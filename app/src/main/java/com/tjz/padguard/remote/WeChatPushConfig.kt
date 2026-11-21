package com.tjz.padguard.remote

import com.tjz.padguard.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * 已绑定微信官方测试号的家长接收人（OpenID）
 */
data class WeChatOfficialParent(
    val openId: String,
    val name: String,
    val boundAtEpochSec: Long = 0L
) {
    override fun toString(): String =
        "WeChatOfficialParent(openId=***, name=$name, boundAtEpochSec=$boundAtEpochSec)"

    fun toJson(): JSONObject = JSONObject().apply {
        put("openId", openId)
        put("name", name)
        put("boundAt", boundAtEpochSec)
    }

    companion object {
        fun fromJson(obj: JSONObject): WeChatOfficialParent? {
            val openId = obj.optString("openId", "").trim()
            if (openId.isBlank()) return null
            val name = obj.optString("name", "").trim().ifBlank { "家长" }
            val boundAt = obj.optLong("boundAt", 0L).coerceAtLeast(0L)
            return WeChatOfficialParent(openId = openId, name = name, boundAtEpochSec = boundAt)
        }
    }
}

/**
 * 方案 B（收纳于高级展开区）：微信官方 iLink Bot（Clawbot 同款双向长轮询通道）配置
 */
data class WeChatIlinkBotConfig(
    val enabled: Boolean = false,
    val botToken: String = "",
    val baseUrl: String = DEFAULT_BASE_URL,
    val botId: String = "",
    val boundUserId: String = "",
    val parentName: String = "家长",
    val lastContextToken: String = "",
    val lastContextEpochSec: Long = 0L,
    val syncCursor: String = ""
) {
    override fun toString(): String =
        "WeChatIlinkBotConfig(enabled=$enabled, botToken=***, baseUrl=$baseUrl, botId=$botId, " +
            "boundUserId=***, parentName=$parentName, lastContextToken=***, syncCursor=***)"

    fun isBound(): Boolean = botToken.isNotBlank() && boundUserId.isNotBlank()

    fun isActive(): Boolean = enabled && isBound()

    fun effectiveBaseUrl(): String = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    fun hasFreshContextToken(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (lastContextToken.isBlank() || lastContextEpochSec <= 0L) return false
        return (nowEpochSec - lastContextEpochSec) in 0L..CONTEXT_TOKEN_TTL_SEC
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("botToken", botToken)
        put("baseUrl", baseUrl)
        put("botId", botId)
        put("boundUserId", boundUserId)
        put("parentName", parentName)
        put("lastContextToken", lastContextToken)
        put("lastContextEpochSec", lastContextEpochSec)
        put("syncCursor", syncCursor)
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com"
        const val CONTEXT_TOKEN_TTL_SEC = 23 * 3600L

        fun fromJson(obj: JSONObject?): WeChatIlinkBotConfig {
            if (obj == null) return WeChatIlinkBotConfig()
            return WeChatIlinkBotConfig(
                enabled = obj.optBoolean("enabled", false),
                botToken = obj.optString("botToken", "").trim(),
                baseUrl = obj.optString("baseUrl", DEFAULT_BASE_URL).trim().ifBlank { DEFAULT_BASE_URL },
                botId = obj.optString("botId", "").trim(),
                boundUserId = obj.optString("boundUserId", "").trim(),
                parentName = obj.optString("parentName", "家长").trim().ifBlank { "家长" },
                lastContextToken = obj.optString("lastContextToken", "").trim(),
                lastContextEpochSec = obj.optLong("lastContextEpochSec", 0L).coerceAtLeast(0L),
                syncCursor = obj.optString("syncCursor", "").trim()
            )
        }
    }
}

/**
 * 微信官方零服务器推送总配置：
 * - 方案 A（主推）：微信公众平台官方测试号（直连 api.weixin.qq.com，每日 10 万免费额度，无第三方 App，不冲突）
 * - 方案 B（高级展开）：微信官方 iLink Bot（Clawbot 同款双向私聊控制，免网页建号，但单微信号互斥且受 24h context_token 限制）
 */
