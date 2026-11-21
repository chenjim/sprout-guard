package com.tjz.padguard.remote

import android.content.Context
import android.os.Build
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.updater.SilentApkUpdater
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/**
 * 统一远程 RPC 业务处理器（第一期局域网 HTTP 与第二期可插拔公网 MQTT 共用同一套 JSON 指令集）：
 * - get_status: 返回实时状态、守护等级、今日统计、分类进度、应用列表与最近审计日志
 * - grant_bonus: 远程给指定应用临时加时（支持 excludeShared 不计入共享时间）
 * - switch_scenario: 远程切换今日情景
 * - set_single_focus / clear_single_focus: 远程开启或结束单应用专注
 * - lock_now / set_guard_mode: 远程立即锁回青芽守护桌面或切换解锁状态
 */
object RemoteRpcEngine {

    fun execute(context: Context, requestJson: String): String {
        return runCatching {
            val req = JSONObject(requestJson)
            val action = req.optString("action", "")
            when (action) {
                "get_status" -> buildStatusJson(context)
                "grant_bonus" -> handleGrantBonus(context, req)
                "switch_scenario" -> handleSwitchScenario(context, req)
                "set_single_focus" -> handleSetSingleFocus(context, req)
                "clear_single_focus" -> handleClearSingleFocus(context)
                "set_homework_mode" -> handleSetHomeworkMode(context, req)
                "set_device_freeze" -> handleSetDeviceFreeze(context, req)
                "lock_now" -> handleLockNow(context)
                "set_guard_mode" -> handleSetGuardMode(context, req)
                else -> errorJson("未知远程指令：$action")
            }
        }.getOrElse { e ->
            errorJson("指令执行异常：${e.message}")
        }.toString()
    }

