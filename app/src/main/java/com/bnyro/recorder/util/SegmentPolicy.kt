package com.bnyro.recorder.util

/**
 * Single-file limit for the lossless (WAV) recorder.
 *
 * The RIFF size field and the `data` chunk size are 32-bit, so a WAV can only declare about
 * 4 GiB of PCM; a writer that keeps appending past that silently produces a container whose
 * declared length wraps around (at exactly 4 GiB the two length fields even read back as
 * `RIFF=36 / data=0`, i.e. like a placeholder header). At 44.1 kHz stereo 16-bit
 * (176 400 B/s) the limit is reached after ~6.76 h of continuous audio, which is inside the
 * range this recorder is actually used for.
 *
 * The recorder therefore rolls over to a new file shortly before the limit; nothing is
 * dropped and every segment stays a self-contained WAV.
 */
internal object SegmentPolicy {
    /** Largest PCM length the two 32-bit fields can express (the RIFF field also has to fit). */
    const val MAX_DECLARABLE_BYTES = 0xFFFFFFFFL - 36L

    /** Head-room below the hard limit: long recordings should roll over, never wrap. */
    const val SAFETY_MARGIN_BYTES = 1024L * 1024L

    const val MAX_SEGMENT_BYTES = MAX_DECLARABLE_BYTES - SAFETY_MARGIN_BYTES

    fun shouldRollOver(segmentBytes: Long, limit: Long = MAX_SEGMENT_BYTES): Boolean =
        segmentBytes >= limit

    /** Name suffix for segment [index] (1-based): the first segment keeps the plain name. */
    fun suffixFor(index: Int): String = if (index <= 1) "" else "_$index"
}
