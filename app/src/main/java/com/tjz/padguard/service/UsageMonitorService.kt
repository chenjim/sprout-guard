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
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.tjz.padguard.PadGuardApp
import com.tjz.padguard.R
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.BlockOverlayActivity
import com.tjz.padguard.ui.KidsLauncherActivity
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicBoolean

class UsageMonitorService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeForegroundPkg: String? = null
    private var lastQueryEndMs: Long = 0L
    private var lastPolicySyncEpochSec: Long = 0L
    private val updateCheckInFlight = AtomicBoolean(false)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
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
                onOneSecondTick()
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
        startTickLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        startTickLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        stopTickLoop()
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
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
            .setSmallIcon(R.drawable.ic_shield_logo)
            .setContentTitle("平板专注控时守护中")
            .setContentText("正在精准管理单次使用时长与休息冷却")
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
        val nowEpochSec = nowMs / 1000L

        if (!store.isGuardActive) {
            return
        }

        // 每 12 小时静默检查一次自动更新（仅在停留在主桌面时触发，避免打断学习）
        maybeRunBackgroundSilentUpdate(store, nowEpochSec)

        if (!KioskController.hasUsageStatsPermission(this)) return

        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val fgPkg = resolveCurrentForegroundPackage(nowMs)
        val rules = store.getAllRules()
        val categoryMap = store.getCategoryMap()
        val states = store.getAllStates().toMutableMap()
        var stateMutated = false
        var needPolicyResync = (nowEpochSec - lastPolicySyncEpochSec) >= 5L
        val tickedStateKeys = mutableSetOf<String>()

        // 1. 先处理当前前台受控应用（确保共享分类计时键先以 isFg=true 步进，不被同分类其它后台应用覆盖）
        val fgRule = fgPkg?.let { rules[it] }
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
                enforceImmediateBlock(fgPkg, fgRule.appLabel, eval.blockReason)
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
            (fgPkg == "com.miui.home" || (systemHomePkg != null && fgPkg == systemHomePkg))

        if (fgPkg != null &&
            fgPkg != packageName &&
            !allowSystemHomeNow &&
            !isSystemEssentialPackage(fgPkg) &&
            rules[fgPkg]?.allowedInLauncher != true
        ) {
            enforceImmediateBlock(fgPkg, fgPkg, BlockReason.NotAllowlisted)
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
                    updater.downloadAndCommitInstall(check.info) {}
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

        val nm = getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(this, PadGuardApp.CHANNEL_HEADS_UP)
            .setSmallIcon(R.drawable.ic_shield_logo)
            .setContentTitle("即将进入休息时间")
            .setContentText(msg)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID_HEADS_UP, notif)
    }

    private fun enforceImmediateBlock(pkg: String, appLabel: String, reason: BlockReason?) {
        activeForegroundPkg = null
        KioskController.syncEnforcementPolicies(this)

        val reasonText = when (reason) {
            is BlockReason.SleepTime ->
                "当前为睡眠休息时间（${reason.windowDesc}），早点休息吧；如需紧急使用可输入 1 个家长 6 位口令临时放行"
            is BlockReason.InCooldown ->
                "单次使用时间已满，需休息 ${TimeFormatters.formatRemainShort(reason.remainingCooldownSec)}"
            is BlockReason.DailyQuotaExhausted ->
                "今日累计可用时长（${reason.quotaSec / 60} 分钟）已用完，明天再来吧"
            is BlockReason.OutsideTimeWindow ->
                "当前不在开放时段（允许时段：${reason.allowedDesc}）"
            else ->
                "该应用当前未开放使用"
        }

        val blockIntent = Intent(this, BlockOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(BlockOverlayActivity.EXTRA_PACKAGE_NAME, pkg)
            putExtra(BlockOverlayActivity.EXTRA_APP_LABEL, appLabel)
            putExtra(BlockOverlayActivity.EXTRA_REASON_TEXT, reasonText)
        }
        startActivity(blockIntent)
    }

    private fun isSystemEssentialPackage(pkg: String): Boolean {
        return pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller" ||
            pkg == "com.android.documentsui" ||
            pkg == "com.google.android.documentsui" ||
            pkg == "com.android.providers.media.module" ||
            pkg == "com.android.printspooler" ||
            pkg == "com.miui.securitycenter" ||
            pkg.contains("inputmethod")
    }

    companion object {
        const val ACTION_RUNTIME_STATE_TICK = "com.tjz.padguard.ACTION_RUNTIME_STATE_TICK"
        private const val NOTIFICATION_ID_MONITOR = 1001
        private const val NOTIFICATION_ID_HEADS_UP = 1002
        private const val UPDATE_CHECK_INTERVAL_SEC = 12 * 3600L

        fun start(context: Context) {
            val intent = Intent(context, UsageMonitorService::class.java)
            context.startForegroundService(intent)
        }
    }
}
