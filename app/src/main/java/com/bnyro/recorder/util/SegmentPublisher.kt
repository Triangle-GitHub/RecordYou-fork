package com.bnyro.recorder.util

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.bnyro.recorder.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single background channel that publishes finished recording segments into the output folder.
 *
 * Guarantees:
 *  - one publish task per source segment (single-flight, FIFO); duplicate requests reuse the
 *    queued/running task instead of copying a multi-GB file twice;
 *  - the source segment is only deleted after the destination exists, verifies as a complete
 *    canonical WAV and is visible under its final name; failures keep both source and checkpoint;
 *  - content (SAF) copies write to a hidden `<final>.part` file and checkpoint their progress so
 *    a crash or kill resumes from the last checkpoint instead of starting over;
 *  - every failure is retried once automatically; a second failure stops in [SegmentState.FAILED]
 *    with the error recorded for the UI / explicit retry.
 */
class SegmentPublisher(private val app: App) {
    private val registry: SegmentRegistry get() = app.segmentRegistry

    private val queueLock = Any()
    private val queued = ArrayDeque<String>()
    private var workerJob: Job? = null
    private var processingId: String? = null

    private val listeners = CopyOnWriteArrayList<(List<SegmentRecord>) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val publishedNames = ConcurrentHashMap<String, String>()

    /** Current registry snapshot (all states). */
    fun snapshot(): List<SegmentRecord> = registry.snapshot()

    fun addListener(listener: (List<SegmentRecord>) -> Unit) {
        listeners.add(listener)
        val initial = snapshot()
        mainHandler.post { listeners.forEach { it(initial) } }
    }

    fun removeListener(listener: (List<SegmentRecord>) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val snapshot = snapshot()
        mainHandler.post { listeners.forEach { it(snapshot) } }
    }

    /** Registers a newly opened active segment (called by the lossless recorder). */
    fun registerRecording(source: File, sessionStart: Long, index: Int) {
        registry.put(
            SegmentRecord(
                sessionStart = sessionStart,
                index = index,
                sourcePath = source.absolutePath,
                state = SegmentState.RECORDING
            )
        )
        notifyListeners()
    }

    /**
     * Registers a sealed + closed segment and queues it for publishing. Idempotent for the same
     * session/segment: re-registering the same source does not reset pending publish progress.
     */
    fun markReady(source: File, sessionStart: Long, index: Int, recovered: Boolean = false) {
        val id = SegmentNaming.id(sessionStart, index)
        val existing = registry.get(id)
        if (existing != null && existing.sourcePath == source.absolutePath &&
            existing.state != SegmentState.RECORDING
        ) {
            // Already known finished segment; just make sure it is queued.
            enqueue(id)
            return
        }
        registry.put(
            SegmentRecord(
                sessionStart = sessionStart,
                index = index,
                sourcePath = source.absolutePath,
                state = SegmentState.READY,
                sourceBytes = source.length(),
                recovered = existing?.recovered ?: recovered
            )
        )
        notifyListeners()
        enqueue(id)
    }

    /** Queues a crash leftover (`pending_...wav`) for recovered publishing. */
    fun publishRecovered(file: File) {
        val parsed = SegmentNaming.parsePending(file.name)
        val sessionStart = parsed?.sessionStart ?: file.lastModified()
        var index = parsed?.index ?: 1
        while (true) {
            val existing = registry.get(SegmentNaming.id(sessionStart, index))
            if (existing == null || existing.sourcePath == file.absolutePath) break
            index++
        }
        val existing = registry.get(SegmentNaming.id(sessionStart, index))
        if (existing != null && existing.sourcePath == file.absolutePath &&
            existing.state != SegmentState.RECORDING
        ) {
            enqueue(existing.id)
            return
        }
        markReady(file, sessionStart, index, recovered = true)
    }

