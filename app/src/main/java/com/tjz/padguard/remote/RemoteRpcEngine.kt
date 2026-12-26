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
                "get_wx_bonus_request" -> handleGetWxBonusRequest(context, req)
                "grant_bonus" -> handleGrantBonus(context, req)
                "set_bonus_remaining" -> handleSetBonusRemaining(context, req)
                "approve_bonus_request" -> handleApproveBonusRequest(context, req)
                "reject_bonus_request" -> handleRejectBonusRequest(context, req)
                "clear_active_child" -> handleClearActiveChild(context)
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
            .filter {
                it.allowedInLauncher &&
                    it.packageName != context.packageName &&
                    !store.isPackageBlockedForActiveChild(it.packageName)
            }
            .sortedWith(compareBy({ catMap[it.categoryId]?.sortOrder ?: 99 }, { it.sortOrder }, { it.appLabel }))
        val states = store.getAllStates()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val appsArr = JSONArray()
        rules.forEach { rule ->
            val cat = catMap[rule.categoryId]
            val eff = store.resolveEffectiveAppRuleForActiveChild(rule, cat, activeScenario, today, rewardOv)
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
                if (ev.childId.isNotBlank()) {
                    put("childId", ev.childId)
                }
            })
        }

        val multiChildActive = store.isMultiChildEffective()
        val activeChild = if (multiChildActive) store.getActiveChildProfile() else null
        val childrenArr = JSONArray()
        if (multiChildActive) {
            val profiles = com.tjz.padguard.security.ChildFaceStore.get(context).getProfiles()
            val perChildMap = report.perChildTotals(profiles.map { it.id to it.name }).associateBy { it.childId }
            val allAllowedRules = store.getAllRules().values
                .filter { it.allowedInLauncher && it.packageName != context.packageName }
                .sortedWith(compareBy({ catMap[it.categoryId]?.sortOrder ?: 99 }, { it.sortOrder }, { it.appLabel }))
            profiles.forEach { profile ->
                val summary = perChildMap[profile.id]
                val childStates = store.getStatesForChild(profile.id)
                val policyNote = store.getChildPolicyOverride(profile.id)
                    ?.describeShort { cid -> catMap[cid]?.name }
                    .orEmpty()
                val childAppsArr = JSONArray()
                allAllowedRules.forEach { r ->
                    if (!store.isPackageBlockedForChild(profile.id, r.packageName)) {
                        val cat = catMap[r.categoryId]
                        val (eff, eval) = store.evaluateAppForChildPreview(
                            childProfile = profile,
                            rule = r,
                            category = cat,
                            childStates = childStates,
                            nowEpochSec = nowEpoch,
                            today = today,
                            minuteOfDay = minuteOfDay
                        )
                        childAppsArr.put(JSONObject().apply {
                            put("packageName", r.packageName)
                            put("label", r.appLabel)
                            put("categoryName", cat?.name ?: "未分类")
                            put("allowedNow", eval.isAllowedNow)
                            put("todayUsedMin", eval.updatedState.todayUsedSec / 60)
                            put("remainMin", eval.effectiveRemainingSec?.let { (it + 59) / 60 } ?: -1)
                            put("defaultBonusMin", (eff.singleSessionLimitSec / 60).takeIf { it > 0 } ?: 15)
                            put("dailyQuotaMin", eff.dailyQuotaSec / 60)
                        })
                    }
                }
                childrenArr.put(JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.name)
                    put("isActive", activeChild?.id == profile.id)
                    put("renewalRequired", activeChild?.id == profile.id && store.isChildFaceRenewalRequired())
                    put("todayUsageText", auditStore.formatDurationDetail(summary?.totalUsageSec ?: 0))
                    put("todayUsedMin", (summary?.totalUsageSec ?: 0) / 60)
                    put("todayLaunches", summary?.totalLaunches ?: 0)
                    put("todayBlocks", summary?.totalBlocks ?: 0)
                    put("policyNote", policyNote)
                    put("apps", childAppsArr)
                })
            }
        }

        return JSONObject().apply {
            put("ok", true)
            put("deviceModel", "${Build.BRAND} ${Build.MODEL}".trim())
            put("appVersion", "v$verName")
            put("appVersionCode", verCode)
            put("capabilities", JSONArray(listOf("homework_mode", "device_freeze", "single_focus", "exclude_shared_bonus", "lan_peers", "pending_bonus_approval", "multi_child_quotas", "multi_child_reports", "clear_active_child")))
            put("protectionTier", tier.name)
            put("protectionLabel", when (tier) {
                KioskController.ProtectionTier.ENTERPRISE_STRONG -> "企业级强力锁定"
                KioskController.ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY -> "轻量辅助守护"
                KioskController.ProtectionTier.NOT_READY -> "尚未就绪"
            })
            put("guardMode", store.guardMode.name)
            put("activeScenarioDesc", store.describeActiveScenario(today))
            put("multiChildActive", multiChildActive)
            put("activeChildId", activeChild?.id.orEmpty())
            put("activeChildName", activeChild?.name.orEmpty())
            put("childRenewalRequired", store.isChildFaceRenewalRequired())
            put("children", childrenArr)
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
            val pendingArr = JSONArray()
            val allRulesMap = store.getAllRules()
            store.getPendingBonusRequests(nowEpoch).forEach { pr ->
                val verifiedRule = allRulesMap[pr.packageName]
                if (verifiedRule != null && verifiedRule.allowedInLauncher && pr.packageName != context.packageName) {
                    val remainMin = ((pr.expiresAtEpochSec - nowEpoch + 59L) / 60L).toInt().coerceAtLeast(1)
                    val rawLabel = verifiedRule.appLabel.ifBlank { pr.appLabel }
                    val displayLabel = if (pr.childName.isNotBlank()) "${pr.childName} · $rawLabel" else rawLabel
                    pendingArr.put(JSONObject().apply {
                        put("requestId", pr.requestId)
                        put("packageName", pr.packageName)
                        put("label", displayLabel)
                        put("minutes", pr.requestedMinutes)
                        put("todayUsedMin", pr.todayUsedMinutes)
                        put("remainValidMin", remainMin)
                    })
                }
            }
            put("pendingBonusRequests", pendingArr)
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
        val rawTargetChildId = req.optString("targetChildId", "").trim()
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = context.packageName,
            targetPackageName = pkg,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = store.isDeviceFrozenEffective(now),
            requireNotFrozen = true
        )
        val rule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> return errorJson(targetCheck.reason)
        }
        val effectiveChild = if (store.isMultiChildEffective()) {
            val profiles = com.tjz.padguard.security.ChildFaceStore.get(context).getProfiles()
            if (rawTargetChildId.isNotEmpty()) {
                profiles.firstOrNull { it.id == rawTargetChildId }
                    ?: return errorJson("未找到指定的孩子档案，请刷新控制台后重试")
            } else {
                store.getActiveChildProfile()
                    ?: profiles.singleOrNull()
                    ?: return errorJson("平板当前未刷脸认领使用人，请先在控制台上方点击选择要加时的孩子")
            }
        } else null
        if (effectiveChild != null && store.isPackageBlockedForChild(effectiveChild.id, pkg)) {
            return errorJson("该应用已对「${effectiveChild.name}」设为专属禁用，请先在家长设置调整该孩子的专属配额")
        }
        val label = rule.appLabel.ifBlank { pkg }
        store.grantTemporaryBonus(
            packageName = pkg,
            minutes = minutes,
            nowEpochSec = now,
            today = LocalDate.now(),
            excludeFromShared = excludeShared,
            targetChildId = effectiveChild?.id
        )
        // 若存在该应用的待批单，放行后顺带清理，避免控制台重复显示
        store.getPendingBonusRequests(now)
            .firstOrNull {
                it.packageName == pkg &&
                    (effectiveChild == null || it.childId.isBlank() || it.childId == effectiveChild.id)
            }
            ?.let { store.consumePendingBonusRequest(it.requestId, now) }

        val childTag = if (effectiveChild != null) "（${effectiveChild.name}）" else ""
        AuditLogStore.get(context).logEvent(
            type = AuditEventType.POLICY_CHANGE,
            title = "远程临时加时$childTag「$label」+${minutes}分",
            detail = if (excludeShared) "通过远程控制台放行（不计入共享时间）" else "通过远程控制台放行",
            packageName = pkg,
            childId = effectiveChild?.id.orEmpty(),
            childName = effectiveChild?.name.orEmpty()
        )
        KioskController.syncEnforcementPolicies(context)
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已为$childTag「$label」临时放行 $minutes 分钟" + if (excludeShared) "（不计入共享时间）" else "")
        }
    }

    private fun handleSetBonusRemaining(context: Context, req: JSONObject): JSONObject {
        val pkg = req.optString("packageName", "").trim()
        val rawMinutes = req.optInt("minutes", -1)
        if (rawMinutes < 0) {
            return errorJson("请提供有效的目标分钟数（0 表示清零收回，1~180 表示设为指定分钟）")
        }
        val minutes = rawMinutes.coerceIn(0, 180)
        val excludeShared = req.optBoolean("excludeShared", false)
        val rawTargetChildId = req.optString("targetChildId", "").trim()
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = context.packageName,
            targetPackageName = pkg,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = store.isDeviceFrozenEffective(now),
            requireNotFrozen = minutes > 0
        )
        val rule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> return errorJson(targetCheck.reason)
        }
        val effectiveChild = if (store.isMultiChildEffective()) {
            val profiles = com.tjz.padguard.security.ChildFaceStore.get(context).getProfiles()
            if (rawTargetChildId.isNotEmpty()) {
                profiles.firstOrNull { it.id == rawTargetChildId }
                    ?: return errorJson("未找到指定的孩子档案，请刷新控制台后重试")
            } else {
                store.getActiveChildProfile()
                    ?: profiles.singleOrNull()
                    ?: return errorJson("平板当前未刷脸认领使用人，请先在控制台上方点击选择目标孩子")
            }
        } else null
        if (minutes > 0 && effectiveChild != null && store.isPackageBlockedForChild(effectiveChild.id, pkg)) {
            return errorJson("该应用已对「${effectiveChild.name}」设为专属禁用，请先在家长设置调整该孩子的专属配额")
        }
        val label = rule.appLabel.ifBlank { pkg }
        store.setExactTemporaryBonusMinutes(
            packageName = pkg,
            minutes = minutes,
            nowEpochSec = now,
            today = LocalDate.now(),
            excludeFromShared = excludeShared,
            targetChildId = effectiveChild?.id
        )
        if (minutes > 0) {
            store.getPendingBonusRequests(now)
                .firstOrNull {
                    it.packageName == pkg &&
                        (effectiveChild == null || it.childId.isBlank() || it.childId == effectiveChild.id)
                }
                ?.let { store.consumePendingBonusRequest(it.requestId, now) }
        }
        val childTag = if (effectiveChild != null) "（${effectiveChild.name}）" else ""
        AuditLogStore.get(context).logEvent(
            type = AuditEventType.POLICY_CHANGE,
            title = if (minutes > 0) {
                "远程设时长$childTag「$label」=${minutes}分"
            } else {
                "远程清零$childTag「$label」临时加时"
            },
            detail = if (minutes > 0) {
                if (excludeShared) "通过远程控制台精确设为 ${minutes} 分钟（不计入共享时间）" else "通过远程控制台精确设为 ${minutes} 分钟"
            } else {
                "通过远程控制台立即清零收回临时加时"
            },
            packageName = pkg,
            childId = effectiveChild?.id.orEmpty(),
            childName = effectiveChild?.name.orEmpty()
        )
        KioskController.syncEnforcementPolicies(context)
        if (minutes == 0) {
            com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(context)
        }
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put(
                "message",
                if (minutes > 0) {
                    "已将$childTag「$label」剩余时长设为 $minutes 分钟" + if (excludeShared) "（不计入共享时间）" else ""
                } else {
                    "已清零收回$childTag「$label」的临时时长"
                }
            )
        }
    }

    private fun handleGetWxBonusRequest(context: Context, req: JSONObject): JSONObject {
        val requestId = req.optString("requestId", "").trim()
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        if (store.isDeviceFrozenEffective(now)) {
            return errorJson("当前设备处于整机停用锁状态，请先在控制台解除整机停用后再审批")
        }
        val matched = PendingBonusRequestLedger.findActiveById(
            store.getPendingBonusRequests(now),
            requestId,
            now
        ) ?: return errorJson("该解锁申请已处理或已过期（超过 15 分钟自动失效）")

        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = context.packageName,
            targetPackageName = matched.packageName,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = false,
            requireNotFrozen = true
        )
        val rule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> return errorJson(targetCheck.reason)
        }
        val reqChildId = matched.childId.takeIf { it.isNotBlank() } ?: store.getActiveChildProfile()?.id
        if (!reqChildId.isNullOrBlank() && store.isPackageBlockedForChild(reqChildId, matched.packageName)) {
            return errorJson("该应用已对该孩子设为专属禁用，请先在家长设置调整该孩子的专属配额")
        }
        val remainMin = ((matched.expiresAtEpochSec - now + 59L) / 60L).toInt().coerceAtLeast(1)
        val rawLabel = rule.appLabel.ifBlank { matched.appLabel }
        val displayLabel = if (matched.childName.isNotBlank()) "${matched.childName} · $rawLabel" else rawLabel
        return JSONObject().apply {
            put("ok", true)
            put("requestId", matched.requestId)
            put("deviceModel", "${Build.BRAND} ${Build.MODEL}".trim())
            put("label", displayLabel)
            put("todayUsedMin", matched.todayUsedMinutes)
            put("remainValidMin", remainMin)
            put("defaultMinutes", 10)
        }
    }

    private fun handleApproveBonusRequest(context: Context, req: JSONObject): JSONObject {
        val requestId = req.optString("requestId", "").trim()
        val overrideMin = req.optInt("minutes", 10)
        val excludeShared = req.optBoolean("excludeShared", true)
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        if (store.isDeviceFrozenEffective(now)) {
            return errorJson("当前设备处于整机停用锁状态，请先解除整机停用后再审批放行")
        }
        val matched = store.consumePendingBonusRequest(requestId, now)
            ?: return errorJson("该解锁申请已处理或已过期（超过 15 分钟自动失效）")

        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = context.packageName,
            targetPackageName = matched.packageName,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = false,
            requireNotFrozen = true
        )
        val rule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> return errorJson(targetCheck.reason)
        }
        val reqChildId = matched.childId.takeIf { it.isNotBlank() } ?: store.getActiveChildProfile()?.id
        if (!reqChildId.isNullOrBlank() && store.isPackageBlockedForChild(reqChildId, matched.packageName)) {
            return errorJson("该应用已对该孩子设为专属禁用，无法审批放行")
        }
        val finalMinutes = (if (overrideMin > 0) overrideMin else 10).coerceIn(5, 180)
        val rawLabel = rule.appLabel.ifBlank { matched.appLabel }
        val childPrefix = if (matched.childName.isNotBlank()) "（${matched.childName}）" else ""
        store.grantTemporaryBonus(
            packageName = matched.packageName,
            minutes = finalMinutes,
            nowEpochSec = now,
            today = LocalDate.now(),
            excludeFromShared = excludeShared,
            targetChildId = matched.childId.takeIf { it.isNotBlank() }
        )
        AuditLogStore.get(context).logEvent(
            type = AuditEventType.POLICY_CHANGE,
            title = "家长同意申请$childPrefix「$rawLabel」+${finalMinutes}分",
            detail = if (excludeShared) "通过远程审批放行（不计入共享时间）" else "通过远程审批放行",
            packageName = matched.packageName,
            childId = matched.childId,
            childName = matched.childName
        )
        KioskController.syncEnforcementPolicies(context)
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put("label", rawLabel)
            put("minutes", finalMinutes)
            put("message", "已同意并放行$childPrefix「$rawLabel」$finalMinutes 分钟")
        }
    }

    private fun handleRejectBonusRequest(context: Context, req: JSONObject): JSONObject {
        val requestId = req.optString("requestId", "").trim()
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        val removed = store.consumePendingBonusRequest(requestId, now)
            ?: return errorJson("该申请已处理或已过期")
        val childPrefix = if (removed.childName.isNotBlank()) "（${removed.childName}）" else ""
        AuditLogStore.get(context).logEvent(
            type = AuditEventType.POLICY_CHANGE,
            title = "家长拒绝解锁申请$childPrefix「${removed.appLabel}」",
            detail = "家长未同意本次微信临时解锁申请",
            packageName = removed.packageName,
            childId = removed.childId,
            childName = removed.childName
        )
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "已拒绝$childPrefix「${removed.appLabel}」的解锁申请")
        }
    }

    private fun handleClearActiveChild(context: Context): JSONObject {
        val store = PolicyStore.get(context)
        if (!store.isMultiChildEffective()) {
            return errorJson("当前未开启多孩子独立计时模式")
        }
        val prev = store.getActiveChildProfile()
        store.setActiveChild(null)
        AuditLogStore.get(context).logEvent(
            type = AuditEventType.UNLOCK_MODE,
            title = if (prev != null) "远程结束「${prev.name}」本次使用" else "远程重置刷脸认领状态",
            detail = "通过远程控制台强制重锁，下次使用需重新刷脸识别",
            childId = prev?.id.orEmpty(),
            childName = prev?.name.orEmpty()
        )
        KioskController.syncEnforcementPolicies(context)
        if (store.isKioskLockedMode) {
            KioskController.launchKidsLauncherFromBackground(context)
        }
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put(
                "message",
                if (prev != null) "已结束「${prev.name}」本次使用，平板已重锁等待刷脸" else "平板已处于待刷脸认领状态"
            )
        }
    }

    private fun notifyRuntimeTick(context: Context) {
        runCatching {
            val intent = android.content.Intent(com.tjz.padguard.service.UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
                .setPackage(context.packageName)
            context.sendBroadcast(intent)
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
        com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(context)
        notifyRuntimeTick(context)
        return JSONObject().apply {
            put("ok", true)
            put("message", "今日情景已切换为：$desc")
        }
    }

    private fun handleSetSingleFocus(context: Context, req: JSONObject): JSONObject {
        val pkg = req.optString("packageName", "").trim()
        val unlimited = req.optBoolean("unlimited", true)
        val store = PolicyStore.get(context)
        val now = System.currentTimeMillis() / 1000L
        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = context.packageName,
            targetPackageName = pkg,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = store.isDeviceFrozenEffective(now),
            requireNotFrozen = true
        )
        val rule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> return errorJson(targetCheck.reason)
        }
        val label = rule.appLabel.ifBlank { pkg }
        store.enableSingleAppFocus(pkg, label, unlimited)
        AuditLogStore.get(context).logEvent(
            AuditEventType.POLICY_CHANGE,
            "远程开启单应用专注：$label",
            if (unlimited) "本次不限时专注" else "按原规则计时",
            pkg
        )
        KioskController.syncEnforcementPolicies(context)
        com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(context)
        val curFg = com.tjz.padguard.service.UsageMonitorService.currentForegroundPackage()
        if (store.isKioskLockedMode && curFg != pkg) {
            KioskController.launchKidsLauncherFromBackground(context)
        }
        notifyRuntimeTick(context)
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
        notifyRuntimeTick(context)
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
            if (enabled) "通过远程控制台一键锁住除「学习」外全部应用，并清零旧临时加时" else "通过远程控制台恢复正常分类规则"
        )
        KioskController.syncEnforcementPolicies(context)
        if (enabled) {
            com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(context)
            if (store.isKioskLockedMode) {
                KioskController.launchKidsLauncherFromBackground(context)
            }
        }
        notifyRuntimeTick(context)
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
            com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(context)
            if (store.isKioskLockedMode) {
                KioskController.launchKidsLauncherFromBackground(context)
            }
            notifyRuntimeTick(context)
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
            notifyRuntimeTick(context)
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
        if (!RemoteAccessPolicy.isAllowedRemoteGuardMode(mode)) {
            return errorJson("安全限制：永久解开管控仅限在设备本机验证家长密码后开启")
        }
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
