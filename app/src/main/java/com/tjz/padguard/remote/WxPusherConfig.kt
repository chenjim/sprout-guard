package com.tjz.padguard.remote

import com.tjz.padguard.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * 已扫码绑定的家长微信接收人（WxPusher UID 模式）
 */
data class WxPusherParentBinding(
    val uid: String,
    val name: String,
    val boundAtEpochSec: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("uid", uid)
        put("name", name)
        put("boundAt", boundAtEpochSec)
    }

    companion object {
        fun fromJson(obj: JSONObject): WxPusherParentBinding? {
            val uid = obj.optString("uid", "").trim()
            if (uid.isBlank()) return null
            val name = obj.optString("name", "").trim().ifBlank { "家长" }
            val boundAt = obj.optLong("boundAt", 0L).coerceAtLeast(0L)
            return WxPusherParentBinding(uid = uid, name = name, boundAtEpochSec = boundAt)
        }
    }
}

/**
 * 微信消息推送配置（WxPusher 零服务器方案）：
 * 1) 推荐「扫码自动绑定模式」：配置 AppToken（可通过 CI 变量 WXPUSHER_APP_TOKEN 自动注入，也可在 App 内手动填写），
 *    平板直接生成临时二维码，爸爸妈妈用微信扫一扫关注公共服务号即可自动回填 UID，零复制粘贴；
 * 2) 兼容「免注册极简 SPT 模式」：未配置 AppToken 时，可直接填入各家长的 SPT_xxx 收件码推送；
 * 3) 安全红线：推送附带的控制台链接强制剥离 #cfg 等密钥片段，绝不向第三方传输任何 E2EE 密钥或口令。
 */
