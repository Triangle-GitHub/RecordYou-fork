package com.bnyro.recorder.services

import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.bnyro.recorder.App
import com.bnyro.recorder.R
import com.bnyro.recorder.enums.RecorderState
import com.bnyro.recorder.util.PcmConverter
import com.bnyro.recorder.util.Preferences
import com.bnyro.recorder.util.SegmentNaming
import com.bnyro.recorder.util.SegmentPolicy
import com.bnyro.recorder.util.SegmentRecord
import com.bnyro.recorder.util.SegmentState
import com.bnyro.recorder.util.WavFinalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Lossless (raw PCM) recorder.
 *
 * Leaves a valid WAV at every moment: a placeholder header is written first and the length
 * fields are re-sealed from the file's own byte length, so even an interrupted recording stays
 * a recognizable, playable file that can simply be moved to the output directory later.
 *
 * Segments are identified by the recording start (`sessionStart`) plus a 1-based index. The
 * active segment is `pending_...`; once sealed and closed it is renamed to `ready_...` and
 * handed to [com.bnyro.recorder.util.SegmentPublisher], which is the only component publishing
 * finished segments into the output folder (single-flight, crash-resumable, retried once
 * automatically).
 */
@RequiresApi(Build.VERSION_CODES.M)
class LosslessRecorderService : RecorderService() {
    override val notificationTitle: String
        get() = getString(R.string.recording_audio)

