package com.tjz.padguard.engine

import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.QuotaPoolConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.util.MiniJson

/**
 * 多孩子人脸独立计时（第一期 + 第二期）纯 JVM 会话租约、连续使用复核与按孩子差异化配额策略：
 * 1. 默认关闭（multiChildEnabled = false）时读写传统单人状态键 `app_states_json`，零额外感知；
 * 2. 开启且已录入至少 1 名孩子人脸时：
 *    - 当前无已识别孩子（activeChildId == null）时返回 null 存储桶并触发 ChildFaceRequired 全锁；
 *    - 息屏满 15 秒（基于单调时钟 elapsedRealtime，防调表绕过）自动清空 activeChildId；
 *    - 连续使用满设定时长（默认 20 分钟，基于单调时钟 lastVerifiedElapsedMs，短按息屏 <15 秒绝不重置计时器）
 *      自动触发 renewalRequired = true，冻结存储桶写回并要求眨眼复核（同人无缝续期，异人自动切账并重算挂起）；
 *    - 支持按孩子轻量覆盖：每日娱乐合计上限、专属睡眠时段、分类每日限额/禁玩、以及单应用隐藏禁用（默认 100% 跟随全局策略）。
 */
object MultiChildSessionPolicy {

    const val LEGACY_SINGLE_STATE_KEY = "app_states_json"
    const val CHILD_STATE_KEY_PREFIX = "app_states_json__child_"
    const val SCREEN_OFF_EXPIRE_MS = 15_000L
    const val DEFAULT_CONTINUOUS_RENEWAL_MINUTES = 20
    const val CONTINUOUS_RENEWAL_WARNING_LEAD_MS = 60_000L
    const val CHILD_CATEGORY_BLOCKED = -1

    data class ChildPolicyOverride(
        val childId: String,
        val dailyEntertainmentQuotaMin: Int? = null,
        val sleepOverride: SleepScheduleConfig? = null,
        val categoryDailyQuotaMinOverrides: Map<String, Int> = emptyMap(),
        val blockedPackages: Set<String> = emptySet()
    ) {
        fun hasAnyOverride(): Boolean {
            return (dailyEntertainmentQuotaMin != null && dailyEntertainmentQuotaMin > 0) ||
                sleepOverride != null ||
                categoryDailyQuotaMinOverrides.isNotEmpty() ||
                blockedPackages.isNotEmpty()
        }

        fun describeShort(categoryNameLookup: (String) -> String? = { null }): String {
            if (!hasAnyOverride()) return ""
            val parts = ArrayList<String>(4)
            if (dailyEntertainmentQuotaMin != null && dailyEntertainmentQuotaMin > 0) {
                parts.add("娱乐日限 ${dailyEntertainmentQuotaMin}分")
            }
            if (sleepOverride != null) {
                parts.add(if (sleepOverride.enabled) "${sleepOverride.formatDisplay()}睡眠" else "独立关闭睡眠")
            }
            if (categoryDailyQuotaMinOverrides.isNotEmpty()) {
                if (categoryDailyQuotaMinOverrides.size == 1) {
                    val entry = categoryDailyQuotaMinOverrides.entries.first()
                    val catName = categoryNameLookup(entry.key).orEmpty().ifBlank { "分类" }
                    val valText = when {
                        entry.value == CHILD_CATEGORY_BLOCKED -> "禁玩"
                        entry.value == 0 -> "不限日总长"
                        else -> "日限${entry.value}分"
                    }
                    parts.add("$catName$valText")
                } else {
                    parts.add("${categoryDailyQuotaMinOverrides.size}个分类定制")
                }
            }
            if (blockedPackages.isNotEmpty()) {
                parts.add("隐藏${blockedPackages.size}款应用")
            }
            return "专属配额：" + parts.joinToString(" · ")
        }
    }

