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
 * 家长管理页面生命周期守卫（VULN-02 修复：底层状态全部委托给纯 JVM ParentAuthSessionManager）：
 * - 严禁在 onCreate() 中自动创建或续期已过期会话；未授权或重建时已超时则立即 finish() 返回受控桌面；
 * - onPause() 立即通知会话进入非前台状态（除非显式标记了内部子页面切换或 3 分钟系统设置维护宽限期，否则切后台不再免管控）；
 * - 息屏或连续 5 分钟无操作（或累计满 20 分钟硬上限）立即撤销会话并重锁。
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
            val remaining = ParentAuthSessionManager.global.remainingIdleMs(now)
            if (remaining <= 0L) {
                forceExitParentSession("家长会话空闲超时或达到最长时限，自动退出", showToast = true)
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

    /**
     * 严禁在此处将过期时间重置为 now！若当前没有由密码/刷脸显式授予的有效会话，立即退出。
     */
    fun onCreate() {
        if (attached) return
        attached = true
        triggered = false
        PolicyStore.get(activity) // 确保 credentialEpoch 已同步
        val now = SystemClock.elapsedRealtime()
        if (!ParentAuthSessionManager.global.onPageCreated(now)) {
            forceExitParentSession("家长授权会话已过期，请重新验证身份", showToast = false)
            return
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
        if (!ParentAuthSessionManager.global.onPageResumed(now)) {
            forceExitParentSession("家长会话已超时或失效，自动退出家长设置", showToast = true)
            return true
        }
        val rem = ParentAuthSessionManager.global.remainingIdleMs(now)
        scheduleIdleTimer(if (rem > 0L) minOf(rem, idleTimeoutMs) else idleTimeoutMs)
        return false
    }

    fun onUserInteraction() {
        if (triggered) return
        val now = SystemClock.elapsedRealtime()
        ParentAuthSessionManager.global.onUserInteraction(now)
        val rem = ParentAuthSessionManager.global.remainingIdleMs(now)
        if (rem <= 0L) {
            forceExitParentSession("家长会话已达最长有效时限，请重新验证", showToast = true)
        } else {
            scheduleIdleTimer(minOf(rem, idleTimeoutMs))
        }
    }

    fun onPause() {
        handler.removeCallbacks(idleTimeoutRunnable)
        ParentAuthSessionManager.global.onPagePaused(SystemClock.elapsedRealtime())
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
        KioskController.revokeParentSession()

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
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = ParentAuthSessionManager.DEFAULT_IDLE_TIMEOUT_MS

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
