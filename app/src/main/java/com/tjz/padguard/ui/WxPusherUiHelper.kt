package com.tjz.padguard.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WxPusherClient
import com.tjz.padguard.remote.WxPusherConfig
import com.tjz.padguard.util.QrCodeBitmapGenerator
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 微信消息推送（WxPusher 零服务器方案）家长配置与扫码绑定界面：
 * - 首推「微信扫码自动绑定」：平板直接生成临时二维码并有限轮询取回家长 UID，零复制粘贴；
 * - 兼容「免注册极简 SPT」：未配置 AppToken 时也可通过粘贴 SPT_xxx 发送推送。
 */
object WxPusherUiHelper {

    private val DAILY_TIME_PRESETS = listOf(
        20 to 30,
        21 to 0,
        21 to 30,
        22 to 0
    )

    fun showManageDialog(
        activity: Activity,
        store: PolicyStore,
        onConfigChanged: () -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        var cfg = store.getWxPusherConfig()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }

        val tvIntro = TextView(activity).apply {
            text = "零服务器免费推送到家长个人微信（单微信号每日免费 500 条，不顶掉其他微信 Bot）。收到通知点卡片即可直达青芽在线远程控制台加时或锁屏。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(tvIntro)

        val swEnabled = Switch(activity).apply {
            text = "开启微信消息推送"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = cfg.enabled
            setPadding(0, dp(4), 0, dp(10))
        }
        root.addView(swEnabled)

        val tvStatusBanner = TextView(activity).apply {
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#F2F8FF"))
            }
            setTextColor(Color.parseColor("#1C4E80"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(tvStatusBanner)

        val btnScanBind = Button(activity).apply {
            text = "微信扫码绑定家长（扫一下自动完成）"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(btnScanBind)

        val llParentsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(llParentsBox)

        val cbBonus = CheckBox(activity).apply {
            text = "孩子拦截页申请加时通知（附控制台一键放行入口）"
            textSize = 13.5f
            isChecked = cfg.notifyBonusRequest
        }
        val cbSecurity = CheckBox(activity).apply {
            text = "安全告警（急救逃生 / 密码连错锁定 / MQTT 熔断）"
            textSize = 13.5f
            isChecked = cfg.notifySecurityAlert
        }
        val cbDaily = CheckBox(activity).apply {
            text = "每日晚间用机日报（${cfg.dailyReportTimeText()} 自动推送）"
            textSize = 13.5f
            isChecked = cfg.notifyDailyReport
        }
        root.addView(cbBonus)
        root.addView(cbSecurity)
        root.addView(cbDaily)

        var selectedHour = cfg.dailyReportHour
        var selectedMinute = cfg.dailyReportMinute

        val btnCycleTime = TextView(activity).apply {
            text = "切换日报时间（当前 ${cfg.dailyReportTimeText()}）▸"
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(dp(30), dp(2), 0, dp(12))
            setOnClickListener {
                val curIdx = DAILY_TIME_PRESETS.indexOfFirst { it.first == selectedHour && it.second == selectedMinute }
                val next = DAILY_TIME_PRESETS[(curIdx + 1) % DAILY_TIME_PRESETS.size]
                selectedHour = next.first
                selectedMinute = next.second
                val t = String.format("%02d:%02d", selectedHour, selectedMinute)
                cbDaily.text = "每日晚间用机日报（$t 自动推送）"
                text = "切换日报时间（当前 $t）▸"
            }
        }
        root.addView(btnCycleTime)

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(8) }
        }
        val btnTestPush = Button(activity).apply {
            text = "发测试推送"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val btnSendReportNow = Button(activity).apply {
            text = "推今日日报"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        actionRow.addView(btnTestPush)
        actionRow.addView(btnSendReportNow)
        root.addView(actionRow)

        val btnAdvanced = TextView(activity).apply {
            text = "配置 WxPusher AppToken / 免注册 SPT（高级）▸"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(dp(8), dp(10), dp(8), dp(6))
        }
        root.addView(btnAdvanced)

        fun collectCurrentConfig(): WxPusherConfig = cfg.copy(
            enabled = swEnabled.isChecked,
            notifyBonusRequest = cbBonus.isChecked,
            notifySecurityAlert = cbSecurity.isChecked,
            notifyDailyReport = cbDaily.isChecked,
            dailyReportHour = selectedHour,
            dailyReportMinute = selectedMinute
        )

        var dialogRef: AlertDialog? = null

        fun refreshView() {
            val tokenReady = cfg.hasAppToken()
            val tokenSource = when {
                cfg.appToken.isNotBlank() -> "AppToken（手动配置：${WxPusherConfig.maskSecret(cfg.appToken)}）"
                cfg.isUsingBuiltInToken() -> "AppToken（已由构建环境变量安全注入）"
                else -> "未配置 AppToken（点下方「高级」填 AT_ 开启扫码绑定，或改填免注册 SPT）"
            }
            tvStatusBanner.text = "当前状态：${cfg.recipientSummary()}\n推送凭据：$tokenSource"
            btnScanBind.text = if (tokenReady) {
                "微信扫码绑定家长（扫一下自动完成）"
            } else {
                "先配置 AppToken 开启微信扫码绑定"
            }

            llParentsBox.removeAllViews()
            if (cfg.parents.isNotEmpty()) {
                llParentsBox.addView(TextView(activity).apply {
                    text = "已扫码绑定的家长微信（支持爸爸/妈妈同时接收）："
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
                    setPadding(0, dp(2), 0, dp(6))
                })
                for (p in cfg.parents) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(8), dp(10), dp(8))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(Color.parseColor("#F5F5F7"))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    row.addView(TextView(activity).apply {
                        text = "${p.name}（${WxPusherConfig.maskSecret(p.uid)}）"
                        textSize = 13.5f
                        setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(TextView(activity).apply {
                        text = "解绑"
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
                        setPadding(dp(10), dp(4), dp(6), dp(4))
                        setOnClickListener {
                            cfg = collectCurrentConfig().removeParent(p.uid)
                            store.saveWxPusherConfig(cfg)
                            onConfigChanged()
                            refreshView()
                            Toast.makeText(activity, "已解绑「${p.name}」", Toast.LENGTH_SHORT).show()
                        }
                    })
                    llParentsBox.addView(row)
                }
            }
        }

        btnScanBind.setOnClickListener {
            cfg = collectCurrentConfig()
            store.saveWxPusherConfig(cfg)
            if (!cfg.hasAppToken()) {
                showAdvancedTokenDialog(activity, store) { updated ->
                    cfg = updated
                    swEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            } else {
                promptParentNameAndScanQr(activity, store, cfg) { updated ->
                    cfg = updated
                    swEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            }
        }

        btnTestPush.setOnClickListener {
            val current = collectCurrentConfig()
            store.saveWxPusherConfig(current)
            cfg = current
            if (!current.hasAnyRecipient()) {
                Toast.makeText(activity, "请先微信扫码绑定家长，或在下方「高级」里填写 SPT", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnTestPush.isEnabled = false
            btnTestPush.text = "发送中..."
            WxPusherClient.sendTestMessageAsync(activity, current) { res ->
                btnTestPush.isEnabled = true
                btnTestPush.text = "发测试推送"
                if (res.isSuccess) {
                    Toast.makeText(activity, "测试推送成功（${res.getOrNull()}），请查看家长微信", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "发送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnSendReportNow.setOnClickListener {
            val current = collectCurrentConfig()
            store.saveWxPusherConfig(current)
            cfg = current
            btnSendReportNow.isEnabled = false
            btnSendReportNow.text = "发送中..."
            WxPusherClient.sendDailyReportAsync(activity, LocalDate.now().toString(), manual = true) { res ->
                btnSendReportNow.isEnabled = true
                btnSendReportNow.text = "推今日日报"
                if (res.isSuccess) {
                    Toast.makeText(activity, "今日用机日报已推到家长微信", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "推送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnAdvanced.setOnClickListener {
            cfg = collectCurrentConfig()
            store.saveWxPusherConfig(cfg)
            showAdvancedTokenDialog(activity, store) { updated ->
                cfg = updated
                swEnabled.isChecked = updated.enabled
                onConfigChanged()
                refreshView()
            }
        }

        refreshView()

        dialogRef = AlertDialog.Builder(activity)
            .setTitle("微信消息推送（WxPusher）")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val finalCfg = collectCurrentConfig()
                store.saveWxPusherConfig(finalCfg)
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    if (finalCfg.enabled) "保存微信推送配置（已开启）" else "保存微信推送配置（已关闭）",
                    finalCfg.recipientSummary()
                )
                onConfigChanged()
                Toast.makeText(activity, "微信推送配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭") { _, _ ->
                dialogRef?.dismiss()
            }
            .create()
        dialogRef.show()
    }

    private fun promptParentNameAndScanQr(
        activity: Activity,
        store: PolicyStore,
        cfg: WxPusherConfig,
        onBound: (WxPusherConfig) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val defaultName = when (cfg.parents.size) {
            0 -> "爸爸"
            1 -> "妈妈"
            else -> "家长${cfg.parents.size + 1}"
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val etName = EditText(activity).apply {
            hint = "家长称呼（如 爸爸 / 妈妈）"
            setText(defaultName)
            setSelection(text.length)
        }
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        for (preset in listOf("爸爸", "妈妈", "爷爷/奶奶")) {
            quickRow.addView(Button(activity).apply {
                text = preset
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    etName.setText(preset)
                    etName.setSelection(preset.length)
                }
            })
        }
        box.addView(TextView(activity).apply {
            text = "为即将扫码的家长起个称呼（支持多次扫码绑定爸爸和妈妈）："
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        })
        box.addView(etName)
        box.addView(quickRow)

        AlertDialog.Builder(activity)
            .setTitle("微信扫码绑定家长")
            .setView(box)
            .setPositiveButton("生成微信二维码") { _, _ ->
                val label = etName.text?.toString()?.trim().orEmpty().ifBlank { defaultName }
                showScanQrPollingDialog(activity, store, cfg, label, onBound)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 展示 WxPusher 临时带参二维码并启动有限轮询（每 3 秒一次，最多 60 次 / 3 分钟；
     * 弹窗关闭或页面销毁时立即停止轮询线程，严格遵守 WxPusher 官方防刷接口规范）。
     */
    private fun showScanQrPollingDialog(
        activity: Activity,
        store: PolicyStore,
        cfg: WxPusherConfig,
        parentName: String,
        onBound: (WxPusherConfig) -> Unit
    ) {
        val token = cfg.effectiveAppToken()
        if (token.isBlank()) {
            Toast.makeText(activity, "缺少 AppToken，请先在高级设置中填写", Toast.LENGTH_LONG).show()
            return
        }

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val tvGuide = TextView(activity).apply {
            text = "正在向 WxPusher 申请专属绑定二维码..."
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val progress = ProgressBar(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                topMargin = dp(40)
                bottomMargin = dp(40)
            }
        }
        val ivQr = ImageView(activity).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(236), dp(236)).apply {
                bottomMargin = dp(12)
            }
        }
        val tvPollingStatus = TextView(activity).apply {
            text = "请保持本窗口打开，扫码关注后约 3~10 秒自动完成绑定"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_tertiary))
        }
        root.addView(tvGuide)
        root.addView(progress)
        root.addView(ivQr)
        root.addView(tvPollingStatus)

        val active = AtomicBoolean(true)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("微信扫一扫绑定「$parentName」")
            .setView(root)
            .setNegativeButton("取消") { _, _ -> active.set(false) }
            .create()
        dialog.setOnDismissListener { active.set(false) }
        dialog.show()

        Thread {
            val qrRes = WxPusherClient.createQrSession(token, parentName)
            if (!active.get() || activity.isFinishing) return@Thread
            if (qrRes.isFailure) {
                val errMsg = qrRes.exceptionOrNull()?.message ?: "申请二维码失败"
                activity.runOnUiThread {
                    if (!active.get()) return@runOnUiThread
                    progress.visibility = View.GONE
                    tvGuide.text = "生成二维码失败：$errMsg\n\n请检查网络连通性及 AppToken（AT_...）是否正确。"
                    tvPollingStatus.text = ""
                }
                return@Thread
            }

            val session = qrRes.getOrThrow()
            val bmp = WxPusherClient.downloadQrBitmap(session)
            if (!active.get() || activity.isFinishing) return@Thread
            if (bmp == null) {
                activity.runOnUiThread {
                    if (!active.get()) return@runOnUiThread
                    progress.visibility = View.GONE
                    tvGuide.text = "二维码图片加载失败，请检查平板网络后重试。"
                }
                return@Thread
            }

            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                progress.visibility = View.GONE
                ivQr.setImageBitmap(bmp)
                ivQr.visibility = View.VISIBLE
                tvGuide.text = "请用「$parentName」的微信扫一扫下方二维码，点击关注「WxPusher消息推送平台」即可自动绑定（一个字都不用复制）"
            }

            // 最多轮询 60 次（每 3 秒一次，约 3 分钟超时自动停止，严禁死循环）
            val maxAttempts = 60
            for (attempt in 1..maxAttempts) {
                if (!active.get() || activity.isFinishing) break
                try {
                    Thread.sleep(3000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!active.get() || activity.isFinishing) break

                when (val poll = WxPusherClient.pollScanUidOnce(session.code)) {
                    is WxPusherClient.ScanUidResult.Bound -> {
                        active.set(false)
                        val nowSec = System.currentTimeMillis() / 1000L
                        val updated = store.getWxPusherConfig()
                            .upsertParent(poll.uid, parentName, nowSec)
                            .copy(enabled = true)
                        store.saveWxPusherConfig(updated)
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "微信扫码绑定家长「$parentName」",
                            "UID=${WxPusherConfig.maskSecret(poll.uid)}"
                        )
                        WxPusherClient.sendBindWelcomeAsync(activity, updated, parentName)
                        activity.runOnUiThread {
                            runCatching { dialog.dismiss() }
                            Toast.makeText(
                                activity,
                                "绑定成功！「$parentName」的微信马上会收到一条欢迎推送",
                                Toast.LENGTH_LONG
                            ).show()
                            onBound(updated)
                        }
                        return@Thread
                    }
                    is WxPusherClient.ScanUidResult.Waiting -> {
                        val remainSec = (maxAttempts - attempt) * 3
                        activity.runOnUiThread {
                            if (active.get()) {
                                tvPollingStatus.text = "等待微信扫码中...（剩余 ${remainSec} 秒，关闭窗口即停止）"
                            }
                        }
                    }
                    is WxPusherClient.ScanUidResult.Error -> {
                        activity.runOnUiThread {
                            if (active.get()) {
                                tvPollingStatus.text = "状态查询波动：${poll.message}，继续等待中..."
                            }
                        }
                    }
                }
            }

            if (active.compareAndSet(true, false) && !activity.isFinishing) {
                activity.runOnUiThread {
                    tvPollingStatus.text = "二维码已超时停止轮询，请关闭后重新点击「微信扫码绑定家长」"
                }
            }
        }.apply {
            name = "SproutGuard-WxQrPoll"
            isDaemon = true
            start()
        }
    }

    private fun showAdvancedTokenDialog(
        activity: Activity,
        store: PolicyStore,
        onSaved: (WxPusherConfig) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val current = store.getWxPusherConfig()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val tvHint = TextView(activity).apply {
            text = "两种方式任选其一（免费、零服务器）：\n" +
                "1. 推荐【扫码自动绑定】：在 WxPusher 后台新建应用拿到 AT_xxx 填入下方（或写入 GitLab CI 变量 WXPUSHER_APP_TOKEN），以后爸爸妈妈扫一下码就自动绑定。\n" +
                "2. 【免注册极简 SPT】：不建应用，直接关注 WxPusher 服务号复制各自的 SPT_xxx 填在下方（每行一个，最多 10 个）。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(tvHint)

        val etAppToken = EditText(activity).apply {
            hint = if (current.isUsingBuiltInToken()) {
                "已内置构建注入的 AppToken（留空即使用内置）"
            } else {
                "WxPusher AppToken（以 AT_ 开头，用于扫码绑定）"
            }
            setText(current.appToken)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val etSpts = EditText(activity).apply {
            hint = "可选：免注册极简 SPT（每行一个 SPT_xxx，最多 10 个）"
            setText(current.spts.joinToString("\n"))
            minLines = 2
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }

        root.addView(TextView(activity).apply { text = "WxPusher AppToken（开启扫码绑定必填）："; textSize = 12.5f })
        root.addView(etAppToken)
        root.addView(TextView(activity).apply {
            text = "免注册极简 SPT 收件码（可选，一行一个）："
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
        })
        root.addView(etSpts)

        val qrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        qrRow.addView(Button(activity).apply {
            text = "扫码打开 WxPusher 后台"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                showHelpQrDialog(
                    activity,
                    title = "手机打开 WxPusher 后台",
                    subtitle = "用手机微信或浏览器扫码打开，微信登录 → 新建应用 → 复制 AT_xxx 填回平板",
                    url = WxPusherClient.ADMIN_CONSOLE_URL
                )
            }
        })
        qrRow.addView(Button(activity).apply {
            text = "扫码获取免注册 SPT"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                showHelpQrDialog(
                    activity,
                    title = "微信扫码获取免注册 SPT",
                    subtitle = "用微信扫一扫打开极简推送页，关注服务号即可拿到自己的 SPT_xxx",
                    url = WxPusherClient.SPT_GUIDE_URL
                )
            }
        })
        root.addView(qrRow)

        AlertDialog.Builder(activity)
            .setTitle("WxPusher 凭据配置")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val rawToken = etAppToken.text?.toString()?.trim().orEmpty()
                val tokenErr = WxPusherConfig.validateAppToken(rawToken)
                if (tokenErr != null) {
                    Toast.makeText(activity, tokenErr, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val (validSpts, invalidSpts) = WxPusherConfig.parseSptList(etSpts.text?.toString().orEmpty())
                if (invalidSpts.isNotEmpty()) {
                    Toast.makeText(
                        activity,
                        "存在格式无效的 SPT（须以 SPT_ 开头）：${invalidSpts.first().take(16)}",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val updated = current.copy(
                    appToken = rawToken,
                    spts = validSpts,
                    enabled = current.enabled || validSpts.isNotEmpty()
                )
                store.saveWxPusherConfig(updated)
                onSaved(updated)
                Toast.makeText(activity, "WxPusher 凭据已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showHelpQrDialog(
        activity: Activity,
        title: String,
        subtitle: String,
        url: String
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        root.addView(TextView(activity).apply {
            text = subtitle
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(12))
        })
        val bmp = QrCodeBitmapGenerator.generate(url, sizePx = dp(220).coerceAtLeast(440))
        if (bmp != null) {
            root.addView(ImageView(activity).apply {
                setImageBitmap(bmp)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(220), dp(220)).apply { bottomMargin = dp(10) }
            })
        }
        root.addView(TextView(activity).apply {
            text = url
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_tertiary))
        })

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("本机浏览器打开") { _, _ ->
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    Toast.makeText(activity, "请用家长手机扫描上方二维码打开", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
