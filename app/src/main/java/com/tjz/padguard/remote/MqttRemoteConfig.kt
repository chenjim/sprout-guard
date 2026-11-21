package com.tjz.padguard.remote

import com.tjz.padguard.security.TotpExtensionVerifier
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * 可插拔公网 MQTT 远程通道配置（不绑定私有服务器，用户可一键选免费公共节点或填任意自建/云 MQTT Broker）：
 * - 频道主题自动由随机 channelKey 做 SHA-256 哈希混淆，外人无法猜测；
 * - 全部状态与指令使用 deriveE2eeKey(pinHash, channelKey) 端到端加密，公共 Broker 仅见密文。
 */
data class MqttRemoteConfig(
    val enabled: Boolean = false,
    val presetName: String = PRESET_EMQX_NAME,
    val host: String = PRESET_EMQX_HOST,
    val tcpPort: Int = 8883,
    val useTls: Boolean = true,
    val wssUrl: String = PRESET_EMQX_WSS,
    val username: String = "",
    val password: String = "",
    val channelKey: String = ""
) {
    fun effectiveChannelKey(): String = channelKey.ifBlank { "DEFAULTKEY000000" }

    fun topicHash(): String =
        LanRemoteCrypto.sha256Hex("SproutTime-Topic-v1:${effectiveChannelKey()}").take(24)

    fun cmdTopic(): String = "st/v1/${topicHash()}/cmd"

    fun respTopic(): String = "st/v1/${topicHash()}/resp"

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("presetName", presetName)
        put("host", host)
        put("tcpPort", tcpPort)
        put("useTls", useTls)
        put("wssUrl", wssUrl)
        put("username", username)
        put("password", password)
        put("channelKey", channelKey)
    }

    companion object {
        const val PRESET_EMQX_NAME = "EMQX 公共免费节点"
        const val PRESET_EMQX_HOST = "broker.emqx.io"
        const val PRESET_EMQX_WSS = "wss://broker.emqx.io:8084/mqtt"

        const val PRESET_HIVEMQ_NAME = "HiveMQ 公共免费节点"
        const val PRESET_HIVEMQ_HOST = "broker.hivemq.com"
        const val PRESET_HIVEMQ_WSS = "wss://broker.hivemq.com:8884/mqtt"

        fun deriveE2eeKey(pinHashHex: String, channelKey: String): ByteArray {
            val material = "SproutTime-MQTT-E2EE-v1:$pinHashHex:$channelKey"
            return LanRemoteCrypto.sha256Bytes(material.toByteArray(StandardCharsets.UTF_8))
        }

        fun createDefault(): MqttRemoteConfig = MqttRemoteConfig(
            enabled = false,
            presetName = PRESET_EMQX_NAME,
            host = PRESET_EMQX_HOST,
            tcpPort = 8883,
            useTls = true,
            wssUrl = PRESET_EMQX_WSS,
            channelKey = TotpExtensionVerifier.generateRandomSecret(20)
        )

        fun fromJson(obj: JSONObject): MqttRemoteConfig {
            val key = obj.optString("channelKey", "").ifBlank {
                TotpExtensionVerifier.generateRandomSecret(20)
            }
            return MqttRemoteConfig(
                enabled = obj.optBoolean("enabled", false),
                presetName = obj.optString("presetName", PRESET_EMQX_NAME),
                host = obj.optString("host", PRESET_EMQX_HOST).trim(),
                tcpPort = obj.optInt("tcpPort", 8883).coerceIn(1, 65535),
                useTls = obj.optBoolean("useTls", true),
                wssUrl = obj.optString("wssUrl", PRESET_EMQX_WSS).trim(),
                username = obj.optString("username", ""),
                password = obj.optString("password", ""),
                channelKey = key
            )
        }
    }
}
