package com.tjz.padguard.location

import org.json.JSONArray
import org.json.JSONObject

/**
 * 上课禁用（固定课表）+ 智能位置围栏（高/中/低精度）+ Wi-Fi 场景联动数据模型
 */
enum class LocationPrecision(
    val displayName: String,
    val desc: String,
    val pollIntervalMs: Long,
    val maxAccuracyMeters: Float,
    val useGpsProvider: Boolean
) {
    HIGH("高精度（GPS+基站）", "1~2 分钟采样，过滤 >80m 漂移，最准但稍耗电", 90_000L, 80f, true),
    BALANCED("中精度（推荐·平衡）", "以基站/Wi-Fi 为主，边界附近短时唤醒 GPS 复核", 180_000L, 180f, true),
    LOW("低耗电（纯网络/基站）", "零 GPS 耗电，适合无 GPS 平板或 ≥300m 宽松围栏", 360_000L, 350f, false);

    companion object {
        fun fromName(raw: String?): LocationPrecision =
            entries.firstOrNull { it.name == raw } ?: BALANCED
    }
}

enum class SceneTriggerAction(val displayName: String) {
    CLASS_LOCK("开启上课禁用"),
    SWITCH_SCENARIO("切换指定情景"),
    RESTORE_NORMAL("退出上课禁用 / 恢复日常"),
    LOG_ONLY("仅记录审计日志");

    companion object {
        fun fromName(raw: String?): SceneTriggerAction =
            entries.firstOrNull { it.name == raw } ?: CLASS_LOCK
    }
}

data class ClassLockSlot(
    val id: String,
    val name: String,
    val daysOfWeek: Set<Int> = setOf(1, 2, 3, 4, 5),
    val startMinuteOfDay: Int = 8 * 60,
    val endMinuteOfDay: Int = 12 * 60,
    val enabled: Boolean = true
) {
    fun matches(dayOfWeekValue: Int, minuteOfDay: Int): Boolean {
        if (!enabled || dayOfWeekValue !in daysOfWeek) return false
        return if (startMinuteOfDay <= endMinuteOfDay) {
            minuteOfDay in startMinuteOfDay until endMinuteOfDay
        } else {
            minuteOfDay >= startMinuteOfDay || minuteOfDay < endMinuteOfDay
        }
    }

    fun formatWindow(): String {
        val sh = startMinuteOfDay / 60
        val sm = startMinuteOfDay % 60
        val eh = endMinuteOfDay / 60
        val em = endMinuteOfDay % 60
        return "%02d:%02d-%02d:%02d".format(sh, sm, eh, em)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("daysOfWeek", JSONArray(daysOfWeek.sorted()))
        put("startMinuteOfDay", startMinuteOfDay)
        put("endMinuteOfDay", endMinuteOfDay)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(obj: JSONObject): ClassLockSlot {
            val days = linkedSetOf<Int>()
            val arr = obj.optJSONArray("daysOfWeek")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val d = arr.optInt(i, -1)
                    if (d in 1..7) days.add(d)
                }
            }
            return ClassLockSlot(
                id = obj.optString("id", "slot_${System.currentTimeMillis()}"),
                name = obj.optString("name", "上课禁用"),
                daysOfWeek = days.ifEmpty { setOf(1, 2, 3, 4, 5) },
                startMinuteOfDay = obj.optInt("startMinuteOfDay", 8 * 60).coerceIn(0, 1439),
                endMinuteOfDay = obj.optInt("endMinuteOfDay", 12 * 60).coerceIn(0, 1439),
                enabled = obj.optBoolean("enabled", true)
            )
        }
    }
}

data class GeoFenceRule(
    val id: String,
    val name: String,
    val latWgs84: Double,
    val lngWgs84: Double,
    val radiusMeters: Int = 200,
    val sourceHint: String = "",
    val onEnterAction: SceneTriggerAction = SceneTriggerAction.CLASS_LOCK,
    val onEnterScenarioId: String = "",
    val onExitAction: SceneTriggerAction = SceneTriggerAction.RESTORE_NORMAL,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("latWgs84", latWgs84)
        put("lngWgs84", lngWgs84)
        put("radiusMeters", radiusMeters)
        put("sourceHint", sourceHint)
        put("onEnterAction", onEnterAction.name)
        put("onEnterScenarioId", onEnterScenarioId)
        put("onExitAction", onExitAction.name)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(obj: JSONObject) = GeoFenceRule(
            id = obj.optString("id", "geo_${System.currentTimeMillis()}"),
            name = obj.optString("name", "学校围栏"),
            latWgs84 = obj.optDouble("latWgs84", 0.0),
            lngWgs84 = obj.optDouble("lngWgs84", 0.0),
            radiusMeters = obj.optInt("radiusMeters", 200).coerceIn(80, 2000),
            sourceHint = obj.optString("sourceHint", ""),
            onEnterAction = SceneTriggerAction.fromName(obj.optString("onEnterAction")),
            onEnterScenarioId = obj.optString("onEnterScenarioId", ""),
            onExitAction = SceneTriggerAction.fromName(obj.optString("onExitAction")),
            enabled = obj.optBoolean("enabled", true)
        )
    }
}

