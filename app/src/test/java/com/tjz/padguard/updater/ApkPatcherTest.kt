package com.tjz.padguard.updater

import com.tjz.padguard.updater.SilentApkUpdater.CheckResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class ApkPatcherTest {

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun buildPatch(
        oldBytes: ByteArray,
        newBytes: ByteArray,
        writeOps: (DataOutputStream) -> Unit
    ): ByteArray {
        val header = ByteArrayOutputStream()
        DataOutputStream(header).use { dos ->
            dos.write("APKPATCH1".toByteArray(Charsets.US_ASCII))
            dos.writeLong(newBytes.size.toLong())
            dos.write(sha256(oldBytes))
            dos.write(sha256(newBytes))
        }
        val body = ByteArrayOutputStream()
        GZIPOutputStream(body).use { gz ->
            DataOutputStream(gz).use { dos ->
                writeOps(dos)
                dos.writeByte(0x00)
            }
        }
        return header.toByteArray() + body.toByteArray()
    }

    @Test
    fun appliesCopyAndInsertPatchBitForBit() {
        val dir = Files.createTempDirectory("apkpatch-test").toFile()
        try {
            val oldBytes = ByteArray(100_000) { ((it * 31) and 0xFF).toByte() }
            val prefix = oldBytes.copyOfRange(0, 60_000)
            val middle = "INCREMENTAL_UPDATE_PAYLOAD".toByteArray(Charsets.UTF_8)
            val suffix = oldBytes.copyOfRange(70_000, 100_000)
            val newBytes = prefix + middle + suffix

            val patchBytes = buildPatch(oldBytes, newBytes) { dos ->
                dos.writeByte(0x01)
                dos.writeLong(0L)
                dos.writeInt(60_000)
                dos.writeByte(0x02)
                dos.writeInt(middle.size)
                dos.write(middle)
                dos.writeByte(0x01)
                dos.writeLong(70_000L)
                dos.writeInt(30_000)
            }

            val baseFile = File(dir, "base.apk").apply { writeBytes(oldBytes) }
            val patchFile = File(dir, "delta.apkpatch").apply { writeBytes(patchBytes) }
            val outFile = File(dir, "out.apk")

            ApkPatcher.applyPatch(
                baseApk = baseFile,
                patchFile = patchFile,
                outputApk = outFile,
                expectedNewSha256 = hex(sha256(newBytes)),
                expectedNewSize = newBytes.size.toLong()
            )
            assertArrayEquals(newBytes, outFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsBaseMismatchAndOutOfBoundsCopy() {
        val dir = Files.createTempDirectory("apkpatch-err").toFile()
        try {
            val oldBytes = ByteArray(80_000) { 1 }
            val wrongBase = ByteArray(80_000) { 2 }
            val newBytes = ByteArray(80_000) { 1 }

            val validPatch = buildPatch(oldBytes, newBytes) { dos ->
                dos.writeByte(0x01)
                dos.writeLong(0L)
                dos.writeInt(80_000)
            }
            val badBaseFile = File(dir, "wrong.apk").apply { writeBytes(wrongBase) }
            val patchFile = File(dir, "valid.apkpatch").apply { writeBytes(validPatch) }
            val outFile = File(dir, "out.apk")

            var failedBase = false
            try {
                ApkPatcher.applyPatch(badBaseFile, patchFile, outFile)
            } catch (_: SecurityException) {
                failedBase = true
            }
            assertTrue(failedBase)
            assertTrue(!outFile.exists())

            val oobPatch = buildPatch(oldBytes, newBytes) { dos ->
                dos.writeByte(0x01)
                dos.writeLong(79_000L)
                dos.writeInt(2_000)
            }
            val baseFile = File(dir, "base.apk").apply { writeBytes(oldBytes) }
            val oobFile = File(dir, "oob.apkpatch").apply { writeBytes(oobPatch) }
            var failedOob = false
            try {
                ApkPatcher.applyPatch(baseFile, oobFile, outFile)
            } catch (_: IOException) {
                failedOob = true
            }
            assertTrue(failedOob)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestParsesTrustedPatchesAndFiltersUntrustedOnes() {
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val shaC = "c".repeat(64)
        val json = """
            {
              "versionCode": 267,
              "versionName": "3.31.5",
              "apk_url": "https://gitlab.com/api/v4/projects/88703576/packages/generic/pad-time-guard/v3.31.5/pad-face.apk",
              "sha256": "$shaA",
              "size": 18000000,
              "patches": [
                {
                  "fromVersionCode": 266,
                  "fromSha256": "$shaB",
                  "patch_url": "https://gitlab.com/api/v4/projects/88703576/packages/generic/pad-time-guard/v3.31.5/from-266.apkpatch",
                  "sha256": "$shaC",
                  "size": 524288
                },
                {
                  "fromVersionCode": 265,
                  "fromSha256": "$shaB",
                  "patch_url": "https://evil.example.com/fake.apkpatch",
                  "sha256": "$shaC",
                  "size": 524288
                },
                {
                  "fromVersionCode": 264,
                  "fromSha256": "$shaB",
                  "patch_url": "https://gitlab.com/api/v4/projects/88703576/packages/generic/pad-time-guard/v3.31.5/too-big.apkpatch",
                  "sha256": "$shaC",
                  "size": 18000000
                }
              ]
            }
        """.trimIndent()

        val res = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = SilentApkUpdater.FACE_EDITION_MANIFEST_URL,
            rawManifestJson = json,
            localCode = 266,
            localName = "3.31.4"
        )
        assertTrue(res is CheckResult.HasUpdate)
        val info = (res as CheckResult.HasUpdate).info
        assertEquals(1, info.patches.size)
        assertEquals(266, info.patches[0].fromVersionCode)
        assertEquals(524288L, info.patches[0].sizeBytes)
    }
}
