package com.tjz.padguard.policy

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

enum class CategoryPalette(
    val key: String,
    val displayName: String,
    val bgHex: String,
    val textHex: String
) {
    GREEN("green", "翠绿", "#DCFCE7", "#166534"),
    AMBER("amber", "琥珀", "#FEF3C7", "#B45309"),
    BLUE("blue", "晴蓝", "#DBEAFE", "#1D4ED8"),
    PURPLE("purple", "紫罗兰", "#F3E8FF", "#6B21A8"),
    TEAL("teal", "青碧", "#CCFBF1", "#0F766E"),
    ROSE("rose", "珊瑚红", "#FFE4E6", "#BE123C");

    companion object {
        fun fromKey(raw: String?): CategoryPalette =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: BLUE
    }
}

/**
 * 可自动保存并一键套用的单次/休息时间档位预设
 */
data class TimePreset(
    val id: String,
    val name: String,
    val singleSessionLimitSec: Int,
    val cooldownSec: Int,
    val mergeWindowSec: Int = 300
) {
    val isUnlimited: Boolean
        get() = singleSessionLimitSec <= 0

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("singleSessionLimitSec", singleSessionLimitSec)
        put("cooldownSec", cooldownSec)
        put("mergeWindowSec", mergeWindowSec)
    }

    companion object {
        const val ID_UNLIMITED = "preset_unlimited"
        const val ID_10_20 = "preset_10_20"
        const val ID_15_25 = "preset_15_25"
        const val ID_20_30 = "preset_20_30"

        fun defaults(): List<TimePreset> = listOf(
            TimePreset(ID_UNLIMITED, "不限时（网课零遮拦）", 0, 0, 300),
            TimePreset(ID_10_20, "10分 / 休20分", 10 * 60, 20 * 60, 300),
            TimePreset(ID_15_25, "15分 / 休25分", 15 * 60, 25 * 60, 300),
            TimePreset(ID_20_30, "20分 / 休30分", 20 * 60, 30 * 60, 300)
        )

        fun fromJson(obj: JSONObject): TimePreset = TimePreset(
            id = obj.getString("id"),
            name = obj.optString("name", "自定义档位"),
            singleSessionLimitSec = obj.optInt("singleSessionLimitSec", 900).coerceAtLeast(0),
            cooldownSec = obj.optInt("cooldownSec", 1500).coerceAtLeast(0),
            mergeWindowSec = obj.optInt("mergeWindowSec", 300).coerceAtLeast(60)
        )
    }
}

/**
 * 特殊情景档位（例如：节假日居家、出行旅游等，支持自由增删）
 */
data class SpecialScenario(
    val id: String,
    val name: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
    }

    companion object {
        const val ACTIVE_AUTO = "AUTO"
        const val KEY_WEEKDAY = "WEEKDAY"
        const val KEY_WEEKEND = "WEEKEND"
        const val ID_HOLIDAY = "SPECIAL_HOLIDAY"
        const val ID_TRAVEL = "SPECIAL_TRAVEL"

        fun defaults(): List<SpecialScenario> = listOf(
            SpecialScenario(ID_HOLIDAY, "节假日居家"),
            SpecialScenario(ID_TRAVEL, "出行旅游")
        )

        fun fromJson(obj: JSONObject): SpecialScenario = SpecialScenario(
            id = obj.getString("id"),
            name = obj.optString("name", "特殊情景")
        )

        fun resolveScheduleKey(activeScenarioId: String, date: LocalDate): String {
            return if (activeScenarioId == ACTIVE_AUTO || activeScenarioId.isBlank()) {
                val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
                if (isWeekend) KEY_WEEKEND else KEY_WEEKDAY
            } else {
                activeScenarioId
            }
        }
    }
}