    /** Explicit user retry of a failed segment; keeps checkpoint / temp destination. */
    fun retry(recordId: String): Boolean {
        val updated = registry.update(recordId) { rec ->
            if (rec.state == SegmentState.FAILED) {
                rec.copy(state = SegmentState.READY, retries = 0, error = null)
            } else {
                rec
            }
        } ?: return false
        notifyListeners()
        if (updated.state == SegmentState.READY) enqueue(updated.id)
        return true
    }

    fun lastPublishedName(sessionStart: Long, maxIndex: Int): String? {
        for (index in maxIndex downTo 1) {
            publishedNames[SegmentNaming.id(sessionStart, index)]?.let { return it }
        }
        return null
    }

    fun hasFailed(sessionStart: Long): Boolean =
        registry.snapshot().any { it.sessionStart == sessionStart && it.state == SegmentState.FAILED }

    /** Suspends until every segment of [sessionStart] has been published or failed. */
    suspend fun awaitSession(sessionStart: Long) {
        while (registry.snapshot().any {
                it.sessionStart == sessionStart &&
                    (it.state == SegmentState.READY || it.state == SegmentState.PUBLISHING)
            }
        ) {
            delay(250)
        }
    }

    /** Called once from [App.onCreate]: reconcile state left over by a crash and resume work. */
    fun resumeOnStartup() {
        app.appScope.launch(Dispatchers.IO) {
            runCatching { reconcile() }.onFailure {
                Log.e(TAG, "Failed to reconcile segments", it)
            }
        }
    }

    private fun reconcile() {
        val records = registry.snapshot()
        for (rec in records) {
            when (rec.state) {
                SegmentState.RECORDING -> {
                    val pending = File(rec.sourcePath)
                    val ready = pending.parentFile?.let { File(it, SegmentNaming.readyName(rec.sessionStart, rec.index)) }
                    if (!pending.exists() && ready != null && ready.exists()) {
                        // Crash between rename-to-ready and registry update.
                        val updated = registry.update(rec.id) {
                            it.copy(sourcePath = ready.absolutePath, state = SegmentState.READY, sourceBytes = ready.length())
                        }
                        updated?.let { enqueue(it.id) }
                    } else if (!pending.exists()) {
                        // Neither file exists: stale record.
                        registry.remove(rec.id)
                    }
                    // pending still exists -> interrupted recording, left for the recovery banner
                }
                SegmentState.READY, SegmentState.PUBLISHING -> {
                    val source = File(rec.sourcePath)
                    if (source.exists()) {
                        enqueue(rec.id)
                    } else {
                        val destDoc = rec.destFinalName?.let { resolveOutputDir(rec)?.findFile(it) }
                        when {
                            destDoc != null && inspectDocument(destDoc)?.ok == true ->
                                registry.remove(rec.id)
                            destDoc != null ->
                                registry.update(rec.id) {
                                    it.copy(state = SegmentState.FAILED, error = "source recording is missing")
                                }
                            else -> {
                                registry.remove(rec.id)
                                Log.w(TAG, "Dropping stale segment record ${rec.id}: source is gone")
                            }
                        }
                    }
                }
                SegmentState.FAILED -> {
                    val source = File(rec.sourcePath)
                    if (!source.exists() && finalDestinationExists(rec)) {
                        registry.remove(rec.id)
                    }
                }
                SegmentState.PUBLISHED -> registry.remove(rec.id)
            }
        }

        // Adopt unregistered ready segments left in tmp (e.g. after losing the registry file).
        for (dir in tmpDirs()) {
            val files = dir.listFiles() ?: continue
            for (file in files) {
                if (!file.isFile) continue
                val parsed = SegmentNaming.parseReady(file.name) ?: continue
                val known = registry.findBySource(file.absolutePath)
                if (known != null) {
                    if (known.state == SegmentState.RECORDING ||
                        known.state == SegmentState.PUBLISHED
                    ) {
                        registry.update(known.id) {
                            it.copy(state = SegmentState.READY, sourceBytes = file.length())
                        }?.let { enqueue(it.id) }
                    }
                    continue
                }
                var index = parsed.index
                while (registry.get(SegmentNaming.id(parsed.sessionStart, index)) != null) index++
                val record = SegmentRecord(
                    sessionStart = parsed.sessionStart,
                    index = index,
                    sourcePath = file.absolutePath,
                    state = SegmentState.READY,
                    sourceBytes = file.length()
                )
                registry.put(record)
                enqueue(record.id)
            }
        }
        notifyListeners()
    }

