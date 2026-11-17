package com.tjz.padguard.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.BlockOverlayActivity

class GuardAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val store = PolicyStore.get(this)
        if (!store.isGuardActive) return

        if (KioskController.isDeviceOwner(this) && KioskController.isInLockTaskMode(this)) {
            return
        }

        if (pkg in SENSITIVE_SETTINGS_PACKAGES) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val intercept = Intent(this, BlockOverlayActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(BlockOverlayActivity.EXTRA_PACKAGE_NAME, pkg)
                putExtra(BlockOverlayActivity.EXTRA_APP_LABEL, "系统设置")
                putExtra(BlockOverlayActivity.EXTRA_REASON_TEXT, "受控模式下访问系统设置需家长密码验证")
            }
            startActivity(intercept)
        }
    }

    override fun onInterrupt() = Unit

    companion object {
        private val SENSITIVE_SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.miui.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }
}
