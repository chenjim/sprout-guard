package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.audit.LogExportScope
import com.tjz.padguard.audit.LogExporter
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager

/**
 * 零依赖极简独立急救逃生页（VULN-04 / VULN-12 加固版）：
 * - 前台停留期间开启最长 90 秒受限急救窗口，阻止监控服务每 2 秒拉回主桌面抢焦，但绝不放行任何受控/第三方应用；
 * - 查看或复制崩溃诊断日志必须先通过 verifyPinWithLockout 验证家长密码；
 * - 密码连错锁定统一发送微信安全告警。
 */
class EmergencyRecoveryActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val reason = intent?.getStringExtra(EXTRA_REASON).orEmpty()
            .ifBlank { "已进入紧急逃生恢复窗口" }
        runCatching {
            WeChatOfficialPushClient.sendSecurityAlertAsync(
                this,
                alertKey = "emergency_recovery_opened",
                title = "设备触发紧急逃生恢复页",
                detail = "触发原因：$reason"
            )
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(ContextCompat.getColor(this@EmergencyRecoveryActivity, R.color.bg_canvas))
            setPadding(dp(24), dp(40), dp(24), dp(32))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                minOf(dp(460), (resources.displayMetrics.widthPixels * 0.92f).toInt()),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        card.addView(TextView(this).apply {
            text = "紧急逃生与系统急救"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@EmergencyRecoveryActivity, R.color.apple_red))
        })
        card.addView(TextView(this).apply {
            text = "触发原因：$reason\n\n本页面独立于主桌面运行，即使主界面出现严重异常或开启了「极致防破解模式」，您仍可通过家长密码一键恢复系统桌面并临时开放 USB 调试。"
            textSize = 13.5f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(this@EmergencyRecoveryActivity, R.color.ink_secondary))
            setPadding(0, dp(10), 0, dp(18))
        })

        fun addActionButton(label: String, bgColorRes: Int, textColor: Int, onClick: () -> Unit) {
            card.addView(TextView(this).apply {
                text = label
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(ContextCompat.getColor(this@EmergencyRecoveryActivity, bgColorRes))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                setOnClickListener { onClick() }
            })
        }

        addActionButton(
            label = "验证家长密码 → 紧急回原桌面并开放 ADB",
            bgColorRes = R.color.apple_red,
            textColor = Color.WHITE
        ) {
            verifyPinAndEscape()
        }

        addActionButton(
            label = "查看 / 复制崩溃诊断日志（需密码）",
            bgColorRes = R.color.brand_primary_soft,
            textColor = ContextCompat.getColor(this, R.color.brand_primary)
        ) {
            verifyPinBeforeViewingLogs()
        }

        addActionButton(
            label = "重试返回受控桌面",
            bgColorRes = R.color.bg_segment_track,
            textColor = ContextCompat.getColor(this, R.color.ink_primary)
        ) {
            ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
            val home = Intent(this, KidsLauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(home)
            finish()
        }

        root.addView(card)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
    }

    override fun onResume() {
        super.onResume()
        ParentAuthSessionManager.global.enterEmergencyRecoveryWindow(SystemClock.elapsedRealtime())
    }

    override fun onPause() {
        ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
        super.onPause()
    }

    override fun onDestroy() {
        ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
        super.onDestroy()
    }

    private fun verifyPinAndEscape() {
        val store = PolicyStore.get(this)
        if (!store.isPinConfigured()) {
            ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
            KioskController.switchToDesktopUnlockOnce(this)
            finish()
            return
        }
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "家长密码紧急逃生验证",
            subtitle = "验证通过后立即解除锁定、回原桌面并临时开放 USB 调试",
            onForgotPin = {
                SecurityQuestionDialog.showRecoveryDialog(this, store) {
                    ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.UNLOCK_MODE,
                        "紧急逃生窗口通过安全问题重置密码并解锁",
                        "已临时解除锁定、开放 USB 调试并切回系统原桌面"
                    )
                    KioskController.switchToDesktopUnlockOnce(this)
                    Toast.makeText(this, "密码已重置并切回系统桌面（USB 调试已临时放开）", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    dismiss()
                    ParentAuthSessionManager.global.exitEmergencyRecoveryWindow()
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.UNLOCK_MODE,
                        "紧急逃生窗口验证通过",
                        "已临时解除锁定、开放 USB 调试并切回系统原桌面"
                    )
                    KioskController.switchToDesktopUnlockOnce(this)
                    Toast.makeText(this, "已紧急解锁并切回系统桌面（USB 调试已临时放开）", Toast.LENGTH_LONG).show()
                    finish()
                }
                is PinVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "紧急逃生窗口密码连错已锁定",
                        "剩余冷却 ${outcome.remainingSec} 秒"
                    )
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        this,
                        alertKey = "emergency_pin_lockout",
                        title = "紧急逃生页家长密码连错触发锁定",
                        detail = "检测到紧急逃生页连续密码输错，已自动锁定 ${outcome.remainingSec} 秒"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is PinVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "紧急逃生窗口密码输错",
                        "剩余机会 ${outcome.remainingAttempts} 次"
                    )
                    showError("家长密码错误（还可重试 ${outcome.remainingAttempts} 次）")
                }
            }
        }
    }

    private fun verifyPinBeforeViewingLogs() {
        val store = PolicyStore.get(this)
        if (!store.isPinConfigured()) {
            showCrashLogs()
            return
        }
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "验证家长密码查看日志",
            subtitle = "崩溃诊断日志可能包含系统路径与环境信息，需验证家长密码",
            allowForgotPassword = false
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    dismiss()
                    showCrashLogs()
                }
                is PinVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "紧急逃生页查看日志密码连错锁定",
                        "剩余冷却 ${outcome.remainingSec} 秒"
                    )
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        this,
                        alertKey = "emergency_log_pin_lockout",
                        title = "紧急逃生页密码连错触发锁定",
                        detail = "尝试查看崩溃日志时连续密码输错，已锁定 ${outcome.remainingSec} 秒"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is PinVerifyOutcome.Invalid -> {
                    showError("家长密码错误（还可重试 ${outcome.remainingAttempts} 次）")
                }
            }
        }
    }

    private fun showCrashLogs() {
        val crashStore = CrashLogStore.get(this)
        val text = crashStore.exportAllAsText()
        AlertDialog.Builder(this)
            .setTitle("崩溃诊断日志")
            .setMessage(text.take(3000))
            .setPositiveButton("导出到下载目录") { _, _ ->
                val prepared = LogExporter.prepareExport(
                    context = this,
                    scope = LogExportScope.ALL_LOGS
                )
                LogExporter.saveToDownloadsDirectory(this, prepared.fileName, prepared.content)
                    .onSuccess { savedPath ->
                        Toast.makeText(this, "全部日志已导出至：$savedPath", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { e ->
                        Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
            }
            .setNeutralButton("复制崩溃日志") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("PadGuardCrashLogs", text))
                Toast.makeText(this, "已复制崩溃日志到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    companion object {
        const val EXTRA_REASON = "extra_recovery_reason"
    }
}
