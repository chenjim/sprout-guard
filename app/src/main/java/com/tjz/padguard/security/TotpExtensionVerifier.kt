package com.tjz.padguard.security

import com.tjz.padguard.util.MiniJson
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

sealed class TotpAction(val actionKey: String, val displayLabel: String) {
    /** 单次临时访问/加时（任意应用通用，1 个口令同时跳过睡眠+冷却+日限额） */
    data class AppBonus(val minutes: Int) : TotpAction("$minutes", "单次临时访问 +${minutes} 分钟")

    /** 远程临时关闭本次睡眠时间限制（天亮后自动恢复） */
    data object BypassSleepOnce : TotpAction("SLEEP_BYPASS", "临时关闭本次睡眠限制")

    /** 远程结束单应用专注锁定（恢复正常受控桌面） */
    data object ExitSingleAppFocus : TotpAction("EXIT_SINGLE_FOCUS", "结束单应用专注锁定")

    /** 远程切换今日情景 */
    data object ScenarioAuto : TotpAction("SCENARIO_AUTO", "今日恢复「日常自动」")
    data object ScenarioHoliday : TotpAction("SCENARIO_HOLIDAY", "今日切为「节假日居家」")
    data object ScenarioTravel : TotpAction("SCENARIO_TRAVEL", "今日切为「出行旅游」")

    /** 远程临时调整今日娱乐类总时长（单次休息限制保留） */
    data class RewardDailyQuota(val minutes: Int) : TotpAction(
        actionKey = "REWARD_QUOTA_$minutes",
        displayLabel = if (minutes <= 0) {
            "今日娱乐总时不限（单次休息保留）"
        } else {
            "今日娱乐总时长设为 ${minutes} 分钟"
        }
    )
}

object TotpExtensionVerifier {

    val SUPPORTED_TIERS_MINUTES = listOf(10, 15, 20, 30)

    val ALL_ACTIONS: List<TotpAction> = listOf(
        TotpAction.AppBonus(10),
        TotpAction.AppBonus(15),
        TotpAction.AppBonus(20),
        TotpAction.AppBonus(30),
        TotpAction.BypassSleepOnce,
        TotpAction.ExitSingleAppFocus,
        TotpAction.ScenarioHoliday,
        TotpAction.ScenarioTravel,
        TotpAction.ScenarioAuto,
        TotpAction.RewardDailyQuota(60),
        TotpAction.RewardDailyQuota(90),
        TotpAction.RewardDailyQuota(120),
        TotpAction.RewardDailyQuota(180),
        TotpAction.RewardDailyQuota(0)
    )

    const val STEP_SECONDS = 300L
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /**
     * 纯 JVM 有序按时间步防重放账本（修复旧版 StringSet 满 64 条无序删 first() 误淘汰当前有效窗令牌的漏洞）：
     * - 每次校验前仅清理 tokenStep < currentStep - 2 的已彻底过期记录；
     * - 处于 [currentStep - 1, currentStep + 1] 有效验证窗内的已消费令牌绝对不会因容量被淘汰；
     * - 同步原子校验并记录，序列化为确定性 JSON 数组保存。
     */
    class ReplayLedger(initialTokens: Iterable<String> = emptyList()) {
        private val lock = Any()
        private val consumed = LinkedHashSet<String>().apply {
            initialTokens.forEach { t ->
                val clean = t.trim()
                if (clean.isNotEmpty()) add(clean)
            }
        }

        fun insertRawTokenForTest(token: String) = synchronized(lock) {
            if (token.isNotBlank()) consumed.add(token.trim())
        }

        fun snapshot(): Set<String> = synchronized(lock) {
            LinkedHashSet(consumed)
        }

        fun pruneExpired(nowEpochSec: Long) = synchronized(lock) {
            pruneExpiredLocked(nowEpochSec / STEP_SECONDS)
        }

        fun verifyAndConsume(
            secret: String,
            inputCode: String,
            nowEpochSec: Long
        ): TotpAction? = synchronized(lock) {
            val currentStep = nowEpochSec / STEP_SECONDS
            pruneExpiredLocked(currentStep)
            val matched = verifyActionCode(secret, inputCode, nowEpochSec, consumed) ?: return null
            val (action, replayToken) = matched
            if (!consumed.add(replayToken)) return null
            action
        }

