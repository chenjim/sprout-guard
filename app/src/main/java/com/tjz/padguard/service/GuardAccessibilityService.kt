package com.tjz.padguard.service

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.kiosk.EssentialPackagePolicy
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.VolumeComboEscapeDetector
import com.tjz.padguard.ui.BlockOverlayActivity
import java.time.LocalDate
import java.time.LocalTime

class GuardAccessibilityService : AccessibilityService() {

    private var edgeGestureManager: EdgeGestureOverlayManager? = null
    private val keyHandler = Handler(Looper.getMainLooper())
    private var lastInterceptAtMs: Long = 0L
    private val volumeEscapeDetector = VolumeComboEscapeDetector(VolumeComboEscapeDetector.DEFAULT_HOLD_MS)
    private val escapeTimerRunnable = Runnable {
        if (volumeEscapeDetector.checkTimerElapsed(SystemClock.elapsedRealtime())) {
            KioskController.launchEmergencyRecovery(this, "物理双音量键同时长按 5 秒触发紧急逃生")
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        activeInstance = this
        edgeGestureManager = EdgeGestureOverlayManager(this).also { it.syncState() }
        KioskController.syncNavigationMode(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        edgeGestureManager?.onConfigurationChanged(newConfig)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownEdgeGestures()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownEdgeGestures()
        super.onDestroy()
    }

    private fun teardownEdgeGestures() {
        keyHandler.removeCallbacks(escapeTimerRunnable)
        volumeEscapeDetector.reset()
        isServiceConnected = false
        if (activeInstance === this) {
            activeInstance = null
        }
        edgeGestureManager?.destroy()
        edgeGestureManager = null
        // 无障碍服务被关闭或系统重启掉线时，立刻回退底部安全两键，确保绝不卡死在子应用内
        KioskController.syncNavigationMode(this)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null) {
            val isUp = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
            val isDown = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            if (isUp || isDown) {
                val now = SystemClock.elapsedRealtime()
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        val fired = volumeEscapeDetector.onKeyDown(isUp, isDown, now)
                        if (fired) {
                            keyHandler.removeCallbacks(escapeTimerRunnable)
                            KioskController.launchEmergencyRecovery(this, "物理双音量键同时长按 5 秒触发紧急逃生")
                        } else if (volumeEscapeDetector.isBothHeld()) {
                            keyHandler.removeCallbacks(escapeTimerRunnable)
                            keyHandler.postDelayed(escapeTimerRunnable, VolumeComboEscapeDetector.DEFAULT_HOLD_MS)
                        }
                    }
                    KeyEvent.ACTION_UP -> {
                        volumeEscapeDetector.onKeyUp(isUp, isDown)
                        keyHandler.removeCallbacks(escapeTimerRunnable)
                    }
                }
            }
        }
        // 不拦截常规单按音量键，保持系统音量调节完全正常
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString()

        // 读取触发事件的交互窗口层级（TYPE_INPUT_METHOD = 2 软键盘层、TYPE_SYSTEM = 3 系统层、TYPE_APPLICATION = 1 应用层）
        val eventWindowType: Int? = runCatching {
            val targetId = event.windowId
            if (targetId >= 0) {
                windows?.firstOrNull { it.id == targetId }?.type
            } else {
                null
            }
        }.getOrNull()

        val activeIme = OemCompatibility.resolveActiveDefaultImePackage(this)
        val enabledImes = OemCompatibility.resolveEnabledImePackages(this)
        val imeLauncherClasses = if (pkg in enabledImes) {
            OemCompatibility.resolveLauncherActivityClassNames(this, pkg)
        } else {
            emptySet()
        }
        val isImeOverlay = EssentialPackagePolicy.isImeOverlayWindow(
            pkg = pkg,
            className = cls,
            windowType = eventWindowType,
            enabledImePackages = enabledImes,
            imeLauncherActivityClasses = imeLauncherClasses
        )
        val isSystemOrA11yWindowLayer =
            eventWindowType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                eventWindowType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        val isTransientSysOverlay = isSystemOrA11yWindowLayer ||
            OemCompatibility.isVerifiedTransientSystemOverlay(this, pkg)

        val isImeSystemOrNoLauncher = if (!activeIme.isNullOrBlank() && pkg == activeIme) {
            val isSys = OemCompatibility.isSystemAppPackage(this, pkg)
            val hasLauncher = runCatching {
                packageManager.getLaunchIntentForPackage(pkg) != null
            }.getOrDefault(false)
            isSys || !hasLauncher
        } else {
            false
        }

        // P0 多源前台感知：软键盘与系统瞬态浮层在追踪器内直接透明跳过，绝不抢占或卡死底层宿主应用（如小红书/微信/游戏）的计时
        UsageMonitorService.notifyAccessibilityWindowChanged(
            pkg = pkg,
            className = cls,
            ownPackage = packageName,
            activeImePkg = activeIme,
            isImeSystemOrNoLauncher = isImeSystemOrNoLauncher,
            isImeOverlayWindow = isImeOverlay,
            isVerifiedTransientSystemOverlay = isTransientSysOverlay
        )

        if (pkg == packageName || isImeOverlay || isTransientSysOverlay) return

        val store = PolicyStore.get(this)
        if (!store.isGuardActive || KioskController.isParentExemptNow()) return

        if (KioskController.isDeviceOwner(this) && KioskController.isInLockTaskMode(this)) {
            return
        }

        if (OemCompatibility.isSensitiveSettingsOrInstaller(this, pkg)) {
            triggerLightweightIntercept(
                pkg = pkg,
                label = "系统设置",
                reason = "受控模式下访问系统设置或应用安装器需家长验证"
            )
            return
        }

