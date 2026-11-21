package com.tjz.padguard.security

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.KidsLauncherActivity

/**
 * 家长会话安全自动退出守卫（防家长忘记退出设置页导致孩子直接接管后台）：
 * 1. 连续 5 分钟无任何交互操作，自动退出家长后台并返回青芽守护桌面（重锁受控模式）；
 * 2. 一旦锁屏 / 息屏（ACTION_SCREEN_OFF），立即结束所有家长页面并返回青芽守护桌面，唤醒后不再停留在设置页。
 */
class ParentSessionGuard(
    private val activity: Activity,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
) {
    private val handler = Handler(Looper.getMainLooper())
    private var attached = false
    private var triggered = false

    private val idleTimeoutRunnable = Runnable {
        if (!activity.isFinishing && !activity.isDestroyed) {
            val now = SystemClock.elapsedRealtime()
            val remaining = remainingIdleMs(sharedLastInteractionElapsedMs, now, idleTimeoutMs)
            if (remaining <= 0L) {
                forceExitParentSession("连续 5 分钟无操作自动退出家长设置", showToast = true)
            } else {
                scheduleIdleTimer(remaining)
            }
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                forceExitParentSession("锁屏/息屏自动退出家长设置", showToast = false)
            }
        }
    }

    fun onCreate() {
        if (attached) return
        attached = true
        triggered = false
        val now = SystemClock.elapsedRealtime()
        if (sharedLastInteractionElapsedMs == 0L || isIdleTimedOut(sharedLastInteractionElapsedMs, now, idleTimeoutMs)) {
            sharedLastInteractionElapsedMs = now
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                activity.registerReceiver(screenOffReceiver, filter)
            }
        }
    }

    /** 返回 true 表示已超时并触发自动退出，调用方无需继续刷新界面 */
    fun onResume(): Boolean {
        if (triggered) return true
        val now = SystemClock.elapsedRealtime()
        if (sharedLastInteractionElapsedMs > 0L && isIdleTimedOut(sharedLastInteractionElapsedMs, now, idleTimeoutMs)) {
            forceExitParentSession("离开超过 5 分钟自动退出家长设置", showToast = true)
            return true
        }
        sharedLastInteractionElapsedMs = now
        scheduleIdleTimer(idleTimeoutMs)
        return false
    }

    fun onUserInteraction() {
        if (triggered) return
        sharedLastInteractionElapsedMs = SystemClock.elapsedRealtime()
        scheduleIdleTimer(idleTimeoutMs)
    }

    fun onPause() {
        handler.removeCallbacks(idleTimeoutRunnable)
    }

    fun onDestroy() {
        handler.removeCallbacks(idleTimeoutRunnable)
        if (attached) {
            attached = false
            runCatching { activity.unregisterReceiver(screenOffReceiver) }
        }
    }

    private fun scheduleIdleTimer(delayMs: Long) {
        handler.removeCallbacks(idleTimeoutRunnable)
        handler.postDelayed(idleTimeoutRunnable, delayMs.coerceAtLeast(1000L))
    }

    private fun forceExitParentSession(reason: String, showToast: Boolean) {
        if (triggered || activity.isFinishing || activity.isDestroyed) return
        triggered = true
        handler.removeCallbacks(idleTimeoutRunnable)
        KioskController.isParentSessionActive = false
        sharedLastInteractionElapsedMs = 0L

        val now = SystemClock.elapsedRealtime()
        val shouldAuditAndRelock = (now - lastAutoExitAuditElapsedMs) > 2000L
        if (shouldAuditAndRelock) {
            lastAutoExitAuditElapsedMs = now
            val store = PolicyStore.get(activity)
            runCatching {
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.UNLOCK_MODE,
                    "自动退出家长设置",
                    reason
                )
            }
            if (!store.isPermanentUnlocked) {
                runCatching { KioskController.activateChildGuardNow(activity) }
            }
            if (showToast) {
                runCatching {
                    Toast.makeText(activity, "已自动退出家长设置并返回受控桌面", Toast.LENGTH_SHORT).show()
                }
            }
            val home = Intent(activity, KidsLauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            runCatching { activity.startActivity(home) }
        }
        activity.finish()
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5 * 60 * 1000L

        @Volatile
        private var sharedLastInteractionElapsedMs: Long = 0L

        @Volatile
        private var lastAutoExitAuditElapsedMs: Long = 0L

        fun isIdleTimedOut(
            lastInteractionElapsedMs: Long,
            nowElapsedMs: Long,
            timeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
        ): Boolean {
            if (lastInteractionElapsedMs <= 0L) return false
            return (nowElapsedMs - lastInteractionElapsedMs) >= timeoutMs
        }

        fun remainingIdleMs(
            lastInteractionElapsedMs: Long,
            nowElapsedMs: Long,
            timeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
        ): Long {
            if (lastInteractionElapsedMs <= 0L) return timeoutMs
            return (timeoutMs - (nowElapsedMs - lastInteractionElapsedMs)).coerceAtLeast(0L)
        }
    }
}