        private fun pruneExpiredLocked(currentStep: Long) {
            val minKeepStep = currentStep - 2L
            val iter = consumed.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val stepPart = entry.substringBefore(':', "")
                val tokenStep = stepPart.toLongOrNull()
                if (tokenStep == null || tokenStep < minKeepStep) {
                    iter.remove()
                }
            }
        }

        fun toJsonArrayString(): String = synchronized(lock) {
            MiniJson.encodeStringArray(consumed)
        }

        companion object {
            fun fromJsonOrLegacySet(rawJson: String?, legacySet: Set<String>? = null): ReplayLedger {
                val merged = LinkedHashSet<String>()
                legacySet?.forEach { if (it.isNotBlank()) merged.add(it.trim()) }
                if (!rawJson.isNullOrBlank()) {
                    val arr = MiniJson.parseArray(rawJson)
                    if (arr != null) {
                        for (elem in arr) {
                            val v = (elem as? String)?.trim().orEmpty()
                            if (v.isNotEmpty()) merged.add(v)
                        }
                    }
                }
                return ReplayLedger(merged)
            }
        }
    }

    fun generateRandomSecret(length: Int = 16): String {
        val rng = SecureRandom()
        return buildString(length) {
            repeat(length) {
                append(ALPHABET[rng.nextInt(ALPHABET.length)])
            }
        }
    }

    fun generateSaltHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, saltHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val payload = "$saltHex:${pin.trim()}".toByteArray(StandardCharsets.UTF_8)
        return digest.digest(payload).joinToString("") { "%02x".format(it) }
    }

    fun generateCode(secret: String, minutesTier: Int, nowEpochSec: Long): String {
        val step = nowEpochSec / STEP_SECONDS
        return computeCodeForAction(secret, "$minutesTier", step)
    }

    fun generateCodeForAction(secret: String, action: TotpAction, nowEpochSec: Long): String {
        val step = nowEpochSec / STEP_SECONDS
        return computeCodeForAction(secret, action.actionKey, step)
    }

    /** 兼容旧版仅验证加时分钟数的接口 */
    fun verifyCode(
        secret: String,
        inputCode: String,
        nowEpochSec: Long,
        consumedTokens: Set<String>
    ): Pair<Int, String>? {
        val matched = verifyActionCode(secret, inputCode, nowEpochSec, consumedTokens) ?: return null
        val (action, token) = matched
        return if (action is TotpAction.AppBonus) action.minutes to token else null
    }

    /** 统一验证 6 位离线指令口令（同时识别单次加时、睡眠临时解锁、情景切换、娱乐总限调整） */
    fun verifyActionCode(
        secret: String,
        inputCode: String,
        nowEpochSec: Long,
        consumedTokens: Set<String>
    ): Pair<TotpAction, String>? {
        val normalizedInput = inputCode.trim()
        if (normalizedInput.length != 6 || normalizedInput.any { !it.isDigit() }) return null
        val normalizedSecret = secret.trim().uppercase()
        if (normalizedSecret.isEmpty()) return null

        val currentStep = nowEpochSec / STEP_SECONDS
        for (offset in listOf(0L, -1L, 1L)) {
            val step = currentStep + offset
            for (action in ALL_ACTIONS) {
                val expected = computeCodeForAction(normalizedSecret, action.actionKey, step)
                if (constantTimeEquals(expected, normalizedInput)) {
                    val replayToken = "$step:${action.actionKey}:$expected"
                    if (replayToken in consumedTokens) {
                        return null
                    }
                    return action to replayToken
                }
            }
        }
        return null
    }

    internal fun computeCodeForAction(secret: String, actionKey: String, step: Long): String {
        val cleanSecret = secret.trim().uppercase()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(cleanSecret.toByteArray(StandardCharsets.UTF_8), "HmacSHA1"))
        val msg = "$step:$actionKey".toByteArray(StandardCharsets.UTF_8)
        val hash = mac.doFinal(msg)
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)
        val otp = binary % 1_000_000
        return "%06d".format(otp)
    }

    internal fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}