data class TimeWindow(
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int
) {
    fun contains(minuteOfDay: Int): Boolean {
        return if (startMinuteOfDay <= endMinuteOfDay) {
            minuteOfDay in startMinuteOfDay until endMinuteOfDay
        } else {
            minuteOfDay >= startMinuteOfDay || minuteOfDay < endMinuteOfDay
        }
    }

    fun formatDisplay(): String {
        return "%02d:%02d-%02d:%02d".format(
            startMinuteOfDay / 60,
            startMinuteOfDay % 60,
            endMinuteOfDay / 60,
            endMinuteOfDay % 60
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("start", startMinuteOfDay)
        put("end", endMinuteOfDay)
    }

    companion object {
        fun fromJson(obj: JSONObject): TimeWindow = TimeWindow(
            startMinuteOfDay = obj.optInt("start", 0).coerceIn(0, 1439),
            endMinuteOfDay = obj.optInt("end", 1440).coerceIn(1, 1440)
        )

        fun parseList(raw: String): List<TimeWindow> {
            if (raw.isBlank()) return emptyList()
            return raw.split(",", "，", ";", "；")
                .mapNotNull { token ->
                    val parts = token.trim().split("-", "~", "—")
                    if (parts.size != 2) return@mapNotNull null
                    val start = parseHm(parts[0].trim()) ?: return@mapNotNull null
                    val end = parseHm(parts[1].trim()) ?: return@mapNotNull null
                    if (start == end) null else TimeWindow(start, end)
                }
        }

        fun parseSingle(raw: String): TimeWindow? = parseList(raw).firstOrNull()

        private fun parseHm(hm: String): Int? {
            val p = hm.split(":", "：")
            if (p.size != 2) return null
            val h = p[0].toIntOrNull() ?: return null
            val m = p[1].toIntOrNull() ?: return null
            if (h !in 0..24 || m !in 0..59) return null
            val total = h * 60 + m
            return if (total in 0..1440) total else null
        }
    }
}

/**
 * 某个分类在某个情景（工作日/周末/节假日居家/出行旅游等）下的具体时长规则
 */
data class ScheduleRule(
    val singleSessionLimitSec: Int = 15 * 60,
    val cooldownSec: Int = 25 * 60,
    val mergeWindowSec: Int = 5 * 60,
    val dailyQuotaSec: Int = 30 * 60, // 0 表示当日总时长不限
    val allowedWindows: List<TimeWindow> = emptyList(),
    val blocked: Boolean = false // true 表示该时段完全禁止使用（如游戏周一至周五不许玩）
) {
    val isCompletelyUnlimited: Boolean
        get() = !blocked && singleSessionLimitSec <= 0 && dailyQuotaSec <= 0 && allowedWindows.isEmpty()

    fun describeShort(): String {
        if (blocked) return "禁止使用"
        if (isCompletelyUnlimited) return "不限时"
        val single = if (singleSessionLimitSec > 0) "${singleSessionLimitSec / 60}分/休${cooldownSec / 60}分" else "单次不限"
        val daily = if (dailyQuotaSec > 0) " · 日限${dailyQuotaSec / 60}分" else ""
        return "$single$daily"
    }

    fun formatWindowsInput(): String =
        allowedWindows.joinToString(", ") { it.formatDisplay() }

    fun toJson(): JSONObject = JSONObject().apply {
        put("singleSessionLimitSec", singleSessionLimitSec)
        put("cooldownSec", cooldownSec)
        put("mergeWindowSec", mergeWindowSec)
        put("dailyQuotaSec", dailyQuotaSec)
        put("blocked", blocked)
        val arr = JSONArray()
        allowedWindows.forEach { arr.put(it.toJson()) }
        put("allowedWindows", arr)
    }

    companion object {
        fun unlimited() = ScheduleRule(
            singleSessionLimitSec = 0,
            cooldownSec = 0,
            mergeWindowSec = 300,
            dailyQuotaSec = 0,
            allowedWindows = emptyList(),
            blocked = false
        )

        fun blocked() = ScheduleRule(
            singleSessionLimitSec = 0,
            cooldownSec = 0,
            mergeWindowSec = 300,
            dailyQuotaSec = 0,
            allowedWindows = emptyList(),
            blocked = true
        )

        fun fromJson(obj: JSONObject): ScheduleRule {
            val winArr = obj.optJSONArray("allowedWindows") ?: JSONArray()
            val windows = buildList {
                for (i in 0 until winArr.length()) {
                    winArr.optJSONObject(i)?.let { add(TimeWindow.fromJson(it)) }
                }
            }
            return ScheduleRule(
                singleSessionLimitSec = obj.optInt("singleSessionLimitSec", 15 * 60).coerceAtLeast(0),
                cooldownSec = obj.optInt("cooldownSec", 25 * 60).coerceAtLeast(0),
                mergeWindowSec = obj.optInt("mergeWindowSec", 300).coerceAtLeast(30),
                dailyQuotaSec = obj.optInt("dailyQuotaSec", 30 * 60).coerceAtLeast(0),
                allowedWindows = windows,
                blocked = obj.optBoolean("blocked", false)
            )
        }
    }
}

/**
 * 全平板睡眠时间配置（默认 23:00-09:00，支持临时跳过本次睡眠时段）
 */
data class SleepScheduleConfig(
    val enabled: Boolean = false,
    val startMinuteOfDay: Int = 23 * 60,
    val endMinuteOfDay: Int = 9 * 60,
    val applyToUnlimitedApps: Boolean = true
) {
    fun window(): TimeWindow = TimeWindow(startMinuteOfDay, endMinuteOfDay)

    fun formatDisplay(): String = window().formatDisplay()

    fun isInSleepWindow(minuteOfDay: Int): Boolean {
        if (!enabled) return false
        return window().contains(minuteOfDay)
    }

    /**
     * 计算当前所处睡眠时段的起点时间戳（秒）；若当前不在睡眠时段则返回 null。
     * 用于「入睡清旧留新」：区分本次入睡前遗留的旧临时加时与本次入睡后家长专门新批的紧急放行。
     */
    fun resolveCurrentSleepStartEpochSec(
        nowEpochSec: Long,
        minuteOfDay: Int,
        todayStartEpochSec: Long? = null
    ): Long? {
        if (!isInSleepWindow(minuteOfDay)) return null
        val safeMin = minuteOfDay.coerceIn(0, 1439)
        val startedToday = startMinuteOfDay <= endMinuteOfDay || safeMin >= startMinuteOfDay
        if (todayStartEpochSec != null && todayStartEpochSec > 0L) {
            val expectedNowApprox = todayStartEpochSec + safeMin * 60L
            if (kotlin.math.abs(nowEpochSec - expectedNowApprox) <= 7_200L) {
                return if (startedToday) {
                    todayStartEpochSec + startMinuteOfDay * 60L
                } else {
                    todayStartEpochSec - 86_400L + startMinuteOfDay * 60L
                }
            }
        }
        val elapsedMin = if (startedToday) {
            (safeMin - startMinuteOfDay).coerceAtLeast(0)
        } else {
            (1440 - startMinuteOfDay) + safeMin
        }
        val secInMinute = ((nowEpochSec % 60L) + 60L) % 60L
        return nowEpochSec - elapsedMin * 60L - secInMinute
    }

    /**
     * 计算当前所处睡眠时段的结束时间戳（秒）；若当前不在睡眠时段则返回下一次睡眠结束时间，
     * 用于“临时关闭本次睡眠限制”在天亮后自动恢复。
     */
    fun computeCurrentWindowEndEpochSec(
        today: LocalDate,
        nowTime: LocalTime,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long {
        val nowMin = nowTime.hour * 60 + nowTime.minute
        val endTime = LocalTime.of((endMinuteOfDay / 60).coerceIn(0, 23), (endMinuteOfDay % 60).coerceIn(0, 59))
        val endDate = if (startMinuteOfDay > endMinuteOfDay) {
            // 跨午夜时段（如 23:00-09:00）：若当前 >= 23:00 则明天 09:00 结束；若当前 < 09:00 则今天 09:00 结束
            if (nowMin >= startMinuteOfDay) today.plusDays(1) else today
        } else {
            if (nowMin < endMinuteOfDay) today else today.plusDays(1)
        }
        return LocalDateTime.of(endDate, endTime).atZone(zoneId).toEpochSecond()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("startMinuteOfDay", startMinuteOfDay)
        put("endMinuteOfDay", endMinuteOfDay)
        put("applyToUnlimitedApps", applyToUnlimitedApps)
    }

    companion object {
        fun fromJson(obj: JSONObject): SleepScheduleConfig = SleepScheduleConfig(
            enabled = obj.optBoolean("enabled", false),
            startMinuteOfDay = obj.optInt("startMinuteOfDay", 23 * 60).coerceIn(0, 1439),
            endMinuteOfDay = obj.optInt("endMinuteOfDay", 9 * 60).coerceIn(0, 1439),
            applyToUnlimitedApps = obj.optBoolean("applyToUnlimitedApps", true)
        )
    }
}

/**
 * 单应用专注锁定配置：开启后仅允许使用这 1 个应用，其它所有应用一律锁定不可打开
 */
data class SingleAppFocusConfig(
    val active: Boolean = false,
    val packageName: String = "",
    val appLabel: String = "",
    val unlimitedDuringFocus: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("active", active)
        put("packageName", packageName)
        put("appLabel", appLabel)
        put("unlimitedDuringFocus", unlimitedDuringFocus)
    }

    companion object {
        fun fromJson(obj: JSONObject): SingleAppFocusConfig = SingleAppFocusConfig(
            active = obj.optBoolean("active", false),
            packageName = obj.optString("packageName", ""),
            appLabel = obj.optString("appLabel", ""),
            unlimitedDuringFocus = obj.optBoolean("unlimitedDuringFocus", true)
        )
    }
}

/**
 * 可选的「跨分类总时长上限池」：
 * 例如将「视频（自身日限 30 分）」与「游戏（自身日限 20 分）」纳入「娱乐总池（合计上限 40 分）」，
 * 既可各自独立控时，也可按需共享一层总时长上限，由家长自由决定。
 */
data class QuotaPoolConfig(
    val id: String,
    val name: String,
    val categoryIds: List<String>,
    val dailyLimitSec: Int,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        val arr = JSONArray()
        categoryIds.distinct().forEach { arr.put(it) }
        put("categoryIds", arr)
        put("dailyLimitSec", dailyLimitSec)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(obj: JSONObject): QuotaPoolConfig {
            val arr = obj.optJSONArray("categoryIds") ?: JSONArray()
            val ids = buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotBlank()) add(v)
                }
            }.distinct()
            return QuotaPoolConfig(
                id = obj.getString("id"),
                name = obj.optString("name", "共享总时长池"),
                categoryIds = ids,
                dailyLimitSec = obj.optInt("dailyLimitSec", 40 * 60).coerceAtLeast(60),
                enabled = obj.optBoolean("enabled", true)
            )
        }
    }
}

