package com.bnyro.recorder.util

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.bnyro.recorder.App
import java.io.File

/**
 * Temp-file bookkeeping for lossless recording segments, destination verification, and the
 * in-place self-heal of interrupted files in the output folders.
 *
 * Active segments live in the pending directory as `pending_<sessionStart>_<index>.wav`; a
 * sealed + closed segment is renamed to `ready_<sessionStart>_<index>.wav` and handed to
 * [SegmentPublisher], which is the only component allowed to move data into the output folder.
 * [findPending] therefore only offers interrupted `pending_` recordings for crash recovery.
 */
object WavFinalizer {
    private const val TAG = "WavFinalizer"
    private const val ABSENT_RECENTLY_MS = 2_000L

    data class PendingRecording(
        val file: File,
        val sizeBytes: Long,
        val sessionStart: Long? = null,
        val index: Int = 1
    ) {
        val sizeMb: Double
            get() = sizeBytes / 1024.0 / 1024.0
    }

    /** Recording start time encoded in a pending file name, or null for a foreign name. */
    fun startedAt(pending: File): Long? =
        SegmentNaming.parsePending(pending.name)?.sessionStart

    /** Directory holding pending recordings for the current output location. */
    fun pendingDir(context: Context): File {
        val outputDir = (context.applicationContext as App).fileRepository.getOutputDir()
        val path = outputDir.uri.path
        return if (outputDir.uri.scheme == "file" && path != null) {
            File(path, "tmp").apply { mkdirs() }
        } else {
            File(context.filesDir, "tmp").apply { mkdirs() }
        }
    }

    fun createPendingFile(context: Context, sessionStart: Long, index: Int): File =
        File(pendingDir(context), SegmentNaming.pendingName(sessionStart, index))

    /**
     * Finds interrupted recordings (`pending_*.wav`) left behind by a crash or a save that could
     * not finish. Finished segments waiting in `ready_*.wav` are never offered here.
     * [excludePaths] holds the active recording plus paths owned by known finished segments.
     */
    fun findPending(
        context: Context,
        excludePaths: Set<String> = emptySet()
    ): List<PendingRecording> {
        val roots = mutableSetOf<File>()
        roots += File(context.filesDir, "tmp")
        context.getExternalFilesDir(null)?.let { roots += File(it, "tmp") }
        val now = System.currentTimeMillis()
        return roots
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.listFiles()?.filter { file ->
                    file.isFile &&
                        SegmentNaming.isPending(file.name) &&
                        file.length() >= PcmConverter.HEADER_SIZE &&
                        file.absolutePath !in excludePaths
                } ?: emptyList()
            }
            .sortedByDescending { it.name }
            .map { file ->
                val parsed = SegmentNaming.parsePending(file.name)
                PendingRecording(
                    file = file,
                    sizeBytes = file.length(),
                    sessionStart = parsed?.sessionStart,
                    index = parsed?.index ?: 1
                )
            }
            .filter { now - it.file.lastModified() > ABSENT_RECENTLY_MS }
    }

    fun discardPending(pending: File) {
        if (!pending.delete()) pending.deleteOnExit()
    }

    /**
     * Re-seals WAV files in the output directories whose length fields no longer match the
     * actual file size (e.g. written by an older build). Cheap and safe: files that already
     * account for every byte are left untouched, containers whose header is not the canonical
     * 44-byte layout are never rewritten, and temporary/in-flight publish targets are skipped.
     */
    private val repairedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    fun repairBrokenWavs(context: Context) {
        if (!repairedOnce.compareAndSet(false, true)) return
        val repo = (context.applicationContext as App).fileRepository
        val inFlightNames = runCatching {
            (context.applicationContext as? App)?.segmentRegistry?.snapshot()
                ?.filter { it.state == SegmentState.READY || it.state == SegmentState.PUBLISHING }
                ?.mapNotNull { it.destFinalName }
                ?.toSet()
                ?: emptySet()
        }.getOrDefault(emptySet())
        var repaired = 0
        var skipped = 0
        repo.getOutputDirs().forEach { dir ->
            dir.listFiles()
                .filter { it.isFile && it.name?.endsWith(".wav") == true }
                .forEach file@{ wav ->
                    val name = wav.name ?: return@file
                    if (name in inFlightNames) {
                        skipped++
                        return@file
                    }
                    if (wav.length() < PcmConverter.HEADER_SIZE) {
                        return@file
                    }
                    val before = inspect(context, wav)
                    if (before == null) {
                        skipped++
                        return@file
                    }
                    if (before.ok) {
                        return@file
                    }
                    if (!before.canonical) {
                        skipped++
                        Log.w(TAG, "Skipped foreign WAV layout: $name (${before.describe()})")
                        return@file
                    }
                    if (sealDocument(context, wav)) {
                        val after = inspect(context, wav)
                        if (after != null && after.ok) {
                            repaired++
                            Log.i(TAG, "Repaired $name: was ${before.describe()}")
                            return@file
                        }
                    }
                    skipped++
                    Log.w(TAG, "Could not repair $name: ${before.describe()}")
                }
        }
        if (repaired > 0 || skipped > 0) {
            Log.i(TAG, "repairBrokenWavs: repaired=$repaired skipped=$skipped")
        }
    }

    /** Reads what [document] claims. Reads only headers, never consumes/edits the content. */
    fun inspectDocument(context: Context, document: DocumentFile): PcmConverter.Check? =
        inspect(context, document)

    fun sealDocument(context: Context, document: DocumentFile): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(document.uri, "rw")?.use { pfd ->
                PcmConverter.sealFromSize(pfd.fileDescriptor)
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "Skipped sealing ${document.name}: ${e.message}")
            false
        }
    }

    private fun inspect(context: Context, document: DocumentFile): PcmConverter.Check? {
        return try {
            context.contentResolver.openFileDescriptor(document.uri, "r")?.use { pfd ->
                PcmConverter.inspect(pfd.fileDescriptor)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Skipped reading ${document.name}: ${e.message}")
            null
        }
    }
}
