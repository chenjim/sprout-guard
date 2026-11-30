package com.tjz.padguard.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.McpLocalServer
import com.tjz.padguard.remote.McpSessionManager
import com.tjz.padguard.security.ParentBiometricHelper

/**
 * AI 助手本地托管配置强授权页（支持 ADB 唤起与家长设置手动打开）：
 * - 即使通过 `adb shell am start` 打开本页面，在家长完成 PIN / 硬件指纹验证前绝不启动本地 MCP 服务；
 * - 授权后仅在 127.0.0.1:18765 监听，内存签发一次性 6 位配对码，到期自动停服，支持一键立即吊销。
 */
class McpAuthConfirmActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var selectedTtlMin: Int = McpSessionManager.DEFAULT_TTL_MINUTES
    private var requestedClientName: String = "WorkBuddy"

    private lateinit var statusBadge: TextView
    private lateinit var codeCard: LinearLayout
    private lateinit var codeText: TextView
    private lateinit var countdownText: TextView
    private lateinit var ttlRow: LinearLayout
    private lateinit var primaryBtn: TextView
    private lateinit var revokeBtn: TextView

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUiState()
            if (McpSessionManager.global.isActive()) {
                handler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedClientName = intent?.getStringExtra(EXTRA_CLIENT)?.trim()
            ?.take(40)
            ?.ifBlank { "WorkBuddy" }
            ?: "WorkBuddy"

        buildUi()
        refreshUiState()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        val bgPage = ContextCompat.getColor(this, R.color.bg_canvas)
        val bgCard = ContextCompat.getColor(this, R.color.bg_card)
        val inkPrimary = ContextCompat.getColor(this, R.color.ink_primary)
        val inkMuted = ContextCompat.getColor(this, R.color.ink_muted)
        val brandBlue = ContextCompat.getColor(this, R.color.brand_primary)
        val errRed = ContextCompat.getColor(this, R.color.apple_red)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgPage)
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(32), dp(20), dp(32))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(bgCard)
            }
            setPadding(dp(22), dp(24), dp(22), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (resources.configuration.smallestScreenWidthDp >= 600) {
                    width = dp(520)
                }
            }
        }

        val title = TextView(this).apply {
            text = "AI 助手托管配置授权"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        }
        val subtitle = TextView(this).apply {
            text = "允许电脑上的「$requestedClientName」通过本机 USB (ADB) 帮您查看应用并调整控时规则。"
            textSize = 14f
            setTextColor(inkMuted)
            setPadding(0, dp(8), 0, dp(14))
        }

        statusBadge = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val safetyNote = TextView(this).apply {
            text = "• 仅监听本机回环端口 127.0.0.1:${McpSessionManager.DEFAULT_PORT}，局域网与公网不可见\n" +
                "• 绝不开放永久解控、修改家长密码、清除人脸或解除 Device Owner\n" +
                "• 每次 AI 修改前自动保存快照，随时可一键撤销，到期自动断开"
            textSize = 12.5f
            setTextColor(inkMuted)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(14), 0, dp(16))
        }

        val ttlLabel = TextView(this).apply {
            text = "本次授权有效期"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
            setPadding(0, 0, 0, dp(8))
        }
        ttlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        renderTtlChips()

        codeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(bgPage)
            }
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
            }
        }
        val codeHint = TextView(this).apply {
            text = "请将下方 6 位一次性配对码告诉 $requestedClientName"
            textSize = 13f
            setTextColor(inkMuted)
        }
        codeText = TextView(this).apply {
            textSize = 36f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(brandBlue)
            letterSpacing = 0.18f
            setPadding(0, dp(10), 0, dp(6))
        }
        countdownText = TextView(this).apply {
            textSize = 13f
            setTextColor(inkMuted)
        }
        codeCard.addView(codeHint)
        codeCard.addView(codeText)
        codeCard.addView(countdownText)

        primaryBtn = TextView(this).apply {
            text = "验证家长身份并开启授权"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(brandBlue)
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
            }
            setOnClickListener { verifyParentAndAuthorize() }
        }

        revokeBtn = TextView(this).apply {
            text = "立即停止并吊销授权"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(errRed)
            }
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
            setOnClickListener {
                McpLocalServer.stopAndRevoke(this@McpAuthConfirmActivity)
                Toast.makeText(this@McpAuthConfirmActivity, "已停止本地 AI 服务并吊销本次授权", Toast.LENGTH_SHORT).show()
                refreshUiState()
            }
        }

        val closeBtn = TextView(this).apply {
            text = "返回"
            textSize = 14f
            setTextColor(inkMuted)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
            setOnClickListener { finish() }
        }

        card.addView(title)
        card.addView(subtitle)
        card.addView(statusBadge)
        card.addView(safetyNote)
        card.addView(ttlLabel)
        card.addView(ttlRow)
        card.addView(codeCard)
        card.addView(primaryBtn)
        card.addView(revokeBtn)
        card.addView(closeBtn)

        container.addView(card)
        scroll.addView(container)
        setContentView(scroll)
    }

    private fun renderTtlChips() {
        ttlRow.removeAllViews()
        val options = listOf(15 to "15 分钟", 30 to "30 分钟（推荐）", 60 to "60 分钟")
        val brandBlue = ContextCompat.getColor(this, R.color.brand_primary)
        val bgPage = ContextCompat.getColor(this, R.color.bg_canvas)
        val inkPrimary = ContextCompat.getColor(this, R.color.ink_primary)

        for ((idx, pair) in options.withIndex()) {
            val (mins, label) = pair
            val selected = mins == selectedTtlMin
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) 0xFFFFFFFF.toInt() else inkPrimary)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (selected) brandBlue else bgPage)
                }
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                setOnClickListener {
                    selectedTtlMin = mins
                    renderTtlChips()
                }
            }
            ttlRow.addView(chip)
        }
    }

    private fun verifyParentAndAuthorize() {
        val store = PolicyStore.get(this)
        if (!store.isPinConfigured()) {
            Toast.makeText(this, "请先在「青芽守护 → 家长设置」设置家长密码后再开启 AI 授权", Toast.LENGTH_LONG).show()
            return
        }
        if (ParentBiometricHelper.canUseStrongHardwareBiometric(this)) {
            ParentBiometricHelper.authenticateStrongBiometric(
                activity = this,
                title = "家长指纹验证",
                subtitle = "确认授权「$requestedClientName」临时配置青芽守护（$selectedTtlMin 分钟）",
                onSuccess = { startAuthorizedSession() },
                onFallbackPin = { reason ->
                    if (!reason.isNullOrBlank()) {
                        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    }
                    showPinVerifyDialog(store)
                }
            )
        } else {
            showPinVerifyDialog(store)
        }
    }

    private fun showPinVerifyDialog(store: PolicyStore) {
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "验证家长身份",
            subtitle = "授权「$requestedClientName」临时托管配置（$selectedTtlMin 分钟）",
            allowForgotPassword = false
        ) { code, dismiss, showError ->
            when (val res = store.verifyPinWithLockout(code)) {
                is PinVerifyOutcome.Success -> {
                    dismiss()
                    startAuthorizedSession()
                }
                is PinVerifyOutcome.Invalid -> {
                    showError("家长密码错误（还可重试 ${res.remainingAttempts} 次）")
                }
                is PinVerifyOutcome.LockedOut -> {
                    showError("连错次数过多，请 ${res.remainingSec} 秒后再试")
                }
            }
        }
    }

    private fun startAuthorizedSession() {
        val info = McpLocalServer.startAuthorizedPairing(
            context = this,
            clientName = requestedClientName,
            ttlMinutes = selectedTtlMin
        )
        if (info == null) {
            Toast.makeText(this, "无法启动本地端口 127.0.0.1:${McpSessionManager.DEFAULT_PORT}，请稍后重试", Toast.LENGTH_LONG).show()
            return
        }
        AuditLogStore.get(this).logEvent(
            AuditEventType.POLICY_CHANGE,
            "开启 AI 助手本地托管授权（${info.clientName}）",
            "仅本机 127.0.0.1:${McpSessionManager.DEFAULT_PORT}，有效期 $selectedTtlMin 分钟"
        )
        refreshUiState()
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, 1000L)
    }

    private fun refreshUiState() {
        val st = McpSessionManager.global.status()
        val brandBlue = ContextCompat.getColor(this, R.color.brand_primary)
        when (st.state) {
            McpSessionManager.SessionState.IDLE -> {
                statusBadge.text = "● 当前未开启（默认安全关闭）"
                statusBadge.setTextColor(0xFF6B7280.toInt())
                statusBadge.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xFFF3F4F6.toInt())
                }
                codeCard.visibility = View.GONE
                primaryBtn.visibility = View.VISIBLE
                primaryBtn.text = "验证家长身份并开启授权"
                revokeBtn.visibility = View.GONE
            }
            McpSessionManager.SessionState.AWAITING_PAIR -> {
                statusBadge.text = "● 等待「${st.clientName}」输入配对码"
                statusBadge.setTextColor(brandBlue)
                statusBadge.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xFFDBEAFE.toInt())
                }
                codeCard.visibility = View.VISIBLE
                val raw = st.pairingCode
                codeText.text = if (raw.length == 6) "${raw.substring(0, 3)} ${raw.substring(3)}" else raw
                countdownText.text = "端口 127.0.0.1:${McpSessionManager.DEFAULT_PORT} · 剩余 ${formatRemain(st.remainingSec)}"
                primaryBtn.visibility = View.VISIBLE
                primaryBtn.text = "重新生成新配对码"
                revokeBtn.visibility = View.VISIBLE
            }
            McpSessionManager.SessionState.AUTHORIZED -> {
                statusBadge.text = "● 已授权连接：${st.clientName}"
                statusBadge.setTextColor(0xFF166534.toInt())
                statusBadge.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xFFDCFCE7.toInt())
                }
                codeCard.visibility = View.VISIBLE
                codeText.text = "已连接"
                countdownText.text = "AI 正在安全托管中 · 剩余 ${formatRemain(st.remainingSec)}（已留存 ${st.snapshotCount} 份回滚快照）"
                primaryBtn.visibility = View.GONE
                revokeBtn.visibility = View.VISIBLE
            }
        }
    }

    private fun formatRemain(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return String.format("%02d:%02d", m, s)
    }

    companion object {
        const val EXTRA_CLIENT = "client"
    }
}
