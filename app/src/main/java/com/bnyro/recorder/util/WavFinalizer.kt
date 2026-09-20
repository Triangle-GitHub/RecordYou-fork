package com.bnyro.recorder.util

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.bnyro.recorder.App
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Moves finished / interrupted WAV recordings from the app's private temp area into the
 * user-selected output directory, and locates interrupted recordings after a crash.
 *
 * Pending files are kept as valid WAV containers (placeholder header + periodic seals), so
 * finalizing is a plain file move - or a buffered copy when the destination lives behind a
 * DocumentsProvider that cannot be renamed into.
 *
 * Every container is sealed from the file's byte length and verified *before* it is published
 * ([publish]); a file that cannot be vouched for is left in tmp for the recovery scan instead
 * of being moved into the library. Containers already in the library that no longer match
 * their own size (e.g. written by an older build) are re-sealed by [repairBrokenWavs].
 */
object WavFinalizer {
    private const val TAG = "WavFinalizer"
    private const val PENDING_PREFIX = "pending_"
    private const val RECOVERED_PREFIX = "Recovered_"
    private const val COPY_BUFFER_SIZE = 256 * 1024
    private const val ABSENT_RECENTLY_MS = 2_000L

    data class PendingRecording(val file: File, val sizeBytes: Long) {
        val sizeMb: Double
            get() = sizeBytes / 1024.0 / 1024.0
    }

    /** Outcome of publishing one recording. [published] is null when nothing was moved. */
    data class PublishResult(val published: DocumentFile?, val check: PcmConverter.Check?) {
        val ok: Boolean get() = published != null
    }

    /** Recording start time encoded in a pending file name, or null for a foreign name. */
    fun startedAt(pending: File): Long? =
        pending.name.removePrefix(PENDING_PREFIX).removeSuffix(".wav").toLongOrNull()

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

    fun createPendingFile(context: Context): File =
        File(pendingDir(context), "${PENDING_PREFIX}${System.currentTimeMillis()}.wav")

