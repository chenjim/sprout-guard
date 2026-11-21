package com.tjz.padguard.security

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.receiver.CrashRecoveryReceiver

/**
 * 全局未捕获异常防崩溃与崩溃后自动拉起恢复加固：
 * 1. 同步持久化完整崩溃堆栈到 CrashLogStore，确保排查有据可依；
 * 2. 若当前处于受控锁定态且 30 秒内连续崩溃 < 3 次（防死循环），通过 AlarmManager 安排 1.5 秒后自动拉起守护服务与受控桌面重锁；
 * 3. 安全交由系统结束异常进程，由恢复广播无缝接管。
 */
object CrashGuardHandler {

    @Volatile
    private var installed = false

    fun install(appContext: Context) {
        if (installed) return
        installed = true
        val ctx = appContext.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val crashStore = CrashLogStore.get(ctx)
                crashStore.recordException(
                    context = ctx,
                    level = "FATAL",
                    threadName = thread.name,
                    throwable = throwable,
                    synchronous = true
                )
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.PERM_ACTION,
                    "捕获异常崩溃并触发自动恢复",
                    "${throwable.javaClass.simpleName}: ${throwable.message ?: "unknown"}"
                )
                val recentCrashes = crashStore.markFatalCrashAndCountRecent(System.currentTimeMillis())
                if (PolicyStore.get(ctx).isKioskLockedMode) {
                    if (recentCrashes >= 3) {
                        // 30 秒内连续崩溃 3 次：自动熔断，拉起零依赖独立急救逃生页防止死循环卡死
                        scheduleCrashAutoRecovery(ctx, delayMs = 1200L, openEmergencyRecovery = true)
                    } else {
                        scheduleCrashAutoRecovery(ctx, delayMs = 1500L, openEmergencyRecovery = false)
                    }
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    fun scheduleCrashAutoRecovery(
        context: Context,
        delayMs: Long = 1500L,
        openEmergencyRecovery: Boolean = false
    ) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val recoveryIntent = Intent(context, CrashRecoveryReceiver::class.java).apply {
            action = CrashRecoveryReceiver.ACTION_RECOVER_AFTER_CRASH
            putExtra(CrashRecoveryReceiver.EXTRA_OPEN_EMERGENCY_RECOVERY, openEmergencyRecovery)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            9099,
            recoveryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(500L)
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }
}