    fun encodeOverridesMap(overrides: Map<String, ChildPolicyOverride>): String = buildString {
        append('{')
        var firstChild = true
        for ((rawId, ov) in overrides) {
            val cid = rawId.trim()
            if (cid.isEmpty() || !ov.hasAnyOverride()) continue
            if (!firstChild) append(',')
            firstChild = false
            append(MiniJson.quote(cid)).append(":{")
            var firstField = true
            fun comma() {
                if (!firstField) append(',')
                firstField = false
            }
            if (ov.dailyEntertainmentQuotaMin != null && ov.dailyEntertainmentQuotaMin > 0) {
                comma()
                append("\"entMin\":").append(ov.dailyEntertainmentQuotaMin.coerceIn(1, 1440))
            }
            if (ov.sleepOverride != null) {
                comma()
                val sl = ov.sleepOverride
                append("\"sleep\":{")
                append("\"enabled\":").append(sl.enabled).append(',')
                append("\"start\":").append(sl.startMinuteOfDay.coerceIn(0, 1439)).append(',')
                append("\"end\":").append(sl.endMinuteOfDay.coerceIn(0, 1439)).append(',')
                append("\"applyUnlimited\":").append(sl.applyToUnlimitedApps)
                append('}')
            }
            if (ov.categoryDailyQuotaMinOverrides.isNotEmpty()) {
                comma()
                append("\"catMin\":{")
                var firstCat = true
                for ((catId, minVal) in ov.categoryDailyQuotaMinOverrides) {
                    val cleanCat = catId.trim()
                    if (cleanCat.isEmpty()) continue
                    if (!firstCat) append(',')
                    firstCat = false
                    val clamped = if (minVal < 0) CHILD_CATEGORY_BLOCKED else minVal.coerceIn(0, 1440)
                    append(MiniJson.quote(cleanCat)).append(':').append(clamped)
                }
                append('}')
            }
            if (ov.blockedPackages.isNotEmpty()) {
                comma()
                val cleanPkgs = ov.blockedPackages.map { it.trim() }.filter { it.isNotEmpty() }.take(200)
                append("\"blockedPkgs\":").append(MiniJson.encodeStringArray(cleanPkgs))
            }
            append('}')
        }
        append('}')
    }

    fun decodeOverridesMap(rawJson: String?): Map<String, ChildPolicyOverride> {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val root = MiniJson.parseObject(text) ?: return emptyMap()
        val out = LinkedHashMap<String, ChildPolicyOverride>()
        for ((rawId, rawVal) in root) {
            val cid = rawId.trim()
            if (cid.isEmpty()) continue
            @Suppress("UNCHECKED_CAST")
            val obj = rawVal as? Map<String, Any?> ?: continue
            val entMin = MiniJson.optInt(obj, "entMin", -1).takeIf { it > 0 }?.coerceIn(1, 1440)
            @Suppress("UNCHECKED_CAST")
            val sleepObj = obj["sleep"] as? Map<String, Any?>
            val sleepOv = if (sleepObj != null) {
                val enabled = (sleepObj["enabled"] as? Boolean) ?: true
                val start = MiniJson.optInt(sleepObj, "start", 21 * 60).coerceIn(0, 1439)
                val end = MiniJson.optInt(sleepObj, "end", 7 * 60).coerceIn(0, 1439)
                val applyUnl = (sleepObj["applyUnlimited"] as? Boolean) ?: true
                SleepScheduleConfig(
                    enabled = enabled,
                    startMinuteOfDay = start,
                    endMinuteOfDay = end,
                    applyToUnlimitedApps = applyUnl
                )
            } else {
                null
            }
            val catMap = LinkedHashMap<String, Int>()
            @Suppress("UNCHECKED_CAST")
            val rawCatMap = obj["catMin"] as? Map<String, Any?>
            if (rawCatMap != null) {
                for ((k, v) in rawCatMap) {
                    val ck = k.trim()
                    if (ck.isEmpty()) continue
                    val iv = when (v) {
                        is Number -> v.toInt()
                        is String -> v.trim().toIntOrNull()
                        else -> null
                    } ?: continue
                    catMap[ck] = if (iv < 0) CHILD_CATEGORY_BLOCKED else iv.coerceIn(0, 1440)
                }
            }
            val blockedSet = LinkedHashSet<String>()
            val rawBlocked = obj["blockedPkgs"] as? List<*>
            if (rawBlocked != null) {
                for (item in rawBlocked) {
                    val pkg = (item as? String)?.trim().orEmpty()
                    if (pkg.isNotEmpty() && blockedSet.size < 200) {
                        blockedSet.add(pkg)
                    }
                }
            }
            val parsed = ChildPolicyOverride(
                childId = cid,
                dailyEntertainmentQuotaMin = entMin,
                sleepOverride = sleepOv,
                categoryDailyQuotaMinOverrides = catMap,
                blockedPackages = blockedSet
            )
            if (parsed.hasAnyOverride()) {
                out[cid] = parsed
            }
        }
        return out
    }

    fun isPackageBlockedForChild(override: ChildPolicyOverride?, packageName: String): Boolean {
        if (override == null) return false
        val clean = packageName.trim()
        return clean.isNotEmpty() && clean in override.blockedPackages
    }

    fun resolveEffectiveSleepForChild(
        globalSleep: SleepScheduleConfig,
        override: ChildPolicyOverride?
    ): SleepScheduleConfig {
        return override?.sleepOverride ?: globalSleep
    }

