package com.bnyro.recorder

import com.bnyro.recorder.util.PcmConverter
import com.bnyro.recorder.util.SegmentPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Regression tests for the WAV container invariants.
 *
 * The 2026-09 defect report ("RECORDER_WAV_TAIL_BUG") found recordings whose header declared
 * 7168 B - one AudioRecord read buffer, 40.63 ms at 44.1 kHz stereo - less audio than the file
 * actually held, because the header was written from a length sampled while the writer thread
 * could still append one in-flight buffer. These tests encode both the defect shape and the
 * seal/inspect contract that has to catch it.
 */
class WavContainerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val converter = PcmConverter(SAMPLE_RATE, CHANNELS, BITS)

    private fun placeholderFile(name: String): File {
        val file = File(folder.root, name)
        FileOutputStream(file).use { converter.writePlaceholder(it) }
        return file
    }

    private fun append(file: File, bytes: ByteArray) {
        FileOutputStream(file, true).use { it.write(bytes) }
    }

    private fun leInt(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    @Test
    fun placeholderHeaderIsCanonicalAndEmpty() {
        val file = placeholderFile("empty.wav")
        assertEquals(PcmConverter.HEADER_SIZE.toLong(), file.length())

        val header = file.readBytes()
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(36L, leInt(header, 4))
        assertEquals(0L, leInt(header, 40))

        val check = PcmConverter.inspect(file)
        assertNotNull(check)
        assertTrue(check!!.ok)
        assertEquals(0L, check.dataSize)
        assertTrue(check.canonical)
    }

    @Test
    fun sealingDeclaresEveryByteOnDisk() {
        val file = placeholderFile("sealed.wav")
        val body = ByteArray(3 * READ_BUFFER)
        append(file, body)

        val check = PcmConverter.sealFromSize(file)
        assertNotNull(check)
        assertTrue(check!!.describe(), check.ok)
        assertEquals((PcmConverter.HEADER_SIZE + body.size).toLong(), check.fileSize)
        assertEquals(body.size.toLong(), check.dataSize)
        assertEquals(check.fileSize - 8, check.riffSize)
    }

    /** The reported defect shape: the seal lagged exactly one in-flight read buffer behind. */
    @Test
    fun oneUncountedReadBufferIsDetectedAndRepaired() {
        val file = placeholderFile("stale.wav")
        append(file, ByteArray(5 * READ_BUFFER))
        PcmConverter.sealFromSize(file) // header sealed for 5 buffers
        append(file, ByteArray(READ_BUFFER)) // the in-flight 6th buffer lands afterwards

        val stale = PcmConverter.inspect(file)
        assertNotNull(stale)
        assertEquals(READ_BUFFER.toLong(), stale!!.gap)
        assertFalse(stale.ok)

        val repaired = PcmConverter.sealFromSize(file)
        assertNotNull(repaired)
        assertTrue(repaired!!.describe(), repaired.ok)
        assertEquals(0L, repaired.gap)
        assertEquals(6L * READ_BUFFER, repaired.dataSize)
    }

    /** A copy that ended short (e.g. an interrupted DocumentsProvider write). */
    @Test
    fun truncatedContainerIsDetected() {
        val file = placeholderFile("truncated.wav")
        append(file, ByteArray(4 * READ_BUFFER))
        PcmConverter.sealFromSize(file)
        RandomAccessFile(file, "rw").use { it.setLength(file.length() - READ_BUFFER) }

        val check = PcmConverter.inspect(file)
        assertNotNull(check)
        assertFalse(check!!.ok)
        assertTrue(check.gap < 0)
    }

    @Test
    fun segmentLimitStaysInsideThe32BitFields() {
        assertEquals(0xFFFFFFFFL - 36L, SegmentPolicy.MAX_DECLARABLE_BYTES)
        assertTrue(SegmentPolicy.MAX_SEGMENT_BYTES + 36 <= 0xFFFFFFFFL)
        assertFalse(SegmentPolicy.shouldRollOver(SegmentPolicy.MAX_SEGMENT_BYTES - 1))
        assertTrue(SegmentPolicy.shouldRollOver(SegmentPolicy.MAX_SEGMENT_BYTES))
    }

    @Test
    fun segmentSuffixesKeepTheRecordingName() {
        assertEquals("", SegmentPolicy.suffixFor(1))
        assertEquals("_2", SegmentPolicy.suffixFor(2))
        assertEquals("_12", SegmentPolicy.suffixFor(12))
    }

    companion object {
        private const val SAMPLE_RATE = 44_100L
        private const val CHANNELS = 2
        private const val BITS = 16

        /** One read buffer on the reporting device: 7168 B = 1792 frames = 40.63 ms. */
        private const val READ_BUFFER = 7168
    }
}