/**
 * 家长可自由增删改名、选色、配置多情景规则与共享计时的动态应用分类
 */
data class CategoryConfig(
    val id: String,
    val name: String,
    val colorKey: String = CategoryPalette.BLUE.key,
    val sortOrder: Int = 0,
    val sharedTimingEnabled: Boolean = false,
    val hiddenFromLauncher: Boolean = false,
    val unifiedRuleEnabled: Boolean = false,
    val scenarioRules: Map<String, ScheduleRule> = emptyMap()
) {
    val palette: CategoryPalette
        get() = CategoryPalette.fromKey(colorKey)

    fun ruleForScenario(scenarioKey: String): ScheduleRule {
        if (unifiedRuleEnabled) {
            scenarioRules[KEY_DEFAULT]?.let { return it }
            scenarioRules[SpecialScenario.KEY_WEEKDAY]?.let { return it }
        }
        scenarioRules[scenarioKey]?.let { return it }
        scenarioRules[KEY_DEFAULT]?.let { return it }
        scenarioRules[SpecialScenario.KEY_WEEKEND]?.let {
            if (scenarioKey.startsWith("SPECIAL")) return it
        }
        scenarioRules[SpecialScenario.KEY_WEEKDAY]?.let { return it }
        return defaultRuleFor(id, scenarioKey)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("colorKey", colorKey)
        put("sortOrder", sortOrder)
        put("sharedTimingEnabled", sharedTimingEnabled)
        put("hiddenFromLauncher", hiddenFromLauncher)
        put("unifiedRuleEnabled", unifiedRuleEnabled)
        val rulesObj = JSONObject()
        scenarioRules.forEach { (k, r) -> rulesObj.put(k, r.toJson()) }
        put("scenarioRules", rulesObj)
    }

    companion object {
        const val KEY_DEFAULT = "DEFAULT"
        const val ID_STUDY = "STUDY"
        const val ID_AUDIO = "AUDIO"
        const val ID_REWARD = "REWARD"
        const val ID_GAMES = "GAMES"
        const val ID_TOOLS = "TOOLS"

        fun defaultRuleFor(catId: String, scenarioKey: String): ScheduleRule {
            return when (catId) {
                ID_STUDY -> ScheduleRule.unlimited()
                ID_AUDIO -> when (scenarioKey) {
                    SpecialScenario.KEY_WEEKDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.KEY_WEEKEND -> ScheduleRule(20 * 60, 20 * 60, 300, 90 * 60)
                    SpecialScenario.ID_HOLIDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 120 * 60)
                    SpecialScenario.ID_TRAVEL -> ScheduleRule(20 * 60, 20 * 60, 300, 0)
                    else -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                }
                ID_GAMES -> when (scenarioKey) {
                    SpecialScenario.KEY_WEEKDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 40 * 60)
                    SpecialScenario.KEY_WEEKEND -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.ID_HOLIDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 120 * 60)
                    SpecialScenario.ID_TRAVEL -> ScheduleRule(20 * 60, 20 * 60, 300, 0)
                    else -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                }
                ID_TOOLS -> when (scenarioKey) {
                    SpecialScenario.KEY_WEEKDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.KEY_WEEKEND -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.ID_HOLIDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.ID_TRAVEL -> ScheduleRule(20 * 60, 20 * 60, 300, 0)
                    else -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                }
                else -> when (scenarioKey) {
                    SpecialScenario.KEY_WEEKDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 40 * 60)
                    SpecialScenario.KEY_WEEKEND -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                    SpecialScenario.ID_HOLIDAY -> ScheduleRule(20 * 60, 20 * 60, 300, 120 * 60)
                    SpecialScenario.ID_TRAVEL -> ScheduleRule(20 * 60, 20 * 60, 300, 0)
                    else -> ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
                }
            }
        }

        fun defaultScenarioRulesFor(catId: String): Map<String, ScheduleRule> = linkedMapOf(
            SpecialScenario.KEY_WEEKDAY to defaultRuleFor(catId, SpecialScenario.KEY_WEEKDAY),
            SpecialScenario.KEY_WEEKEND to defaultRuleFor(catId, SpecialScenario.KEY_WEEKEND),
            SpecialScenario.ID_HOLIDAY to defaultRuleFor(catId, SpecialScenario.ID_HOLIDAY),
            SpecialScenario.ID_TRAVEL to defaultRuleFor(catId, SpecialScenario.ID_TRAVEL)
        )

        fun defaultAudioCategory(sortOrder: Int = 1): CategoryConfig = CategoryConfig(
            id = ID_AUDIO,
            name = "音频",
            colorKey = CategoryPalette.TEAL.key,
            sortOrder = sortOrder,
            sharedTimingEnabled = false,
            scenarioRules = defaultScenarioRulesFor(ID_AUDIO)
        )

        fun defaultToolsCategory(sortOrder: Int = 4): CategoryConfig = CategoryConfig(
            id = ID_TOOLS,
            name = "工具",
            colorKey = CategoryPalette.BLUE.key,
            sortOrder = sortOrder,
            sharedTimingEnabled = false,
            scenarioRules = defaultScenarioRulesFor(ID_TOOLS)
        )

        fun defaults(): List<CategoryConfig> = listOf(
            CategoryConfig(
                id = ID_STUDY,
                name = "学习",
                colorKey = CategoryPalette.GREEN.key,
                sortOrder = 0,
                sharedTimingEnabled = false,
                scenarioRules = defaultScenarioRulesFor(ID_STUDY)
            ),
            defaultAudioCategory(sortOrder = 1),
            CategoryConfig(
                id = ID_REWARD,
                name = "视频",
                colorKey = CategoryPalette.AMBER.key,
                sortOrder = 2,
                sharedTimingEnabled = true,
                scenarioRules = defaultScenarioRulesFor(ID_REWARD)
            ),
            CategoryConfig(
                id = ID_GAMES,
                name = "游戏",
                colorKey = CategoryPalette.PURPLE.key,
                sortOrder = 3,
                sharedTimingEnabled = true,
                scenarioRules = defaultScenarioRulesFor(ID_GAMES)
            ),
            defaultToolsCategory(sortOrder = 4)
        )

        fun fromJson(obj: JSONObject): CategoryConfig {
            val id = obj.getString("id")
            val parsedRules = linkedMapOf<String, ScheduleRule>()
            val rulesObj = obj.optJSONObject("scenarioRules")
            if (rulesObj != null) {
                val keys = rulesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    rulesObj.optJSONObject(k)?.let { parsedRules[k] = ScheduleRule.fromJson(it) }
                }
            }
            val finalRules = if (parsedRules.isEmpty()) defaultScenarioRulesFor(id) else parsedRules
            val defaultShared = id != ID_STUDY
            return CategoryConfig(
                id = id,
                name = obj.optString("name", "未命名分类"),
                colorKey = obj.optString("colorKey", CategoryPalette.BLUE.key),
                sortOrder = obj.optInt("sortOrder", 0),
                sharedTimingEnabled = if (obj.has("sharedTimingEnabled")) {
                    obj.optBoolean("sharedTimingEnabled", defaultShared)
                } else {
                    defaultShared
                },
                hiddenFromLauncher = obj.optBoolean("hiddenFromLauncher", false),
                unifiedRuleEnabled = obj.optBoolean("unifiedRuleEnabled", false),
                scenarioRules = finalRules
            )
        }
    }
}

