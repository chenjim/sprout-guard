package com.tjz.padguard.remote

import java.io.BufferedInputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 反向扫码授权登录协议（电脑打开网页 → 平板扫电脑二维码 → 电脑获取独立可撤销短期 PairedRemoteGrant）：
 * - 强制要求 TLS 加密（拒绝 tls=0 明文降级）；
 * - 严格限制 Broker 主机名仅能为内置可信节点（broker.emqx.io / broker.hivemq.com）或本机已显式配置的 Broker，防止 SSRF / 诱导外连未知端口；
 * - TLS 握手统一走 VerifiedTlsSocketFactory（强制 HTTPS 主机名校验 + SNI）；
 * - 报文采用 LanRemoteCrypto Protocol v2 绑定 pairTopic 与 pairId。
 */
object ReverseQrPairingProtocol {

    const val SCHEME_PREFIX = "sproutpair://v1?"
    private val SAFE_PAIR_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

    data class WebPairingRequest(
        val pairId: String,
        val pairKeyHex: String,
        val host: String,
        val tcpPort: Int,
        val useTls: Boolean = true
    ) {
        override fun toString(): String {
            return "WebPairingRequest(pairId=$pairId, pairKeyHex=***, host=$host, tcpPort=$tcpPort, useTls=$useTls)"
        }

        fun pairTopic(): String = "st/pair/v1/$pairId"
    }

    fun parsePairingQr(
        raw: String,
        configuredHost: String? = null
    ): WebPairingRequest? {
        val text = raw.trim()
        if (!text.startsWith(SCHEME_PREFIX, ignoreCase = true)) return null
        val query = text.substring(SCHEME_PREFIX.length)
        val params = LinkedHashMap<String, String>()
        query.split("&").forEach { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) {
                val k = kv.substring(0, idx).trim()
                val v = runCatching {
                    URLDecoder.decode(kv.substring(idx + 1).trim(), StandardCharsets.UTF_8.name())
                }.getOrDefault(kv.substring(idx + 1).trim())
                params[k] = v
            }
        }
        // 严禁 tls=0 明文降级配对
        val tlsRaw = params["tls"]?.trim()?.lowercase()
        if (tlsRaw == "0" || tlsRaw == "false") return null

        val pid = params["pid"].orEmpty().trim()
        val pk = params["pk"].orEmpty().trim().lowercase()
        val host = params["host"].orEmpty().trim().lowercase().ifBlank { MqttRemoteConfig.PRESET_EMQX_HOST }
        val port = params["port"]?.toIntOrNull() ?: 8883
        if (port !in 1..65535) return null

        val allowedHosts = LinkedHashSet<String>()
        MqttRemoteConfig.BUILTIN_TRUSTED_HOSTS.forEach { allowedHosts.add(it.lowercase()) }
        val cleanConfigured = configuredHost?.trim()?.lowercase().orEmpty()
        if (cleanConfigured.isNotEmpty()) {
            allowedHosts.add(cleanConfigured)
        }
        if (host !in allowedHosts) return null

        if (!SAFE_PAIR_ID_REGEX.matches(pid) || pk.length != 64 || LanRemoteCrypto.hexToBytes(pk) == null) {
            return null
        }
        return WebPairingRequest(
            pairId = pid,
            pairKeyHex = pk,
            host = host,
            tcpPort = port,
            useTls = true
        )
    }

    fun buildEncryptedPairingEnvelope(
        req: WebPairingRequest,
        deviceConfigJson: String,
        seq: Long = System.currentTimeMillis()
    ): String? {
        if (!req.useTls) return null
        val keyBytes = LanRemoteCrypto.hexToBytes(req.pairKeyHex) ?: return null
        val env = LanRemoteCrypto.encryptV2(
            rootKey = keyBytes,
            direction = LanRemoteCrypto.DIR_S2C,
            contextId = req.pairTopic(),
            reqId = req.pairId,
            seq = seq,
            plaintextUtf8 = deviceConfigJson
        )
        return env.toJsonString()
    }

    fun decryptPairingEnvelope(
        req: WebPairingRequest,
        envelopeJson: String
    ): String? {
        val keyBytes = LanRemoteCrypto.hexToBytes(req.pairKeyHex) ?: return null
        val env = LanRemoteCrypto.EnvelopeV2.fromJsonString(envelopeJson) ?: return null
        return LanRemoteCrypto.decryptV2(
            rootKey = keyBytes,
            expectedDirection = LanRemoteCrypto.DIR_S2C,
            expectedContextId = req.pairTopic(),
            envelope = env,
            expectedReqId = req.pairId
        )
    }

    /** 将一次性加密配对报文通过强校验 TLS 发布到临时主题（需在后台线程调用） */
    fun publishPairingEnvelope(req: WebPairingRequest, envelopeJson: String): Result<Unit> = runCatching {
        require(req.useTls) { "禁止非 TLS 明文配对连接" }
        val sock = VerifiedTlsSocketFactory.connectTls(
            host = req.host,
            port = req.tcpPort,
            connectTimeoutMs = 10_000,
            readTimeoutMs = 10_000
        )
        sock.use { s ->
            val out = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream())
            val cid = "st_pair_${LanRemoteCrypto.randomHex(4)}"
            out.write(MqttPacketCodec.encodeConnect(cid, 30, "", ""))
            out.flush()
            val ack = MqttPacketCodec.readPacket(input)
            if (ack == null || ack.type != MqttPacketCodec.TYPE_CONNACK ||
                ack.body.size < 2 || ack.body[1].toInt() != 0
            ) {
                throw IllegalStateException("临时配对通道连接失败")
            }
            out.write(MqttPacketCodec.encodePublish(req.pairTopic(), envelopeJson))
            out.flush()
            Thread.sleep(250L)
            runCatching {
                out.write(byteArrayOf(0xE0.toByte(), 0x00))
                out.flush()
            }
        }
    }
}
