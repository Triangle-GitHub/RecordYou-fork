package com.bnyro.recorder.util

/**
 * File naming for lossless recording segments.
 *
 * A recording session is identified by its start timestamp (`sessionStart`); each rolled-over
 * segment gets a stable 1-based index. The active segment is written as `pending_...` and,
 * once it is sealed and closed, renamed to `ready_...` so a crash can never confuse a finished
 * segment waiting to be published with an interrupted recording.
 *
 * Legacy files named `pending_<millis>.wav` (the pre-segment layout) parse as session=<millis>,
 * index=1 so old interrupted recordings stay recoverable.
 */
object SegmentNaming {
    private const val PENDING_PREFIX = "pending_"
    private const val READY_PREFIX = "ready_"
    private const val WAV_SUFFIX = ".wav"

    data class Parsed(val sessionStart: Long, val index: Int)

    fun id(sessionStart: Long, index: Int): String = "$sessionStart-$index"

    fun pendingName(sessionStart: Long, index: Int): String =
        "$PENDING_PREFIX${sessionStart}_$index$WAV_SUFFIX"

    fun readyName(sessionStart: Long, index: Int): String =
        "$READY_PREFIX${sessionStart}_$index$WAV_SUFFIX"

    fun isPending(name: String): Boolean = name.startsWith(PENDING_PREFIX) && name.endsWith(WAV_SUFFIX)

    fun isReady(name: String): Boolean = name.startsWith(READY_PREFIX) && name.endsWith(WAV_SUFFIX)

    fun parsePending(name: String): Parsed? = parse(name, PENDING_PREFIX)

    fun parseReady(name: String): Parsed? = parse(name, READY_PREFIX)

    private fun parse(name: String, prefix: String): Parsed? {
        if (!name.startsWith(prefix) || !name.endsWith(WAV_SUFFIX)) return null
        val core = name.removePrefix(prefix).removeSuffix(WAV_SUFFIX)
        val parts = core.split('_')
        return when (parts.size) {
            1 -> parts[0].toLongOrNull()?.let { Parsed(it, 1) }
            2 -> {
                val session = parts[0].toLongOrNull()
                val index = parts[1].toIntOrNull()
                if (session != null && index != null && index >= 1) Parsed(session, index) else null
            }
            else -> null
        }
    }
}
