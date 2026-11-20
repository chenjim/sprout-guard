package com.tjz.padguard.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.service.UsageMonitorService

class BootAndScreenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context)
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // 静默自更新完成后自动恢复常驻服务并拉起新版受控桌面
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context)
                if (PolicyStore.get(context).isKioskLockedMode) {
                    KioskController.activateChildGuardNow(context)
                }
            }
        }
    }
}
