package com.tjz.padguard.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.service.UsageMonitorService

class SilentInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // 非 Device Owner 模式下的兜底：弹出系统确认安装页
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirmIntent)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // 双保险：部分机型 STATUS_SUCCESS 比 MY_PACKAGE_REPLACED 更早/更稳，立刻拉起服务并重锁桌面
                val isLocked = PolicyStore.get(context).isKioskLockedMode
                KioskController.isParentSessionActive = false
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context, forceRelockLauncher = isLocked)
                if (isLocked) {
                    KioskController.launchKidsLauncherFromBackground(context)
                }
                Toast.makeText(context, "新版本静默升级完成", Toast.LENGTH_SHORT).show()
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "签名不一致或系统拒绝"
                Toast.makeText(context, "自动更新失败：$msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}