enum class AppPolicyInheritance {
    /** 完全跟随所属分类当前情景规则（最省心） */
    FOLLOW_CATEGORY,
    /** 跟随分类总时长与联动休息，仅单独覆盖本应用的单次/休息档位（适合个别游戏如最低20分钟） */
    OVERRIDE_SESSION_ONLY,
    /** 完全独立自定义本应用规则 */
    CUSTOM_STANDALONE;

    companion object {
        fun fromName(raw: String?): AppPolicyInheritance =
            entries.firstOrNull { it.name == raw } ?: FOLLOW_CATEGORY
    }
}

data class AppRule(
    val packageName: String,
    val appLabel: String,
    val allowedInLauncher: Boolean = false,
    val hiddenFromLauncher: Boolean = false,
    val allowBackgroundAudio: Boolean = false,
    val categoryId: String = CategoryConfig.ID_REWARD,
    val sortOrder: Int = 0,
    val policyMode: AppPolicyInheritance = AppPolicyInheritance.FOLLOW_CATEGORY,
    val singleSessionLimitSec: Int = 15 * 60,
    val cooldownSec: Int = 25 * 60,
    val mergeWindowSec: Int = 300,
    val weekdayDailyQuotaSec: Int = 30 * 60,
    val weekendDailyQuotaSec: Int = 60 * 60,
    val allowedWindows: List<TimeWindow> = emptyList(),
    val weekdayBlocked: Boolean = false,
    val weekendBlocked: Boolean = false,
    val requireParentApproval: Boolean = false,
    val companionParentPackages: List<String> = emptyList()
) {
    val isCompanionDependency: Boolean
        get() = !allowedInLauncher && companionParentPackages.isNotEmpty()

    val isApprovalOnlyMode: Boolean
        get() = requireParentApproval ||
            (policyMode == AppPolicyInheritance.CUSTOM_STANDALONE && weekdayBlocked && weekendBlocked)

    fun isBlockedFor(date: LocalDate): Boolean {
        if (requireParentApproval) return true
        val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        return if (isWeekend) weekendBlocked else weekdayBlocked
    }

    fun dailyQuotaFor(date: LocalDate): Int {
        val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        return if (isWeekend) weekendDailyQuotaSec else weekdayDailyQuotaSec
    }

    fun formatWindowsInput(): String =
        allowedWindows.joinToString(", ") { it.formatDisplay() }

    /**
     * 解析当前生效的最终规则（融合分类当前情景、今日远程娱乐总限覆盖、以及单应用特例覆盖）
     */
    fun resolveEffectiveRule(
        category: CategoryConfig?,
        activeScenarioId: String,
        today: LocalDate,
        todayRewardQuotaOverrideSec: Int? = null
    ): ScheduleRule {
        if (requireParentApproval) {
            return ScheduleRule.blocked()
        }
        val scheduleKey = SpecialScenario.resolveScheduleKey(activeScenarioId, today)
        val catRule = category?.ruleForScenario(scheduleKey)
            ?: CategoryConfig.defaultRuleFor(categoryId, scheduleKey)

        val base = when (policyMode) {
            AppPolicyInheritance.FOLLOW_CATEGORY -> catRule
            AppPolicyInheritance.OVERRIDE_SESSION_ONLY -> catRule.copy(
                singleSessionLimitSec = singleSessionLimitSec,
                cooldownSec = cooldownSec,
                mergeWindowSec = mergeWindowSec
            )
            AppPolicyInheritance.CUSTOM_STANDALONE -> ScheduleRule(
                singleSessionLimitSec = singleSessionLimitSec,
                cooldownSec = cooldownSec,
                mergeWindowSec = mergeWindowSec,
                dailyQuotaSec = dailyQuotaFor(today),
                allowedWindows = allowedWindows,
                blocked = isBlockedFor(today)
            )
        }

        // 若家长通过远程 6 位口令临时修改了今日“娱乐类”总时长（非学习与音乐听书分类），直接应用到当日总限
        if (todayRewardQuotaOverrideSec != null &&
            categoryId != CategoryConfig.ID_STUDY &&
            categoryId != CategoryConfig.ID_AUDIO &&
            policyMode != AppPolicyInheritance.CUSTOM_STANDALONE
        ) {
            return base.copy(dailyQuotaSec = todayRewardQuotaOverrideSec.coerceAtLeast(0))
        }
        return base
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("appLabel", appLabel)
        put("allowedInLauncher", allowedInLauncher)
        put("hiddenFromLauncher", hiddenFromLauncher)
        put("allowBackgroundAudio", allowBackgroundAudio)
        put("categoryId", categoryId)
        put("sortOrder", sortOrder)
        put("policyMode", policyMode.name)
        put("singleSessionLimitSec", singleSessionLimitSec)
        put("cooldownSec", cooldownSec)
        put("mergeWindowSec", mergeWindowSec)
        put("weekdayDailyQuotaSec", weekdayDailyQuotaSec)
        put("weekendDailyQuotaSec", weekendDailyQuotaSec)
        put("weekdayBlocked", weekdayBlocked)
        put("weekendBlocked", weekendBlocked)
        put("requireParentApproval", requireParentApproval)
        if (companionParentPackages.isNotEmpty()) {
            val compArr = JSONArray()
            companionParentPackages.forEach { compArr.put(it) }
            put("companionParentPackages", compArr)
        }
        val arr = JSONArray()
        allowedWindows.forEach { arr.put(it.toJson()) }
        put("allowedWindows", arr)
    }

    companion object {
        fun fromJson(obj: JSONObject): AppRule {
            val winArr = obj.optJSONArray("allowedWindows") ?: JSONArray()
            val windows = buildList {
                for (i in 0 until winArr.length()) {
                    winArr.optJSONObject(i)?.let { add(TimeWindow.fromJson(it)) }
                }
            }
            val compArr = obj.optJSONArray("companionParentPackages") ?: JSONArray()
            val companionParents = buildList {
                for (i in 0 until compArr.length()) {
                    val p = compArr.optString(i, "").trim()
                    if (p.isNotEmpty() && p !in this) add(p)
                }
            }
            val resolvedCatId = obj.optString("categoryId", "").ifBlank { CategoryConfig.ID_REWARD }
            val mode = AppPolicyInheritance.fromName(obj.optString("policyMode", ""))
            return AppRule(
                packageName = obj.getString("packageName"),
                appLabel = obj.optString("appLabel", obj.getString("packageName")),
                allowedInLauncher = obj.optBoolean("allowedInLauncher", false),
                hiddenFromLauncher = obj.optBoolean("hiddenFromLauncher", false),
                allowBackgroundAudio = obj.optBoolean("allowBackgroundAudio", false),
                categoryId = resolvedCatId,
                sortOrder = obj.optInt("sortOrder", 0),
                policyMode = mode,
                singleSessionLimitSec = obj.optInt("singleSessionLimitSec", 15 * 60).coerceAtLeast(0),
                cooldownSec = obj.optInt("cooldownSec", 25 * 60).coerceAtLeast(0),
                mergeWindowSec = obj.optInt("mergeWindowSec", 300).coerceAtLeast(30),
                weekdayDailyQuotaSec = obj.optInt("weekdayDailyQuotaSec", 30 * 60).coerceAtLeast(0),
                weekendDailyQuotaSec = obj.optInt("weekendDailyQuotaSec", 60 * 60).coerceAtLeast(0),
                allowedWindows = windows,
                weekdayBlocked = obj.optBoolean("weekdayBlocked", false),
                weekendBlocked = obj.optBoolean("weekendBlocked", false),
                requireParentApproval = obj.optBoolean("requireParentApproval", false),
                companionParentPackages = companionParents
            )
        }

        fun presetUnlimitedStudy(pkg: String, label: String, categoryId: String = CategoryConfig.ID_STUDY) = AppRule(
            packageName = pkg,
            appLabel = label,
            allowedInLauncher = true,
            categoryId = categoryId,
            policyMode = AppPolicyInheritance.FOLLOW_CATEGORY,
            singleSessionLimitSec = 0,
            cooldownSec = 0,
            mergeWindowSec = 300,
            weekdayDailyQuotaSec = 0,
            weekendDailyQuotaSec = 0,
            allowedWindows = emptyList()
        )
    }
}