    override val fgServiceType: Int?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            null
        }

    private var audioRecorder: AudioRecord? = null
    private var recorderThread: Thread? = null
    private var pendingFile: File? = null
    private var currentMaxAmplitude: Int? = null

    /** Start of the whole recording, shared by every segment name in this session. */
    private var sessionStart = 0L

    /** 1-based index of the segment currently being recorded. */
    private var segmentIndex = 1

    /** Released by the writer thread as its last act, whatever the outcome was. */
    private var writerDone = CountDownLatch(1)
    private var writerStarted = false

    private val registry get() = (application as App).segmentRegistry
    private val publisher get() = (application as App).segmentPublisher

    private val pcmConverter = PcmConverter(
        SAMPLING_RATE.toLong(),
        CHANNEL_COUNT,
        16
    )

    /** Requests the recording thread to refresh the WAV header lengths (pause/stop). */
    private val patchRequested = AtomicBoolean(false)

    /** Guards [onDestroy] so a repeated call (UI, notification, framework) runs the save once. */
    private var finalizeStarted = false

    @SuppressLint("MissingPermission")
    override fun start() {
        // The framework can hand the same instance to a new recording (start → stop → start),
        // so every run gets its own bookkeeping.
        val done = CountDownLatch(1)
        writerDone = done
        writerStarted = false
        finalizeStarted = false
        patchRequested.set(false)
        segmentIndex = 1
        sessionStart = System.currentTimeMillis()

        super.start()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val audioFormat: AudioFormat = AudioFormat.Builder()
                .setSampleRate(SAMPLING_RATE)
                .setChannelMask(CHANNEL_IN)
                .setEncoding(FORMAT)
                .build()

            audioRecorder = AudioRecord(
                MediaRecorder.AudioSource.DEFAULT,
                audioFormat.sampleRate,
                audioFormat.channelMask,
                audioFormat.encoding,
                BUFFER_SIZE_IN_BYTES
            )
        }

        val pending = WavFinalizer.createPendingFile(this, sessionStart, segmentIndex)
        pendingFile = pending
        try {
            writePlaceholder(pending)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to create pending recording", e)
            registry.remove(SegmentNaming.id(sessionStart, segmentIndex))
            onDestroy()
            return
        }
        registry.put(
            SegmentRecord(
                sessionStart = sessionStart,
                index = segmentIndex,
                sourcePath = pending.absolutePath,
                state = SegmentState.RECORDING
            )
        )
        // Remember which pending file belongs to the running recording so the recovery
        // scan never mistakes it for an interrupted one.
        Preferences.edit { putString(Preferences.activePendingRecordKey, pending.absolutePath) }

        audioRecorder?.startRecording()

        writerStarted = true
        recorderThread = thread(true) {
            writeAudioDataToFile(done)
        }
    }

    private fun writePlaceholder(file: File) {
        BufferedOutputStream(FileOutputStream(file), COPY_BUFFER_SIZE).use { out ->
            pcmConverter.writePlaceholder(out)
        }
    }

    private fun openSegmentStream(file: File) =
        BufferedOutputStream(FileOutputStream(file, true), COPY_BUFFER_SIZE)

    private fun writeAudioDataToFile(done: CountDownLatch) {
        val data = ByteArray(BUFFER_SIZE_IN_BYTES / 2)
        var chunksSincePatch = 0
        var segmentBytes = 0L
        try {
            // Append: the placeholder header was already written in start().
            var segment = pendingFile ?: run {
                Log.e(TAG, "No pending file - aborting recording thread")
                return
            }
            var out = openSegmentStream(segment)
            while (recorderState != RecorderState.IDLE) {
                val read = audioRecorder?.read(data, 0, data.size) ?: 0
                if (read > 0) {
                    if (recorderState == RecorderState.ACTIVE) {
                        out.write(data, 0, read)
                        segmentBytes += read
                        currentMaxAmplitude = maxAmplitude(data, read)
                    }
                    chunksSincePatch++
                } else {
                    // Recorder stopped (paused or finishing) - avoid busy-spinning.
                    Thread.sleep(50)
                }
                if (chunksSincePatch >= CHUNKS_PER_PATCH || patchRequested.getAndSet(false)) {
                    out.flush()
                    // Seal from the file length, not from a counter: the two can only disagree
                    // if something is still buffered.
                    PcmConverter.sealFromSize(segment)
                    chunksSincePatch = 0
                }
                if (SegmentPolicy.shouldRollOver(segmentBytes)) {
                    // 32-bit WAV fields cannot declare more than ~4 GiB of PCM: finish this
                    // segment, hand it to the publisher and keep recording into a fresh file.
                    out.flush()
                    out.close()
                    Log.i(
                        TAG,
                        "Segment $segmentIndex reached the single-file limit " +
                            "(${PcmConverter.sealFromSize(segment)?.describe()})"
                    )
                    finishSegment(segment, segmentIndex)
                    segmentIndex++
                    val fresh = WavFinalizer.createPendingFile(this, sessionStart, segmentIndex)
                    pendingFile = fresh
                    writePlaceholder(fresh)
                    registry.put(
                        SegmentRecord(
                            sessionStart = sessionStart,
                            index = segmentIndex,
                            sourcePath = fresh.absolutePath,
                            state = SegmentState.RECORDING
                        )
                    )
                    Preferences.edit {
                        putString(Preferences.activePendingRecordKey, fresh.absolutePath)
                    }
                    segment = fresh
                    out = openSegmentStream(fresh)
                    segmentBytes = 0L
                    chunksSincePatch = 0
                }
            }
            // Normal stop: the writer seals its own container as its last act - that is the
            // only place that can know the true byte count is on disk.
            out.flush()
            out.close()
            Log.i(TAG, "Writer finished: ${PcmConverter.sealFromSize(segment)?.describe()}")
        } catch (t: Throwable) {
            // Includes IllegalStateException from an AudioRecord released by onDestroy.
            Log.e(TAG, "Failed to write audio data", t)
        } finally {
            done.countDown()
        }
    }

    /**
     * A closed + sealed segment becomes `ready_<sessionStart>_<index>.wav` (same directory
     * rename) and is handed to the single publish queue. Renaming first means a crash can never
     * leave a completed segment looking like an interrupted `pending_` recording.
     */
    private fun finishSegment(segment: File, index: Int) {
        val ready = File(segment.parentFile, SegmentNaming.readyName(sessionStart, index))
        val source = if (segment.renameTo(ready)) {
            ready
        } else {
            Log.w(TAG, "Could not rename ${segment.name} to ${ready.name}; publishing in place")
            segment
        }
        publisher.markReady(source, sessionStart, index)
    }

    /** Peak amplitude over the first [length] bytes, without allocating per chunk. */
    private fun maxAmplitude(bytes: ByteArray, length: Int): Int {
        var max = 0
        var i = 0
        while (i < length - 1) {
            val sample = (((bytes[i + 1].toInt() and 0xFF) shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            val abs = if (sample < 0) -sample else sample
            if (abs > max) max = abs
            i += 2
        }
        return max
    }

    @RequiresApi(Build.VERSION_CODES.N)
    override fun pause() {
        super.pause()
        audioRecorder?.stop()
        // Seal the WAV header at the pause point so the file is complete up to here.
        patchRequested.set(true)
    }

    @RequiresApi(Build.VERSION_CODES.N)
    override fun resume() {
        super.resume()
        audioRecorder?.startRecording()
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        if (finalizeStarted) return
        finalizeStarted = true

        runCatching {
            recorderState = RecorderState.IDLE
            onRecorderStateChanged(recorderState)
        }
        cancelRecordingNotification()
        onSaveStateChanged(true, null)

        audioRecorder?.stop()
        audioRecorder?.release()
        audioRecorder = null
        val recordingThread = recorderThread
        recorderThread = null
        val session = sessionStart

        (application as App).appScope.launch {
            var saveName: String? = null
            withContext(Dispatchers.IO) {
                // The writer seals the container when it finishes; wait for it so a header that
                // lags the bytes on disk can never reach the library. Bounded: if the writer is
                // wedged we leave the file in tmp for the recovery scan instead of publishing a
                // container we cannot vouch for.
                val finished = !writerStarted ||
                    writerDone.await(WRITER_DONE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (finished) {
                    recordingThread?.let { runCatching { it.join(100) } }
                    // Read after the writer stopped: a rollover might have just moved the
                    // session to the next segment.
                    val pending = pendingFile
                    val finalIndex = segmentIndex
                    if (pending != null && pending.exists() && pending.length() > PcmConverter.HEADER_SIZE) {
                        finishSegment(pending, finalIndex)
                        // Keep the foreground service alive until every segment of this session
                        // has been published (or failed after its automatic retry).
                        publisher.awaitSession(session)
                        val failed = publisher.hasFailed(session)
                        val last = publisher.lastPublishedName(session, finalIndex)
                        if (!failed) saveName = last
                    } else {
                        pending?.let { runCatching { it.delete() } }
                        if (session > 0) registry.remove(SegmentNaming.id(session, finalIndex))
                    }
                    pendingFile = null
                } else {
                    Log.e(
                        TAG,
                        "Writer still busy after ${WRITER_DONE_TIMEOUT_MS}ms - leaving " +
                            "${pendingFile?.name} for the recovery scan"
                    )
                }
            }
            // The recording is no longer pending, whatever the outcome was.
            Preferences.edit { remove(Preferences.activePendingRecordKey) }
            withContext(Dispatchers.Main) {
                onSaveStateChanged(false, saveName)
            }
            cleanupAndStop()
        }
    }

    override fun getCurrentAmplitude() = currentMaxAmplitude

    companion object {
        private const val TAG = "LosslessRecorderService"
        private const val SAMPLING_RATE = 44100
        private const val CHANNEL_COUNT = 2
        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_STEREO
        private const val FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val COPY_BUFFER_SIZE = 256 * 1024
        private const val WRITER_DONE_TIMEOUT_MS = 5_000L

        /** Patch the WAV header roughly every 5 seconds of audio (at 44.1kHz stereo). */
        private const val CHUNKS_PER_PATCH = 64

        private val BUFFER_SIZE_IN_BYTES = 2 * AudioRecord.getMinBufferSize(
            SAMPLING_RATE,
            CHANNEL_IN,
            FORMAT
        )
    }
}
