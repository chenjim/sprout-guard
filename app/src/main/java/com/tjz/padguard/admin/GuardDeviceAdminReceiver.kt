package com.tjz.padguard.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.widget.Toast
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore

class GuardDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Toast.makeText(context, "设备管理权限已激活", Toast.LENGTH_SHORT).show()
    }

    override fun onLockTaskModeEntering(context: Context, intent: Intent, pkg: String) {
        super.onLockTaskModeEntering(context, intent, pkg)
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = getComponentName(context)
        runCatching {
            // 与 KioskController 共用单一策略真源：不启用 DISALLOW_CREATE_WINDOWS，并在锁定态禁用锁屏通知
            KioskController.applyWindowAndKeyguardPolicy(dpm, admin, GuardMode.LOCKED)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        }
    }

    override fun onLockTaskModeExiting(context: Context, intent: Intent) {
        super.onLockTaskModeExiting(context, intent)
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = getComponentName(context)
        runCatching {
            val mode = PolicyStore.get(context).guardMode
            KioskController.applyWindowAndKeyguardPolicy(dpm, admin, mode)
        }
    }

    companion object {
        fun getComponentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, GuardDeviceAdminReceiver::class.java)
    }
}
