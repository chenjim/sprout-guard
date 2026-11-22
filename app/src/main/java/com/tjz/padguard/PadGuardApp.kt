package com.tjz.padguard

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.CrashGuardHandler

class PadGuardApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashGuardHandler.install(this)
        runCatching { PolicyStore.get(this).themeMode.applyToApp() }
        ensureNotificationChannels()
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return

        val monitorChannel = NotificationChannel(
            CHANNEL_MONITOR,
            "受控桌面常驻计时引擎",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持单次使用时长与强制冷却状态机在后台稳定运行"
            setShowBadge(false)
        }

        val alertChannel = NotificationChannel(
            CHANNEL_HEADS_UP,
            "单次时长到期提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "在单次可用时间剩余最后 60 秒时发出温和保存提醒"
        }

        nm.createNotificationChannel(monitorChannel)
        nm.createNotificationChannel(alertChannel)
    }

    companion object {
        const val CHANNEL_MONITOR = "pad_guard_monitor_v1"
        const val CHANNEL_HEADS_UP = "pad_guard_heads_up_v1"
    }
}
