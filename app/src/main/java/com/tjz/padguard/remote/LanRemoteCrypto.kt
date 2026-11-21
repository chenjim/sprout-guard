package com.tjz.padguard.remote

import com.tjz.padguard.util.MiniJson
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * 局域网 / 可插拔公网远程通道共用的应用层端到端加密（E2EE Protocol v2）原语：
 * - 兼容纯 HTTP 局域网无 WebCrypto 环境与公网 HTTPS/WSS 控制台；
 * - 方向子密钥严格分离（c2s / s2c 各自独立派生加密密钥与 MAC 密钥，彻底阻断请求反射伪造回执）；
 * - 强制关联认证数据（AAD）完整覆盖："v2|$direction|$contextId|$reqId|$seq|$ivHex|$ctHex"，
 *   篡改外层 reqId、跨会话/跨 Topic 搬运报文或修改序号均必然导致 HMAC 验签失败。
 */
object LanRemoteCrypto {

    const val DIR_C2S = "c2s"
    const val DIR_S2C = "s2c"

    private val rng = SecureRandom()

    /** 旧版 v1 数据结构（仅保留供单测对比） */
    data class EncryptedEnvelope(
        val ivHex: String,
        val seq: Long,
        val ctHex: String,
        val macHex: String
    )

    /** Protocol v2 上下文完整绑定信封 */
    data class EnvelopeV2(
        val v: Int = 2,
        val reqId: String,
        val ivHex: String,
        val seq: Long,
        val ctHex: String,
        val macHex: String
    ) {
        fun toJsonString(): String = buildString(256 + ctHex.length) {
            append("{\"v\":").append(v)
            append(",\"reqId\":").append(MiniJson.quote(reqId))
            append(",\"iv\":").append(MiniJson.quote(ivHex))
            append(",\"seq\":").append(seq)
            append(",\"ct\":").append(MiniJson.quote(ctHex))
            append(",\"mac\":").append(MiniJson.quote(macHex))
            append('}')
        }

        fun toJson(): JSONObject = JSONObject().apply {
            put("v", v)
            put("reqId", reqId)
            put("iv", ivHex)
            put("seq", seq)
            put("ct", ctHex)
            put("mac", macHex)
        }

        companion object {
            fun fromJsonString(raw: String): EnvelopeV2? {
                val map = MiniJson.parseObject(raw) ?: return null
                return fromParsedValues(
                    v = MiniJson.optInt(map, "v", 0),
                    reqId = MiniJson.optString(map, "reqId", ""),
                    ivRaw = MiniJson.optString(map, "iv", ""),
                    seq = MiniJson.optLong(map, "seq", -1L),
                    ctRaw = MiniJson.optString(map, "ct", ""),
                    macRaw = MiniJson.optString(map, "mac", "")
                )
            }

            fun fromJson(obj: JSONObject): EnvelopeV2? {
                return fromParsedValues(
                    v = obj.optInt("v", 0),
                    reqId = obj.optString("reqId", ""),
                    ivRaw = obj.optString("iv", ""),
                    seq = obj.optLong("seq", -1L),
                    ctRaw = obj.optString("ct", ""),
                    macRaw = obj.optString("mac", "")
                )
            }

            private fun fromParsedValues(
                v: Int,
                reqId: String,
                ivRaw: String,
                seq: Long,
                ctRaw: String,
                macRaw: String
            ): EnvelopeV2? {
                val cleanReqId = reqId.trim()
                val iv = ivRaw.trim().lowercase()
                val ct = ctRaw.trim().lowercase()
                val mac = macRaw.trim().lowercase()
                if (v != 2 || cleanReqId.isEmpty() || cleanReqId.length > 64 || iv.length != 24 || seq < 0L || mac.length != 64) {
                    return null
                }
                if (hexToBytes(iv) == null || hexToBytes(ct) == null || hexToBytes(mac) == null) {
                    return null
                }
                return EnvelopeV2(v = 2, reqId = cleanReqId, ivHex = iv, seq = seq, ctHex = ct, macHex = mac)
            }
        }
    }

