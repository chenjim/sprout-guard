package com.tjz.padguard.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.service.UsageMonitorService

class BootAndScreenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                KioskController.syncEnforcementPolicies(context)
                UsageMonitorService.start(context)
            }
        }
    }
}
