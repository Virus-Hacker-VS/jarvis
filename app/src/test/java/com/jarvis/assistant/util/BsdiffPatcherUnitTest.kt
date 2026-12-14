package com.jarvis.assistant.util

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class BsdiffPatcherUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun encodeOfft(value: Long): ByteArray {
        val out = ByteArray(8)
        var y = if (value < 0) -value else value
        for (i in 0..7) {
            out[i] = (y and 0xFFL).toByte()
            y = y ushr 8
        }
        if (value < 0) {
            out[7] = (out[7].toInt() or 0x80).toByte()
        }
        return out
    }

    private fun bzip2(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }

    @Test
    fun offtin_decodesPositiveAndNegativeValues() {
        assertEquals(0L, BsdiffPatcher.offtin(encodeOfft(0L), 0))
        assertEquals(123456L, BsdiffPatcher.offtin(encodeOfft(123456L), 0))
        assertEquals(-4096L, BsdiffPatcher.offtin(encodeOfft(-4096L), 0))
    }

    @Test
    fun applyPatch_reconstructsExactTargetBytes() {
        val oldBytes = "HEADER-1234-UNCHANGED-BLOCK-ABCDEFGHIJKLMNOPQRSTUVWXYZ-END".toByteArray()
        val newBytes = "HEADER-9999-INSERTED-UNCHANGED-BLOCK-ABCDEFGHIJKLMNOPQRSTUVWXYZ-TAIL".toByteArray()

        val oldFile = File(tempFolder.root, "old.bin").apply { writeBytes(oldBytes) }
        val patchFile = File(tempFolder.root, "patch.bsdiff")
        val outFile = File(tempFolder.root, "out.bin")

        // Op 1: add 7 bytes from old[0..7] ("HEADER-") with zero diff -> copy 7
        //       extra 11 bytes ("9999-INSERT")
        //       seek +4 (skip "1234" in old) -> oldPos = 11 ("-")
        // Op 2: add 44 bytes from old[11..55] ("-UNCHANGED-BLOCK-ABCDEFGHIJKLMNOPQRSTUVWXYZ")
        //       extra 5 bytes ("-TAIL")
        val ctrlStream = ByteArrayOutputStream().apply {
            write(encodeOfft(7L))
            write(encodeOfft(11L))
            write(encodeOfft(4L))

            write(encodeOfft(44L))
            write(encodeOfft(5L))
            write(encodeOfft(0L))
        }.toByteArray()

        val diffStream = ByteArrayOutputStream().apply {
            for (i in 0 until 7) write(0)
            for (i in 0 until 44) write(0)
        }.toByteArray()

        val extraStream = ("9999-INSERT" + "-TAIL").toByteArray()

        val ctrlBz2 = bzip2(ctrlStream)
        val diffBz2 = bzip2(diffStream)
        val extraBz2 = bzip2(extraStream)

        val fullPatch = ByteArrayOutputStream().apply {
            write("BSDIFF40".toByteArray())
            write(encodeOfft(ctrlBz2.size.toLong()))
            write(encodeOfft(diffBz2.size.toLong()))
            write(encodeOfft(newBytes.size.toLong()))
            write(ctrlBz2)
            write(diffBz2)
            write(extraBz2)
        }.toByteArray()
        patchFile.writeBytes(fullPatch)

        BsdiffPatcher.applyPatch(oldFile, patchFile, outFile)
        assertArrayEquals(newBytes, outFile.readBytes())
        assertEquals(64, BsdiffPatcher.sha256Hex(outFile).length)
    }

    @Test
    fun parsePatches_extractsMatchingPatchFromReleaseNotes() {
        val baseSha = "a".repeat(64)
        val targetSha = "b".repeat(64)
        val body = """
            VersionCode: 154
            Commit: abc1234
            Patch: base=$baseSha target=$targetSha asset=delta-arm64.bsdiff size=2450123
        """.trimIndent()

        val patches = AppUpdateManager.parsePatches(
            body,
            mapOf("delta-arm64.bsdiff" to ("https://example.com/delta-arm64.bsdiff" to 2450123L))
        )
        assertEquals(1, patches.size)
        assertEquals(baseSha, patches[0].baseSha256)
        assertEquals(targetSha, patches[0].targetSha256)
        assertEquals(2450123L, patches[0].sizeBytes)
    }
}