    private fun buildStatusJson(context: Context): JSONObject {
        val store = PolicyStore.get(context)
        val auditStore = AuditLogStore.get(context)
        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute
        val todayKey = today.toString()

        val report = auditStore.getDailyReport(todayKey)
        val (verCode, verName) = SilentApkUpdater(context).localVersionInfo()
        val tier = KioskController.resolveProtectionTier(context)
        val singleFocus = store.getSingleAppFocus()

        val categories = store.getCategories()
        val catMap = categories.associateBy { it.id }
        val rules = store.getAllRules().values
            .filter { it.allowedInLauncher && it.packageName != context.packageName }
            .sortedWith(compareBy({ catMap[it.categoryId]?.sortOrder ?: 99 }, { it.sortOrder }, { it.appLabel }))
        val states = store.getAllStates()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val appsArr = JSONArray()
        rules.forEach { rule ->
            val cat = catMap[rule.categoryId]
            val eff = rule.resolveEffectiveRule(cat, activeScenario, today, rewardOv)
            val (_, eval) = store.evaluateApp(
                rule = rule,
                category = cat,
                states = states,
                nowEpochSec = nowEpoch,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
            appsArr.put(JSONObject().apply {
                put("packageName", rule.packageName)
                put("label", rule.appLabel)
                put("categoryName", cat?.name ?: "未分类")
                put("allowedNow", eval.isAllowedNow)
                put("todayUsedMin", eval.updatedState.todayUsedSec / 60)
                put("remainMin", eval.effectiveRemainingSec?.let { (it + 59) / 60 } ?: -1)
                put("defaultBonusMin", (eff.singleSessionLimitSec / 60).takeIf { it > 0 } ?: 15)
                put("dailyQuotaMin", eff.dailyQuotaSec / 60)
            })
        }

        val scenariosArr = JSONArray().apply {
            put(JSONObject().apply { put("id", SpecialScenario.ACTIVE_AUTO); put("name", "日常自动") })
            store.getSpecialScenarios().forEach { s ->
                put(JSONObject().apply { put("id", s.id); put("name", s.name) })
            }
        }

        val eventsArr = JSONArray()
        auditStore.getEventsForDate(todayKey).takeLast(15).reversed().forEach { ev ->
            eventsArr.put(JSONObject().apply {
                put("time", auditStore.formatClock(ev.timestampEpochSec))
                put("title", ev.title)
                put("detail", ev.detail)
            })
        }

        return JSONObject().apply {
            put("ok", true)
            put("deviceModel", "${Build.BRAND} ${Build.MODEL}".trim())
            put("appVersion", "v$verName")
            put("appVersionCode", verCode)
            put("capabilities", JSONArray(listOf("homework_mode", "device_freeze", "single_focus", "exclude_shared_bonus", "lan_peers")))
            put("protectionTier", tier.name)
            put("protectionLabel", when (tier) {
                KioskController.ProtectionTier.ENTERPRISE_STRONG -> "企业级强力锁定"
                KioskController.ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY -> "轻量辅助守护"
                KioskController.ProtectionTier.NOT_READY -> "尚未就绪"
            })
            put("guardMode", store.guardMode.name)
            put("activeScenarioDesc", store.describeActiveScenario(today))
            put("singleFocusActive", singleFocus.active)
            put("singleFocusLabel", singleFocus.appLabel)
            put("homeworkStudyOnly", store.homeworkStudyOnlyEnabled)
            put("deviceFrozen", store.isDeviceFrozenEffective(nowEpoch))
            put("deviceFrozenAutoRelockEpochSec", store.deviceFrozenAutoRelockEpochSec)
            put("emergencyContactsCount", store.getEmergencyContacts().size)
            put("onlineConsoleUrl", store.getMqttRemoteConfig().effectiveConsoleBaseUrl())
            val peersArr = JSONArray()
            LanNsdDiscoveryManager.listPeers().forEach { peer ->
                peersArr.put(JSONObject().apply {
                    put("name", peer.deviceModel)
                    put("appVersion", peer.appVersion)
                    put("host", peer.host)
                    put("port", peer.port)
                    put("url", peer.baseUrl())
                })
            }
            put("lanPeers", peersArr)
            put("todayUsageText", auditStore.formatDurationDetail(report.totalUsageSec))
            put("todayLaunches", report.totalLaunches)
            put("todayBlocks", report.totalBlocks)
            put("apps", appsArr)
            put("scenarios", scenariosArr)
            put("recentLogs", eventsArr)
        }
    }

    private fun handleGrantBonus(context: Context, req: JSONObject): JSONObject {
        val pkg = req.optString("packageName", "").trim()
        val minutes = req.optInt("minutes", 15).coerceIn(5, 180)
        val excludeShared = req.optBoolean("excludeShared", false)
        if (pkg.isBlank()) return errorJson("缺少目标应用包名")

        val store = PolicyStore.get(context)
        val label = store.getAllRules()[pkg]?.appLabel ?: pkg
        val now = System.currentTimeMillis() / 1000L
        store.grantTemporaryBonus(pkg, minutes, now, LocalDate.now(), excludeFromShared = excludeShared)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "远程临时加时「$label」+${minutes}分",
            if (excludeShared) "通过远程控制台放行（不计入共享时间）" else "通过远程控制台放行",
            pkg
        )
        KioskController.syncEnforcementPolicies(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已为「$label」临时放行 $minutes 分钟" + if (excludeShared) "（不计入共享时间）" else "")
        }
    }