    /**
     * 跨重启持久化的公网 MQTT 请求滑动窗口与幂等去重表（纯 JVM）：
     * - 校验时间戳在 nowMs ± windowMs（默认 120s）内；
     * - 记录最近 maxEntries（默认 32）条已验签通过的 reqId -> timestampMs；
     * - 当容量满淘汰最旧项时推进 minAllowedTsMs 水位线，确保被淘汰的旧报文也绝无重放可能。
     */
    class MqttReplayWindow(
        private val windowMs: Long = DEFAULT_WINDOW_MS,
        private val maxEntries: Int = DEFAULT_MAX_ENTRIES
    ) {
        private val lock = Any()
        private var lastAcceptedTsMs: Long = 0L
        private var minAllowedTsMs: Long = 0L
        private val acceptedReqMap = LinkedHashMap<String, Long>()

        fun lastAcceptedTimestampMs(): Long = synchronized(lock) { lastAcceptedTsMs }

        /** 预检（不修改状态）：拒绝超出 ±120s 窗口、低于淘汰水位或已消费过的 reqId */
        fun canAccept(reqId: String, seqTsMs: Long, nowMs: Long): Boolean = synchronized(lock) {
            val cleanId = reqId.trim()
            if (cleanId.isEmpty() || cleanId.length > 64 || cleanId.contains('|')) return false
            if (abs(nowMs - seqTsMs) > windowMs) return false
            if (minAllowedTsMs > 0L && seqTsMs <= minAllowedTsMs) return false
            !acceptedReqMap.containsKey(cleanId)
        }

        /** 验签通过后原子登记消费；若并发重复或超窗则返回 false */
        fun checkAndRecord(reqId: String, seqTsMs: Long, nowMs: Long): Boolean = synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val cleanId = reqId.trim()
            if (cleanId.isEmpty() || cleanId.length > 64 || cleanId.contains('|')) return false
            if (abs(nowMs - seqTsMs) > windowMs) return false
            if (minAllowedTsMs > 0L && seqTsMs <= minAllowedTsMs) return false
            if (acceptedReqMap.containsKey(cleanId)) return false

            acceptedReqMap[cleanId] = seqTsMs
            if (seqTsMs > lastAcceptedTsMs) {
                lastAcceptedTsMs = seqTsMs
            }
            while (acceptedReqMap.size > maxEntries) {
                val oldestEntry = acceptedReqMap.entries.minByOrNull { it.value } ?: break
                acceptedReqMap.remove(oldestEntry.key)
                if (oldestEntry.value > minAllowedTsMs) {
                    minAllowedTsMs = oldestEntry.value
                }
            }
            true
        }