    private fun tmpDirs(): List<File> {
        val dirs = mutableListOf(File(app.filesDir, "tmp"))
        app.getExternalFilesDir(null)?.let { dirs += File(it, "tmp") }
        return dirs.filter { it.isDirectory }
    }

    private fun enqueue(id: String) {
        synchronized(queueLock) {
            if (processingId == id) return
            if (queued.contains(id)) return
            queued.add(id)
            if (workerJob?.isActive != true) {
                workerJob = app.appScope.launch { workerLoop() }
            }
        }
    }

    private suspend fun workerLoop() {
        while (true) {
            val id = synchronized(queueLock) {
                val next = queued.removeFirstOrNull()
                if (next == null) {
                    workerJob = null
                    ""
                } else {
                    processingId = next
                    next
                }
            }
            if (id.isEmpty()) return
            try {
                process(id)
            } catch (t: Throwable) {
                Log.e(TAG, "Unexpected failure processing segment $id", t)
                val msg = t.message ?: t.javaClass.simpleName
                registry.update(id) { it.copy(state = SegmentState.FAILED, error = msg) }
                notifyListeners()
            } finally {
                synchronized(queueLock) {
                    if (processingId == id) processingId = null
                }
            }
        }
    }

    private suspend fun process(id: String) {
        var autoRetried = false
        while (true) {
            val record = registry.get(id) ?: return
            if (record.state == SegmentState.FAILED || record.state == SegmentState.PUBLISHED) return
            val source = File(record.sourcePath)
            var retryable = true
            var message: String? = null
            try {
                if (!source.exists() || source.length() <= PcmConverter.HEADER_SIZE) {
                    retryable = false
                    message = "recording file is missing or empty"
                } else {
                    val sealed = PcmConverter.sealFromSize(source)
                    if (sealed == null || !sealed.ok) {
                        retryable = false
                        message = "cannot seal recording (${sealed?.describe() ?: "unreadable"})"
                    } else {
                        publishRecord(record, source, sealed.fileSize)
                        return
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Publish attempt failed for $id", t)
                message = t.message ?: t.javaClass.simpleName
                if (isOutOfSpace(t)) retryable = false
            }

            val msg = message ?: "save failed"
            val current = registry.get(id) ?: return
            if (retryable && !autoRetried && current.retries < 1) {
                autoRetried = true
                registry.update(id) {
                    it.copy(state = SegmentState.READY, retries = it.retries + 1, error = msg)
                }
                notifyListeners()
                delay(AUTO_RETRY_DELAY_MS)
                continue
            }
            registry.update(id) { it.copy(state = SegmentState.FAILED, error = msg) }
            notifyListeners()
            return
        }
    }

    private fun isOutOfSpace(t: Throwable): Boolean {
        val text = (t.message ?: "").lowercase()
        return text.contains("no space") || text.contains("enospc")
    }

    private fun publishRecord(record: SegmentRecord, source: File, sourceLength: Long) {
        val outputDir = resolveOutputDir(record) ?: app.fileRepository.getOutputDir()
        val treeUri = outputDir.uri.toString()
        val prefix = if (record.recovered) RECOVERED_PREFIX else ""
        val finalName = record.destFinalName ?: app.fileRepository.getUniqueOutputName(
            extension = "wav",
            prefix = prefix,
            timestampMs = record.sessionStart,
            suffix = SegmentPolicy.suffixFor(record.index)
        ) ?: throw IOException("cannot create a file in the target folder")
        val updated = registry.update(record.id) {
            it.copy(
                state = SegmentState.PUBLISHING,
                sourceBytes = sourceLength,
                destTreeUri = treeUri,
                destFinalName = finalName,
                error = null
            )
        } ?: return
        notifyListeners()
        if (outputDir.uri.scheme == "file" && outputDir.uri.path != null) {
            publishFileScheme(updated, source, sourceLength, outputDir, finalName)
        } else {
            publishContentScheme(updated, source, sourceLength, outputDir, finalName)
        }
    }

    private fun resolveOutputDir(record: SegmentRecord): DocumentFile? {
        val uriString = record.destTreeUri ?: return null
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        return try {
            when (uri.scheme) {
                "file" -> uri.path?.let { DocumentFile.fromFile(File(it)) }
                "content" -> DocumentFile.fromTreeUri(app, uri)
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun finalDestinationExists(record: SegmentRecord): Boolean {
        val name = record.destFinalName ?: return false
        val dir = resolveOutputDir(record) ?: return false
        val doc = dir.findFile(name) ?: return false
        return inspectDocument(doc)?.ok == true
    }

    // ---- file:// output directory: atomic rename fast path ----

    private fun publishFileScheme(
        record: SegmentRecord,
        source: File,
        sourceLength: Long,
        outputDir: DocumentFile,
        finalName: String
    ) {
        val dir = File(outputDir.uri.path!!)
        dir.mkdirs()
        val dest = File(dir, finalName)
        if (dest.exists()) {
            val check = PcmConverter.inspect(dest)
            if (check?.ok == true && dest.length() == sourceLength) {
                if (source.exists()) source.delete()
                onPublished(record, finalName, DocumentFile.fromFile(dest))
                return
            }
            throw IOException("output file already exists: $finalName")
        }
        if (source.renameTo(dest)) {
            var check = PcmConverter.inspect(dest)
            if (check?.ok != true) {
                check = PcmConverter.sealFromSize(dest)
            }
            if (check?.ok != true) {
                // Keep the audio: move it back so the source survives for a retry.
                if (!dest.renameTo(source)) {
                    Log.e(TAG, "Could not move unverified $finalName back to ${source.name}")
                }
                throw IOException("published file failed verification (${check?.describe() ?: "unreadable"})")
            }
            registry.update(record.id) { it.copy(copiedBytes = sourceLength) }
            onPublished(record, finalName, DocumentFile.fromFile(dest))
            return
        }
        // Cross-filesystem fallback: copy to hidden temp, verify, promote.
        val temp = File(dir, "$finalName.part")
        val start = if (temp.exists() && temp.length() in 1..sourceLength) temp.length() else 0L
        if (start < sourceLength) {
            copyFileResumable(record, source, temp, start)
        }
        var check = PcmConverter.inspect(temp)
        if (temp.length() != sourceLength) {
            throw IOException("temp copy is short (${temp.length()} of $sourceLength)")
        }
        if (check?.ok != true) {
            if (PcmConverter.sealFromSize(temp)?.ok != true) {
                throw IOException("temp copy failed verification")
            }
        }
        if (dest.exists()) throw IOException("output file already exists: $finalName")
        if (!temp.renameTo(dest)) throw IOException("cannot promote temp file")
        val landed = PcmConverter.inspect(dest)
        if (landed?.ok != true) {
            // Source still exists; keep temp around for resume.
            runCatching { dest.renameTo(temp) }
            throw IOException("published file failed verification")
        }
        source.delete()
        registry.update(record.id) { it.copy(copiedBytes = sourceLength) }
        onPublished(record, finalName, DocumentFile.fromFile(dest))
    }

    private fun copyFileResumable(record: SegmentRecord, source: File, temp: File, startOffset: Long) {
        var copied = startOffset
        var lastCheckpoint = copied
        RandomAccessFile(source, "r").use { input ->
            input.seek(startOffset)
            FileOutputStream(temp, startOffset > 0).use { out ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    copied += read
                    if (copied - lastCheckpoint >= CHECKPOINT_BYTES) {
                        out.flush()
                        registry.update(record.id) { it.copy(copiedBytes = copied) }
                        notifyListeners()
                        lastCheckpoint = copied
                    }
                }
                out.flush()
            }
        }
        registry.update(record.id) { it.copy(copiedBytes = copied) }
        notifyListeners()
    }

    // ---- content:// (SAF) output directory: resumable copy to .part then promote ----

    private fun publishContentScheme(
        record: SegmentRecord,
        source: File,
        sourceLength: Long,
        outputDir: DocumentFile,
        finalName: String
    ) {
        val existingFinal = outputDir.findFile(finalName)
        if (existingFinal != null) {
            val check = inspectDocument(existingFinal)
            if (check?.ok == true && existingFinal.length() == sourceLength) {
                if (source.exists()) source.delete()
                onPublished(record, finalName, existingFinal)
                return
            }
        }

        var current = record
        var tempDoc: DocumentFile? = current.destTempName?.let { outputDir.findFile(it) }
        var copied = current.copiedBytes
        if (tempDoc == null) {
            val tempName = "$finalName.part"
            val created = outputDir.createFile("audio/*", tempName)
                ?: throw IOException("cannot create temp file in output folder")
            tempDoc = created
            val actualName = created.name ?: tempName
            copied = 0
            current = registry.update(current.id) {
                it.copy(
                    destTreeUri = outputDir.uri.toString(),
                    destTempName = actualName,
                    destFinalName = finalName,
                    copiedBytes = 0,
                    sourceBytes = sourceLength
                )
            } ?: return
            notifyListeners()
        }

        val existingTemp = tempDoc ?: throw IOException("temp file is missing")
        val tempLength = existingTemp.length()
        if (copied < 0 || copied > sourceLength || tempLength < copied || tempLength > sourceLength) {
            // Untrustworthy checkpoint (e.g. sparse/truncated file): restart the copy.
            val tempName = existingTemp.name ?: current.destTempName ?: "$finalName.part"
            runCatching { existingTemp.delete() }
            val recreated = outputDir.createFile("audio/*", tempName)
                ?: throw IOException("cannot recreate temp file")
            tempDoc = recreated
            copied = 0
            current = registry.update(current.id) {
                it.copy(destTempName = recreated.name ?: tempName, copiedBytes = 0)
            } ?: return
            notifyListeners()
        }

        var restartAllowed = true
        while (true) {
            try {
                copied = copySourceToContent(current, source, sourceLength, tempDoc!!, copied)
                break
            } catch (restart: RestartCopyException) {
                if (!restartAllowed) throw IOException("temp destination is not seekable")
                restartAllowed = false
                val tempName = tempDoc?.name ?: current.destTempName ?: "$finalName.part"
                runCatching { tempDoc?.delete() }
                val recreated = outputDir.createFile("audio/*", tempName)
                    ?: throw IOException("cannot recreate temp file")
                tempDoc = recreated
                copied = 0
                current = registry.update(current.id) {
                    it.copy(destTempName = recreated.name ?: tempName, copiedBytes = 0)
                } ?: return
                notifyListeners()
            }
        }

        if (tempDoc!!.length() != sourceLength) {
            throw IOException("copy ended short (${tempDoc.length()} of $sourceLength)")
        }

        var check = inspectDocument(tempDoc!!)
        if (check?.ok != true) {
            if (sealDocument(tempDoc!!)) check = inspectDocument(tempDoc!!)
        }
        if (check?.ok != true) {
            throw IOException("saved copy is incomplete (${check?.describe() ?: "unreadable"})")
        }

        // Promote `<final>.part` to the visible `<final>` name.
        var destDoc: DocumentFile? = null
        if (tempDoc!!.name == finalName) {
            destDoc = tempDoc
        } else {
            val renamed = runCatching { tempDoc!!.renameTo(finalName) }.getOrDefault(false)
            if (renamed) {
                destDoc = outputDir.findFile(finalName)
            }
        }

        if (destDoc == null) {
            // Provider does not rename: copy the verified temp document into the final document.
            val existing = outputDir.findFile(finalName)
            val finalDoc = existing ?: outputDir.createFile("audio/*", finalName)
                ?: throw IOException("cannot create final output file")
            val createdFinal = existing == null
            try {
                app.contentResolver.openOutputStream(finalDoc.uri, "w")?.use { out ->
                    app.contentResolver.openInputStream(tempDoc!!.uri)?.use { input ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    } ?: throw IOException("cannot read temp output file")
                    out.flush()
                } ?: throw IOException("cannot open final output file")
                val finalCheck = inspectDocument(finalDoc)
                if (finalCheck?.ok != true) {
                    throw IOException("final copy failed verification")
                }
            } catch (t: Throwable) {
                if (createdFinal) runCatching { finalDoc.delete() }
                throw t
            }
            destDoc = finalDoc
            runCatching { tempDoc!!.delete() }
            registry.update(current.id) { it.copy(destTempName = null) }
            notifyListeners()
        }

        val finalDoc = destDoc ?: throw IOException("final output file is missing")
        val finalCheck = inspectDocument(finalDoc)
        if (finalCheck?.ok != true) {
            throw IOException("published file failed verification (${finalCheck?.describe() ?: "unreadable"})")
        }
        // Destination is complete, visible and verified: only now drop the source.
        if (!source.delete() && source.exists()) {
            Log.w(TAG, "Published ${finalDoc.name} but could not remove source ${source.name}")
        }
        onPublished(current, finalName, finalDoc)
    }

    private class RestartCopyException : Exception()

    private fun copySourceToContent(
        record: SegmentRecord,
        source: File,
        sourceLength: Long,
        tempDoc: DocumentFile,
        startOffset: Long
    ): Long {
        var copied = startOffset
        val pfd = app.contentResolver.openFileDescriptor(tempDoc.uri, "rw")
            ?: throw IOException("cannot open temp destination")
        pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            if (startOffset > 0) {
                try {
                    Os.lseek(fd, startOffset, OsConstants.SEEK_SET)
                } catch (t: Throwable) {
                    throw RestartCopyException()
                }
            }
            FileInputStream(source).use { input ->
                if (startOffset > 0) {
                    try {
                        input.channel.position(startOffset)
                    } catch (t: Throwable) {
                        throw RestartCopyException()
                    }
                }
                FileOutputStream(fd).use { out ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    var lastCheckpoint = copied
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        if (copied > sourceLength) {
                            throw IOException("copied more bytes than the source holds")
                        }
                        if (copied - lastCheckpoint >= CHECKPOINT_BYTES) {
                            out.flush()
                            runCatching { out.fd.sync() }
                            registry.update(record.id) { it.copy(copiedBytes = copied) }
                            notifyListeners()
                            lastCheckpoint = copied
                        }
                    }
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            }
        }
        registry.update(record.id) {
            it.copy(copiedBytes = copied, sourceBytes = sourceLength)
        }
        notifyListeners()
        return copied
    }

    private fun inspectDocument(document: DocumentFile): PcmConverter.Check? =
        runCatching { WavFinalizer.inspectDocument(app, document) }.getOrNull()

    private fun sealDocument(document: DocumentFile): Boolean =
        runCatching { WavFinalizer.sealDocument(app, document) }.getOrDefault(false)

    private fun onPublished(record: SegmentRecord, finalName: String, document: DocumentFile) {
        publishedNames[record.id] = finalName
        registry.remove(record.id)
        notifyListeners()
        Log.i(TAG, "Published segment ${record.id} -> $finalName")
    }

    companion object {
        private const val TAG = "SegmentPublisher"
        private const val COPY_BUFFER_SIZE = 256 * 1024
        private const val CHECKPOINT_BYTES = 16L * 1024 * 1024
        private const val AUTO_RETRY_DELAY_MS = 1_500L
        private const val RECOVERED_PREFIX = "Recovered_"
    }
}