data class WxPusherConfig(
    val enabled: Boolean = false,
    val appToken: String = "",
    val parents: List<WxPusherParentBinding> = emptyList(),
    val spts: List<String> = emptyList(),
    val notifyBonusRequest: Boolean = true,
    val notifySecurityAlert: Boolean = true,
    val notifyDailyReport: Boolean = true,
    val dailyReportHour: Int = 21,
    val dailyReportMinute: Int = 0,
    val lastDailyReportDate: String = ""
) {
    fun effectiveAppToken(builtInDefault: String = builtInDefaultAppToken()): String =
        resolveEffectiveAppToken(appToken, builtInDefault)

    fun hasAppToken(builtInDefault: String = builtInDefaultAppToken()): Boolean =
        effectiveAppToken(builtInDefault).isNotBlank()

    fun isUsingBuiltInToken(builtInDefault: String = builtInDefaultAppToken()): Boolean =
        appToken.isBlank() && builtInDefault.trim().isNotBlank()

    fun hasAnyRecipient(builtInDefault: String = builtInDefaultAppToken()): Boolean =
        (hasAppToken(builtInDefault) && parents.isNotEmpty()) || spts.isNotEmpty()

    fun isActive(builtInDefault: String = builtInDefaultAppToken()): Boolean =
        enabled && hasAnyRecipient(builtInDefault)

    fun dailyReportTimeText(): String =
        String.format("%02d:%02d", dailyReportHour.coerceIn(0, 23), dailyReportMinute.coerceIn(0, 59))

    fun recipientSummary(builtInDefault: String = builtInDefaultAppToken()): String {
        val parts = mutableListOf<String>()
        if (parents.isNotEmpty()) {
            val names = parents.joinToString("、") { it.name }
            if (hasAppToken(builtInDefault)) {
                parts.add("已扫码绑定 ${parents.size} 位家长（$names）")
            } else {
                parts.add("已存 ${parents.size} 位家长 UID（需配置 AppToken 生效）")
            }
        }
        if (spts.isNotEmpty()) {
            parts.add("极简 SPT ${spts.size} 个")
        }
        return if (parts.isEmpty()) "尚未绑定接收微信" else parts.joinToString(" · ")
    }

    fun upsertParent(uid: String, name: String, nowEpochSec: Long): WxPusherConfig {
        val cleanUid = uid.trim()
        val cleanName = name.trim().ifBlank { "家长${parents.size + 1}" }
        val filtered = parents.filterNot { it.uid == cleanUid }
        val updated = filtered + WxPusherParentBinding(cleanUid, cleanName, nowEpochSec)
        return copy(parents = updated.take(MAX_RECIPIENTS))
    }

    fun removeParent(uid: String): WxPusherConfig =
        copy(parents = parents.filterNot { it.uid == uid })

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("appToken", appToken)
        val pArr = JSONArray()
        parents.forEach { pArr.put(it.toJson()) }
        put("parents", pArr)
        val sArr = JSONArray()
        spts.forEach { sArr.put(it) }
        put("spts", sArr)
        put("notifyBonusRequest", notifyBonusRequest)
        put("notifySecurityAlert", notifySecurityAlert)
        put("notifyDailyReport", notifyDailyReport)
        put("dailyReportHour", dailyReportHour.coerceIn(0, 23))
        put("dailyReportMinute", dailyReportMinute.coerceIn(0, 59))
        put("lastDailyReportDate", lastDailyReportDate)
    }

    companion object {
        const val MAX_RECIPIENTS = 10

        private val cachedBuiltInToken: String by lazy {
            decodeObfuscatedToken(BuildConfig.WXPUSHER_TOKEN_MASK, BuildConfig.WXPUSHER_TOKEN_DATA)
        }

        fun builtInDefaultAppToken(): String = cachedBuiltInToken

        /** 运行时还原编译期 XOR + 位置盐混淆后的内置 AppToken（与 app/build.gradle.kts 算法一一对应） */
        fun decodeObfuscatedToken(mask: IntArray, data: IntArray): String {
            if (mask.isEmpty() || data.isEmpty()) return ""
            val out = ByteArray(data.size)
            for (i in data.indices) {
                val m = mask[i % mask.size] and 0xFF
                val salt = ((i * 31) + 73) and 0xFF
                out[i] = ((data[i] xor m xor salt) and 0xFF).toByte()
            }
            return String(out, Charsets.UTF_8).trim()
        }

        fun encodeObfuscatedToken(rawToken: String, mask: IntArray): IntArray {
            val clean = rawToken.trim()
            if (clean.isEmpty() || mask.isEmpty()) return IntArray(0)
            val rawBytes = clean.toByteArray(Charsets.UTF_8)
            return IntArray(rawBytes.size) { i ->
                val b = rawBytes[i].toInt() and 0xFF
                val m = mask[i % mask.size] and 0xFF
                val salt = ((i * 31) + 73) and 0xFF
                b xor m xor salt
            }
        }

        fun resolveEffectiveAppToken(manualToken: String, builtInToken: String): String {
            val manual = manualToken.trim()
            if (manual.isNotEmpty()) return manual
            return builtInToken.trim()
        }

        fun validateAppToken(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            if (!t.startsWith("AT_") || t.length < 12 || t.any { it.isWhitespace() }) {
                return "AppToken 格式应以 AT_ 开头且不含空格（可在 WxPusher 后台复制）"
            }
            return null
        }

        /** 解析多行 / 逗号 / 空格分隔的 SPT_xxx 列表，自动去重并限制最多 10 个 */
        fun parseSptList(raw: String): Pair<List<String>, List<String>> {
            val valid = LinkedHashSet<String>()
            val invalid = mutableListOf<String>()
            val tokens = raw.split('\n', '\r', ',', '，', ';', '；', ' ', '\t')
            for (item in tokens) {
                val t = item.trim()
                if (t.isEmpty()) continue
                if (t.startsWith("SPT_") && t.length >= 10) {
                    if (valid.size < MAX_RECIPIENTS) {
                        valid.add(t)
                    }
                } else {
                    invalid.add(t)
                }
            }
            return valid.toList() to invalid
        }

        fun maskSecret(raw: String): String {
            val s = raw.trim()
            if (s.length <= 10) return if (s.isEmpty()) "未设置" else "${s.take(3)}***"
            return "${s.take(7)}...${s.takeLast(4)}"
        }

        fun fromJson(obj: JSONObject): WxPusherConfig {
            val parentsList = mutableListOf<WxPusherParentBinding>()
            val pArr = obj.optJSONArray("parents")
            if (pArr != null) {
                for (i in 0 until pArr.length()) {
                    val item = pArr.optJSONObject(i) ?: continue
                    val parsed = WxPusherParentBinding.fromJson(item) ?: continue
                    parentsList.add(parsed)
                }
            }
            val sptsList = mutableListOf<String>()
            val sArr = obj.optJSONArray("spts")
            if (sArr != null) {
                for (i in 0 until sArr.length()) {
                    val s = sArr.optString(i, "").trim()
                    if (s.startsWith("SPT_") && s.length >= 10 && s !in sptsList && sptsList.size < MAX_RECIPIENTS) {
                        sptsList.add(s)
                    }
                }
            }
            return WxPusherConfig(
                enabled = obj.optBoolean("enabled", false),
                appToken = obj.optString("appToken", "").trim(),
                parents = parentsList.take(MAX_RECIPIENTS),
                spts = sptsList,
                notifyBonusRequest = obj.optBoolean("notifyBonusRequest", true),
                notifySecurityAlert = obj.optBoolean("notifySecurityAlert", true),
                notifyDailyReport = obj.optBoolean("notifyDailyReport", true),
                dailyReportHour = obj.optInt("dailyReportHour", 21).coerceIn(0, 23),
                dailyReportMinute = obj.optInt("dailyReportMinute", 0).coerceIn(0, 59),
                lastDailyReportDate = obj.optString("lastDailyReportDate", "").trim()
            )
        }
    }
}
