package com.tjz.padguard.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.tjz.padguard.PadGuardApp
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.MqttRemoteClient
import com.tjz.padguard.remote.WeChatIlinkBotClient
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.CrashGuardHandler
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.ui.BlockOverlayActivity
import com.tjz.padguard.ui.KidsLauncherActivity
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicBoolean

class UsageMonitorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lanRemoteServer: LanRemoteServer? = null
    private var mqttRemoteClient: MqttRemoteClient? = null
    private var ilinkBotClient: WeChatIlinkBotClient? = null
    private var activeForegroundPkg: String? = null
    private var lastQueryEndMs: Long = 0L
    private var lastPolicySyncEpochSec: Long = 0L
    private var lastRelockAttemptEpochSec: Long = 0L
    private var lastDailyReportCheckEpochSec: Long = 0L
    private val updateCheckInFlight = AtomicBoolean(false)

    // 详尽会话追踪状态（用于每日报表与时间轴审计）
    private var trackedSessionPkg: String? = null
    private var trackedSessionLabel: String = ""
    private var trackedSessionCatId: String = ""
    private var trackedSessionCatName: String = "未分类"
    private var trackedSessionStartEpochSec: Long = 0L
    private var trackedSessionDurationSec: Int = 0
    private var lastBlockedLogKey: String = ""
    private var lastBlockedLogEpochSec: Long = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    flushTrackedSession(System.currentTimeMillis() / 1000L)
                    activeForegroundPkg = null
                    stopTickLoop()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    startTickLoop()
                }
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val pm = getSystemService(PowerManager::class.java)
            if (pm?.isInteractive == true) {
                runCatching {
                    onOneSecondTick()
                }.onFailure { e ->
                    CrashLogStore.get(this@UsageMonitorService)
                        .recordException(this@UsageMonitorService, "CAUGHT", Thread.currentThread().name, e)
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        promoteToForeground()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
        AuditLogStore.get(this).pruneOldLogs(60L)
        syncLanRemoteServerLocked()
        startTickLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        syncLanRemoteServerLocked()
        startTickLoop()
        if (intent?.getBooleanExtra(EXTRA_FORCE_RELOCK_LAUNCHER, false) == true) {
            val store = PolicyStore.get(this)
            if (store.isKioskLockedMode && !KioskController.isParentExemptNow()) {
                KioskController.syncEnforcementPolicies(this)
                KioskController.launchKidsLauncherFromBackground(this)
                // 延迟 1.2 秒二次校验：防止覆盖安装刚完成时系统桌面尚未切稳导致首次拉起丢失
                mainHandler.postDelayed({
                    if (PolicyStore.get(this).isKioskLockedMode &&
                        !KioskController.isParentExemptNow() &&
                        !KioskController.isInLockTaskMode(this)
                    ) {
                        KioskController.syncEnforcementPolicies(this)
                        KioskController.launchKidsLauncherFromBackground(this)
                    }
                }, 1200L)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        lanRemoteServer?.stop()
        lanRemoteServer = null
        mqttRemoteClient?.stop()
        mqttRemoteClient = null
        ilinkBotClient?.stop()
        ilinkBotClient = null
        flushTrackedSession(System.currentTimeMillis() / 1000L)
        stopTickLoop()
        runCatching { unregisterReceiver(screenReceiver) }
        if (PolicyStore.get(this).isKioskLockedMode) {
            CrashGuardHandler.scheduleCrashAutoRecovery(this, delayMs = 2000L)
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (PolicyStore.get(this).isKioskLockedMode) {
            CrashGuardHandler.scheduleCrashAutoRecovery(this, delayMs = 1200L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground() {
        val launchIntent = Intent(this, KidsLauncherActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, PadGuardApp.CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_sprout)
            .setContentTitle("青芽守护 · 专注控时守护中")
            .setContentText("正在精准管理单次使用时长与护眼休息冷却")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID_MONITOR,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID_MONITOR, notification)
        }
    }

    private fun startTickLoop() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    private fun stopTickLoop() {
        mainHandler.removeCallbacks(tickRunnable)
    }

    private fun onOneSecondTick() {
        val store = PolicyStore.get(this)
        val nowMs = System.currentTimeMillis()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val nowEpochSec = nowMs / 1000L

        // VULN-13：轻量辅助模式/非锁死场景下的系统时钟人为跳变（调表）检测
        val clockDriftSec = store.checkSystemClockTamper(nowMs, nowElapsedMs)
        if (clockDriftSec != null) {
            val directionText = if (clockDriftSec > 0) "向后快进 ${clockDriftSec} 秒" else "向前回拨 ${kotlin.math.abs(clockDriftSec)} 秒"
            AuditLogStore.get(this).logEvent(
                AuditEventType.PERM_ACTION,
                "检测到系统时间异常跳变",
                "系统挂钟相对单调时钟发生突变（$directionText）"
            )
            WeChatOfficialPushClient.sendSecurityAlertAsync(
                this,
                alertKey = "clock_tamper",
                title = "检测到设备系统时间被异常修改",
                detail = "系统时间瞬间$directionText，疑似尝试调表绕过时段或配额管控"
            )
        }

        val hasUsagePerm = KioskController.hasUsageStatsPermission(this)
        val fgPkg = if (hasUsagePerm) resolveCurrentForegroundPackage(nowMs) else null
        val rules = store.getAllRules()
        val categoryMap = store.getCategoryMap()

        // 即使处于解锁状态也持续记录每日使用时长与启动/退出日志，确保家长报表完整不漏记
        if (hasUsagePerm) {
            updateAuditSessionTracking(fgPkg, rules, categoryMap, nowEpochSec)
        }

        // VULN-02：若家长跳转外部系统设置的 3 分钟维护窗口刚刚到期，立即拉回受控桌面重锁
        if (ParentAuthSessionManager.global.consumeExpiredExternalGraceRelock(nowElapsedMs) &&
            store.isKioskLockedMode
        ) {
            KioskController.syncEnforcementPolicies(this)
            KioskController.launchKidsLauncherFromBackground(this)
            return
        }

        if (!store.isGuardActive || KioskController.isParentExemptNow()) {
            return
        }

        val inEmergencyRecovery = ParentAuthSessionManager.global.isEmergencyRecoveryWindowActive(nowElapsedMs)
        val inEmergencyCallNow = fgPkg != null && OemCompatibility.isActiveCallOrEmergencyDialAllowed(this, fgPkg, nowElapsedMs)

        // LockTask 异常掉出自动自愈守护（急救逃生页 90s 前台窗口期与紧急通话中暂停拉回抢焦，绝不卡死急救与 110/120）
        if (store.isKioskLockedMode &&
            KioskController.isDeviceOwner(this) &&
            !KioskController.isInLockTaskMode(this) &&
            !inEmergencyRecovery &&
            !inEmergencyCallNow &&
            (nowEpochSec - lastRelockAttemptEpochSec) >= 2L
        ) {
            lastRelockAttemptEpochSec = nowEpochSec
            KioskController.syncEnforcementPolicies(this)
            KioskController.launchKidsLauncherFromBackground(this)
            return
        }

        // 每 12 小时静默检查一次自动更新（仅在停留在主桌面时触发，避免打断学习）
        maybeRunBackgroundSilentUpdate(store, nowEpochSec)

        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        maybeSendDailyWechatReport(store, nowEpochSec, today, nowTime)

        if (!hasUsagePerm) return

        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val states = store.getAllStates().toMutableMap()
        var stateMutated = false
        var needPolicyResync = (nowEpochSec - lastPolicySyncEpochSec) >= 5L
        val tickedStateKeys = mutableSetOf<String>()
        val singleFocus = store.getSingleAppFocus()

        // 1. 先处理当前前台受控应用（包含单应用专注目标即使未事先加入 rules）
        val fgRule = fgPkg?.let { pkg ->
            rules[pkg] ?: if (singleFocus.active && pkg == singleFocus.packageName) {
                AppRule(packageName = pkg, appLabel = singleFocus.appLabel, allowedInLauncher = true)
            } else null
        }
        if (fgPkg != null && fgPkg != packageName && fgRule != null) {
            val (stateKey, eval) = store.evaluateApp(
                rule = fgRule,
                category = categoryMap[fgRule.categoryId],
                states = states,
                nowEpochSec = nowEpochSec,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = true,
                deltaSec = 1
            )
            tickedStateKeys.add(stateKey)
            val prevState = states[stateKey]
            if (eval.updatedState != prevState) {
                states[stateKey] = eval.updatedState
                stateMutated = true
            }
            if ((prevState?.cooldownUntilEpochSec ?: 0L) > 0L && eval.updatedState.cooldownUntilEpochSec == 0L) {
                needPolicyResync = true
            }
            // 不限时网课零遮拦：isUnlimitedAndFree 时绝不弹提醒、绝不拦截
            if (!eval.isUnlimitedAndFree && eval.shouldWarnHeadsUp && eval.effectiveRemainingSec != null) {
                issueHeadsUpWarning(fgRule.appLabel, eval.effectiveRemainingSec)
            }
            if (!eval.isAllowedNow || eval.justTriggeredFuse) {
                needPolicyResync = true
                enforceImmediateBlock(fgPkg, fgRule.appLabel, fgRule.categoryId, categoryMap[fgRule.categoryId]?.name ?: "未分类", eval.blockReason)
            }
        }

        // 2. 处理非前台应用（更新合并窗口空闲重置与冷却到期解封）
        for ((pkg, rule) in rules) {
            if (pkg == packageName || pkg == fgPkg) continue
            val stateKey = store.stateKeyFor(rule, categoryMap[rule.categoryId])
            if (stateKey in tickedStateKeys) continue
            tickedStateKeys.add(stateKey)

            val prevState = states[stateKey]
            val (_, eval) = store.evaluateApp(
                rule = rule,
                category = categoryMap[rule.categoryId],
                states = states,
                nowEpochSec = nowEpochSec,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
            if (eval.updatedState != prevState) {
                states[stateKey] = eval.updatedState
                stateMutated = true
            }
            if ((prevState?.cooldownUntilEpochSec ?: 0L) > 0L && eval.updatedState.cooldownUntilEpochSec == 0L) {
                needPolicyResync = true
            }
        }

        val systemHomePkg = KioskController.getSystemHomePackageName(this)
        val allowSystemHomeNow = store.guardMode == GuardMode.TEMP_DESKTOP_KEEP_GUARD &&
            (OemCompatibility.isSystemHomePackage(this, fgPkg) || (systemHomePkg != null && fgPkg == systemHomePkg))

        val isSingleFocusTarget = singleFocus.active && fgPkg == singleFocus.packageName
        val isFrozenNow = store.isDeviceFrozenEffective(nowEpochSec)
        val clockPkg = if (!isFrozenNow) store.resolveEffectiveClockPackage(this) else null
        val isAllowedClockApp = !singleFocus.active && !isFrozenNow && !clockPkg.isNullOrBlank() && fgPkg == clockPkg
        if (fgPkg != null &&
            fgPkg != packageName &&
            !allowSystemHomeNow &&
            !isSystemEssentialPackage(fgPkg) &&
            !inEmergencyCallNow &&
            !isSingleFocusTarget &&
            !isAllowedClockApp &&
            (isFrozenNow || singleFocus.active || rules[fgPkg]?.allowedInLauncher != true)
        ) {
            val label = resolveAppLabel(fgPkg, rules)
            val reason = when {
                isFrozenNow -> BlockReason.DeviceFrozen
                singleFocus.active -> BlockReason.SingleAppFocusOnly(singleFocus.appLabel)
                else -> BlockReason.NotAllowlisted
            }
            enforceImmediateBlock(fgPkg, label, rules[fgPkg]?.categoryId ?: "", categoryMap[rules[fgPkg]?.categoryId]?.name ?: "未开放", reason)
        }

        if (stateMutated) {
            store.saveStates(states)
            sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(packageName))
        }

        if (needPolicyResync) {
            lastPolicySyncEpochSec = nowEpochSec
            KioskController.syncEnforcementPolicies(this)
        }
    }

    private fun maybeSendDailyWechatReport(
        store: PolicyStore,
        nowEpochSec: Long,
        today: LocalDate,
        nowTime: LocalTime
    ) {
        if ((nowEpochSec - lastDailyReportCheckEpochSec) < 30L) return
        lastDailyReportCheckEpochSec = nowEpochSec
        val wxCfg = store.getWeChatPushConfig()
        if (!wxCfg.isAnyPushChannelActive() || !wxCfg.notifyDailyReport) return
        val todayKey = today.toString()
        if (wxCfg.lastDailyReportDate == todayKey) return
        val nowMin = nowTime.hour * 60 + nowTime.minute
        val targetMin = wxCfg.dailyReportHour.coerceIn(0, 23) * 60 + wxCfg.dailyReportMinute.coerceIn(0, 59)
        if (nowMin < targetMin) return

        // 先落盘标记当日已触发，避免 30 秒后重复推送
        store.saveWeChatPushConfig(wxCfg.copy(lastDailyReportDate = todayKey))
        WeChatOfficialPushClient.sendDailyReportAsync(applicationContext, todayKey, manual = false)
    }

    private fun maybeRunBackgroundSilentUpdate(store: PolicyStore, nowEpochSec: Long) {
        if (!store.autoSilentUpdateEnabled) return
        if (!KioskController.isDeviceOwner(this)) return
        val url = store.updateManifestUrl
        if (url.isBlank()) return
        if (activeForegroundPkg != packageName) return
        if ((nowEpochSec - store.lastUpdateCheckEpochSec) < UPDATE_CHECK_INTERVAL_SEC) return
        if (!updateCheckInFlight.compareAndSet(false, true)) return

        store.lastUpdateCheckEpochSec = nowEpochSec
        Thread {
            try {
                val updater = SilentApkUpdater(applicationContext)
                val check = updater.checkUpdate(url)
                if (check is SilentApkUpdater.CheckResult.HasUpdate) {
                    updater.downloadAndCommitInstall(info = check.info, onStatus = {})
                }
            } finally {
                updateCheckInFlight.set(false)
            }
        }.start()
    }

    private fun resolveCurrentForegroundPackage(nowMs: Long): String? {
        val usm = getSystemService(UsageStatsManager::class.java) ?: return activeForegroundPkg
        val beginMs = if (lastQueryEndMs in (nowMs - 15_000L)..nowMs) {
            lastQueryEndMs - 500L
        } else {
            nowMs - 10_000L
        }
        lastQueryEndMs = nowMs

        val events = usm.queryEvents(beginMs, nowMs) ?: return activeForegroundPkg
        val event = UsageEvents.Event()
        var latestMoveTs = -1L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.timeStamp < latestMoveTs) continue
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    latestMoveTs = event.timeStamp
                    activeForegroundPkg = event.packageName
                }
                UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    latestMoveTs = event.timeStamp
                    activeForegroundPkg = null
                }
            }
        }
        return activeForegroundPkg
    }

    private fun issueHeadsUpWarning(appLabel: String, remainingSec: Int) {
        val msg = "「$appLabel」本次还剩 ${TimeFormatters.formatRemainShort(remainingSec)}，请提前保存进度"
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        AuditLogStore.get(this).logEvent(
            AuditEventType.WARNING_SHOWN,
            "到期前提醒「$appLabel」",
            msg
        )

        val nm = getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(this, PadGuardApp.CHANNEL_HEADS_UP)
            .setSmallIcon(R.drawable.ic_stat_sprout)
            .setContentTitle("青芽守护 · 即将进入休息时间")
            .setContentText(msg)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID_HEADS_UP, notif)
    }

    private fun enforceImmediateBlock(
        pkg: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        reason: BlockReason?
    ) {
        val nowEpoch = System.currentTimeMillis() / 1000L
        flushTrackedSession(nowEpoch)
        activeForegroundPkg = null
        KioskController.syncEnforcementPolicies(this)

        val reasonText = when (reason) {
            is BlockReason.DeviceFrozen ->
                "设备已开启「整机停用锁」，所有应用（含学习）已暂停，仅保留紧急呼叫，需家长手动解开"
            is BlockReason.ScheduleBlocked ->
                "当前日期已禁止使用此分类（如工作日不许玩），需家长临时放行"
            is BlockReason.HomeworkStudyOnly ->
                "当前处于「写作业专注模式」，仅开放「学习」分类应用"
            is BlockReason.SingleAppFocusOnly ->
                "当前处于「单应用专注锁定」模式，仅允许使用「${reason.focusAppLabel}」"
            is BlockReason.SleepTime ->
                "当前为睡眠休息时间（${reason.windowDesc}），早点休息吧；如需紧急使用可输入 1 个家长 6 位口令临时放行"
            is BlockReason.InCooldown ->
                "单次使用时间已满，需休息 ${TimeFormatters.formatRemainShort(reason.remainingCooldownSec)}"
            is BlockReason.DailyQuotaExhausted ->
                "今日累计可用时长（${reason.quotaSec / 60} 分钟）已用完，明天再来吧"
            is BlockReason.SharedPoolExhausted ->
                "「${reason.poolName}」今日合计上限（${reason.limitSec / 60} 分钟）已用满，明天再来吧"
            is BlockReason.OutsideTimeWindow ->
                "当前不在开放时段（允许时段：${reason.allowedDesc}）"
            else ->
                "该应用当前未开放使用"
        }

        val dedupKey = "$pkg:${reason?.javaClass?.simpleName}"
        if (dedupKey != lastBlockedLogKey || (nowEpoch - lastBlockedLogEpochSec) >= 5L) {
            lastBlockedLogKey = dedupKey
            lastBlockedLogEpochSec = nowEpoch
            AuditLogStore.get(this).recordAppBlocked(pkg, appLabel, categoryId, categoryName, reasonText, nowEpoch)
        }

        val maskIntent = Intent(this, KidsLauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(KidsLauncherActivity.EXTRA_MASK_PACKAGE, pkg)
            putExtra(KidsLauncherActivity.EXTRA_MASK_LABEL, appLabel)
            putExtra(KidsLauncherActivity.EXTRA_MASK_REASON, reasonText)
        }
        startActivity(maskIntent)
    }

    private fun updateAuditSessionTracking(
        fgPkg: String?,
        rules: Map<String, AppRule>,
        categoryMap: Map<String, com.tjz.padguard.policy.CategoryConfig>,
        nowEpochSec: Long
    ) {
        val isTrackableApp = fgPkg != null &&
            fgPkg != packageName &&
            !OemCompatibility.isSystemHomePackage(this, fgPkg) &&
            !isSystemEssentialPackage(fgPkg)

        if (!isTrackableApp) {
            flushTrackedSession(nowEpochSec)
            return
        }

        if (fgPkg == trackedSessionPkg) {
            trackedSessionDurationSec += 1
            return
        }

        // 前台应用切换：先结算上一段，再记录新应用启动
        flushTrackedSession(nowEpochSec)
        val pkg = fgPkg!!
        val label = resolveAppLabel(pkg, rules)
        val catId = rules[pkg]?.categoryId.orEmpty()
        val catName = categoryMap[catId]?.name ?: if (rules[pkg]?.allowedInLauncher == true) "未分类" else "系统/未分组"

        trackedSessionPkg = pkg
        trackedSessionLabel = label
        trackedSessionCatId = catId
        trackedSessionCatName = catName
        trackedSessionStartEpochSec = nowEpochSec
        trackedSessionDurationSec = 1

        AuditLogStore.get(this).recordAppLaunch(pkg, label, catId, catName, nowEpochSec)
    }

    private fun flushTrackedSession(endEpochSec: Long) {
        val pkg = trackedSessionPkg ?: return
        val dur = trackedSessionDurationSec
        val start = trackedSessionStartEpochSec
        val label = trackedSessionLabel
        val catId = trackedSessionCatId
        val catName = trackedSessionCatName

        trackedSessionPkg = null
        trackedSessionDurationSec = 0
        trackedSessionStartEpochSec = 0L

        if (dur > 0) {
            AuditLogStore.get(this).recordAppSessionEnd(
                packageName = pkg,
                appLabel = label,
                categoryId = catId,
                categoryName = catName,
                startEpochSec = start,
                endEpochSec = maxOf(endEpochSec, start + dur),
                durationSec = dur
            )
        }
    }

    private fun resolveAppLabel(pkg: String, rules: Map<String, AppRule>): String {
        rules[pkg]?.appLabel?.takeIf { it.isNotBlank() }?.let { return it }
        return runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            ai.loadLabel(packageManager).toString()
        }.getOrDefault(pkg)
    }

    private fun isSystemEssentialPackage(pkg: String): Boolean {
        return OemCompatibility.isForegroundExemptEssentialPackage(this, pkg)
    }

    private fun syncLanRemoteServerLocked() {
        val store = PolicyStore.get(this)
        if (store.lanRemoteEnabled) {
            val srv = lanRemoteServer ?: LanRemoteServer(applicationContext).also { lanRemoteServer = it }
            if (!srv.isRunning()) {
                srv.start(store.lanRemotePort)
            }
            com.tjz.padguard.remote.LanNsdDiscoveryManager.start(applicationContext, store.lanRemotePort)
        } else {
            lanRemoteServer?.stop()
            lanRemoteServer = null
            com.tjz.padguard.remote.LanNsdDiscoveryManager.stop()
        }

        val mqttCfg = store.getMqttRemoteConfig()
        if (mqttCfg.enabled && mqttCfg.host.isBlank().not()) {
            val desiredSig = "${mqttCfg.host}:${mqttCfg.tcpPort}:${mqttCfg.cmdTopic()}:${mqttCfg.e2eeKeyHex}"
            val client = mqttRemoteClient ?: MqttRemoteClient(applicationContext).also { mqttRemoteClient = it }
            if (!client.isRunning()) {
                client.start()
            } else if (client.activeConfigSignature.isNotBlank() && client.activeConfigSignature != desiredSig) {
                client.restart()
            }
        } else {
            mqttRemoteClient?.stop()
            mqttRemoteClient = null
        }

        val ilinkCfg = store.getWeChatPushConfig().ilinkBot
        if (ilinkCfg.isActive()) {
            val desiredSig = "${ilinkCfg.botToken}:${ilinkCfg.boundUserId}:${ilinkCfg.effectiveBaseUrl()}"
            val bot = ilinkBotClient ?: WeChatIlinkBotClient(applicationContext).also { ilinkBotClient = it }
            if (!bot.isRunning()) {
                bot.start()
            } else if (bot.activeConfigSignature.isNotBlank() && bot.activeConfigSignature != desiredSig) {
                bot.restart()
            }
        } else {
            ilinkBotClient?.stop()
            ilinkBotClient = null
        }
    }

    companion object {
        const val ACTION_RUNTIME_STATE_TICK = "com.tjz.padguard.ACTION_RUNTIME_STATE_TICK"
        const val EXTRA_FORCE_RELOCK_LAUNCHER = "extra_force_relock_launcher"
        private const val NOTIFICATION_ID_MONITOR = 1001
        private const val NOTIFICATION_ID_HEADS_UP = 1002
        private const val UPDATE_CHECK_INTERVAL_SEC = 12 * 3600L

        fun start(context: Context, forceRelockLauncher: Boolean = false) {
            val intent = Intent(context, UsageMonitorService::class.java).apply {
                if (forceRelockLauncher) {
                    putExtra(EXTRA_FORCE_RELOCK_LAUNCHER, true)
                }
            }
            context.startForegroundService(intent)
        }

        fun syncLanRemoteServer(context: Context) {
            runCatching { start(context, forceRelockLauncher = false) }
        }
    }
}
