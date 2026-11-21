package com.tjz.padguard.remote

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 局域网 / 可插拔公网远程通道共用的应用层端到端加密（E2EE）原语：
 * - 不依赖浏览器 HTTPS WebCrypto，完美兼容局域网 http://192.168.x.x 及 Tailscale 内网访问（零证书红屏警告）
 * - 登录采用 Challenge-Response：明文家长密码绝不走网络
 * - 数据采用 SHA-256-CTR 流加密 + HMAC-SHA256 完整性认证 + 单调递增序号 seq 防重放
 */
object LanRemoteCrypto {

    private val rng = SecureRandom()

    data class EncryptedEnvelope(
        val ivHex: String,
        val seq: Long,
        val ctHex: String,
        val macHex: String
    )

    fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        rng.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    /** PBKDF2-HMAC-SHA256 慢哈希密钥拉伸（用于公网独立强口令，彻底抵御离线穷举） */
    fun pbkdf2HmacSha256(
        passwordUtf8: String,
        saltUtf8: String,
        iterations: Int,
        keyBits: Int = 256
    ): ByteArray {
        val spec = PBEKeySpec(
            passwordUtf8.toCharArray(),
            saltUtf8.toByteArray(StandardCharsets.UTF_8),
            iterations,
            keyBits
        )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun sha256Bytes(input: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input)

    fun sha256Hex(text: String): String =
        bytesToHex(sha256Bytes(text.toByteArray(StandardCharsets.UTF_8)))

    fun hmacSha256Hex(keyUtf8: String, messageUtf8: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyUtf8.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return bytesToHex(mac.doFinal(messageUtf8.toByteArray(StandardCharsets.UTF_8)))
    }

    fun hmacSha256Hex(keyBytes: ByteArray, messageUtf8: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return bytesToHex(mac.doFinal(messageUtf8.toByteArray(StandardCharsets.UTF_8)))
    }

    /** 登录挑战证明：HMAC-SHA256(pinHashHex, "$nonce:$lanSecret") */
    fun computeLoginProof(pinHashHex: String, nonce: String, lanSecret: String): String {
        return hmacSha256Hex(pinHashHex, "$nonce:$lanSecret")
    }

    /** 派生 32 字节会话加密密钥 */
    fun deriveSessionKey(pinHashHex: String, nonce: String, lanSecret: String): ByteArray {
        val material = "SproutTime-Session-v1:$pinHashHex:$nonce:$lanSecret"
        return sha256Bytes(material.toByteArray(StandardCharsets.UTF_8))
    }

    fun encrypt(sessionKey: ByteArray, plaintextUtf8: String, seq: Long, ivHex: String = randomHex(12)): EncryptedEnvelope {
        val plainBytes = plaintextUtf8.toByteArray(StandardCharsets.UTF_8)
        val cipherBytes = xorKeystream(sessionKey, ivHex, plainBytes)
        val ctHex = bytesToHex(cipherBytes)
        val macHex = hmacSha256Hex(sessionKey, "$ivHex:$seq:$ctHex")
        return EncryptedEnvelope(ivHex = ivHex, seq = seq, ctHex = ctHex, macHex = macHex)
    }

    fun decrypt(sessionKey: ByteArray, envelope: EncryptedEnvelope): String? {
        val expectedMac = hmacSha256Hex(sessionKey, "${envelope.ivHex}:${envelope.seq}:${envelope.ctHex}")
        if (!constantTimeEquals(expectedMac, envelope.macHex)) return null
        val cipherBytes = hexToBytes(envelope.ctHex) ?: return null
        val plainBytes = xorKeystream(sessionKey, envelope.ivHex, cipherBytes)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    private fun xorKeystream(sessionKey: ByteArray, ivHex: String, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var offset = 0
        var counter = 0
        val ivBytes = ivHex.toByteArray(StandardCharsets.UTF_8)
        while (offset < data.size) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(sessionKey)
            md.update(ivBytes)
            md.update(":$counter".toByteArray(StandardCharsets.UTF_8))
            val block = md.digest()
            val take = minOf(block.size, data.size - offset)
            for (i in 0 until take) {
                out[offset + i] = (data[offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += take
            counter++
        }
        return out
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