data class WeChatPushConfig(
    val enabled: Boolean = false,
    val appId: String = "",
    val appSecret: String = "",
    val templateId: String = "",
    val parents: List<WeChatOfficialParent> = emptyList(),
    val notifyBonusRequest: Boolean = true,
    val notifySecurityAlert: Boolean = true,
    val notifyDailyReport: Boolean = true,
    val dailyReportHour: Int = 21,
    val dailyReportMinute: Int = 0,
    val lastDailyReportDate: String = "",
    val ilinkBot: WeChatIlinkBotConfig = WeChatIlinkBotConfig()
) {
    override fun toString(): String =
        "WeChatPushConfig(enabled=$enabled, appId=${maskSecret(appId)}, appSecret=***, " +
            "templateId=$templateId, parentsCount=${parents.size}, ilinkBot=$ilinkBot)"

    fun effectiveAppId(builtIn: String = builtInAppId()): String =
        appId.trim().ifBlank { builtIn.trim() }

    fun effectiveAppSecret(builtIn: String = builtInAppSecret()): String =
        appSecret.trim().ifBlank { builtIn.trim() }

    fun hasOfficialCredentials(
        builtInId: String = builtInAppId(),
        builtInSecret: String = builtInAppSecret()
    ): Boolean = effectiveAppId(builtInId).isNotBlank() && effectiveAppSecret(builtInSecret).isNotBlank()

    fun isUsingBuiltInCredentials(
        builtInId: String = builtInAppId(),
        builtInSecret: String = builtInAppSecret()
    ): Boolean = appId.isBlank() && appSecret.isBlank() &&
        builtInId.trim().isNotBlank() && builtInSecret.trim().isNotBlank()

    fun isOfficialActive(
        builtInId: String = builtInAppId(),
        builtInSecret: String = builtInAppSecret()
    ): Boolean = enabled && hasOfficialCredentials(builtInId, builtInSecret) && parents.isNotEmpty()

    fun isAnyPushChannelActive(
        builtInId: String = builtInAppId(),
        builtInSecret: String = builtInAppSecret()
    ): Boolean = isOfficialActive(builtInId, builtInSecret) || ilinkBot.isActive()

    fun dailyReportTimeText(): String =
        String.format("%02d:%02d", dailyReportHour.coerceIn(0, 23), dailyReportMinute.coerceIn(0, 59))

    fun statusSummary(
        builtInId: String = builtInAppId(),
        builtInSecret: String = builtInAppSecret()
    ): String {
        val parts = mutableListOf<String>()
        if (parents.isNotEmpty()) {
            val names = parents.joinToString("、") { it.name }
            if (hasOfficialCredentials(builtInId, builtInSecret)) {
                parts.add("官方测试号已绑 ${parents.size} 位（$names）")
            } else {
                parts.add("已存 ${parents.size} 位家长（需填 AppID/Secret 生效）")
            }
        }
        if (ilinkBot.isBound()) {
            parts.add(
                if (ilinkBot.enabled) "iLink 双向对话已开启（${ilinkBot.parentName}）"
                else "iLink 已绑定（未启用）"
            )
        }
        return if (parts.isEmpty()) "尚未绑定微信接收人" else parts.joinToString(" · ")
    }

    fun upsertParent(openId: String, name: String, nowEpochSec: Long): WeChatPushConfig {
        val cleanId = openId.trim()
        val cleanName = name.trim().ifBlank { "家长${parents.size + 1}" }
        val filtered = parents.filterNot { it.openId == cleanId }
        val updated = filtered + WeChatOfficialParent(cleanId, cleanName, nowEpochSec)
        return copy(parents = updated.take(MAX_PARENTS))
    }

    fun removeParent(openId: String): WeChatPushConfig =
        copy(parents = parents.filterNot { it.openId == openId })

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("appId", appId)
        put("appSecret", appSecret)
        put("templateId", templateId)
        val arr = JSONArray()
        parents.forEach { arr.put(it.toJson()) }
        put("parents", arr)
        put("notifyBonusRequest", notifyBonusRequest)
        put("notifySecurityAlert", notifySecurityAlert)
        put("notifyDailyReport", notifyDailyReport)
        put("dailyReportHour", dailyReportHour.coerceIn(0, 23))
        put("dailyReportMinute", dailyReportMinute.coerceIn(0, 59))
        put("lastDailyReportDate", lastDailyReportDate)
        put("ilinkBot", ilinkBot.toJson())
    }

    companion object {
        const val MAX_PARENTS = 10

        private val cachedBuiltInAppId: String by lazy {
            decodeObfuscatedSecret(BuildConfig.WECHAT_APPID_MASK, BuildConfig.WECHAT_APPID_DATA)
        }

        private val cachedBuiltInAppSecret: String by lazy {
            decodeObfuscatedSecret(BuildConfig.WECHAT_SECRET_MASK, BuildConfig.WECHAT_SECRET_DATA)
        }

        fun builtInAppId(): String = cachedBuiltInAppId
        fun builtInAppSecret(): String = cachedBuiltInAppSecret

        fun decodeObfuscatedSecret(mask: IntArray, data: IntArray): String {
            if (mask.isEmpty() || data.isEmpty()) return ""
            val out = ByteArray(data.size)
            for (i in data.indices) {
                val m = mask[i % mask.size] and 0xFF
                val salt = ((i * 31) + 73) and 0xFF
                out[i] = ((data[i] xor m xor salt) and 0xFF).toByte()
            }
            return String(out, Charsets.UTF_8).trim()
        }

        fun encodeObfuscatedSecret(raw: String, mask: IntArray): IntArray {
            val clean = raw.trim()
            if (clean.isEmpty() || mask.isEmpty()) return IntArray(0)
            val rawBytes = clean.toByteArray(Charsets.UTF_8)
            return IntArray(rawBytes.size) { i ->
                val b = rawBytes[i].toInt() and 0xFF
                val m = mask[i % mask.size] and 0xFF
                val salt = ((i * 31) + 73) and 0xFF
                b xor m xor salt
            }
        }

        fun validateAppId(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            if (!t.startsWith("wx") || t.length < 12 || t.any { it.isWhitespace() }) {
                return "AppID 格式应以 wx 开头且不含空格"
            }
            return null
        }

        fun validateAppSecret(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            if (t.length < 16 || t.any { it.isWhitespace() }) {
                return "AppSecret 长度不足或包含空格"
            }
            return null
        }

        fun maskSecret(raw: String): String {
            val s = raw.trim()
            if (s.length <= 10) return if (s.isEmpty()) "未设置" else "${s.take(3)}***"
            return "${s.take(6)}...${s.takeLast(4)}"
        }

        fun fromJson(obj: JSONObject): WeChatPushConfig {
            val list = mutableListOf<WeChatOfficialParent>()
            val arr = obj.optJSONArray("parents")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val parsed = WeChatOfficialParent.fromJson(item) ?: continue
                    if (list.none { it.openId == parsed.openId } && list.size < MAX_PARENTS) {
                        list.add(parsed)
                    }
                }
            }
            return WeChatPushConfig(
                enabled = obj.optBoolean("enabled", false),
                appId = obj.optString("appId", "").trim(),
                appSecret = obj.optString("appSecret", "").trim(),
                templateId = obj.optString("templateId", "").trim(),
                parents = list,
                notifyBonusRequest = obj.optBoolean("notifyBonusRequest", true),
                notifySecurityAlert = obj.optBoolean("notifySecurityAlert", true),
                notifyDailyReport = obj.optBoolean("notifyDailyReport", true),
                dailyReportHour = obj.optInt("dailyReportHour", 21).coerceIn(0, 23),
                dailyReportMinute = obj.optInt("dailyReportMinute", 0).coerceIn(0, 59),
                lastDailyReportDate = obj.optString("lastDailyReportDate", "").trim(),
                ilinkBot = WeChatIlinkBotConfig.fromJson(obj.optJSONObject("ilinkBot"))
            )
        }
    }
}
