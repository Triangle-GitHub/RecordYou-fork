package com.bnyro.recorder.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

enum class SegmentState {
    /** The active segment is still being written by the recorder. */
    RECORDING,
    /** Sealed and closed; waiting to be published. */
    READY,
    /** Publish in progress (possibly resumable after a crash). */
    PUBLISHING,
    /** Successfully published to the output folder. */
    PUBLISHED,
    /** Automatic retry failed; the source is preserved for an explicit retry. */
    FAILED
}

data class SegmentRecord(
    val sessionStart: Long,
    val index: Int,
    val sourcePath: String,
    val state: SegmentState,
    val sourceBytes: Long = 0L,
    val destTreeUri: String? = null,
    val destTempName: String? = null,
    val destFinalName: String? = null,
    val copiedBytes: Long = 0L,
    val retries: Int = 0,
    val error: String? = null,
    val recovered: Boolean = false
) {
    val id: String get() = SegmentNaming.id(sessionStart, index)
}

/**
 * Small persistent segment state store (plain Java properties, atomic rewrite).
 *
 * It is the single source of truth for "which segment is still recording", "which finished
 * segment is waiting to be published / publishing / failed". Only a few entries exist at a
 * time, so a whole-file rewrite on transitions is cheap.
 */
class SegmentRegistry(private val storeFile: File) {
    private val lock = Any()
    private val records = LinkedHashMap<String, SegmentRecord>()

    init {
        load()
    }

    fun snapshot(): List<SegmentRecord> = synchronized(lock) {
        records.values.sortedWith(compareBy<SegmentRecord> { it.sessionStart }.thenBy { it.index })
    }

    fun get(id: String): SegmentRecord? = synchronized(lock) { records[id] }

    fun findBySource(path: String): SegmentRecord? = synchronized(lock) {
        records.values.firstOrNull { it.sourcePath == path }
    }

    fun put(record: SegmentRecord): SegmentRecord = synchronized(lock) {
        records[record.id] = record
        saveLocked()
        record
    }

    fun update(id: String, transform: (SegmentRecord) -> SegmentRecord): SegmentRecord? = synchronized(lock) {
        val current = records[id] ?: return null
        val updated = transform(current)
        if (updated.id != id) {
            records.remove(id)
        }
        records[updated.id] = updated
        saveLocked()
        updated
    }

    fun remove(id: String): SegmentRecord? = synchronized(lock) {
        val removed = records.remove(id)
        if (removed != null) saveLocked()
        removed
    }

    private fun load() {
        if (!storeFile.exists()) return
        val props = Properties()
        try {
            FileInputStream(storeFile).use { props.load(it) }
        } catch (e: Exception) {
            return
        }
        val ids = props.stringPropertyNames()
            .filter { it.endsWith(".sourcePath") }
            .map { it.removeSuffix(".sourcePath") }
        for (id in ids) {
            val sessionStart = props.getProperty("$id.sessionStart")?.toLongOrNull() ?: continue
            val index = props.getProperty("$id.index")?.toIntOrNull() ?: continue
            val sourcePath = props.getProperty("$id.sourcePath") ?: continue
            val state = runCatching {
                SegmentState.valueOf(props.getProperty("$id.state") ?: SegmentState.READY.name)
            }.getOrDefault(SegmentState.READY)
            val record = SegmentRecord(
                sessionStart = sessionStart,
                index = index,
                sourcePath = sourcePath,
                state = state,
                sourceBytes = props.getProperty("$id.sourceBytes")?.toLongOrNull() ?: 0L,
                destTreeUri = props.getProperty("$id.destTreeUri")?.takeIf { it.isNotEmpty() },
                destTempName = props.getProperty("$id.destTempName")?.takeIf { it.isNotEmpty() },
                destFinalName = props.getProperty("$id.destFinalName")?.takeIf { it.isNotEmpty() },
                copiedBytes = props.getProperty("$id.copiedBytes")?.toLongOrNull() ?: 0L,
                retries = props.getProperty("$id.retries")?.toIntOrNull() ?: 0,
                error = props.getProperty("$id.error")?.takeIf { it.isNotEmpty() },
                recovered = props.getProperty("$id.recovered")?.toBooleanStrictOrNull() ?: false
            )
            records[record.id] = record
        }
    }

    private fun saveLocked() {
        val props = Properties()
        for (record in records.values) {
            val id = record.id
            props.setProperty("$id.sessionStart", record.sessionStart.toString())
            props.setProperty("$id.index", record.index.toString())
            props.setProperty("$id.sourcePath", record.sourcePath)
            props.setProperty("$id.state", record.state.name)
            props.setProperty("$id.sourceBytes", record.sourceBytes.toString())
            props.setProperty("$id.destTreeUri", record.destTreeUri ?: "")
            props.setProperty("$id.destTempName", record.destTempName ?: "")
            props.setProperty("$id.destFinalName", record.destFinalName ?: "")
            props.setProperty("$id.copiedBytes", record.copiedBytes.toString())
            props.setProperty("$id.retries", record.retries.toString())
            props.setProperty("$id.error", record.error ?: "")
            props.setProperty("$id.recovered", record.recovered.toString())
        }
        storeFile.parentFile?.mkdirs()
        val temp = File(storeFile.parentFile, "${storeFile.name}.tmp")
        try {
            FileOutputStream(temp).use { props.store(it, "RecordYou segments") }
            if (!temp.renameTo(storeFile)) {
                FileOutputStream(storeFile).use { props.store(it, "RecordYou segments") }
                temp.delete()
            }
        } catch (e: Exception) {
            temp.delete()
        }
    }
}
