package com.tjz.padguard.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.service.UsageMonitorService
import java.io.File

class BootAndScreenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val isLocked = PolicyStore.get(context).isKioskLockedMode
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context, forceRelockLauncher = isLocked)
                if (isLocked) {
                    KioskController.launchKidsLauncherFromBackground(context)
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // 静默自更新完成后清理暂存 APK，立即恢复常驻监控并强制拉回受控桌面重锁（杜绝更新掉出漏洞）
                runCatching {
                    File(context.filesDir, "padguard_update/update.apk").delete()
                }
                KioskController.isParentSessionActive = false
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context, forceRelockLauncher = isLocked)
                if (isLocked) {
                    KioskController.launchKidsLauncherFromBackground(context)
                }
            }
        }
    }
}

