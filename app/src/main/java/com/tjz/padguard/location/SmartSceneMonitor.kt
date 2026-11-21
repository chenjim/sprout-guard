package com.tjz.padguard.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import java.time.LocalDate

class SmartSceneMonitor(private val appContext: Context) {

    private val geoTracker = GeoFenceStateTracker(hysteresisMeters = 50.0, requiredConfirmations = 2)
    private val wifiInsideMap = HashMap<String, Boolean>()
    private var lastGeoPollMs: Long = 0L
    private var lastWifiPollMs: Long = 0L

    @Volatile
    var dynamicClassLockReason: String? = null
        private set

    fun tickIfDue(nowMs: Long) {
        val store = PolicyStore.get(appContext)
        val cfg = store.getSmartSceneConfig()

        if (cfg.wifiSceneEnabled && cfg.wifiRules.any { it.enabled }) {
            if (nowMs - lastWifiPollMs >= 30_000L) {
                lastWifiPollMs = nowMs
                evaluateWifiRules(store, cfg)
            }
        }

        if (cfg.geoFenceEnabled && cfg.geoFenceRules.any { it.enabled }) {
            val effectivePrecision = if (!hasHardwareGps(appContext)) LocationPrecision.LOW else cfg.locationPrecision
            if (nowMs - lastGeoPollMs >= effectivePrecision.pollIntervalMs) {
                lastGeoPollMs = nowMs
                evaluateGeoRules(store, cfg, effectivePrecision)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun evaluateGeoRules(
        store: PolicyStore,
        cfg: SmartSceneConfig,
        precision: LocationPrecision
    ) {
        if (!hasLocationPermission(appContext)) return
        val loc = getBestLastKnownLocation(appContext, precision) ?: return
        if (loc.hasAccuracy() && loc.accuracy > precision.maxAccuracyMeters) return

        cfg.geoFenceRules.filter { it.enabled }.forEach { rule ->
            val dist = CoordTransform.distanceMeters(loc.latitude, loc.longitude, rule.latWgs84, rule.lngWgs84)
            when (geoTracker.onDistanceSample(rule.id, dist, rule.radiusMeters)) {
                GeoFenceStateTracker.Transition.ENTERED -> {
                    applyTriggerAction(
                        store = store,
                        sourceLabel = "进入位置围栏「${rule.name}」（距中心 ${dist.toInt()}m）",
                        action = rule.onEnterAction,
                        scenarioId = rule.onEnterScenarioId
                    )
                }
                GeoFenceStateTracker.Transition.EXITED -> {
                    applyTriggerAction(
                        store = store,
                        sourceLabel = "离开位置围栏「${rule.name}」",
                        action = rule.onExitAction,
                        scenarioId = ""
                    )
                }
                GeoFenceStateTracker.Transition.NONE -> Unit
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun evaluateWifiRules(store: PolicyStore, cfg: SmartSceneConfig) {
        val (connSsid, connBssid) = readConnectedWifi(appContext)
        val (nearbySsids, nearbyBssids) = readCachedNearbyWifi(appContext)

        cfg.wifiRules.filter { it.enabled }.forEach { rule ->
            val nowInside = rule.matches(connSsid, connBssid, nearbySsids, nearbyBssids)
            val prevInside = wifiInsideMap[rule.id] == true
            if (nowInside != prevInside) {
                wifiInsideMap[rule.id] = nowInside
                if (nowInside) {
                    applyTriggerAction(
                        store = store,
                        sourceLabel = "识别到 Wi-Fi「${rule.name}（${rule.ssid}）」",
                        action = rule.onEnterAction,
                        scenarioId = rule.onEnterScenarioId
                    )
                } else {
                    applyTriggerAction(
                        store = store,
                        sourceLabel = "离开 Wi-Fi「${rule.name}（${rule.ssid}）」",
                        action = rule.onExitAction,
                        scenarioId = ""
                    )
                }
            }
        }
    }

    private fun applyTriggerAction(
        store: PolicyStore,
        sourceLabel: String,
        action: SceneTriggerAction,
        scenarioId: String
    ) {
        when (action) {
            SceneTriggerAction.CLASS_LOCK -> {
                dynamicClassLockReason = sourceLabel
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "智能触发上课禁用",
                    sourceLabel
                )
            }
            SceneTriggerAction.SWITCH_SCENARIO -> {
                if (scenarioId.isNotBlank()) {
                    store.setTodayScenarioOverride(LocalDate.now(), scenarioId)
                    AuditLogStore.get(appContext).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "智能切换今日情景",
                        "$sourceLabel → ${store.describeActiveScenario(LocalDate.now())}"
                    )
                }
            }
            SceneTriggerAction.RESTORE_NORMAL -> {
                dynamicClassLockReason = null
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "智能恢复正常管控",
                    sourceLabel
                )
            }
            SceneTriggerAction.LOG_ONLY -> {
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "位置/Wi-Fi 状态记录",
                    sourceLabel
                )
            }
        }
    }

    companion object {
        fun hasHardwareGps(context: Context): Boolean {
            val hasFeature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)
            val lm = context.getSystemService(LocationManager::class.java)
            val hasProvider = runCatching {
                lm?.allProviders?.contains(LocationManager.GPS_PROVIDER) == true
            }.getOrDefault(false)
            return hasFeature && hasProvider
        }

        fun hasLocationPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

        @SuppressLint("MissingPermission")
        fun getBestLastKnownLocation(context: Context, precision: LocationPrecision): Location? {
            if (!hasLocationPermission(context)) return null
            val lm = context.getSystemService(LocationManager::class.java) ?: return null
            val providers = buildList {
                if (precision.useGpsProvider) add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.PASSIVE_PROVIDER)
            }
            return providers
                .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
        }

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        fun readConnectedWifi(context: Context): Pair<String?, String?> {
            if (!hasLocationPermission(context)) return null to null
            val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null to null
            val info = runCatching { wm.connectionInfo }.getOrNull() ?: return null to null
            val ssid = info.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
            val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
            return ssid to bssid
        }

        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        fun readCachedNearbyWifi(context: Context): Pair<Set<String>, Set<String>> {
            if (!hasLocationPermission(context)) return emptySet<String>() to emptySet()
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
                ?: return emptySet<String>() to emptySet()
            val results = runCatching { wm.scanResults.orEmpty() }.getOrDefault(emptyList())
            val ssids = linkedSetOf<String>()
            val bssids = linkedSetOf<String>()
            results.forEach { sr ->
                val s = sr.SSID?.trim()
                if (!s.isNullOrBlank()) ssids.add(s)
                val b = sr.BSSID?.trim()?.lowercase()
                if (!b.isNullOrBlank()) bssids.add(b)
            }
            return ssids to bssids
        }
    }
}
