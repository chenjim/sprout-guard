package com.tjz.padguard.remote

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * 反向扫码 / HookLink 网关签发的短期独立客户端授权记录（可单点撤销、支持最小权限 action 白名单，绝不下发主 e2eeKeyHex）
 */
data class PairedRemoteGrant(
    val grantId: String,
    val grantKeyHex: String,
    val deviceLabel: String,
    val createdAtEpochSec: Long,
    val expiresAtEpochSec: Long,
    val allowedActions: Set<String> = emptySet()
) {
    fun isExpired(nowEpochSec: Long): Boolean = nowEpochSec >= expiresAtEpochSec

    /** 空集合表示完整家长网页授权；非空集合则严格按最小权限白名单校验 RPC action。 */
    fun isActionAllowed(action: String): Boolean =
        allowedActions.isEmpty() || action.trim() in allowedActions

    override fun toString(): String {
        return "PairedRemoteGrant(grantId=$grantId, grantKeyHex=***, deviceLabel=$deviceLabel, expiresAtEpochSec=$expiresAtEpochSec, scoped=${allowedActions.isNotEmpty()})"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("grantId", grantId)
        put("grantKeyHex", grantKeyHex)
        put("deviceLabel", deviceLabel)
        put("createdAtEpochSec", createdAtEpochSec)
        put("expiresAtEpochSec", expiresAtEpochSec)
        if (allowedActions.isNotEmpty()) {
            val arr = JSONArray()
            allowedActions.sorted().forEach { arr.put(it) }
            put("allowedActions", arr)
        }
    }

    companion object {
        const val DEFAULT_TTL_SEC = 30 * 24 * 3600L
        const val MAX_ACTIVE_GRANTS = 5
        val HOOKLINK_ALLOWED_ACTIONS: Set<String> = setOf(
            "approve_bonus_request",
            "reject_bonus_request",
            "lock_now",
            "set_homework_mode",
            "set_device_freeze",
            "grant_bonus",
            "set_bonus_remaining",
            "get_status"
        )

        fun fromJson(obj: JSONObject): PairedRemoteGrant? {
            val id = obj.optString("grantId", "").trim().lowercase()
            val key = obj.optString("grantKeyHex", "").trim().lowercase()
            val label = obj.optString("deviceLabel", "网页扫码客户端").trim().ifBlank { "网页扫码客户端" }
            val created = obj.optLong("createdAtEpochSec", 0L)
            val expires = obj.optLong("expiresAtEpochSec", 0L)
            if (id.length < 8 || key.length != 64 || LanRemoteCrypto.hexToBytes(key) == null || expires <= 0L) {
                return null
            }
            val actions = LinkedHashSet<String>()
            val arr = obj.optJSONArray("allowedActions")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val a = arr.optString(i, "").trim()
                    if (a.isNotEmpty()) actions.add(a)
                }
            }
            return PairedRemoteGrant(
                grantId = id,
                grantKeyHex = key,
                deviceLabel = label.take(32),
                createdAtEpochSec = created,
                expiresAtEpochSec = expires,
                allowedActions = actions
            )
        }
    }
}

/**
 * 可插拔公网 MQTT 远程通道配置（零私有服务器 + 纵深安全加固）：
 * - 控制台网址 consoleBaseUrl 完全可自定义（支持 Cloudflare Pages / GitLab Pages / Vercel / 自建 NAS），不写死任何域名；
 * - 使用 256-bit 随机 channelKey（64 位十六进制）混淆主题，并独立于平板 6 位 PIN 采用「独立公网强口令 + PBKDF2-HMAC-SHA256 15 万轮」派生 E2EE 密钥；
 * - 二维码/配对链接绝不含公网口令或派生根密钥（Split-Secret）。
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
    override fun toString(): String {
        return "MqttRemoteConfig(enabled=$enabled, presetName=$presetName, host=$host, tcpPort=$tcpPort, " +
            "useTls=$useTls, wssUrl=$wssUrl, username=$username, password=***, " +
            "channelKey=${if (channelKey.isBlank()) "" else "${channelKey.take(6)}***"}, " +
            "consoleBaseUrl=$consoleBaseUrl, e2eeKeyHex=***, kdfIterations=$kdfIterations, remotePassphrase=***)"
    }

    fun effectiveChannelKey(): String = channelKey.ifBlank { "DEFAULTKEY000000" }

    fun effectiveConsoleBaseUrl(): String = normalizeConsoleBaseUrl(consoleBaseUrl)

    fun hasHardenedPassphrase(): Boolean =
        passphraseSalt.isNotBlank() && e2eeKeyHex.length == 64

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

        val BUILTIN_TRUSTED_HOSTS: Set<String> = setOf(
            PRESET_EMQX_HOST,
            PRESET_HIVEMQ_HOST
        )

        const val DEFAULT_CONSOLE_BASE_URL = "https://altjz.gitlab.io/sprout-guard/remote/"
        const val DEFAULT_KDF_ITERATIONS = 150_000
        const val MIN_PASSPHRASE_LENGTH = 10

        /**
         * 将配置的控制台网址统一规范化至 `/remote/` 目录（带尾部斜杠免 301 重定向）：
         * - 自动剥离误填的 `?query` / `#fragment`；
         * - 若用户填的是官网根域名（如 `https://sprout.cqw.dpdns.org` 或 `https://altjz.gitlab.io/sprout-guard/`），
         *   自动补齐 `/remote/`，避免微信卡片或切换按钮误跳进官网介绍页。
         */
        fun normalizeConsoleBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
                .substringBefore('#')
                .substringBefore('?')
                .trim()
            if (trimmed.isEmpty()) return DEFAULT_CONSOLE_BASE_URL
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) {
                return DEFAULT_CONSOLE_BASE_URL
            }
            val replacedLegacy = trimmed
                .replace("https://altjz.gitlab.io/pad-time-guard", "https://altjz.gitlab.io/sprout-guard", ignoreCase = true)
                .replace("http://altjz.gitlab.io/pad-time-guard", "https://altjz.gitlab.io/sprout-guard", ignoreCase = true)

            val schemeSep = replacedLegacy.indexOf("://")
            if (schemeSep < 0) return DEFAULT_CONSOLE_BASE_URL
            val pathStart = replacedLegacy.indexOf('/', schemeSep + 3)
            val origin = if (pathStart < 0) replacedLegacy else replacedLegacy.substring(0, pathStart)
            val host = origin.substring(schemeSep + 3).substringBefore(':').lowercase()
            val rawPath = if (pathStart < 0) "" else replacedLegacy.substring(pathStart)
            val cleanPath = rawPath.trimEnd('/')

            return when {
                host == "altjz.gitlab.io" && (cleanPath.isEmpty() || cleanPath.equals("/sprout-guard", ignoreCase = true)) ->
                    "$origin/sprout-guard/remote/"
                cleanPath.isEmpty() && host.startsWith("remote.") ->
                    "$origin/"
                cleanPath.isEmpty() ->
                    "$origin/remote/"
                cleanPath.equals("/sprout-guard", ignoreCase = true) ->
                    "$origin/sprout-guard/remote/"
                cleanPath.endsWith("/remote", ignoreCase = true) ->
                    "$origin$cleanPath/"
                cleanPath.endsWith(".html", ignoreCase = true) || cleanPath.endsWith(".htm", ignoreCase = true) ->
                    "$origin$cleanPath"
                else -> "$origin$cleanPath/"
            }
        }

        private const val STRONG_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"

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