        val nowElapsedMs = SystemClock.elapsedRealtime()
        // VULN-05：严格校验 FLAG_SYSTEM 核心组件与活跃紧急通话，彻底删除子串模糊白名单
        if (OemCompatibility.isForegroundExemptEssentialPackage(this, pkg) ||
            OemCompatibility.isSystemHomePackage(this, pkg) ||
            OemCompatibility.isActiveCallOrEmergencyDialAllowed(this, pkg, nowElapsedMs)
        ) {
            return
        }
        val hasLauncherEntry = runCatching {
            packageManager.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
        if (!hasLauncherEntry) return

        val nowEpoch = System.currentTimeMillis() / 1000L
        val isFrozenNow = store.isDeviceFrozenEffective(nowEpoch)
        // 允许已绑定的时钟应用（整机停用态除外）
        if (!isFrozenNow && store.clockAppEnabled && pkg == store.resolveEffectiveClockPackage(this)) return

        val rule = store.getAllRules()[pkg]
        val appLabel = rule?.appLabel?.takeIf { it.isNotBlank() } ?: runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            ai.loadLabel(packageManager).toString()
        }.getOrDefault(pkg)

        if (isFrozenNow) {
            triggerLightweightIntercept(
                pkg = pkg,
                label = appLabel,
                reason = "设备已开启「整机停用锁」，仅支持紧急呼叫，需家长手动解开"
            )
            return
        }

        if (rule == null || !rule.allowedInLauncher) {
            triggerLightweightIntercept(
                pkg = pkg,
                label = appLabel,
                reason = "「$appLabel」未在家长白名单中，请回到青芽守护桌面使用已开放应用"
            )
            return
        }

        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val cat = store.getCategoryMap()[rule.categoryId]
        val (_, eval) = store.evaluateApp(
            rule = rule,
            category = cat,
            states = store.getAllStates(),
            nowEpochSec = nowEpoch,
            today = today,
            minuteOfDay = nowTime.hour * 60 + nowTime.minute,
            isForegroundTick = false,
            deltaSec = 0
        )
        if (!eval.isAllowedNow) {
            val reasonText = when (val r = eval.blockReason) {
                is BlockReason.DeviceFrozen -> "设备已开启「整机停用锁」，仅支持紧急呼叫，需家长手动解开"
                is BlockReason.ChildFaceRequired -> "已开启多孩子独立计时，请先刷脸识别当前使用的小朋友"
                is BlockReason.ChildFaceRenewalRequired -> "「${r.childName}」已连续使用满 ${r.renewalMinutes} 分钟，请眨眼复核身份后继续使用"
                is BlockReason.ChildAppRestricted -> "家长已将此应用对「${r.childName}」设为禁用；如换人请在桌面刷脸切换"
                is BlockReason.ScheduleBlocked -> "当前日期已禁止使用此分类（如工作日不许玩）"
                is BlockReason.SleepTime -> "当前处于睡眠保护时段（${r.windowDesc}），请早点休息"
                is BlockReason.InCooldown -> "休息冷却中，还需等待 ${(r.remainingCooldownSec + 59) / 60} 分钟"
                is BlockReason.DailyQuotaExhausted -> "今日可用时长已满 ${r.quotaSec / 60} 分钟，明天 00:00 重置"
                is BlockReason.SharedPoolExhausted -> "「${r.poolName}」今日合计额度已用完"
                is BlockReason.OutsideTimeWindow -> "当前不在允许时段（开放时段：${r.allowedDesc}）"
                is BlockReason.HomeworkStudyOnly -> "写作业专注中，当前仅开放「学习」分类应用"
                is BlockReason.SingleAppFocusOnly -> "当前单应用专注中，仅允许使用「${r.focusAppLabel}」"
                else -> "当前应用暂不可用，请返回青芽守护桌面"
            }
            triggerLightweightIntercept(pkg = pkg, label = appLabel, reason = reasonText)
        }
    }

    private fun triggerLightweightIntercept(pkg: String, label: String, reason: String) {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastInterceptAtMs < 600L) return
        lastInterceptAtMs = nowMs

        performGlobalAction(GLOBAL_ACTION_HOME)
        val intercept = Intent(this, BlockOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(BlockOverlayActivity.EXTRA_PACKAGE_NAME, pkg)
            putExtra(BlockOverlayActivity.EXTRA_APP_LABEL, label)
            putExtra(BlockOverlayActivity.EXTRA_REASON_TEXT, reason)
        }
        val optsBundle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }.toBundle()
        } else {
            null
        }
        val launchedViaPi = runCatching {
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getActivity(this, 9003, intercept, piFlags, optsBundle)
            pi.send()
            true
        }.getOrDefault(false)
        if (!launchedViaPi) {
            runCatching {
                if (optsBundle != null) startActivity(intercept, optsBundle) else startActivity(intercept)
            }.onFailure {
                runCatching { startActivity(intercept) }
            }
        }
    }

    override fun onInterrupt() = Unit

    companion object {
        @Volatile
        var isServiceConnected: Boolean = false
            private set

        @Volatile
        private var activeInstance: GuardAccessibilityService? = null

        fun isEdgeGestureReady(context: Context): Boolean {
            return isServiceConnected && PolicyStore.get(context).edgeGestureInLockedMode
        }

        fun refreshOverlayState() {
            activeInstance?.edgeGestureManager?.syncState()
        }

        /** 主动执行系统 HOME 动作踢出当前前台应用（作为后台拉起受控桌面的无障碍兜底） */
        fun requestGoHome(): Boolean {
            val svc = activeInstance ?: return false
            return runCatching {
                svc.performGlobalAction(GLOBAL_ACTION_HOME)
            }.getOrDefault(false)
        }

        private val SENSITIVE_SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.miui.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }
}