        private fun pruneExpiredLocked(nowMs: Long) {
            val expireBefore = nowMs - windowMs
            val iter = acceptedReqMap.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (e.value < expireBefore) {
                    if (e.value > minAllowedTsMs) {
                        minAllowedTsMs = e.value
                    }
                    iter.remove()
                }
            }
        }

        fun toJsonString(): String = synchronized(lock) {
            buildString {
                append("{\"lastAcceptedTsMs\":").append(lastAcceptedTsMs)
                append(",\"minAllowedTsMs\":").append(minAllowedTsMs)
                append(",\"entries\":[")
                var first = true
                for ((id, ts) in acceptedReqMap) {
                    if (!first) append(',')
                    first = false
                    append("{\"id\":").append(MiniJson.quote(id))
                    append(",\"ts\":").append(ts).append('}')
                }
                append("]}")
            }
        }

        companion object {
            const val DEFAULT_WINDOW_MS = 120_000L
            const val DEFAULT_MAX_ENTRIES = 32

            fun fromJsonString(
                raw: String?,
                windowMs: Long = DEFAULT_WINDOW_MS,
                maxEntries: Int = DEFAULT_MAX_ENTRIES
            ): MqttReplayWindow {
                val guard = MqttReplayWindow(windowMs = windowMs, maxEntries = maxEntries)
                if (raw.isNullOrBlank()) return guard
                val obj = MiniJson.parseObject(raw) ?: return guard
                guard.lastAcceptedTsMs = MiniJson.optLong(obj, "lastAcceptedTsMs", 0L).coerceAtLeast(0L)
                guard.minAllowedTsMs = MiniJson.optLong(obj, "minAllowedTsMs", 0L).coerceAtLeast(0L)
                val arr = obj["entries"] as? List<*>
                if (arr != null) {
                    for (elem in arr) {
                        @Suppress("UNCHECKED_CAST")
                        val item = elem as? Map<String, Any?> ?: continue
                        val id = MiniJson.optString(item, "id", "").trim()
                        val ts = MiniJson.optLong(item, "ts", 0L)
                        if (id.isNotEmpty() && ts > 0L && guard.acceptedReqMap.size < maxEntries) {
                            guard.acceptedReqMap[id] = ts
                        }
                    }
                }
                return guard
            }
        }
    }

    fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        rng.nextBytes(bytes)
        return bytesToHex(bytes)
    }

    /** PBKDF2-HMAC-SHA256 慢哈希密钥拉伸（用于公网独立强口令与离线导出保护口令） */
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

    fun hmacSha256Bytes(keyBytes: ByteArray, messageUtf8: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        return mac.doFinal(messageUtf8.toByteArray(StandardCharsets.UTF_8))
    }

    fun hmacSha256Hex(keyUtf8: String, messageUtf8: String): String =
        bytesToHex(hmacSha256Bytes(keyUtf8.toByteArray(StandardCharsets.UTF_8), messageUtf8))

    fun hmacSha256Hex(keyBytes: ByteArray, messageUtf8: String): String =
        bytesToHex(hmacSha256Bytes(keyBytes, messageUtf8))

    fun deriveDirectionEncKey(rootKey: ByteArray, direction: String): ByteArray =
        hmacSha256Bytes(rootKey, "Sprout-v2-$direction-enc")

    fun deriveDirectionMacKey(rootKey: ByteArray, direction: String): ByteArray =
        hmacSha256Bytes(rootKey, "Sprout-v2-$direction-mac")

    fun buildAadString(
        direction: String,
        contextId: String,
        reqId: String,
        seq: Long,
        ivHex: String,
        ctHex: String
    ): String = "v2|$direction|$contextId|$reqId|$seq|$ivHex|$ctHex"

    /**
     * Protocol v2 加密：方向隔离 + 完整上下文 AAD 认证
     */
    fun encryptV2(
        rootKey: ByteArray,
        direction: String,
        contextId: String,
        reqId: String,
        seq: Long,
        plaintextUtf8: String,
        ivHex: String = randomHex(12)
    ): EnvelopeV2 {
        require(direction == DIR_C2S || direction == DIR_S2C) { "Invalid direction: $direction" }
        require(reqId.isNotBlank() && !reqId.contains('|')) { "Invalid reqId" }
        require(contextId.isNotBlank() && !contextId.contains('|')) { "Invalid contextId" }
        val cleanIv = ivHex.lowercase()
        val encKey = deriveDirectionEncKey(rootKey, direction)
        val macKey = deriveDirectionMacKey(rootKey, direction)
        val packetKey = hmacSha256Bytes(encKey, "pkt:$cleanIv:$seq:$reqId")
        val plainBytes = plaintextUtf8.toByteArray(StandardCharsets.UTF_8)
        val cipherBytes = xorKeystream(packetKey, cleanIv, plainBytes)
        val ctHex = bytesToHex(cipherBytes)
        val aad = buildAadString(direction, contextId, reqId, seq, cleanIv, ctHex)
        val macHex = hmacSha256Hex(macKey, aad)
        return EnvelopeV2(
            v = 2,
            reqId = reqId,
            ivHex = cleanIv,
            seq = seq,
            ctHex = ctHex,
            macHex = macHex
        )
    }

    /**
     * Protocol v2 解密与上下文强校验：
     * - 校验方向（c2s 密文绝不能当 s2c 回执解密）；
     * - 校验 contextId（sessionId 或 cmdTopic）；
     * - 若调用方指定了 expectedReqId / expectedSeq（如客户端核对挂起表），必须精确相等；
     * - 先验 HMAC 再解密（Encrypt-then-MAC）。
     */
    fun decryptV2(
        rootKey: ByteArray,
        expectedDirection: String,
        expectedContextId: String,
        envelope: EnvelopeV2,
        expectedReqId: String? = null,
        expectedSeq: Long? = null
    ): String? {
        if (envelope.v != 2) return null
        if (expectedDirection != DIR_C2S && expectedDirection != DIR_S2C) return null
        if (expectedContextId.isBlank() || expectedContextId.contains('|')) return null
        if (envelope.reqId.isBlank() || envelope.reqId.contains('|')) return null
        if (expectedReqId != null && envelope.reqId != expectedReqId) return null
        if (expectedSeq != null && envelope.seq != expectedSeq) return null
        if (envelope.ivHex.length != 24 || envelope.macHex.length != 64) return null

        val macKey = deriveDirectionMacKey(rootKey, expectedDirection)
        val aad = buildAadString(
            direction = expectedDirection,
            contextId = expectedContextId,
            reqId = envelope.reqId,
            seq = envelope.seq,
            ivHex = envelope.ivHex,
            ctHex = envelope.ctHex
        )
        val expectedMac = hmacSha256Hex(macKey, aad)
        if (!constantTimeEquals(expectedMac, envelope.macHex.lowercase())) return null

        val cipherBytes = hexToBytes(envelope.ctHex) ?: return null
        val encKey = deriveDirectionEncKey(rootKey, expectedDirection)
        val packetKey = hmacSha256Bytes(encKey, "pkt:${envelope.ivHex.lowercase()}:${envelope.seq}:${envelope.reqId}")
        val plainBytes = xorKeystream(packetKey, envelope.ivHex.lowercase(), cipherBytes)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    /** 登录挑战证明：HMAC-SHA256(pinHashHex, "$nonce:$lanSecret") */
    fun computeLoginProof(pinHashHex: String, nonce: String, lanSecret: String): String {
        return hmacSha256Hex(pinHashHex, "$nonce:$lanSecret")
    }

    /** 派生 32 字节会话根密钥 */
    fun deriveSessionKey(pinHashHex: String, nonce: String, lanSecret: String): ByteArray {
        val material = "SproutTime-Session-v2:$pinHashHex:$nonce:$lanSecret"
        return sha256Bytes(material.toByteArray(StandardCharsets.UTF_8))
    }

    fun encrypt(sessionKey: ByteArray, plaintextUtf8: String, seq: Long, ivHex: String = randomHex(12)): EncryptedEnvelope {
        val env2 = encryptV2(
            rootKey = sessionKey,
            direction = DIR_C2S,
            contextId = "legacy-compat",
            reqId = "seq_$seq",
            seq = seq,
            plaintextUtf8 = plaintextUtf8,
            ivHex = ivHex
        )
        return EncryptedEnvelope(ivHex = env2.ivHex, seq = env2.seq, ctHex = env2.ctHex, macHex = env2.macHex)
    }

    fun decrypt(sessionKey: ByteArray, envelope: EncryptedEnvelope): String? {
        val env2 = EnvelopeV2(
            v = 2,
            reqId = "seq_${envelope.seq}",
            ivHex = envelope.ivHex,
            seq = envelope.seq,
            ctHex = envelope.ctHex,
            macHex = envelope.macHex
        )
        return decryptV2(
            rootKey = sessionKey,
            expectedDirection = DIR_C2S,
            expectedContextId = "legacy-compat",
            envelope = env2
        )
    }

    private fun xorKeystream(keyBytes: ByteArray, ivHex: String, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var offset = 0
        var counter = 0
        val ivBytes = ivHex.toByteArray(StandardCharsets.UTF_8)
        while (offset < data.size) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(keyBytes)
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
