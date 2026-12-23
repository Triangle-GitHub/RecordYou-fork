package com.bnyro.recorder.ui.models

import android.app.Activity
import android.app.ActivityManager
import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import com.bnyro.recorder.App
import com.bnyro.recorder.R
import com.bnyro.recorder.canvas_overlay.CanvasOverlay
import com.bnyro.recorder.enums.AudioDeviceSource
import com.bnyro.recorder.enums.AudioSource
import com.bnyro.recorder.enums.RecorderState
import com.bnyro.recorder.services.AudioRecorderService
import com.bnyro.recorder.services.LosslessRecorderService
import com.bnyro.recorder.services.RecorderService
import com.bnyro.recorder.services.ScreenRecorderService
import com.bnyro.recorder.util.PermissionHelper
import com.bnyro.recorder.util.Preferences
import com.bnyro.recorder.util.SegmentPublisher
import com.bnyro.recorder.util.SegmentRecord
import com.bnyro.recorder.util.SegmentState
import com.bnyro.recorder.util.WavFinalizer


/** Outcome of a background save, shown briefly in the UI banner. */
class SaveOutcome(val ok: Boolean, val name: String?)
class RecorderModel : ViewModel() {
    private val supportsOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    var recorderState by mutableStateOf(RecorderState.IDLE)
    var isSaving by mutableStateOf(false)
    var saveDone: SaveOutcome? by mutableStateOf(null)
    var pendingBannerDismissed by mutableStateOf(false)
    var pendingRecordings by mutableStateOf<List<WavFinalizer.PendingRecording>>(emptyList())
    var segmentTasks by mutableStateOf<List<SegmentRecord>>(emptyList())
    private var observedPublisher: SegmentPublisher? = null
    private var segmentListener: ((List<SegmentRecord>) -> Unit)? = null
    var recordedTime by mutableStateOf<Long?>(null)
    val recordedAmplitudes = mutableStateListOf<Int>()
    private var activityResult: ActivityResult? = null
    private var canvasOverlay: CanvasOverlay? = null

    private val handler = Handler(Looper.getMainLooper())
    private var saveDoneRunnable: Runnable? = null
    private val saveDoneDismissMs = 3_000L
    private var timeLoopRunning = false
    private var amplitudeLoopRunning = false
    private val tag = "RecorderModel"

