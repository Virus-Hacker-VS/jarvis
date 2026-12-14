package com.jarvis.assistant.util

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.math.min

/**
 * Pure JVM/Android BSDIFF40 binary delta patcher using RandomAccessFile (low memory usage)
 * so incremental JARVIS updates only download changed DEX/resources (~2-4 MB) instead of the
 * full ~75-106 MB APK.
 */
object BsdiffPatcher {
    private val MAGIC = byteArrayOf(
        'B'.code.toByte(), 'S'.code.toByte(), 'D'.code.toByte(), 'I'.code.toByte(),
        'F'.code.toByte(), 'F'.code.toByte(), '4'.code.toByte(), '0'.code.toByte()
    )
    private const val HEADER_SIZE = 32L
    private const val CHUNK_SIZE = 64 * 1024

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(CHUNK_SIZE)
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun applyPatch(oldFile: File, patchFile: File, outputFile: File) {
        require(oldFile.exists() && oldFile.isFile) { "Base APK missing: ${oldFile.absolutePath}" }
        require(patchFile.exists() && patchFile.length() >= HEADER_SIZE) { "Invalid patch file" }

        val header = ByteArray(32)
        FileInputStream(patchFile).use { fis ->
            var readTotal = 0
            while (readTotal < 32) {
                val r = fis.read(header, readTotal, 32 - readTotal)
                if (r <= 0) throw IllegalArgumentException("Truncated BSDIFF40 header")
                readTotal += r
            }
        }

        for (i in MAGIC.indices) {
            if (header[i] != MAGIC[i]) {
                throw IllegalArgumentException("Invalid BSDIFF40 magic header")
            }
        }

        val ctrlLen = offtin(header, 8)
        val diffLen = offtin(header, 16)
        val newSize = offtin(header, 24)
        require(ctrlLen >= 0 && diffLen >= 0 && newSize >= 0) {
            "Corrupt BSDIFF40 header lengths: ctrl=$ctrlLen diff=$diffLen new=$newSize"
        }

        val patchSize = patchFile.length()
        val diffOffset = HEADER_SIZE + ctrlLen
        val extraOffset = diffOffset + diffLen
        require(extraOffset <= patchSize) { "Patch file smaller than header offsets" }

        val oldSize = oldFile.length()
        val tempOut = File(outputFile.parentFile, "${outputFile.name}.tmp")
        if (tempOut.exists()) tempOut.delete()

        BZip2CompressorInputStream(BoundedFileInputStream(patchFile, HEADER_SIZE, ctrlLen)).use { ctrlIn ->
            BZip2CompressorInputStream(BoundedFileInputStream(patchFile, diffOffset, diffLen)).use { diffIn ->
                BZip2CompressorInputStream(
                    BoundedFileInputStream(patchFile, extraOffset, patchSize - extraOffset)
                ).use { extraIn ->
                    RandomAccessFile(oldFile, "r").use { oldRaf ->
                        BufferedOutputStream(FileOutputStream(tempOut), CHUNK_SIZE).use { out ->
                            val ctrlBuf = ByteArray(24)
                            val diffBuf = ByteArray(CHUNK_SIZE)
                            val oldBuf = ByteArray(CHUNK_SIZE)
                            val extraBuf = ByteArray(CHUNK_SIZE)

                            var newPos = 0L
                            var oldPos = 0L

                            while (newPos < newSize) {
                                readFully(ctrlIn, ctrlBuf, 24)
                                val addLen = offtin(ctrlBuf, 0)
                                val extraLen = offtin(ctrlBuf, 8)
                                val seekLen = offtin(ctrlBuf, 16)

                                require(addLen >= 0 && extraLen >= 0 && newPos + addLen <= newSize) {
                                    "Corrupt BSDIFF40 ctrl tuple at newPos=$newPos"
                                }

                                var remainingAdd = addLen
                                while (remainingAdd > 0) {
                                    val step = min(remainingAdd, CHUNK_SIZE.toLong()).toInt()
                                    readFully(diffIn, diffBuf, step)
                                    readOldChunk(oldRaf, oldPos, oldSize, oldBuf, step)
                                    for (i in 0 until step) {
                                        diffBuf[i] = ((diffBuf[i].toInt() + oldBuf[i].toInt()) and 0xFF).toByte()
                                    }
                                    out.write(diffBuf, 0, step)
                                    newPos += step
                                    oldPos += step
                                    remainingAdd -= step
                                }

                                require(newPos + extraLen <= newSize) {
                                    "Corrupt BSDIFF40 extra length at newPos=$newPos"
                                }

                                var remainingExtra = extraLen
                                while (remainingExtra > 0) {
                                    val step = min(remainingExtra, CHUNK_SIZE.toLong()).toInt()
                                    readFully(extraIn, extraBuf, step)
                                    out.write(extraBuf, 0, step)
                                    newPos += step
                                    remainingExtra -= step
                                }

                                oldPos += seekLen
                            }
                        }
                    }
                }
            }
        }

        if (outputFile.exists()) outputFile.delete()
        if (!tempOut.renameTo(outputFile)) {
            tempOut.copyTo(outputFile, overwrite = true)
            tempOut.delete()
        }
    }

    private fun readOldChunk(
        raf: RandomAccessFile,
        pos: Long,
        oldSize: Long,
        buf: ByteArray,
        len: Int
    ) {
        buf.fill(0, 0, len)
        if (pos < 0 || pos >= oldSize) return
        val available = min(len.toLong(), oldSize - pos).toInt()
        if (available <= 0) return
        raf.seek(pos)
        var readTotal = 0
        while (readTotal < available) {
            val r = raf.read(buf, readTotal, available - readTotal)
            if (r <= 0) break
            readTotal += r
        }
    }

    private fun readFully(stream: InputStream, buf: ByteArray, len: Int) {
        var readTotal = 0
        while (readTotal < len) {
            val r = stream.read(buf, readTotal, len - readTotal)
            if (r < 0) throw IllegalStateException("Unexpected EOF in BSDIFF40 stream ($readTotal/$len)")
            readTotal += r
        }
    }

    internal fun offtin(buf: ByteArray, offset: Int): Long {
        var y = (buf[offset + 7].toInt() and 0x7F).toLong()
        for (i in 6 downTo 0) {
            y = (y shl 8) or (buf[offset + i].toInt() and 0xFF).toLong()
        }
        if ((buf[offset + 7].toInt() and 0x80) != 0) {
            y = -y
        }
        return y
    }

    private class BoundedFileInputStream(
        file: File,
        startOffset: Long,
        private var remaining: Long
    ) : InputStream() {
        private val fis = FileInputStream(file).also {
            var skippedTotal = 0L
            while (skippedTotal < startOffset) {
                val skipped = it.skip(startOffset - skippedTotal)
                if (skipped > 0) {
                    skippedTotal += skipped
                } else {
                    if (it.read() < 0) break
                    skippedTotal += 1
                }
            }
        }

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = fis.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val toRead = min(len.toLong(), remaining).toInt()
            val r = fis.read(b, off, toRead)
            if (r > 0) remaining -= r
            return r
        }

        override fun close() {
            fis.close()
        }
    }
}
