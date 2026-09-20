package com.bnyro.recorder.util

import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Minimal WAV container handling for the lossless recorder.
 *
 * The recorder writes a placeholder header first and streams raw PCM right after it, then
 * re-seals the length fields periodically and once more when the recording ends. Because the
 * file stays a valid WAV at every moment, an interrupted recording is still recognizable,
 * playable up to the last seal and directly movable/recoverable without any re-encoding.
 *
 * Invariant: the length fields are always derived from the file's byte length
 * ([sealFromSize]) - never from an in-memory counter and never from
 * `InputStream.available()`. A length counted while another thread may still append is
 * exactly how a container ends up declaring less audio than it holds, and `available()` is
 * not authoritative for files above 2 GiB. (See the 2026-09 "WAV tail" defect report: the
 * pre-9.0.1 recorder wrote the header from `available()` before joining the writer thread,
 * so one in-flight read buffer (7168 B = 40.63 ms at 44.1 kHz stereo) could land after the
 * declared end.)
 */
class PcmConverter(
    private val sampleRate: Long,
    private val channels: Int,
    private val bitsPerSample: Int
) {
    private val byteRate = channels * sampleRate * bitsPerSample / 8
    private val blockAlign = channels * bitsPerSample / 8

    /** What a WAV container claims versus what the file actually holds. */
    data class Check(
        val fileSize: Long,
        val dataOffset: Long,
        val dataSize: Long,
        val riffSize: Long
    ) {
        /** Bytes sitting after the declared end of the audio: > 0 means undeclared audio. */
        val gap: Long get() = fileSize - dataOffset - dataSize

        /** True when every byte of the file is declared by both length fields. */
        val ok: Boolean get() = gap == 0L && riffSize == fileSize - 8

        /**
         * True for the canonical 44-byte header this recorder writes. Only such files may be
         * sealed by offset; a layout with extra chunks has its sizes somewhere else entirely.
         */
        val canonical: Boolean get() = dataOffset == HEADER_SIZE.toLong()

        fun describe(): String =
            "file=$fileSize data@$dataOffset size=$dataSize riff=$riffSize gap=$gap ok=$ok"
    }

    /** Writes the 44-byte placeholder header (zero length fields) of an empty container. */
    fun writePlaceholder(outputStream: OutputStream) {
        outputStream.write(buildHeader(0, sampleRate, channels, bitsPerSample, byteRate, blockAlign))
    }

    /** Writes a complete WAV header declaring exactly [audioLength] bytes of PCM. */
    fun writeHeader(outputStream: OutputStream, audioLength: Long) {
        outputStream.write(
            buildHeader(audioLength, sampleRate, channels, bitsPerSample, byteRate, blockAlign)
        )
    }

    /**
     * Converts raw PCM (with no header) into a complete WAV. [audioLength] must be the
     * exact number of PCM bytes in [inputStream] - usually obtained from the file length -
     * so the header is accurate regardless of how [inputStream] reports `available()`.
     */
    fun convertToWave(inputStream: InputStream, outputStream: OutputStream, bufferSize: Int, audioLength: Long) {
        val data = ByteArray(bufferSize)
        try {
            writeHeader(outputStream, audioLength)
            var total = 0L
            while (true) {
                val read = inputStream.read(data)
                if (read == -1) break
                outputStream.write(data, 0, read)
                total += read
            }
            if (total != audioLength) {
                Log.w(TAG, "Converted $total bytes, header claims $audioLength")
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to convert to wav", e)
        }
    }

    companion object {
        private const val TAG = "PcmConverter"
        const val HEADER_SIZE = 44
        private const val FORMAT_PCM = 1

        /** RIFF size field lives at offset 4, the data chunk size at offset 40. */
        private const val RIFF_SIZE_OFFSET = 4
        private const val DATA_SIZE_OFFSET = 40

        /**
         * Seals [file] from its own byte length and reads the header back, so the caller gets
         * the verification instead of a promise. Null when the file is missing/unreadable or
         * shorter than a header.
         *
         * Assumes the canonical 44-byte layout this recorder writes (`Check.canonical`).
         */
        fun sealFromSize(file: File): Check? {
            val length = file.length()
            if (length < HEADER_SIZE) return null
            return try {
                RandomAccessFile(file, "rw").use { raf ->
                    writeLengthFields(raf, length - HEADER_SIZE)
                }
                inspect(file)
            } catch (e: IOException) {
                Log.e(TAG, "Failed to seal ${file.name}", e)
                null
            }
        }

        /**
         * Seals a descriptor (a SAF/uri target) from its byte length. Write-only: a
         * descriptor cannot be read back through the same stream, so callers verify the
         * result with a second, read-only open ([inspect]).
         */
        fun sealFromSize(fd: FileDescriptor): Boolean {
            return try {
                FileOutputStream(fd).use { fos ->
                    val channel = fos.channel
                    val audioLength = (channel.size() - HEADER_SIZE).coerceAtLeast(0L)
                    channel.position(RIFF_SIZE_OFFSET.toLong())
                    channel.write(ByteBuffer.wrap(leIntBytes(audioLength + 36)))
                    channel.position(DATA_SIZE_OFFSET.toLong())
                    channel.write(ByteBuffer.wrap(leIntBytes(audioLength)))
                }
                true
            } catch (e: IOException) {
                Log.e(TAG, "Failed to seal descriptor", e)
                false
            }
        }

        /** Reads what [file] claims, or null when it is not a readable RIFF/WAVE with data. */
        fun inspect(file: File): Check? = try {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                inspectWith(length) { pos, count ->
                    val bytes = ByteArray(count)
                    raf.seek(pos)
                    raf.readFully(bytes)
                    bytes
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "inspect(${file.name}) failed: ${e.message}")
            null
        }

        /** Reads what a descriptor claims. Consumes (closes) [fd]: pass a fresh one. */
        fun inspect(fd: FileDescriptor): Check? = try {
            FileInputStream(fd).use { fis ->
                val channel = fis.channel
                val length = channel.size()
                inspectWith(length) { pos, count ->
                    val buffer = ByteBuffer.allocate(count)
                    channel.position(pos)
                    while (buffer.hasRemaining()) {
                        if (channel.read(buffer) <= 0) return@inspectWith null
                    }
                    buffer.array()
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "inspect(fd) failed: ${e.message}")
            null
        }

        /**
         * Walks the chunk list of a RIFF/WAVE file using [readAt], so a container with extra
         * chunks (LIST/bext/...) is understood rather than having offsets assumed.
         */
        private inline fun inspectWith(fileSize: Long, readAt: (Long, Int) -> ByteArray?): Check? {
            if (fileSize < HEADER_SIZE) return null
            val magic = readAt(0L, 12) ?: return null
            if (String(magic, 0, 4, Charsets.US_ASCII) != "RIFF") return null
            if (String(magic, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            val riffSize = leUInt(magic, RIFF_SIZE_OFFSET)

            var pos = 12L
            while (pos + 8 <= fileSize) {
                val head = readAt(pos, 8) ?: return null
                val id = String(head, 0, 4, Charsets.US_ASCII)
                val size = leUInt(head, 4)
                if (id == "data") return Check(fileSize, pos + 8, size, riffSize)
                pos += 8 + size + (size and 1L)
            }
            return null
        }

        private fun writeLengthFields(raf: RandomAccessFile, audioLength: Long) {
            raf.seek(RIFF_SIZE_OFFSET.toLong())
            writeLeInt(raf, audioLength + 36)
            raf.seek(DATA_SIZE_OFFSET.toLong())
            writeLeInt(raf, audioLength)
        }

        private fun leUInt(bytes: ByteArray, offset: Int): Long =
            (bytes[offset].toLong() and 0xff) or
                ((bytes[offset + 1].toLong() and 0xff) shl 8) or
                ((bytes[offset + 2].toLong() and 0xff) shl 16) or
                ((bytes[offset + 3].toLong() and 0xff) shl 24)

        fun buildHeader(
            audioLength: Long,
            sampleRate: Long,
            channels: Int,
            bitsPerSample: Int,
            byteRate: Long,
            blockAlign: Int
        ): ByteArray {
            val header = ByteArray(HEADER_SIZE)
            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            writeLeInt(header, RIFF_SIZE_OFFSET, audioLength + 36)
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            writeLeInt(header, 16, 16) // fmt chunk size
            writeLeShort(header, 20, FORMAT_PCM)
            writeLeShort(header, 22, channels)
            writeLeInt(header, 24, sampleRate)
            writeLeInt(header, 28, byteRate)
            writeLeShort(header, 32, blockAlign)
            writeLeShort(header, 34, bitsPerSample)
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            writeLeInt(header, DATA_SIZE_OFFSET, audioLength)
            return header
        }

        private fun writeLeInt(out: ByteArray, offset: Int, value: Long) {
            out[offset] = (value and 0xffL).toByte()
            out[offset + 1] = ((value shr 8) and 0xffL).toByte()
            out[offset + 2] = ((value shr 16) and 0xffL).toByte()
            out[offset + 3] = ((value shr 24) and 0xffL).toByte()
        }

        private fun writeLeShort(out: ByteArray, offset: Int, value: Int) {
            out[offset] = (value and 0xff).toByte()
            out[offset + 1] = ((value shr 8) and 0xff).toByte()
        }

        private fun leIntBytes(value: Long): ByteArray = byteArrayOf(
            (value and 0xffL).toByte(),
            ((value shr 8) and 0xffL).toByte(),
            ((value shr 16) and 0xffL).toByte(),
            ((value shr 24) and 0xffL).toByte()
        )

        private fun writeLeInt(raf: RandomAccessFile, value: Long) {
            raf.write((value and 0xffL).toInt())
            raf.write(((value shr 8) and 0xffL).toInt())
            raf.write(((value shr 16) and 0xffL).toInt())
            raf.write(((value shr 24) and 0xffL).toInt())
        }
    }
}