    @SuppressLint("StaticFieldLeak")
    private var recorderService: RecorderService? = null
    private var reattaching = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            recorderService = (service as RecorderService.LocalBinder).getService()
            recorderService?.onRecorderStateChanged = {
                recorderState = it
            }
            recorderService?.onSaveStateChanged = { saving, name ->
                isSaving = saving
                if (!saving) markSaveDone(name != null, name)
            }
            if (reattaching) {
                // Activity was recreated while the service kept recording: resume UI state
                // without restarting the recorder.
                reattaching = false
                recorderState = recorderService?.recorderState ?: recorderState
                // Resume the real elapsed time instead of restarting from 0:00.
                recordedTime = (recorderService?.getElapsedSeconds() ?: 0L) * 10
                startElapsedTimeCounter()
                startAmplitudeLoop()
            } else {
                (recorderService as? ScreenRecorderService)?.prepare(activityResult!!)
                if (supportsOverlay) canvasOverlay?.show()
                recorderService?.start()
            }
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            recorderService = null
        }
    }

    /**
     * Binds to a recorder service that is already running (e.g. the activity was
     * recreated after a background stay) so the waveform continues to show.
     */
    fun attachToRunningRecorder(context: Context) {
        if (recorderService != null) return
        val running = listOfNotNull(
            AudioRecorderService::class.java,
            LosslessRecorderService::class.java,
            ScreenRecorderService::class.java
        ).firstOrNull { isServiceRunning(context, it) } ?: return
        reattaching = true
        context.bindService(Intent(context, running), connection, Context.BIND_AUTO_CREATE)
    }

    private fun isServiceRunning(context: Context, serviceClass: Class<*>): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(50).any { it.service.className == serviceClass.name }
    }

    private fun isAnyRecorderRunning(context: Context): Boolean = listOfNotNull(
        AudioRecorderService::class.java,
        LosslessRecorderService::class.java,
        ScreenRecorderService::class.java
    ).any { isServiceRunning(context, it) }

    fun startVideoRecorder(context: Context, result: ActivityResult) {
        activityResult = result
        val serviceIntent = Intent(context, ScreenRecorderService::class.java)
        startRecorderService(context, serviceIntent)
        val showOverlayAnnotation =
            Preferences.prefs.getBoolean(Preferences.showOverlayAnnotationToolKey, false)
        if (supportsOverlay && showOverlayAnnotation) {
            canvasOverlay = CanvasOverlay(context)
        }
    }

    @SuppressLint("NewApi")
    fun startAudioRecorder(context: Context) {
        val audioPermission = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audioPermission.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val internalAudio = Preferences.prefs.getInt(
            Preferences.audioDeviceSourceKey,
            0
        ) == AudioDeviceSource.REMOTE_SUBMIX.value
        if (internalAudio) {
            audioPermission.add(Manifest.permission.CAPTURE_AUDIO_OUTPUT)
        }

        if (!PermissionHelper.checkPermissions(context, audioPermission.toTypedArray())) {
            Toast.makeText(
                context,
                context.getString(R.string.no_sufficient_permissions), Toast.LENGTH_SHORT
            )
                .show()
            return
        }

        val serviceIntent =
            if (Preferences.prefs.getBoolean(Preferences.losslessRecorderKey, false)) {
                Intent(context, LosslessRecorderService::class.java)
            } else {
                Intent(context, AudioRecorderService::class.java)
            }

        startRecorderService(context, serviceIntent)
    }

    private fun startRecorderService(context: Context, intent: Intent) {
        runCatching {
            context.unbindService(connection)
        }

        listOfNotNull(
            AudioRecorderService::class.java,
            ScreenRecorderService::class.java,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) LosslessRecorderService::class.java else null
        ).forEach {
            runCatching {
                context.stopService(Intent(context, it))
            }
        }
        ContextCompat.startForegroundService(context, intent)

        if (Preferences.prefs.getBoolean(Preferences.autoBackOnRecordingStartKey, false)) {
            (context as? Activity)?.moveTaskToBack(true)
        }
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)

        recordedTime = 0L
        startElapsedTimeCounter()
        startAmplitudeLoop()
    }

    fun stopRecording() {
        val service = recorderService
        // Only flip the save banner when a recording is actually being stopped;
        // repeat calls (e.g. RecorderView's state observer after a save finished)
        // must not leave isSaving stuck on.
        if (service is LosslessRecorderService && recorderState != RecorderState.IDLE) {
            isSaving = true
        }
        service?.onDestroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) canvasOverlay?.remove()
        recordedTime = null
        recordedAmplitudes.clear()
    }

    /**
     * Scans for recordings interrupted by a crash / interrupted save. Only genuine crash
     * leftovers (`pending_*` files that are not the active recording and not owned by a known
     * finished segment) are offered; finished segments waiting for publication never appear here.
     */
    fun checkPendingRecordings(context: Context) {
        observeSegments(context)
        val appContext = context.applicationContext as App
        val excludePaths = mutableSetOf<String>()
        // Never offer the recording that is currently running for recovery:
        // its pending file is written continuously and looks "old" between flushes.
        if (isAnyRecorderRunning(context)) {
            Preferences.prefs.getString(Preferences.activePendingRecordKey, null)?.let {
                excludePaths += it
            }
        }
        // Files owned by known finished/failed segments belong to the publish pipeline, not to
        // the crash-recovery prompt (a recovered save can still carry its original pending_ name).
        appContext.segmentRegistry.snapshot()
            .filter { it.state != SegmentState.RECORDING }
            .forEach { excludePaths += it.sourcePath }
        pendingRecordings = WavFinalizer.findPending(appContext, excludePaths)
    }

    private fun observeSegments(context: Context) {
        val publisher = (context.applicationContext as App).segmentPublisher
        if (observedPublisher !== publisher) {
            observedPublisher?.let { pub -> segmentListener?.let { pub.removeListener(it) } }
            val listener: (List<SegmentRecord>) -> Unit = { records ->
                val next = records.filter {
                    it.state == SegmentState.READY ||
                        it.state == SegmentState.PUBLISHING ||
                        it.state == SegmentState.FAILED
                }
                val activeBefore = segmentTasks
                    .filter { it.state == SegmentState.READY || it.state == SegmentState.PUBLISHING }
                    .map { it.id }
                    .toSet()
                val activeNow = next
                    .filter { it.state == SegmentState.READY || it.state == SegmentState.PUBLISHING }
                    .map { it.id }
                    .toSet()
                val failedNow = next.filter { it.state == SegmentState.FAILED }.map { it.id }.toSet()
                val newlyFailed = activeBefore.any { it in failedNow }
                val newlyCompleted = activeBefore.any { it !in activeNow && it !in failedNow }
                segmentTasks = next
                // Lightweight "saved" feedback when a segment finishes outside a stop-save flow.
                if (!isSaving && newlyCompleted && !newlyFailed) {
                    markSaveDone(ok = true, name = null)
                }
            }
            observedPublisher = publisher
            segmentListener = listener
            publisher.addListener(listener)
        } else {
            segmentTasks = publisher.snapshot().filter {
                it.state == SegmentState.READY ||
                    it.state == SegmentState.PUBLISHING ||
                    it.state == SegmentState.FAILED
            }
        }
    }

    override fun onCleared() {
        observedPublisher?.let { pub -> segmentListener?.let { pub.removeListener(it) } }
        observedPublisher = null
        segmentListener = null
        super.onCleared()
    }

    /**
     * Hands interrupted recordings (`pending_*` crash leftovers) to the single publish queue.
     * The source is sealed from its own byte length by the publisher before anything is moved.
     */
    fun savePendingRecordings(context: Context) {
        val pending = pendingRecordings.toList()
        if (pending.isEmpty()) return
        observeSegments(context)
        val publisher = (context.applicationContext as App).segmentPublisher
        pending.forEach { publisher.publishRecovered(it.file) }
        pendingRecordings = emptyList()
    }

    /** Retries every failed segment; keeps its checkpoint / source file. */
    fun retryFailedSegments(context: Context) {
        observeSegments(context)
        val publisher = (context.applicationContext as App).segmentPublisher
        segmentTasks.filter { it.state == SegmentState.FAILED }.forEach { publisher.retry(it.id) }
    }

    /** Deletes the interrupted recordings (caller must confirm with the user first). */
    fun discardPendingRecordings(context: Context) {
        val count = pendingRecordings.size
        val app = context.applicationContext as App
        pendingRecordings.forEach { pending ->
            WavFinalizer.discardPending(pending.file)
            app.segmentRegistry.snapshot()
                .filter { it.sourcePath == pending.file.absolutePath && it.state == SegmentState.RECORDING }
                .forEach { app.segmentRegistry.remove(it.id) }
        }
        pendingRecordings = emptyList()
        Toast.makeText(
            context,
            context.getString(R.string.discarded_pending, count),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** Shows the finished-save banner for a moment, then removes it by itself. */
    private fun markSaveDone(ok: Boolean, name: String?) {
        saveDone = SaveOutcome(ok, name)
        saveDoneRunnable?.let(handler::removeCallbacks)
        val runnable = Runnable { saveDone = null; saveDoneRunnable = null }
        saveDoneRunnable = runnable
        handler.postDelayed(runnable, saveDoneDismissMs)
    }


    @RequiresApi(Build.VERSION_CODES.N)
    fun pauseRecording() {
        recorderService?.pause()
    }

    @RequiresApi(Build.VERSION_CODES.N)
    fun resumeRecording() {
        recorderService?.resume()
    }

    // Both loops always re-post themselves: a single non-ACTIVE tick must never kill
    // them (that used to freeze the timer and the waveform for good).
    private fun updateTime() {
        if (recorderState == RecorderState.ACTIVE) {
            recordedTime = recordedTime?.plus(1)
        }
        handler.postDelayed(this::updateTime, 100)
    }

    private fun updateAmplitude() {
        if (recorderState == RecorderState.ACTIVE) {
            recorderService?.getCurrentAmplitude()?.let {
                if (recordedAmplitudes.size >= 90) recordedAmplitudes.removeAt(0)
                recordedAmplitudes.add(it)
            }
        }
        handler.postDelayed(this::updateAmplitude, 100)
    }

    private fun startElapsedTimeCounter() {
        if (timeLoopRunning) return
        timeLoopRunning = true
        // The loop only guarantees ticking; the value is set by the callers.
        handler.postDelayed(this::updateTime, 100)
    }

    private fun startAmplitudeLoop() {
        if (amplitudeLoopRunning) return
        amplitudeLoopRunning = true
        handler.postDelayed(this::updateAmplitude, 100)
    }

    /**
     * Called on every foreground entry: re-attach if unbounded and resync the
     * timer/amplitude loops with the actual recording state (covers activity
     * recreation and process restarts after a background stay).
     */
    fun onAppResumed(context: Context) {
        if (recorderService == null) attachToRunningRecorder(context)
        runCatching { observeSegments(context) }
        val service = recorderService ?: return
        val actual = service.recorderState
        Log.d(tag, "onAppResumed: bound service state=$actual")
        if (actual == RecorderState.IDLE) {
            if (recorderState != RecorderState.IDLE) recorderState = RecorderState.IDLE
            return
        }
        if (recorderState != actual) recorderState = actual
        // Timer: keep the real elapsed time instead of restarting from 0:00.
        val expected = service.getElapsedSeconds() * 10
        val current = recordedTime
        if (current == null || current < expected - 30) {
            recordedTime = expected
        }
        startElapsedTimeCounter()
        startAmplitudeLoop()
    }

    @SuppressLint("NewApi")
    fun hasScreenRecordingPermissions(context: Context): Boolean {
        val requiredPermissions = arrayListOf<String>()

        val recordAudio =
            Preferences.prefs.getInt(Preferences.audioSourceKey, 0) == AudioSource.MICROPHONE.value

        if (recordAudio) requiredPermissions.add(Manifest.permission.RECORD_AUDIO)

        val internalAudio = Preferences.prefs.getInt(
            Preferences.audioDeviceSourceKey,
            0
        ) == AudioDeviceSource.REMOTE_SUBMIX.value
        if (internalAudio) requiredPermissions.add(Manifest.permission.CAPTURE_AUDIO_OUTPUT)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (requiredPermissions.isEmpty()) return true

        val granted = PermissionHelper.checkPermissions(context, requiredPermissions.toTypedArray())
        if (!granted) {
            Toast.makeText(
                context,
                context.getString(R.string.no_sufficient_permissions), Toast.LENGTH_SHORT
            )
                .show()
        }
        return granted
    }
}
