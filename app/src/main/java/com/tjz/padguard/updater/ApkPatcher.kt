package com.tjz.padguard.updater

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * 纯 Kotlin 零依赖流式 APK 二进制增量合成器（APKPATCH1 格式）。
 *
 * 特点：
 * 1. 直接基于已安装旧 APK（sourceDir）+ 补丁流式合成完整新版 APK，完整保留 V1/V2/V3 原始签名；
 * 2. 64 KB 固定缓冲区，内存占用 < 1 MB，兼容低内存平板；
 * 3. 合成前校验旧包 SHA-256 与目标体积安全上限，合成中实时计算目标 SHA-256 并防越界/解压炸弹。
 */
object ApkPatcher {
    private val MAGIC = "APKPATCH1".toByteArray(Charsets.US_ASCII)
    private const val HEADER_SIZE = 81
    private const val OP_EOF = 0x00
    private const val OP_COPY = 0x01
    private const val OP_INSERT = 0x02
    private const val IO_BUF_SIZE = 64 * 1024

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(IO_BUF_SIZE)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return bytesToHex(md.digest())
    }

    fun applyPatch(
        baseApk: File,
        patchFile: File,
        outputApk: File,
        expectedNewSha256: String? = null,
        expectedNewSize: Long? = null,
        maxOutputBytes: Long = SilentApkUpdater.MAX_APK_BYTES
    ) {
        if (!baseApk.isFile || !baseApk.canRead()) {
            throw IOException("无法读取当前已安装的基础 APK")
        }
        if (!patchFile.isFile || patchFile.length() < HEADER_SIZE) {
            throw IOException("增量补丁文件不完整")
        }

        val baseLength = baseApk.length()
        val buf = ByteArray(IO_BUF_SIZE)
        var success = false

        try {
            FileInputStream(patchFile).use { rawFis ->
                val bis = BufferedInputStream(rawFis, IO_BUF_SIZE)
                val hdrIn = DataInputStream(bis)

                val magic = ByteArray(MAGIC.size)
                hdrIn.readFully(magic)
                if (!magic.contentEquals(MAGIC)) {
                    throw IOException("增量补丁格式魔数无效")
                }

                val headerNewSize = hdrIn.readLong()
                if (headerNewSize <= 0L || headerNewSize > maxOutputBytes) {
                    throw IOException("增量补丁声明的目标体积超出安全边界: $headerNewSize")
                }
                if (expectedNewSize != null && headerNewSize != expectedNewSize) {
                    throw IOException("增量补丁目标体积与清单不一致: $headerNewSize != $expectedNewSize")
                }

                val expectedOldShaBytes = ByteArray(32)
                val expectedNewShaBytes = ByteArray(32)
                hdrIn.readFully(expectedOldShaBytes)
                hdrIn.readFully(expectedNewShaBytes)

                val expectedOldHex = bytesToHex(expectedOldShaBytes)
                val expectedNewHex = bytesToHex(expectedNewShaBytes)
                if (!expectedNewSha256.isNullOrBlank() &&
                    !expectedNewHex.equals(expectedNewSha256.trim(), ignoreCase = true)
                ) {
                    throw SecurityException("增量补丁目标 SHA-256 与清单不一致")
                }

                val actualBaseHex = sha256Hex(baseApk)
                if (!actualBaseHex.equals(expectedOldHex, ignoreCase = true)) {
                    throw SecurityException("当前已安装 APK 摘要与补丁基准不匹配")
                }

                val outDigest = MessageDigest.getInstance("SHA-256")
                var totalWritten = 0L

                RandomAccessFile(baseApk, "r").use { raf ->
                    GZIPInputStream(bis, IO_BUF_SIZE).use { gzis ->
                        val cmdIn = DataInputStream(BufferedInputStream(gzis, IO_BUF_SIZE))
                        BufferedOutputStream(FileOutputStream(outputApk), IO_BUF_SIZE).use { out ->
                            var sawEof = false
                            while (true) {
                                val op = cmdIn.read()
                                if (op < 0) break
                                when (op) {
                                    OP_EOF -> {
                                        sawEof = true
                                        break
                                    }
                                    OP_COPY -> {
                                        val oldOffset = cmdIn.readLong()
                                        val copyLen = cmdIn.readInt().toLong() and 0xFFFF_FFFFL
                                        if (oldOffset < 0L || copyLen <= 0L ||
                                            oldOffset > baseLength || copyLen > baseLength - oldOffset
                                        ) {
                                            throw IOException("增量补丁 COPY 偏移越界")
                                        }
                                        if (copyLen > headerNewSize - totalWritten) {
                                            throw IOException("增量补丁输出超出目标体积上限")
                                        }
                                        raf.seek(oldOffset)
                                        var rem = copyLen
                                        while (rem > 0L) {
                                            val step = minOf(rem, buf.size.toLong()).toInt()
                                            val n = raf.read(buf, 0, step)
                                            if (n <= 0) throw EOFException("读取基础 APK 提前结束")
                                            out.write(buf, 0, n)
                                            outDigest.update(buf, 0, n)
                                            rem -= n
                                            totalWritten += n
                                        }
                                    }
                                    OP_INSERT -> {
                                        val insertLen = cmdIn.readInt().toLong() and 0xFFFF_FFFFL
                                        if (insertLen <= 0L || insertLen > headerNewSize - totalWritten) {
                                            throw IOException("增量补丁 INSERT 长度异常或超出目标体积上限")
                                        }
                                        var rem = insertLen
                                        while (rem > 0L) {
                                            val step = minOf(rem, buf.size.toLong()).toInt()
                                            cmdIn.readFully(buf, 0, step)
                                            out.write(buf, 0, step)
                                            outDigest.update(buf, 0, step)
                                            rem -= step
                                            totalWritten += step
                                        }
                                    }
                                    else -> throw IOException("未知的增量补丁指令: $op")
                                }
                            }
                            if (!sawEof) {
                                throw IOException("增量补丁流缺少结束标记")
                            }
                            out.flush()
                        }
                    }
                }

                if (totalWritten != headerNewSize) {
                    throw IOException("合成 APK 体积不匹配: $totalWritten != $headerNewSize")
                }
                val actualNewHex = bytesToHex(outDigest.digest())
                if (!actualNewHex.equals(expectedNewHex, ignoreCase = true)) {
                    throw SecurityException("合成 APK SHA-256 校验未通过")
                }
                success = true
            }
        } finally {
            if (!success && outputApk.exists()) {
                outputApk.delete()
            }
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