    /**
     * Finds pending recordings left behind by a crash or an interrupted save.
     * [excludePath] is the pending file of a still running recording - it must never be
     * offered for recovery.
     */
    fun findPending(context: Context, excludePath: String? = null): List<PendingRecording> {
        val roots = mutableSetOf<File>()
        roots += File(context.filesDir, "tmp")
        context.getExternalFilesDir(null)?.let { roots += File(it, "tmp") }
        val now = System.currentTimeMillis()
        return roots
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.listFiles()?.filter { file ->
                    file.isFile &&
                        file.name.startsWith(PENDING_PREFIX) &&
                        file.name.endsWith(".wav") &&
                        file.length() >= PcmConverter.HEADER_SIZE &&
                        file.absolutePath != excludePath
                } ?: emptyList()
            }
            .sortedByDescending { it.name }
            .map { PendingRecording(it, it.length()) }
            .filter { now - it.file.lastModified() > ABSENT_RECENTLY_MS }
    }

    /**
     * Seals the container from the file's own byte length, verifies it, moves it into the
     * output directory and verifies it once more under its final name.
     *
     * Refuses to publish when the container cannot be sealed or does not account for every
     * byte on disk: such a file would silently lose its tail in every strict reader, so it is
     * left in tmp for the recovery scan (and the next start's repair pass) instead.
     */
    fun publish(
        context: Context,
        pending: File,
        recovered: Boolean = false,
        suffix: String = "",
        timestampMs: Long? = null
    ): PublishResult {
        val check = PcmConverter.sealFromSize(pending)
        if (check == null || !check.ok) {
            Log.e(TAG, "Refusing to publish ${pending.name}: ${check?.describe() ?: "cannot be sealed"}")
            return PublishResult(null, check)
        }

        val dest = finalizeToOutput(context, pending, recovered, suffix, timestampMs)
            ?: return PublishResult(null, check)

        // Verify what actually landed under the destination name: a copy through a
        // DocumentsProvider can end short, and a rename keeps whatever the header said.
        val landed = inspect(context, dest)
        if (landed == null) {
            Log.w(TAG, "Published ${dest.name} without verification (cannot read it back)")
            return PublishResult(dest, check)
        }
        if (landed.ok) return PublishResult(dest, landed)

        Log.w(TAG, "Published ${dest.name} is inconsistent (${landed.describe()}), re-sealing")
        seal(context, dest)
        val resealed = inspect(context, dest)
        if (resealed != null && resealed.ok) return PublishResult(dest, resealed)

        // Never delete the user's audio, but do not claim success either.
        Log.e(TAG, "Could not verify ${dest.name}: ${resealed?.describe() ?: "unreadable"} - file kept")
        return PublishResult(dest, resealed ?: landed)
    }

    /**
     * Moves a pending WAV into the output directory. Uses an atomic rename when the
     * destination is a real path the app owns, otherwise falls back to a buffered copy.
     * Returns the destination document, or null on failure.
     */
    fun finalizeToOutput(
        context: Context,
        pending: File,
        recovered: Boolean = false,
        suffix: String = "",
        timestampMs: Long? = null
    ): DocumentFile? {
        val repo = (context.applicationContext as App).fileRepository
        val outputDir = repo.getOutputDir()
        // Name the file after the moment the recording started (encoded in the pending name).
        // [timestampMs] overrides it for rolled-over segments, which are named after the start
        // of the recording they belong to plus their segment suffix.
        val startMs = timestampMs ?: startedAt(pending)
        val dest = repo.getUniqueOutputFile(
            "wav",
            if (recovered) RECOVERED_PREFIX else "",
            startMs,
            suffix
        ) ?: return null

        return try {
            if (outputDir.uri.scheme == "file" && outputDir.uri.path != null) {
                val destName = dest.name ?: return null
                if (pending.renameTo(File(outputDir.uri.path, destName))) {
                    return dest
                }
            }
            // DocumentsProvider destination: stream-copy, then drop the temp file.
            context.contentResolver.openOutputStream(dest.uri, "w")?.use { out ->
                FileInputStream(pending).use { input ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                    }
                }
            } ?: return null
            if (!pending.delete()) pending.deleteOnExit()
            dest
        } catch (e: IOException) {
            Log.e(TAG, "Failed to finalize ${pending.name}", e)
            null
        }
    }

    fun discardPending(pending: File) {
        if (!pending.delete()) pending.deleteOnExit()
    }

    /**
     * Re-seals WAV files in the output directories whose length fields no longer match the
     * actual file size (e.g. a save that was interrupted mid-copy, or a recording published by
     * an older build with a stale header). Cheap and safe: files that already account for
     * every byte are left untouched, and containers whose header is not the canonical 44-byte
     * layout (a foreign WAV with extra chunks) are never rewritten by offset.
     */
    private val repairedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    fun repairBrokenWavs(context: Context) {
        if (!repairedOnce.compareAndSet(false, true)) return
        val repo = (context.applicationContext as App).fileRepository
        var repaired = 0
        var skipped = 0
        repo.getOutputDirs().forEach { dir ->
            dir.listFiles()
                .filter { it.isFile && it.name?.endsWith(".wav") == true }
                .forEach file@{ wav ->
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
                        Log.w(TAG, "Skipped foreign WAV layout: ${wav.name} (${before.describe()})")
                        return@file
                    }
                    if (seal(context, wav)) {
                        val after = inspect(context, wav)
                        if (after != null && after.ok) {
                            repaired++
                            Log.i(TAG, "Repaired ${wav.name}: was ${before.describe()}")
                            return@file
                        }
                    }
                    skipped++
                    Log.w(TAG, "Could not repair ${wav.name}: ${before.describe()}")
                }
        }
        if (repaired > 0 || skipped > 0) {
            Log.i(TAG, "repairBrokenWavs: repaired=$repaired skipped=$skipped")
        }
    }

    private fun seal(context: Context, document: DocumentFile): Boolean {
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
