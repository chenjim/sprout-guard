package com.tjz.padguard.remote

import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocketFactory

/**
 * 反向扫码授权登录协议（电脑打开网页 → 平板扫电脑二维码 → 电脑自动获取加密配置，零复制粘贴）：
 * - 电脑网页生成一次性随机 pairId 与 256-bit pairKeyHex，并展示二维码：
 *   sproutpair://v1?pid=<pairId>&pk=<64hex>&host=<brokerHost>&port=<8883>&tls=1
 * - 平板扫码并经家长确认后，用 pairKeyHex 端到端加密本机远程配对参数（不含明文口令），
 *   通过一次性主题 st/pair/v1/<pairId> 推给电脑浏览器。
 */
object ReverseQrPairingProtocol {

    const val SCHEME_PREFIX = "sproutpair://v1?"

    data class WebPairingRequest(
        val pairId: String,
        val pairKeyHex: String,
        val host: String,
        val tcpPort: Int,
        val useTls: Boolean
    ) {
        fun pairTopic(): String = "st/pair/v1/$pairId"
    }

    fun parsePairingQr(raw: String): WebPairingRequest? {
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
        val pid = params["pid"].orEmpty().trim()
        val pk = params["pk"].orEmpty().trim().lowercase()
        val host = params["host"].orEmpty().trim().ifBlank { MqttRemoteConfig.PRESET_EMQX_HOST }
        val port = (params["port"]?.toIntOrNull() ?: 8883).coerceIn(1, 65535)
        val tls = params["tls"] != "0"

        if (pid.length < 8 || pk.length != 64 || LanRemoteCrypto.hexToBytes(pk) == null) return null
        return WebPairingRequest(
            pairId = pid,
            pairKeyHex = pk,
            host = host,
            tcpPort = port,
            useTls = tls
        )
    }

    fun buildEncryptedPairingEnvelope(
        req: WebPairingRequest,
        deviceConfigJson: String,
        seq: Long = System.currentTimeMillis()
    ): String? {
        val keyBytes = LanRemoteCrypto.hexToBytes(req.pairKeyHex) ?: return null
        val env = LanRemoteCrypto.encrypt(keyBytes, deviceConfigJson, seq)
        return "{\"iv\":\"${env.ivHex}\",\"seq\":${env.seq},\"ct\":\"${env.ctHex}\",\"mac\":\"${env.macHex}\"}"
    }

    /** 将一次性加密配对报文发布到临时主题（需在后台线程调用） */
    fun publishPairingEnvelope(req: WebPairingRequest, envelopeJson: String): Result<Unit> = runCatching {
        val sock: Socket = if (req.useTls) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            factory.createSocket().apply {
                connect(InetSocketAddress(req.host, req.tcpPort), 10_000)
                soTimeout = 10_000
            }
        } else {
            Socket().apply {
                connect(InetSocketAddress(req.host, req.tcpPort), 10_000)
                soTimeout = 10_000
            }
        }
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
