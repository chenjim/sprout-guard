package com.tjz.padguard.policy

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate

enum class AppCategory(val label: String) {
    STUDY("学习专注"),
    REWARD("限时娱乐");

    companion object {
        fun fromName(raw: String?): AppCategory =
            entries.firstOrNull { it.name == raw } ?: REWARD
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

data class AppRule(
    val packageName: String,
    val appLabel: String,
    val allowedInLauncher: Boolean = false,
    val category: AppCategory = AppCategory.REWARD,
    val singleSessionLimitSec: Int = 900,
    val cooldownSec: Int = 2700,
    val mergeWindowSec: Int = 300,
    val weekdayDailyQuotaSec: Int = 1800,
    val weekendDailyQuotaSec: Int = 2700,
    val allowedWindows: List<TimeWindow> = emptyList()
) {
    fun dailyQuotaFor(date: LocalDate): Int {
        val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        return if (isWeekend) weekendDailyQuotaSec else weekdayDailyQuotaSec
    }

    fun formatWindowsInput(): String =
        allowedWindows.joinToString(", ") { it.formatDisplay() }

    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("appLabel", appLabel)
        put("allowedInLauncher", allowedInLauncher)
        put("category", category.name)
        put("singleSessionLimitSec", singleSessionLimitSec)
        put("cooldownSec", cooldownSec)
        put("mergeWindowSec", mergeWindowSec)
        put("weekdayDailyQuotaSec", weekdayDailyQuotaSec)
        put("weekendDailyQuotaSec", weekendDailyQuotaSec)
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
            return AppRule(
                packageName = obj.getString("packageName"),
                appLabel = obj.optString("appLabel", obj.getString("packageName")),
                allowedInLauncher = obj.optBoolean("allowedInLauncher", false),
                category = AppCategory.fromName(obj.optString("category")),
                singleSessionLimitSec = obj.optInt("singleSessionLimitSec", 900).coerceAtLeast(0),
                cooldownSec = obj.optInt("cooldownSec", 2700).coerceAtLeast(0),
                mergeWindowSec = obj.optInt("mergeWindowSec", 300).coerceAtLeast(30),
                weekdayDailyQuotaSec = obj.optInt("weekdayDailyQuotaSec", 1800).coerceAtLeast(0),
                weekendDailyQuotaSec = obj.optInt("weekendDailyQuotaSec", 2700).coerceAtLeast(0),
                allowedWindows = windows
            )
        }

        fun presetUnlimitedStudy(pkg: String, label: String) = AppRule(
            packageName = pkg,
            appLabel = label,
            allowedInLauncher = true,
            category = AppCategory.STUDY,
            singleSessionLimitSec = 0,
            cooldownSec = 0,
            mergeWindowSec = 300,
            weekdayDailyQuotaSec = 0,
            weekendDailyQuotaSec = 0,
            allowedWindows = emptyList()
        )

        fun presetEyeCareStudy(pkg: String, label: String) = AppRule(
            packageName = pkg,
            appLabel = label,
            allowedInLauncher = true,
            category = AppCategory.STUDY,
            singleSessionLimitSec = 40 * 60,
            cooldownSec = 10 * 60,
            mergeWindowSec = 5 * 60,
            weekdayDailyQuotaSec = 0,
            weekendDailyQuotaSec = 0,
            allowedWindows = emptyList()
        )

        fun presetStrictReward(pkg: String, label: String) = AppRule(
            packageName = pkg,
            appLabel = label,
            allowedInLauncher = true,
            category = AppCategory.REWARD,
            singleSessionLimitSec = 15 * 60,
            cooldownSec = 45 * 60,
            mergeWindowSec = 5 * 60,
            weekdayDailyQuotaSec = 30 * 60,
            weekendDailyQuotaSec = 45 * 60,
            allowedWindows = listOf(TimeWindow(18 * 60 + 30, 20 * 60 + 30))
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
    val bonusGraceUntilEpochSec: Long = 0L,
    val warnedInCurrentSession: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("dateKey", dateKey)
        put("todayUsedSec", todayUsedSec)
        put("currentSessionUsedSec", currentSessionUsedSec)
        put("lastForegroundEpochSec", lastForegroundEpochSec)
        put("cooldownUntilEpochSec", cooldownUntilEpochSec)
        put("bonusGraceUntilEpochSec", bonusGraceUntilEpochSec)
        put("warnedInCurrentSession", warnedInCurrentSession)
    }

    companion object {
        fun fromJson(obj: JSONObject): AppRuntimeState = AppRuntimeState(
            packageName = obj.getString("packageName"),
            dateKey = obj.optString("dateKey", ""),
            todayUsedSec = obj.optInt("todayUsedSec", 0).coerceAtLeast(0),
            currentSessionUsedSec = obj.optInt("currentSessionUsedSec", 0).coerceAtLeast(0),
            lastForegroundEpochSec = obj.optLong("lastForegroundEpochSec", 0L),
            cooldownUntilEpochSec = obj.optLong("cooldownUntilEpochSec", 0L),
            bonusGraceUntilEpochSec = obj.optLong("bonusGraceUntilEpochSec", 0L),
            warnedInCurrentSession = obj.optBoolean("warnedInCurrentSession", false)
        )
    }
}
