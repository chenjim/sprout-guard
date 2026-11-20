package com.tjz.padguard.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.view.accessibility.AccessibilityEvent
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.BlockOverlayActivity

class GuardAccessibilityService : AccessibilityService() {

    private var edgeGestureManager: EdgeGestureOverlayManager? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        activeInstance = this
        edgeGestureManager = EdgeGestureOverlayManager(this).also { it.syncState() }
        KioskController.syncNavigationMode(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        edgeGestureManager?.onConfigurationChanged(newConfig)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownEdgeGestures()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownEdgeGestures()
        super.onDestroy()
    }

    private fun teardownEdgeGestures() {
        isServiceConnected = false
        if (activeInstance === this) {
            activeInstance = null
        }
        edgeGestureManager?.destroy()
        edgeGestureManager = null
        // 无障碍服务被关闭或系统重启掉线时，立刻回退底部安全两键，确保绝不卡死在子应用内
        KioskController.syncNavigationMode(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val store = PolicyStore.get(this)
        if (!store.isGuardActive) return

        if (KioskController.isDeviceOwner(this) && KioskController.isInLockTaskMode(this)) {
            return
        }

        if (OemCompatibility.isSensitiveSettingsOrInstaller(this, pkg)) {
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
        @Volatile
        var isServiceConnected: Boolean = false
            private set

        @Volatile
        private var activeInstance: GuardAccessibilityService? = null

        fun isEdgeGestureReady(context: Context): Boolean {
            return isServiceConnected && PolicyStore.get(context).edgeGestureInLockedMode
        }

        fun refreshOverlayState() {
            activeInstance?.edgeGestureManager?.syncState()
        }

        private val SENSITIVE_SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.miui.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }
}
