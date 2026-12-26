package com.tjz.padguard.service

import android.app.KeyguardManager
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
import com.tjz.padguard.engine.CompanionDependencyPolicy
import com.tjz.padguard.engine.ForegroundPackageTracker
import com.tjz.padguard.engine.ObservedUsageEvent
import com.tjz.padguard.engine.TickSchedulerState
import com.tjz.padguard.engine.UsageEventKind
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.MqttRemoteClient
import com.tjz.padguard.remote.WeChatIlinkBotClient
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.CrashGuardHandler
import com.tjz.padguard.security.ParentAuthSessionManager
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
    private val tickScheduler = TickSchedulerState()
    private val foregroundTracker = ForegroundPackageTracker()
    private var lastPolicySyncEpochSec: Long = 0L
    private var lastRelockAttemptEpochSec: Long = 0L
    private var lastDailyReportCheckEpochSec: Long = 0L
    private var lastEnforcedBlockPkg: String? = null
    private var lastEnforcedBlockElapsedMs: Long = 0L
    private var lastAllowedForegroundPkg: String? = null
    private var lastAllowedForegroundLabel: String = ""
    private var lastAllowedForegroundElapsedMs: Long = 0L
    private val updateCheckInFlight = AtomicBoolean(false)

    // 详尽会话追踪状态（用于每日报表与时间轴审计，支持多孩子精准分片）
    private var trackedSessionPkg: String? = null
    private var trackedSessionLabel: String = ""
    private var trackedSessionCatId: String = ""
    private var trackedSessionCatName: String = "未分类"
    private var trackedSessionChildId: String = ""
    private var trackedSessionChildName: String = ""
    private var trackedSessionDateKey: String = ""
    private var trackedSessionStartEpochSec: Long = 0L
    private var trackedSessionDurationSec: Int = 0
    private var trackedSessionPersistedSec: Int = 0
    private var lastBlockedLogKey: String = ""
    private var lastBlockedLogEpochSec: Long = 0L

    private data class PendingImmediateBlock(
        val pkg: String,
        val appLabel: String,
        val categoryId: String,
        val categoryName: String,
        val reason: BlockReason?
    )

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    val nowEl = SystemClock.elapsedRealtime()
                    flushTrackedSession(System.currentTimeMillis() / 1000L)
                    activeForegroundPkg = null
                    foregroundTracker.onScreenOff()
                    PolicyStore.get(this@UsageMonitorService).onMultiChildScreenOff(nowEl)
                    // 临时解锁回桌面后息屏立即恢复受控锁定，彻底堵住家长忘切回青芽的免密锁屏漏洞
                    KioskController.relockFromTemporaryDesktopOnScreenOff(this@UsageMonitorService)
                    tickScheduler.onTickStep(nowEl, isInteractive = false)
                    // 息屏后切入 5 秒低频自愈心跳而非彻底停止调度，彻底消除亮屏广播竞态导致计时永久停摆
                    scheduleIdleHeartbeat()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val nowEl = SystemClock.elapsedRealtime()
                    val store = PolicyStore.get(this@UsageMonitorService)
                    val expired = store.checkMultiChildLeaseTick(nowEl, isInteractive = true)
                    if (expired) {
                        KioskController.syncEnforcementPolicies(this@UsageMonitorService)
                        sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(packageName))
                    }
                    // 亮屏/解锁二次兜底：若已处于受控锁定但系统尚未拉起 LockTask，立即拉回青芽桌面
                    if (store.isKioskLockedMode &&
                        !KioskController.isParentExemptNow() &&
                        !ParentAuthSessionManager.global.isEmergencyRecoveryWindowActive(nowEl) &&
                        !KioskController.isInLockTaskMode(this@UsageMonitorService)
                    ) {
                        KioskController.syncEnforcementPolicies(this@UsageMonitorService)
                        KioskController.launchKidsLauncherFromBackground(this@UsageMonitorService)
                    }
                    startTickLoop()
                }
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val pm = getSystemService(PowerManager::class.java)
            val isInteractive = pm?.isInteractive == true
            val nowElapsedMs = SystemClock.elapsedRealtime()
            if (isInteractive) {
                val deltaSec = tickScheduler.onTickStep(nowElapsedMs, isInteractive = true)
                runCatching {
                    onOneSecondTick(deltaSec = deltaSec, nowElapsedMs = nowElapsedMs, isInteractive = true)
                }.onFailure { e ->
                    CrashLogStore.get(this@UsageMonitorService)
                        .recordException(this@UsageMonitorService, "CAUGHT", Thread.currentThread().name, e)
                }
            } else {
                tickScheduler.onTickStep(nowElapsedMs, isInteractive = false)
                // 息屏心跳期满 15 秒立即吊销多孩子活跃身份并提前挂起受控应用，亮屏瞬间零窗口泄漏
                if (PolicyStore.get(this@UsageMonitorService)
                        .checkMultiChildLeaseTick(nowElapsedMs, isInteractive = false)
                ) {
                    KioskController.syncEnforcementPolicies(this@UsageMonitorService)
                    sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(packageName))
                }
            }
            val nextDelayMs = tickScheduler.nextScheduleDelayMs(isInteractive)
            mainHandler.postDelayed(this, nextDelayMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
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
        activeInstance = this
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
        if (activeInstance === this) {
            activeInstance = null
        }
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

    private fun scheduleIdleHeartbeat() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, TickSchedulerState.IDLE_HEARTBEAT_INTERVAL_MS)
    }

    private fun stopTickLoop() {
        mainHandler.removeCallbacks(tickRunnable)
    }

    private fun onOneSecondTick(deltaSec: Int, nowElapsedMs: Long, isInteractive: Boolean) {
        val store = PolicyStore.get(this)
        val nowMs = System.currentTimeMillis()
        val nowEpochSec = nowMs / 1000L
        if (store.checkMultiChildLeaseTick(nowElapsedMs, isInteractive)) {
            flushTrackedSession(nowEpochSec)
            KioskController.syncEnforcementPolicies(this)
            sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(packageName))
        }
        store.consumePreRenewalWarningSec(nowElapsedMs, isInteractive)?.let { remSec ->
            val childName = store.getActiveChildProfile()?.name ?: "小朋友"
            Toast.makeText(
                this,
                "「$childName」约 ${remSec} 秒后将进行眨眼身份复核，请留意保存进度",
                Toast.LENGTH_LONG
            ).show()
        }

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
        val km = getSystemService(KeyguardManager::class.java)
        val isKeyguardLocked = km?.isKeyguardLocked == true
        val fgPkg = resolveCurrentForegroundPackage(
            nowWallMs = nowMs,
            nowElapsedMs = nowElapsedMs,
            hasUsagePerm = hasUsagePerm,
            isInteractive = isInteractive,
            isKeyguardLocked = isKeyguardLocked
        )
        activeForegroundPkg = fgPkg
        val rules = store.getAllRules()
        val categoryMap = store.getCategoryMap()
        val companionParentRule = if (fgPkg != null && rules[fgPkg]?.isCompanionDependency == true) {
            CompanionDependencyPolicy.resolveEffectiveCompanionParent(
                companionPkg = fgPkg,
                preferredParentPkg = lastAllowedForegroundPkg,
                rules = rules
            )
        } else {
            null
        }
        val auditTargetPkg = companionParentRule?.packageName ?: fgPkg

        // 即使处于解锁状态也持续记录每日使用时长与启动/退出日志（伴生组件统一归账至宿主主应用，与管控账本口径一致）
        if (hasUsagePerm || auditTargetPkg != null) {
            updateAuditSessionTracking(auditTargetPkg, rules, categoryMap, nowEpochSec, deltaSec)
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
        val inEmergencyCallNow = OemCompatibility.isInActiveSystemCallOrEmergencyGrace(this, nowElapsedMs) ||
            (fgPkg != null && OemCompatibility.isActiveCallOrEmergencyDialAllowed(this, fgPkg, nowElapsedMs))

        // LockTask 异常掉出自动自愈守护（锁屏未解锁、急救逃生页 90s 前台窗口期与紧急通话中暂停拉回抢焦，绝不卡死急救与 110/120）
        if (store.isKioskLockedMode &&
            !isKeyguardLocked &&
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

        if (!hasUsagePerm && fgPkg == null) return

        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val tickSnapshot = store.snapshotStatesForTick()
        val states = tickSnapshot.states.toMutableMap()
        val changedEntries = linkedMapOf<String, AppRuntimeState>()
        val previousSnapshots = linkedMapOf<String, AppRuntimeState?>()
        var needPolicyResync = (nowEpochSec - lastPolicySyncEpochSec) >= 5L
        val tickedStateKeys = mutableSetOf<String>()
        val singleFocus = store.getSingleAppFocus()
        var pendingBlock: PendingImmediateBlock? = null

        // 1. 先处理当前前台受控应用（包含已在上方解析的伴生依赖归账至主应用、以及单应用专注目标即使未事先加入 rules）
        val fgRule = fgPkg?.let { pkg ->
            companionParentRule ?: rules[pkg] ?: if (singleFocus.active && pkg == singleFocus.packageName) {
                AppRule(packageName = pkg, appLabel = singleFocus.appLabel, allowedInLauncher = true)
            } else null
        }
        val isCompanionActiveNow = companionParentRule != null
        if (fgPkg != null && fgPkg != packageName && fgRule != null && (fgRule.allowedInLauncher || (singleFocus.active && fgPkg == singleFocus.packageName))) {
            val (stateKey, eval) = store.evaluateApp(
                rule = fgRule,
                category = categoryMap[fgRule.categoryId],
                states = states,
                nowEpochSec = nowEpochSec,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = true,
                deltaSec = deltaSec
            )
            tickedStateKeys.add(stateKey)
            val prevState = states[stateKey]
            if (eval.updatedState != prevState) {
                previousSnapshots.putIfAbsent(stateKey, prevState)
                states[stateKey] = eval.updatedState
                changedEntries[stateKey] = eval.updatedState
            }
            val nextFgAppBonus = eval.updatedAppBonusState
            if (nextFgAppBonus != null && stateKey != fgRule.packageName) {
                val prevAppBonus = states[fgRule.packageName]
                if (nextFgAppBonus != prevAppBonus) {
                    previousSnapshots.putIfAbsent(fgRule.packageName, prevAppBonus)
                    states[fgRule.packageName] = nextFgAppBonus
                    changedEntries[fgRule.packageName] = nextFgAppBonus
                }
            }
            if ((prevState?.cooldownUntilEpochSec ?: 0L) > 0L && eval.updatedState.cooldownUntilEpochSec == 0L) {
                needPolicyResync = true
            }
            if (eval.isAllowedNow && !eval.justTriggeredFuse && !isCompanionActiveNow && fgRule.allowedInLauncher) {
                lastAllowedForegroundPkg = fgRule.packageName
                lastAllowedForegroundLabel = fgRule.appLabel.ifBlank { resolveAppLabel(fgRule.packageName, rules) }
                lastAllowedForegroundElapsedMs = nowElapsedMs
            }
            // 不限时网课零遮拦：isUnlimitedAndFree 时绝不弹提醒、绝不拦截
            if (!eval.isUnlimitedAndFree && eval.shouldWarnHeadsUp && eval.effectiveRemainingSec != null) {
                issueHeadsUpWarning(fgRule.appLabel, eval.effectiveRemainingSec)
            }
            if (!eval.isAllowedNow || eval.justTriggeredFuse) {
                needPolicyResync = true
                pendingBlock = PendingImmediateBlock(
                    pkg = fgRule.packageName,
                    appLabel = fgRule.appLabel,
                    categoryId = fgRule.categoryId,
                    categoryName = categoryMap[fgRule.categoryId]?.name ?: "未分类",
                    reason = eval.blockReason
                )
            }
        }

        // 2. 处理非前台应用（更新合并窗口空闲重置、冷却到期解封与独立临时加时过期/入睡清零）
        for ((pkg, rule) in rules) {
            if (pkg == packageName || pkg == fgPkg) continue
            val stateKey = store.stateKeyFor(rule, categoryMap[rule.categoryId])
            val alreadyTickedBucket = stateKey in tickedStateKeys
            val hasSeparatePersistedBonus = stateKey != pkg && states[pkg]?.hasAnyPersistedBonusFields() == true
            if (alreadyTickedBucket && !hasSeparatePersistedBonus) continue
            tickedStateKeys.add(stateKey)

            val prevState = states[stateKey]
            val prevSeparateBonus = if (stateKey != pkg) states[pkg] else null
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
            if (!alreadyTickedBucket && eval.updatedState != prevState) {
                previousSnapshots.putIfAbsent(stateKey, prevState)
                states[stateKey] = eval.updatedState
                changedEntries[stateKey] = eval.updatedState
                if (prevState?.hasAnyPersistedBonusFields() == true && !eval.updatedState.hasAnyPersistedBonusFields()) {
                    needPolicyResync = true
                }
            }
            val nextBgAppBonus = eval.updatedAppBonusState
            if (nextBgAppBonus != null && stateKey != pkg) {
                if (nextBgAppBonus != prevSeparateBonus) {
                    previousSnapshots.putIfAbsent(pkg, prevSeparateBonus)
                    states[pkg] = nextBgAppBonus
                    changedEntries[pkg] = nextBgAppBonus
                    if (prevSeparateBonus?.hasAnyPersistedBonusFields() == true && !nextBgAppBonus.hasAnyPersistedBonusFields()) {
                        needPolicyResync = true
                    }
                }
            }
            if (!alreadyTickedBucket && (prevState?.cooldownUntilEpochSec ?: 0L) > 0L && eval.updatedState.cooldownUntilEpochSec == 0L) {
                needPolicyResync = true
            }
        }

        // 3. P0+P1 原子先落盘（局部增量合并，不覆盖并发加时/重置），确保随后的策略同步与挂起读取到最新冷却状态
        var committed = true
        if (changedEntries.isNotEmpty()) {
            committed = store.commitTickStates(
                baseResetGeneration = tickSnapshot.resetGeneration,
                changedEntries = changedEntries,
                previousSnapshots = previousSnapshots,
                expectedStorageKey = tickSnapshot.storageKey
            )
            if (committed) {
                sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(packageName))
            }
        }

        var policySyncedDuringBlock = false

        // 4. 若触发受控应用到点/冷却拦截，确认未在并发瞬间被重置或加时后，立即挂起并 BAL 安全拉起遮罩
        if (pendingBlock != null) {
            val stillBlocked = if (!committed && fgRule != null) {
                val (_, recheck) = store.evaluateApp(
                    rule = fgRule,
                    category = categoryMap[fgRule.categoryId],
                    states = store.getAllStates(),
                    nowEpochSec = nowEpochSec,
                    today = today,
                    minuteOfDay = minuteOfDay,
                    isForegroundTick = false,
                    deltaSec = 0
                )
                !recheck.isAllowedNow
            } else {
                true
            }
            if (stillBlocked) {
                enforceImmediateBlock(
                    pkg = pendingBlock.pkg,
                    appLabel = pendingBlock.appLabel,
                    categoryId = pendingBlock.categoryId,
                    categoryName = pendingBlock.categoryName,
                    reason = pendingBlock.reason,
                    nowElapsedMs = nowElapsedMs
                )
                policySyncedDuringBlock = true
                lastPolicySyncEpochSec = nowEpochSec
            }
        }

        // 5. 非白名单 / 整机停用 / 单应用专注锁定拦截（伴生依赖已在上方归属主应用评估，此处跳过重复拦截）
        val isSingleFocusTarget = singleFocus.active && fgPkg == singleFocus.packageName
        val isFrozenNow = store.isDeviceFrozenEffective(nowEpochSec)
        val clockPkg = if (!isFrozenNow) store.resolveEffectiveClockPackage(this) else null
        val isAllowedClockApp = !singleFocus.active && !isFrozenNow && !clockPkg.isNullOrBlank() && fgPkg == clockPkg
        if (pendingBlock == null &&
            fgPkg != null &&
            fgPkg != packageName &&
            !isCompanionActiveNow &&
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
            val recentSourcePkg = if (
                reason is BlockReason.NotAllowlisted &&
                !lastAllowedForegroundPkg.isNullOrBlank() &&
                lastAllowedForegroundPkg != fgPkg &&
                (nowElapsedMs - lastAllowedForegroundElapsedMs) <= 20_000L
            ) {
                lastAllowedForegroundPkg.orEmpty()
            } else {
                ""
            }
            val recentSourceLabel = if (recentSourcePkg.isNotBlank()) lastAllowedForegroundLabel else ""
            enforceImmediateBlock(
                pkg = fgPkg,
                appLabel = label,
                categoryId = rules[fgPkg]?.categoryId ?: "",
                categoryName = categoryMap[rules[fgPkg]?.categoryId]?.name ?: "未开放",
                reason = reason,
                nowElapsedMs = nowElapsedMs,
                sourcePkg = recentSourcePkg,
                sourceLabel = recentSourceLabel
            )
            policySyncedDuringBlock = true
            lastPolicySyncEpochSec = nowEpochSec
        }

        if (needPolicyResync && !policySyncedDuringBlock) {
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
        val candidates = store.resolveUpdateManifestCandidates()
        if (candidates.isEmpty()) return
        if (activeForegroundPkg != packageName) return
        if ((nowEpochSec - store.lastUpdateCheckEpochSec) < UPDATE_CHECK_INTERVAL_SEC) return
        if (!updateCheckInFlight.compareAndSet(false, true)) return

        store.lastUpdateCheckEpochSec = nowEpochSec
        Thread {
            try {
                val updater = SilentApkUpdater(applicationContext)
                val check = updater.checkUpdateWithFallbacks(candidates)
                if (check is SilentApkUpdater.CheckResult.HasUpdate) {
                    updater.downloadAndCommitInstall(info = check.info, onStatus = {})
                }
            } finally {
                updateCheckInFlight.set(false)
            }
        }.start()
    }

    private fun resolveCurrentForegroundPackage(
        nowWallMs: Long,
        nowElapsedMs: Long,
        hasUsagePerm: Boolean,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean
    ): String? {
        if (hasUsagePerm) {
            val usm = getSystemService(UsageStatsManager::class.java)
            if (usm != null) {
                val beginMs = foregroundTracker.computeUsageQueryBeginMs(nowWallMs)
                val events = runCatching { usm.queryEvents(beginMs, nowWallMs) }.getOrNull()
                if (events != null) {
                    val observed = ArrayList<ObservedUsageEvent>()
                    val event = UsageEvents.Event()
                    while (events.hasNextEvent()) {
                        events.getNextEvent(event)
                        val kind = when (event.eventType) {
                            UsageEvents.Event.ACTIVITY_RESUMED -> UsageEventKind.ACTIVITY_RESUMED
                            UsageEvents.Event.KEYGUARD_SHOWN -> UsageEventKind.KEYGUARD_SHOWN
                            UsageEvents.Event.KEYGUARD_HIDDEN -> UsageEventKind.KEYGUARD_HIDDEN
                            UsageEvents.Event.SCREEN_NON_INTERACTIVE -> UsageEventKind.SCREEN_NON_INTERACTIVE
                            UsageEvents.Event.SCREEN_INTERACTIVE -> UsageEventKind.SCREEN_INTERACTIVE
                            else -> null
                        }
                        if (kind != null) {
                            observed.add(
                                ObservedUsageEvent(
                                    eventTimeWallMs = event.timeStamp,
                                    kind = kind,
                                    packageName = event.packageName
                                )
                            )
                        }
                    }
                    foregroundTracker.onUsageEventsBatch(
                        events = observed,
                        nowWallMs = nowWallMs,
                        nowElapsedMs = nowElapsedMs,
                        isInteractive = isInteractive,
                        isKeyguardLocked = isKeyguardLocked,
                        transientOverlayPackages = OemCompatibility.getVerifiedTransientSystemOverlayPackages(this)
                    )
                }
            }
        }
        return foregroundTracker.resolveCurrentForeground(
            ownPackage = packageName,
            nowElapsedMs = nowElapsedMs,
            isInteractive = isInteractive,
            isKeyguardLocked = isKeyguardLocked
        )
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
        reason: BlockReason?,
        nowElapsedMs: Long,
        sourcePkg: String = "",
        sourceLabel: String = ""
    ) {
        if (pkg == lastEnforcedBlockPkg && (nowElapsedMs - lastEnforcedBlockElapsedMs) < ENFORCE_RETRY_COOLDOWN_MS) {
            return
        }
        lastEnforcedBlockPkg = pkg
        lastEnforcedBlockElapsedMs = nowElapsedMs

        val nowEpoch = System.currentTimeMillis() / 1000L
        flushTrackedSession(nowEpoch)
        KioskController.syncEnforcementPolicies(this)

        val reasonText = when (reason) {
            is BlockReason.DeviceFrozen ->
                "设备已开启「整机停用锁」，所有应用（含学习）已暂停，仅保留紧急呼叫，需家长手动解开"
            is BlockReason.ChildFaceRequired ->
                "已开启多孩子独立计时，请先在青芽桌面刷脸识别当前是哪位小朋友"
            is BlockReason.ChildFaceRenewalRequired ->
                "「${reason.childName}」已连续使用满 ${reason.renewalMinutes} 分钟，请眨眼复核身份以继续使用"
            is BlockReason.ChildAppRestricted ->
                "家长已将此应用对「${reason.childName}」设为禁用；如换其他孩子使用请刷脸切换"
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

        val store = PolicyStore.get(this)
        val activeChild = if (store.isMultiChildEffective() && !store.isChildFaceCheckInRequired()) {
            store.getActiveChildProfile()
        } else null
        val dedupKey = "${activeChild?.id.orEmpty()}:$pkg:${reason?.javaClass?.simpleName}"
        if (dedupKey != lastBlockedLogKey || (nowEpoch - lastBlockedLogEpochSec) >= 5L) {
            lastBlockedLogKey = dedupKey
            lastBlockedLogEpochSec = nowEpoch
            AuditLogStore.get(this).recordAppBlocked(
                packageName = pkg,
                appLabel = appLabel,
                categoryId = categoryId,
                categoryName = categoryName,
                reasonDesc = reasonText,
                nowEpochSec = nowEpoch,
                childId = activeChild?.id.orEmpty(),
                childName = activeChild?.name.orEmpty()
            )
        }

        KioskController.launchKidsLauncherMaskFromBackground(
            context = this,
            pkg = pkg,
            appLabel = appLabel,
            reasonText = reasonText,
            sourcePkg = sourcePkg,
            sourceLabel = sourceLabel
        )
    }

    private fun updateAuditSessionTracking(
        fgPkg: String?,
        rules: Map<String, AppRule>,
        categoryMap: Map<String, com.tjz.padguard.policy.CategoryConfig>,
        nowEpochSec: Long,
        deltaSec: Int
    ) {
        val store = PolicyStore.get(this)
        // 多孩子模式下处于待刷脸认领或待眨眼复核遮罩期间，不计入任何孩子的有效使用时长
        if (store.isAnyChildFaceActionRequired()) {
            flushTrackedSession(nowEpochSec)
            return
        }
        val activeChild = if (store.isMultiChildEffective()) store.getActiveChildProfile() else null
        val curChildId = activeChild?.id.orEmpty()
        val curChildName = activeChild?.name.orEmpty()

        val isTrackableApp = fgPkg != null &&
            fgPkg != packageName &&
            !OemCompatibility.isSystemHomePackage(this, fgPkg) &&
            !isSystemEssentialPackage(fgPkg)

        if (!isTrackableApp) {
            flushTrackedSession(nowEpochSec)
            return
        }

        val todayDateKey = LocalDate.now().toString()
        if (trackedSessionPkg != null && trackedSessionDateKey.isNotEmpty() && trackedSessionDateKey != todayDateKey) {
            // 跨自然日午夜 00:00 自动切分昨日与今日会话分片，保证每日报表与管控日限口径严格对齐
            flushTrackedSession(nowEpochSec)
        }

        if (fgPkg == trackedSessionPkg && curChildId == trackedSessionChildId) {
            if (deltaSec > 0) {
                trackedSessionDurationSec += deltaSec
                if (curChildName.isNotBlank()) {
                    trackedSessionChildName = curChildName
                }
                if ((trackedSessionDurationSec - trackedSessionPersistedSec) >= SESSION_CHECKPOINT_INTERVAL_SEC) {
                    AuditLogStore.get(this).checkpointAppSession(
                        packageName = trackedSessionPkg.orEmpty(),
                        appLabel = trackedSessionLabel,
                        categoryId = trackedSessionCatId,
                        categoryName = trackedSessionCatName,
                        startEpochSec = trackedSessionStartEpochSec,
                        nowEpochSec = nowEpochSec,
                        durationSec = trackedSessionDurationSec,
                        previouslyPersistedSec = trackedSessionPersistedSec,
                        childId = trackedSessionChildId,
                        childName = trackedSessionChildName
                    )
                    trackedSessionPersistedSec = trackedSessionDurationSec
                }
            }
            return
        }

        // 前台应用切换或中途刷脸切换孩子：先结算上一段归属分片，再开启新归属分片
        flushTrackedSession(nowEpochSec)
        val pkg = fgPkg!!
        val label = resolveAppLabel(pkg, rules)
        val catId = rules[pkg]?.categoryId.orEmpty()
        val catName = categoryMap[catId]?.name ?: if (rules[pkg]?.allowedInLauncher == true) "未分类" else "系统/未分组"

        trackedSessionPkg = pkg
        trackedSessionLabel = label
        trackedSessionCatId = catId
        trackedSessionCatName = catName
        trackedSessionChildId = curChildId
        trackedSessionChildName = curChildName
        trackedSessionDateKey = todayDateKey
        trackedSessionStartEpochSec = nowEpochSec
        trackedSessionDurationSec = deltaSec.coerceAtLeast(1)
        trackedSessionPersistedSec = 0

        AuditLogStore.get(this).recordAppLaunch(
            packageName = pkg,
            appLabel = label,
            categoryId = catId,
            categoryName = catName,
            nowEpochSec = nowEpochSec,
            childId = curChildId,
            childName = curChildName
        )
    }

    private fun flushTrackedSession(endEpochSec: Long) {
        val pkg = trackedSessionPkg ?: return
        val dur = trackedSessionDurationSec
        val prevPersisted = trackedSessionPersistedSec
        val start = trackedSessionStartEpochSec
        val label = trackedSessionLabel
        val catId = trackedSessionCatId
        val catName = trackedSessionCatName
        val childId = trackedSessionChildId
        val childName = trackedSessionChildName

        trackedSessionPkg = null
        trackedSessionDateKey = ""
        trackedSessionDurationSec = 0
        trackedSessionPersistedSec = 0
        trackedSessionStartEpochSec = 0L
        trackedSessionChildId = ""
        trackedSessionChildName = ""

        if (dur > 0) {
            AuditLogStore.get(this).recordAppSessionEnd(
                packageName = pkg,
                appLabel = label,
                categoryId = catId,
                categoryName = catName,
                startEpochSec = start,
                endEpochSec = maxOf(endEpochSec, start + dur),
                durationSec = dur,
                childId = childId,
                childName = childName,
                previouslyPersistedSec = prevPersisted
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
        val nowSec = System.currentTimeMillis() / 1000L
        val needMqttForWeChat = WeChatOfficialPushClient.canChildRequestBonus(this) ||
            store.getPendingBonusRequests(nowSec).isNotEmpty()
        if ((mqttCfg.enabled || needMqttForWeChat) && mqttCfg.host.isBlank().not()) {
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
        private const val ENFORCE_RETRY_COOLDOWN_MS = 1_500L
        private const val SESSION_CHECKPOINT_INTERVAL_SEC = 60

        @Volatile
        private var activeInstance: UsageMonitorService? = null

        fun start(context: Context, forceRelockLauncher: Boolean = false) {
            val intent = Intent(context, UsageMonitorService::class.java).apply {
                if (forceRelockLauncher) {
                    putExtra(EXTRA_FORCE_RELOCK_LAUNCHER, true)
                }
            }
            context.startForegroundService(intent)
        }

        /** 轻量保活：服务已在进程内运行时直接唤醒计时循环，否则拉起前台服务 */
        fun ensureRunning(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.startTickLoop()
            } else {
                runCatching { start(context.applicationContext, forceRelockLauncher = false) }
            }
        }

        fun notifyOwnLauncherResumed(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.foregroundTracker.onOwnLauncherResumed(SystemClock.elapsedRealtime())
                inst.startTickLoop()
            } else {
                runCatching { start(context.applicationContext, forceRelockLauncher = false) }
            }
        }

        fun notifyLauncherAppLaunched(context: Context, targetPkg: String) {
            val inst = activeInstance
            if (inst != null) {
                inst.foregroundTracker.onLauncherAppLaunched(targetPkg, SystemClock.elapsedRealtime())
                inst.startTickLoop()
            } else {
                runCatching { start(context.applicationContext, forceRelockLauncher = false) }
            }
        }

        fun notifyAccessibilityWindowChanged(
            pkg: String?,
            className: String?,
            ownPackage: String,
            activeImePkg: String?,
            isImeSystemOrNoLauncher: Boolean,
            isImeOverlayWindow: Boolean = false,
            isVerifiedTransientSystemOverlay: Boolean = false
        ) {
            activeInstance?.foregroundTracker?.onAccessibilityWindowChanged(
                pkg = pkg,
                className = className,
                ownPackage = ownPackage,
                activeImePkg = activeImePkg,
                isImeSystemOrNoLauncher = isImeSystemOrNoLauncher,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                isImeOverlayWindow = isImeOverlayWindow,
                isVerifiedTransientSystemOverlay = isVerifiedTransientSystemOverlay
            )
        }

        fun syncLanRemoteServer(context: Context) {
            runCatching { start(context, forceRelockLauncher = false) }
        }

        fun currentForegroundPackage(): String? = activeInstance?.activeForegroundPkg

        /**
         * 模式或策略刚切换时立即触发一次前台重检与踢出（deltaSec = 0，不重复扣时）：
         * - 清除 1.5s 拦截防抖冷却，确保新模式立刻对当前前台应用生效；
         * - 广播刷新桌面状态，若前台应用已不再允许则立即同步挂起并拉回桌面/遮罩。
         */
        fun triggerImmediateEnforcement(context: Context) {
            val inst = activeInstance
            if (inst != null) {
                inst.mainHandler.post {
                    inst.lastEnforcedBlockPkg = null
                    inst.lastEnforcedBlockElapsedMs = 0L
                    inst.lastPolicySyncEpochSec = 0L
                    val pm = inst.getSystemService(PowerManager::class.java)
                    val isInteractive = pm?.isInteractive == true
                    val nowElapsedMs = SystemClock.elapsedRealtime()
                    if (isInteractive) {
                        runCatching {
                            inst.onOneSecondTick(
                                deltaSec = 0,
                                nowElapsedMs = nowElapsedMs,
                                isInteractive = true
                            )
                        }.onFailure { e ->
                            CrashLogStore.get(inst)
                                .recordException(inst, "CAUGHT", Thread.currentThread().name, e)
                        }
                    }
                    inst.sendBroadcast(Intent(ACTION_RUNTIME_STATE_TICK).setPackage(inst.packageName))
                }
            } else {
                runCatching { start(context.applicationContext, forceRelockLauncher = false) }
            }
        }
    }
}