data class AppRuntimeState(
    val packageName: String,
    val dateKey: String,
    val todayUsedSec: Int = 0,
    val currentSessionUsedSec: Int = 0,
    val lastForegroundEpochSec: Long = 0L,
    val cooldownUntilEpochSec: Long = 0L,
    val bonusRemainingSec: Int = 0,
    val bonusGrantedTotalSec: Int = 0,
    val bonusExcludeSharedRemainingSec: Int = 0,
    val bonusGrantEpochSec: Long = 0L,
    val bonusGraceUntilEpochSec: Long = 0L,
    val bonusExcludeSharedUntilEpochSec: Long = 0L,
    val warnedInCurrentSession: Boolean = false
) {
    /**
     * 解析当前有效的前台临时加时剩余秒数：
     * - 新版（bonusGrantEpochSec > 0 或 bonusRemainingSec > 0）：严格按前台实际使用秒数扣减，退回桌面/息屏完全暂停；
     *   bonusGraceUntilEpochSec 仅作为跨日午夜 00:30 有效期硬上限；
     * - 兼容旧版存档：若旧状态仅有 bonusGraceUntilEpochSec > nowEpochSec，平滑折算剩余秒数。
     */
    fun effectiveBonusRemainingSec(nowEpochSec: Long): Int {
        if (bonusGraceUntilEpochSec in 1L..nowEpochSec) {
            return 0
        }
        if (bonusGrantEpochSec > 0L || bonusRemainingSec > 0) {
            val rawRem = bonusRemainingSec.coerceAtLeast(0)
            return if (bonusGraceUntilEpochSec > nowEpochSec) {
                val windowRem = (bonusGraceUntilEpochSec - nowEpochSec)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
                minOf(rawRem, windowRem)
            } else {
                rawRem
            }
        }
        if (bonusGraceUntilEpochSec > nowEpochSec) {
            return (bonusGraceUntilEpochSec - nowEpochSec).toInt().coerceIn(0, 180 * 60)
        }
        return 0
    }

    fun hasActiveBonus(nowEpochSec: Long): Boolean = effectiveBonusRemainingSec(nowEpochSec) > 0

    fun hasAnyPersistedBonusFields(): Boolean =
        bonusRemainingSec > 0 ||
            bonusGrantedTotalSec > 0 ||
            bonusExcludeSharedRemainingSec > 0 ||
            bonusGraceUntilEpochSec > 0L ||
            bonusExcludeSharedUntilEpochSec > 0L

    fun clearBonusFields(): AppRuntimeState = copy(
        bonusRemainingSec = 0,
        bonusGrantedTotalSec = 0,
        bonusExcludeSharedRemainingSec = 0,
        bonusGraceUntilEpochSec = 0L,
        bonusExcludeSharedUntilEpochSec = 0L,
        warnedInCurrentSession = false
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("dateKey", dateKey)
        put("todayUsedSec", todayUsedSec)
        put("currentSessionUsedSec", currentSessionUsedSec)
        put("lastForegroundEpochSec", lastForegroundEpochSec)
        put("cooldownUntilEpochSec", cooldownUntilEpochSec)
        put("bonusRemainingSec", bonusRemainingSec)
        put("bonusGrantedTotalSec", bonusGrantedTotalSec)
        put("bonusExcludeSharedRemainingSec", bonusExcludeSharedRemainingSec)
        put("bonusGrantEpochSec", bonusGrantEpochSec)
        put("bonusGraceUntilEpochSec", bonusGraceUntilEpochSec)
        put("bonusExcludeSharedUntilEpochSec", bonusExcludeSharedUntilEpochSec)
        put("warnedInCurrentSession", warnedInCurrentSession)
    }

    companion object {
        const val CATEGORY_STATE_PREFIX = "__cat__:"

        fun categoryStateKey(categoryId: String): String = "$CATEGORY_STATE_PREFIX$categoryId"

        fun fromJson(obj: JSONObject): AppRuntimeState = AppRuntimeState(
            packageName = obj.getString("packageName"),
            dateKey = obj.optString("dateKey", ""),
            todayUsedSec = obj.optInt("todayUsedSec", 0).coerceAtLeast(0),
            currentSessionUsedSec = obj.optInt("currentSessionUsedSec", 0).coerceAtLeast(0),
            lastForegroundEpochSec = obj.optLong("lastForegroundEpochSec", 0L),
            cooldownUntilEpochSec = obj.optLong("cooldownUntilEpochSec", 0L),
            bonusRemainingSec = obj.optInt("bonusRemainingSec", 0).coerceAtLeast(0),
            bonusGrantedTotalSec = obj.optInt("bonusGrantedTotalSec", 0).coerceAtLeast(0),
            bonusExcludeSharedRemainingSec = obj.optInt("bonusExcludeSharedRemainingSec", 0).coerceAtLeast(0),
            bonusGrantEpochSec = obj.optLong("bonusGrantEpochSec", 0L).coerceAtLeast(0L),
            bonusGraceUntilEpochSec = obj.optLong("bonusGraceUntilEpochSec", 0L),
            bonusExcludeSharedUntilEpochSec = obj.optLong("bonusExcludeSharedUntilEpochSec", 0L),
            warnedInCurrentSession = obj.optBoolean("warnedInCurrentSession", false)
        )
    }
}