    private fun handleSwitchScenario(context: Context, req: JSONObject): JSONObject {
        val scenarioId = req.optString("scenarioId", SpecialScenario.ACTIVE_AUTO)
        val store = PolicyStore.get(context)
        store.setTodayScenarioOverride(LocalDate.now(), scenarioId)
        val desc = store.describeActiveScenario(LocalDate.now())
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "远程切换今日情景：$desc",
            "通过远程控制台切换情景"
        )
        KioskController.syncEnforcementPolicies(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "今日情景已切换为：$desc")
        }
    }

    private fun handleSetSingleFocus(context: Context, req: JSONObject): JSONObject {
        val pkg = req.optString("packageName", "").trim()
        val unlimited = req.optBoolean("unlimited", true)
        if (pkg.isBlank()) return errorJson("缺少专注应用包名")
        val store = PolicyStore.get(context)
        val label = store.getAllRules()[pkg]?.appLabel ?: pkg
        store.enableSingleAppFocus(pkg, label, unlimited)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "远程开启单应用专注：$label",
            if (unlimited) "本次不限时专注" else "按原规则计时",
            pkg
        )
        KioskController.syncEnforcementPolicies(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已开启单应用专注：「$label」")
        }
    }

    private fun handleClearSingleFocus(context: Context): JSONObject {
        val store = PolicyStore.get(context)
        store.clearSingleAppFocus()
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "远程结束单应用专注",
            "已恢复正常桌面"
        )
        KioskController.syncEnforcementPolicies(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已结束单应用专注")
        }
    }

    private fun handleSetHomeworkMode(context: Context, req: JSONObject): JSONObject {
        val enabled = req.optBoolean("enabled", true)
        val store = PolicyStore.get(context)
        store.homeworkStudyOnlyEnabled = enabled
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            if (enabled) "远程开启写作业模式（仅留学习）" else "远程结束写作业模式",
            if (enabled) "通过远程控制台一键锁住除「学习」外全部应用" else "通过远程控制台恢复正常分类规则"
        )
        KioskController.syncEnforcementPolicies(context)
        if (enabled && store.isKioskLockedMode) {
            KioskController.launchKidsLauncherFromBackground(context)
        }
        return JSONObject().apply {
            put("ok", true)
            put(
                "message",
                if (enabled) "已开启写作业模式：仅保留「学习」，其余已全部锁住" else "已结束写作业模式，恢复正常规则"
            )
        }
    }

    private fun handleSetDeviceFreeze(context: Context, req: JSONObject): JSONObject {
        val enabled = req.optBoolean("enabled", true)
        val tempUnlockMinutes = req.optInt("tempUnlockMinutes", 0).coerceIn(0, 24 * 60)
        val store = PolicyStore.get(context)
        if (enabled) {
            store.deviceFrozenEnabled = true
            store.deviceFrozenAutoRelockEpochSec = 0L
            AuditLogStore.get(context).logEvent(
                AuditEventType.POLICY_CHANGE,
                "远程开启整机停用锁（含学习全锁）",
                "仅保留紧急呼叫，不随时间到期自动解除"
            )
            KioskController.syncEnforcementPolicies(context)
            if (store.isKioskLockedMode) {
                KioskController.launchKidsLauncherFromBackground(context)
            }
            return JSONObject().apply {
                put("ok", true)
                put("message", "已开启整机停用锁：含学习在内全部应用已锁死，仅留紧急呼叫")
            }
        } else {
            store.deviceFrozenEnabled = false
            val nowEpoch = System.currentTimeMillis() / 1000L
            store.deviceFrozenAutoRelockEpochSec = if (tempUnlockMinutes > 0) {
                nowEpoch + tempUnlockMinutes * 60L
            } else {
                0L
            }
            val desc = if (tempUnlockMinutes > 0) {
                "临时启用 ${tempUnlockMinutes} 分钟后自动重新进入整机停用"
            } else {
                "已恢复正常分类管控"
            }
            AuditLogStore.get(context).logEvent(
                AuditEventType.POLICY_CHANGE,
                "远程解除整机停用锁",
                desc
            )
            KioskController.syncEnforcementPolicies(context)
            return JSONObject().apply {
                put("ok", true)
                put("message", "已解除整机停用锁（$desc）")
            }
        }
    }

    private fun handleLockNow(context: Context): JSONObject {
        val store = PolicyStore.get(context)
        store.guardMode = GuardMode.LOCKED
        AuditLogStore.get(context).logEvent(
            AuditEventType.UNLOCK_MODE,
            "远程立即锁回青芽守护桌面",
            "通过远程控制台强制锁定"
        )
        KioskController.syncEnforcementPolicies(context)
        KioskController.launchKidsLauncherFromBackground(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已立即锁定并返回青芽守护桌面")
        }
    }

    private fun handleSetGuardMode(context: Context, req: JSONObject): JSONObject {
        val mode = GuardMode.fromName(req.optString("mode")) ?: return errorJson("无效模式")
        val store = PolicyStore.get(context)
        store.guardMode = mode
        AuditLogStore.get(context).logEvent(
            AuditEventType.UNLOCK_MODE,
            "远程切换守护状态：${mode.name}",
            "通过远程控制台调整锁定模式"
        )
        KioskController.syncEnforcementPolicies(context)
        if (mode == GuardMode.LOCKED) {
            KioskController.launchKidsLauncherFromBackground(context)
        }
        return JSONObject().apply {
            put("ok", true)
            put("message", "已切换守护状态")
        }
    }

    private fun errorJson(msg: String) = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }
}