data class WifiSceneRule(
    val id: String,
    val name: String,
    val ssid: String,
    val bssid: String = "",
    val matchByNearbyScan: Boolean = true,
    val onEnterAction: SceneTriggerAction = SceneTriggerAction.RESTORE_NORMAL,
    val onEnterScenarioId: String = "",
    val onExitAction: SceneTriggerAction = SceneTriggerAction.LOG_ONLY,
    val enabled: Boolean = true
) {
    fun matches(connectedSsid: String?, connectedBssid: String?, nearbySsids: Set<String>, nearbyBssids: Set<String>): Boolean {
        if (!enabled) return false
        val targetBssid = bssid.trim().lowercase()
        val targetSsid = ssid.trim()
        if (targetBssid.isNotEmpty()) {
            if (connectedBssid?.trim()?.lowercase() == targetBssid) return true
            if (matchByNearbyScan && targetBssid in nearbyBssids) return true
        }
        if (targetSsid.isNotEmpty()) {
            if (connectedSsid?.trim()?.trim('"') == targetSsid) return true
            if (matchByNearbyScan && targetSsid in nearbySsids) return true
        }
        return false
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("ssid", ssid)
        put("bssid", bssid)
        put("matchByNearbyScan", matchByNearbyScan)
        put("onEnterAction", onEnterAction.name)
        put("onEnterScenarioId", onEnterScenarioId)
        put("onExitAction", onExitAction.name)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(obj: JSONObject) = WifiSceneRule(
            id = obj.optString("id", "wifi_${System.currentTimeMillis()}"),
            name = obj.optString("name", "家里 Wi-Fi"),
            ssid = obj.optString("ssid", ""),
            bssid = obj.optString("bssid", ""),
            matchByNearbyScan = obj.optBoolean("matchByNearbyScan", true),
            onEnterAction = SceneTriggerAction.fromName(obj.optString("onEnterAction")),
            onEnterScenarioId = obj.optString("onEnterScenarioId", ""),
            onExitAction = SceneTriggerAction.fromName(obj.optString("onExitAction")),
            enabled = obj.optBoolean("enabled", true)
        )
    }
}

data class SmartSceneConfig(
    val classLockEnabled: Boolean = false,
    val classLockSlots: List<ClassLockSlot> = emptyList(),
    val geoFenceEnabled: Boolean = false,
    val locationPrecision: LocationPrecision = LocationPrecision.BALANCED,
    val geoFenceRules: List<GeoFenceRule> = emptyList(),
    val wifiSceneEnabled: Boolean = false,
    val wifiRules: List<WifiSceneRule> = emptyList()
) {
    fun activeClassLockSlot(dayOfWeekValue: Int, minuteOfDay: Int): ClassLockSlot? {
        if (!classLockEnabled) return null
        return classLockSlots.firstOrNull { it.matches(dayOfWeekValue, minuteOfDay) }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("classLockEnabled", classLockEnabled)
        put("classLockSlots", JSONArray().apply { classLockSlots.forEach { put(it.toJson()) } })
        put("geoFenceEnabled", geoFenceEnabled)
        put("locationPrecision", locationPrecision.name)
        put("geoFenceRules", JSONArray().apply { geoFenceRules.forEach { put(it.toJson()) } })
        put("wifiSceneEnabled", wifiSceneEnabled)
        put("wifiRules", JSONArray().apply { wifiRules.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): SmartSceneConfig {
            val slots = mutableListOf<ClassLockSlot>()
            obj.optJSONArray("classLockSlots")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { slots.add(ClassLockSlot.fromJson(it)) }
            }
            val geos = mutableListOf<GeoFenceRule>()
            obj.optJSONArray("geoFenceRules")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { geos.add(GeoFenceRule.fromJson(it)) }
            }
            val wifis = mutableListOf<WifiSceneRule>()
            obj.optJSONArray("wifiRules")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { wifis.add(WifiSceneRule.fromJson(it)) }
            }
            return SmartSceneConfig(
                classLockEnabled = obj.optBoolean("classLockEnabled", false),
                classLockSlots = slots,
                geoFenceEnabled = obj.optBoolean("geoFenceEnabled", false),
                locationPrecision = LocationPrecision.fromName(obj.optString("locationPrecision")),
                geoFenceRules = geos,
                wifiSceneEnabled = obj.optBoolean("wifiSceneEnabled", false),
                wifiRules = wifis
            )
        }
    }
}

class GeoFenceStateTracker(
    private val hysteresisMeters: Double = 50.0,
    private val requiredConfirmations: Int = 2
) {
    private val insideMap = HashMap<String, Boolean>()
    private val pendingTarget = HashMap<String, Boolean>()
    private val pendingCount = HashMap<String, Int>()

    enum class Transition { NONE, ENTERED, EXITED }

    fun isInside(ruleId: String): Boolean = insideMap[ruleId] == true

    fun onDistanceSample(ruleId: String, distanceMeters: Double, radiusMeters: Int): Transition {
        val currentlyInside = insideMap[ruleId] == true
        val sampleInside = if (currentlyInside) {
            distanceMeters <= (radiusMeters + hysteresisMeters)
        } else {
            distanceMeters <= radiusMeters
        }

        if (sampleInside == currentlyInside) {
            pendingTarget.remove(ruleId)
            pendingCount.remove(ruleId)
            return Transition.NONE
        }

        val prevTarget = pendingTarget[ruleId]
        val nextCount = if (prevTarget == sampleInside) (pendingCount[ruleId] ?: 0) + 1 else 1
        pendingTarget[ruleId] = sampleInside
        pendingCount[ruleId] = nextCount

        if (nextCount >= requiredConfirmations) {
            insideMap[ruleId] = sampleInside
            pendingTarget.remove(ruleId)
            pendingCount.remove(ruleId)
            return if (sampleInside) Transition.ENTERED else Transition.EXITED
        }
        return Transition.NONE
    }
}