    fun resolveEffectiveScheduleForChild(
        baseSchedule: ScheduleRule,
        categoryId: String,
        packageName: String,
        override: ChildPolicyOverride?,
        hasGlobalTodayRewardOverride: Boolean = false
    ): ScheduleRule {
        if (override == null) return baseSchedule
        if (isPackageBlockedForChild(override, packageName)) {
            return ScheduleRule.blocked()
        }
        val catOv = override.categoryDailyQuotaMinOverrides[categoryId] ?: return baseSchedule
        if (catOv == CHILD_CATEGORY_BLOCKED) {
            return baseSchedule.copy(blocked = true, dailyQuotaSec = 0)
        }
        if (hasGlobalTodayRewardOverride &&
            categoryId != CategoryConfig.ID_STUDY &&
            categoryId != CategoryConfig.ID_AUDIO
        ) {
            return baseSchedule
        }
        return baseSchedule.copy(dailyQuotaSec = catOv.coerceAtLeast(0) * 60)
    }

    fun buildChildEntertainmentPool(
        childId: String,
        childName: String,
        override: ChildPolicyOverride?,
        allCategoryIds: Iterable<String>
    ): QuotaPoolConfig? {
        val capMin = override?.dailyEntertainmentQuotaMin ?: return null
        if (capMin <= 0) return null
        val targetCats = allCategoryIds
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != CategoryConfig.ID_STUDY && it != CategoryConfig.ID_AUDIO }
            .distinct()
        if (targetCats.isEmpty()) return null
        val label = childName.trim().ifBlank { "当前小朋友" }
        return QuotaPoolConfig(
            id = "__child_ent_pool__${childId.trim()}",
            name = "${label}每日娱乐总上限",
            categoryIds = targetCats,
            dailyLimitSec = capMin.coerceIn(1, 1440) * 60,
            enabled = true
        )
    }

    fun childStateStorageKey(childId: String): String {
        val clean = childId.trim()
        require(clean.isNotEmpty()) { "childId must not be blank" }
        return "$CHILD_STATE_KEY_PREFIX$clean"
    }

    fun resolveEffectiveActiveChildId(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?
    ): String? {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) return null
        val clean = rawActiveChildId?.trim().orEmpty()
        return if (clean.isNotEmpty() && clean in enrolledChildIds) clean else null
    }

    fun isChildFaceCheckInRequired(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?
    ): Boolean {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) return false
        return resolveEffectiveActiveChildId(multiChildEnabled, enrolledChildIds, rawActiveChildId) == null
    }

    /**
     * 返回当前生效的运行时状态持久化键：
     * - 单人模式（或尚未录入任何孩子人脸）：返回 LEGACY_SINGLE_STATE_KEY；
     * - 多人模式已识别孩子且未处于待复核续期状态：返回 `app_states_json__child_<id>`；
     * - 多人模式未识别孩子或已到点等待眨眼复核：返回 null（只读空表或冻结落盘，防无主扣减与串写）。
     */
    fun resolveStateStorageKey(
        multiChildEnabled: Boolean,
        enrolledChildIds: Set<String>,
        rawActiveChildId: String?,
        renewalRequired: Boolean = false
    ): String? {
        if (!multiChildEnabled || enrolledChildIds.isEmpty()) {
            return LEGACY_SINGLE_STATE_KEY
        }
        if (renewalRequired) return null
        val activeId = resolveEffectiveActiveChildId(true, enrolledChildIds, rawActiveChildId)
            ?: return null
        return childStateStorageKey(activeId)
    }

    class ChildSessionLeaseTracker(
        private val screenOffExpireMs: Long = SCREEN_OFF_EXPIRE_MS
    ) {
        private var activeChildId: String? = null
        private var screenOffSinceElapsedMs: Long? = null
        private var lastVerifiedElapsedMs: Long = 0L
        private var renewalRequired: Boolean = false
        private var warnedBeforeRenewal: Boolean = false

        @Synchronized
        fun currentRawActiveChildId(): String? = activeChildId

        @Synchronized
        fun isRenewalRequired(): Boolean = activeChildId != null && renewalRequired

        @Synchronized
        fun remainingRenewalSec(nowElapsedMs: Long, continuousRenewalMs: Long): Int? {
            if (activeChildId == null || continuousRenewalMs <= 0L) return null
            if (renewalRequired) return 0
            val usedMs = (nowElapsedMs - lastVerifiedElapsedMs).coerceAtLeast(0L)
            val remainMs = (continuousRenewalMs - usedMs).coerceAtLeast(0L)
            return ((remainMs + 999L) / 1000L).toInt()
        }

        @Synchronized
        fun setActiveChild(childId: String?, nowElapsedMs: Long = 0L): Boolean {
            val normalized = childId?.trim()?.takeIf { it.isNotEmpty() }
            val wasRenewal = renewalRequired
            val changed = activeChildId != normalized || (normalized != null && wasRenewal)
            activeChildId = normalized
            if (normalized != null) {
                screenOffSinceElapsedMs = null
                lastVerifiedElapsedMs = nowElapsedMs
                renewalRequired = false
                warnedBeforeRenewal = false
            } else {
                screenOffSinceElapsedMs = null
                lastVerifiedElapsedMs = 0L
                renewalRequired = false
                warnedBeforeRenewal = false
            }
            return changed
        }

        @Synchronized
        fun onScreenOff(nowElapsedMs: Long) {
            if (activeChildId != null && screenOffSinceElapsedMs == null) {
                screenOffSinceElapsedMs = nowElapsedMs
            }
        }

        @Synchronized
        fun onScreenOn(nowElapsedMs: Long, continuousRenewalMs: Long = 0L): Boolean {
            val offSince = screenOffSinceElapsedMs
            screenOffSinceElapsedMs = null
            if (offSince != null && activeChildId != null && (nowElapsedMs - offSince) >= screenOffExpireMs) {
                activeChildId = null
                lastVerifiedElapsedMs = 0L
                renewalRequired = false
                warnedBeforeRenewal = false
                return true
            }
            if (activeChildId != null &&
                continuousRenewalMs > 0L &&
                !renewalRequired &&
                (nowElapsedMs - lastVerifiedElapsedMs) >= continuousRenewalMs
            ) {
                renewalRequired = true
                return true
            }
            return false
        }

        @Synchronized
        fun onRenewalSettingChanged(nowElapsedMs: Long, continuousRenewalMs: Long): Boolean {
            if (activeChildId == null) return false
            if (continuousRenewalMs <= 0L) {
                val hadRenewal = renewalRequired
                renewalRequired = false
                warnedBeforeRenewal = false
                return hadRenewal
            }
            if (!renewalRequired && (nowElapsedMs - lastVerifiedElapsedMs) >= continuousRenewalMs) {
                renewalRequired = true
                return true
            }
            return false
        }

        @Synchronized
        fun consumePreRenewalWarningSec(
            nowElapsedMs: Long,
            isInteractive: Boolean,
            continuousRenewalMs: Long,
            warningLeadMs: Long = CONTINUOUS_RENEWAL_WARNING_LEAD_MS
        ): Int? {
            if (!isInteractive ||
                activeChildId == null ||
                renewalRequired ||
                warnedBeforeRenewal ||
                continuousRenewalMs < 5 * 60_000L
            ) {
                return null
            }
            val remainMs = continuousRenewalMs - (nowElapsedMs - lastVerifiedElapsedMs).coerceAtLeast(0L)
            if (remainMs in 1..warningLeadMs) {
                warnedBeforeRenewal = true
                return ((remainMs + 999L) / 1000L).toInt()
            }
            return null
        }

        @Synchronized
        fun checkTick(
            nowElapsedMs: Long,
            isInteractive: Boolean,
            multiChildEffective: Boolean,
            enrolledChildIds: Set<String>,
            continuousRenewalMs: Long = 0L
        ): Boolean {
            if (!multiChildEffective) {
                val hadAny = activeChildId != null || screenOffSinceElapsedMs != null || renewalRequired
                activeChildId = null
                screenOffSinceElapsedMs = null
                lastVerifiedElapsedMs = 0L
                renewalRequired = false
                warnedBeforeRenewal = false
                return hadAny
            }
            val cur = activeChildId
            if (cur != null && cur !in enrolledChildIds) {
                activeChildId = null
                screenOffSinceElapsedMs = null
                lastVerifiedElapsedMs = 0L
                renewalRequired = false
                warnedBeforeRenewal = false
                return true
            }
            if (!isInteractive) {
                if (cur != null) {
                    val offSince = screenOffSinceElapsedMs
                    if (offSince == null) {
                        screenOffSinceElapsedMs = nowElapsedMs
                    } else if ((nowElapsedMs - offSince) >= screenOffExpireMs) {
                        activeChildId = null
                        screenOffSinceElapsedMs = null
                        lastVerifiedElapsedMs = 0L
                        renewalRequired = false
                        warnedBeforeRenewal = false
                        return true
                    }
                    if (continuousRenewalMs > 0L &&
                        !renewalRequired &&
                        (nowElapsedMs - lastVerifiedElapsedMs) >= continuousRenewalMs
                    ) {
                        renewalRequired = true
                        return true
                    }
                }
                return false
            } else {
                var changed = onScreenOn(nowElapsedMs, continuousRenewalMs)
                if (activeChildId != null &&
                    continuousRenewalMs > 0L &&
                    !renewalRequired &&
                    (nowElapsedMs - lastVerifiedElapsedMs) >= continuousRenewalMs
                ) {
                    renewalRequired = true
                    changed = true
                }
                return changed
            }
        }
    }
}
