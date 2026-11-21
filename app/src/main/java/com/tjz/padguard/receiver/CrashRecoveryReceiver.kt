package com.tjz.padguard.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.service.UsageMonitorService

/**
 * 崩溃后自动恢复接收器：
 * 收到 AlarmManager 触发后立刻重新同步策略、拉起 UsageMonitorService 并将受控桌面重新锁定到前台。
 */
class CrashRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val openEmergency = intent.getBooleanExtra(EXTRA_OPEN_EMERGENCY_RECOVERY, false)
            if (openEmergency) {
                KioskController.launchEmergencyRecovery(
                    context,
                    "检测到 30 秒内连续崩溃 3 次，已自动熔断并打开独立急救逃生页"
                )
                return
            }
            val isLocked = PolicyStore.get(context).isKioskLockedMode
            KioskController.isParentSessionActive = false
            KioskController.syncEnforcementPolicies(context)
            UsageMonitorService.start(context, forceRelockLauncher = isLocked)
            if (isLocked) {
                KioskController.launchKidsLauncherFromBackground(context)
            }
        }.onFailure { e ->
            CrashLogStore.get(context).recordException(context, "CAUGHT", Thread.currentThread().name, e)
        }
    }

    companion object {
        const val ACTION_RECOVER_AFTER_CRASH = "com.tjz.padguard.ACTION_RECOVER_AFTER_CRASH"
        const val EXTRA_OPEN_EMERGENCY_RECOVERY = "extra_open_emergency_recovery"
    }
}
