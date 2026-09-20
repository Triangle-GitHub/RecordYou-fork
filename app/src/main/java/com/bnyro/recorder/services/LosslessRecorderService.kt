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
import com.bnyro.recorder.util.SegmentPolicy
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
 * Two invariants keep that promise honest (see the 2026-09 "WAV tail" defect report):
 *  - the header is *only* sealed from the file length, and the writer thread performs the final
 *    seal before it exits. A header written from a counter that lags the bytes on disk (or from
 *    `available()` while the writer still runs) is exactly how a container ends up declaring
 *    less audio than it holds;
 *  - a recording that outgrows what the 32-bit WAV length fields can express rolls over into a
 *    new file ([SegmentPolicy]) instead of silently wrapping around.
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

    /** Start of the whole recording, so every rolled-over segment is named after it. */
    private var recordingStartMs = 0L

    /** Released by the writer thread as its last act, whatever the outcome was. */
    private var writerDone = CountDownLatch(1)
    private var writerStarted = false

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
        // so every run gets its own bookkeeping: a latch left at zero by the previous run
        // would let the save publish before the writer had sealed its file.
        val done = CountDownLatch(1)
        writerDone = done
        writerStarted = false
        finalizeStarted = false
        patchRequested.set(false)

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

        val pending = WavFinalizer.createPendingFile(this)
        pendingFile = pending
        recordingStartMs = WavFinalizer.startedAt(pending) ?: System.currentTimeMillis()
        // Remember which pending file belongs to the running recording so the recovery
        // scan never mistakes it for an interrupted one.
        Preferences.edit { putString(Preferences.activePendingRecordKey, pending.absolutePath) }
        try {
            writePlaceholder(pending)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to create pending recording", e)
            onDestroy()
            return
        }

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
        var segmentIndex = 1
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
                    // segment and keep recording into a fresh file instead of wrapping.
                    out.flush()
                    out.close()
                    Log.i(
                        TAG,
                        "Segment $segmentIndex reached the single-file limit " +
                            "(${PcmConverter.sealFromSize(segment)?.describe()})"
                    )
                    handOverSegment(segment, segmentIndex)
                    segmentIndex++
                    val fresh = WavFinalizer.createPendingFile(this)
                    pendingFile = fresh
                    Preferences.edit {
                        putString(Preferences.activePendingRecordKey, fresh.absolutePath)
                    }
                    writePlaceholder(fresh)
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
     * Publishing a finished segment must not block the recorder (a SAF copy of a multi-GB
     * segment would stall `AudioRecord` and drop audio), so it happens on the app scope. If the
     * process dies during the hand-over the segment is still a sealed `pending_*.wav` in tmp
     * and the recovery scan offers it like any other interrupted recording.
     */
    private fun handOverSegment(finished: File, index: Int) {
        val context = applicationContext
        val suffix = SegmentPolicy.suffixFor(index)
        val startMs = recordingStartMs
        (application as App).appScope.launch {
            val result = runCatching {
                WavFinalizer.publish(
                    context,
                    finished,
                    recovered = false,
                    suffix = suffix,
                    timestampMs = startMs
                )
            }.getOrNull()
            if (result?.ok != true) {
                Log.e(TAG, "Failed to publish segment $index (${finished.name})")
            }
        }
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
        val pending = pendingFile

        (application as App).appScope.launch {
            withContext(Dispatchers.IO) {
                // The writer seals the container when it finishes; wait for it so a header that
                // lags the bytes on disk can never reach the library. Bounded: if the writer is
                // wedged we leave the file in tmp for the recovery scan (which seals it again on
                // its own) instead of publishing a container we cannot vouch for.
                val finished = !writerStarted ||
                    writerDone.await(WRITER_DONE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (finished) {
                    recordingThread?.let { runCatching { it.join(100) } }
                    if (pending != null && pending.exists() && pending.length() > PcmConverter.HEADER_SIZE) {
                        outputFile = WavFinalizer.publish(
                            this@LosslessRecorderService,
                            pending,
                            timestampMs = recordingStartMs
                        ).published
                    } else {
                        runCatching { pending?.delete() }
                    }
                } else {
                    Log.e(
                        TAG,
                        "Writer still busy after ${WRITER_DONE_TIMEOUT_MS}ms - leaving " +
                            "${pending?.name} for the recovery scan"
                    )
                }
            }
            // The recording is no longer pending, whatever the outcome was.
            Preferences.edit { remove(Preferences.activePendingRecordKey) }
            withContext(Dispatchers.Main) {
                onSaveStateChanged(false, outputFile?.name)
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

        /** Patch the WAV header roughly every 5 seconds of audio (at 44.1kHz stereo). */
        private const val CHUNKS_PER_PATCH = 64

        /** How long the save waits for the writer to seal and close its file. */
        private const val WRITER_DONE_TIMEOUT_MS = 5_000L

        private val BUFFER_SIZE_IN_BYTES = 2 * AudioRecord.getMinBufferSize(
            SAMPLING_RATE,
            CHANNEL_IN,
            FORMAT
        )
    }
}
