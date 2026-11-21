package com.tjz.padguard.remote

import org.json.JSONObject
import java.security.SecureRandom

/**
 * 可插拔公网 MQTT 远程通道配置（零私有服务器 + 纵深安全加固）：
 * - 控制台网址 consoleBaseUrl 完全可自定义（支持 Cloudflare Pages / GitLab Pages / Vercel / 自建 NAS），不写死任何域名；
 * - 使用 256-bit 随机 channelKey（64 位十六进制）混淆主题，并独立于平板 6 位 PIN 采用「独立公网强口令 + PBKDF2-HMAC-SHA256 15 万轮」派生 E2EE 密钥；
 * - 二维码/配对链接绝不含公网口令或派生密钥（Split-Secret）。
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
    val channelKey: String = "",
    val consoleBaseUrl: String = DEFAULT_CONSOLE_BASE_URL,
    val passphraseSalt: String = "",
    val e2eeKeyHex: String = "",
    val kdfIterations: Int = DEFAULT_KDF_ITERATIONS,
    val remotePassphrase: String = ""
) {
    fun effectiveChannelKey(): String = channelKey.ifBlank { "DEFAULTKEY000000" }

    fun effectiveConsoleBaseUrl(): String {
        val raw = consoleBaseUrl.trim().ifBlank { DEFAULT_CONSOLE_BASE_URL }
        return if (raw.endsWith("/")) raw else "$raw/"
    }

    fun hasHardenedPassphrase(): Boolean =
        passphraseSalt.isNotBlank() && e2eeKeyHex.length == 64

    fun topicHash(): String =
        LanRemoteCrypto.sha256Hex("SproutTime-Topic-v1:${effectiveChannelKey()}").take(24)

    fun cmdTopic(): String = "st/v1/${topicHash()}/cmd"

    fun respTopic(): String = "st/v1/${topicHash()}/resp"

    /** 用于后台客户端判定配置是否变化并触发自动重连（含 TLS 开关与账密变更） */
    fun connectionSignature(): String =
        "$host:$tcpPort:$useTls:$username:${LanRemoteCrypto.sha256Hex(password)}:${cmdTopic()}:$e2eeKeyHex"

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
        put("consoleBaseUrl", consoleBaseUrl)
        put("passphraseSalt", passphraseSalt)
        put("e2eeKeyHex", e2eeKeyHex)
        put("kdfIterations", kdfIterations)
        put("remotePassphrase", remotePassphrase)
    }

    companion object {
        const val PRESET_EMQX_NAME = "EMQX 公共免费节点"
        const val PRESET_EMQX_HOST = "broker.emqx.io"
        const val PRESET_EMQX_WSS = "wss://broker.emqx.io:8084/mqtt"

        const val PRESET_HIVEMQ_NAME = "HiveMQ 公共免费节点"
        const val PRESET_HIVEMQ_HOST = "broker.hivemq.com"
        const val PRESET_HIVEMQ_WSS = "wss://broker.hivemq.com:8884/mqtt"

        const val PRESET_EMQX_SERVERLESS_NAME = "EMQX Serverless（国内专属）"
        const val PRESET_EMQX_SERVERLESS_WSS_PORT = 8084

        const val DEFAULT_CONSOLE_BASE_URL = "https://altjz.gitlab.io/sprout-guard/remote/"
        const val DEFAULT_KDF_ITERATIONS = 150_000
        const val MIN_PASSPHRASE_LENGTH = 10

        private const val STRONG_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"

        /** 清理用户粘贴的主机地址（自动去除 mqtts:// 等协议头、端口与路径） */
        fun normalizeHost(raw: String): String = raw.trim()
            .removePrefix("mqtts://")
            .removePrefix("mqtt://")
            .removePrefix("ssl://")
            .removePrefix("wss://")
            .removePrefix("ws://")
            .substringBefore("/")
            .substringBefore(":")
            .trim()

        /** 根据主机名自动推导 EMQX Serverless / 标准 Broker 的浏览器 WSS 地址 */
        fun buildWssUrlForHost(host: String, wssPort: Int = PRESET_EMQX_SERVERLESS_WSS_PORT): String {
            val clean = normalizeHost(host)
            if (clean.isEmpty()) return ""
            return "wss://$clean:$wssPort/mqtt"
        }

        /** 加固版密钥派生：独立公网强口令 + 256-bit channelKey + 随机盐，PBKDF2-HMAC-SHA256 15 万轮 */
        fun deriveHardenedE2eeKey(
            remotePassphrase: String,
            passphraseSalt: String,
            channelKey: String,
            iterations: Int = DEFAULT_KDF_ITERATIONS
        ): ByteArray {
            val salt = "SproutGuard-MQTT-v2:$passphraseSalt:$channelKey"
            return LanRemoteCrypto.pbkdf2HmacSha256(
                passwordUtf8 = remotePassphrase.trim(),
                saltUtf8 = salt,
                iterations = iterations.coerceAtLeast(10_000),
                keyBits = 256
            )
        }

        /** 校验公网独立强口令：至少 10 位、必须同时包含字母与数字、不能含空格 */
        fun validateRemotePassphrase(raw: String): String? {
            val p = raw.trim()
            if (p.length < MIN_PASSPHRASE_LENGTH) {
                return "公网远程口令至少需要 $MIN_PASSPHRASE_LENGTH 位（与平板 6 位 PIN 分离防穷举）"
            }
            if (p.any { it.isWhitespace() }) {
                return "公网远程口令不能包含空格"
            }
            val hasLetter = p.any { it.isLetter() }
            val hasDigit = p.any { it.isDigit() }
            if (!hasLetter || !hasDigit) {
                return "公网远程口令必须同时包含字母和数字"
            }
            return null
        }

        /** 生成 12 位易读高强随机口令（约 68 bit 熵，配合 PBKDF2 15 万轮彻底无法穷举） */
        fun generateStrongPassphrase(length: Int = 12): String {
            val rng = SecureRandom()
            while (true) {
                val candidate = buildString(length) {
                    repeat(length) {
                        append(STRONG_ALPHABET[rng.nextInt(STRONG_ALPHABET.length)])
                    }
                }
                if (candidate.any { it.isLetter() } && candidate.any { it.isDigit() }) {
                    return candidate
                }
            }
        }

        fun generateChannelKey256Hex(): String = LanRemoteCrypto.randomHex(32)

        fun createDefault(): MqttRemoteConfig = MqttRemoteConfig(
            enabled = false,
            presetName = PRESET_EMQX_NAME,
            host = PRESET_EMQX_HOST,
            tcpPort = 8883,
            useTls = true,
            wssUrl = PRESET_EMQX_WSS,
            channelKey = generateChannelKey256Hex(),
            consoleBaseUrl = DEFAULT_CONSOLE_BASE_URL,
            passphraseSalt = LanRemoteCrypto.randomHex(16),
            e2eeKeyHex = "",
            kdfIterations = DEFAULT_KDF_ITERATIONS
        )

        fun fromJson(obj: JSONObject): MqttRemoteConfig {
            val key = obj.optString("channelKey", "").ifBlank {
                generateChannelKey256Hex()
            }
            val salt = obj.optString("passphraseSalt", "").ifBlank {
                LanRemoteCrypto.randomHex(16)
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
                channelKey = key,
                consoleBaseUrl = obj.optString("consoleBaseUrl", DEFAULT_CONSOLE_BASE_URL).trim()
                    .ifBlank { DEFAULT_CONSOLE_BASE_URL },
                passphraseSalt = salt,
                e2eeKeyHex = obj.optString("e2eeKeyHex", "").trim(),
                kdfIterations = obj.optInt("kdfIterations", DEFAULT_KDF_ITERATIONS).coerceIn(10_000, 500_000),
                remotePassphrase = obj.optString("remotePassphrase", "").trim()
            )
        }
    }
}

