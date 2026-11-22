package com.tjz.padguard.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import com.tjz.padguard.remote.WeChatIlinkBotClient
import com.tjz.padguard.remote.WeChatIlinkBotConfig
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.remote.WeChatPushConfig
import com.tjz.padguard.util.QrCodeBitmapGenerator
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 微信官方消息推送配置弹窗：
 * - 主界面（方案 A）：微信公众平台官方测试号（直连腾讯 api.weixin.qq.com，扫码自动抓 OpenID，不装额外 App，不冲突）
 * - 底部折叠高级区（方案 B）：微信官方 iLink Bot（Clawbot 同款免配置扫码双向控制，内置冲突与 24h 限制提醒）
 */
object WeChatPushUiHelper {

    private val DAILY_TIME_PRESETS = listOf(20 to 30, 21 to 0, 21 to 30, 22 to 0)

    fun showManageDialog(
        activity: Activity,
        store: PolicyStore,
        onConfigChanged: () -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        var cfg = store.getWeChatPushConfig()
        var lastSavedIlink = cfg.ilinkBot
        var showAdvancedIlink = cfg.ilinkBot.isBound()

        fun saveWeChatConfig(nextCfg: WeChatPushConfig, forceNotifyIlink: Boolean = false) {
            store.saveWeChatPushConfig(nextCfg)
            if (forceNotifyIlink || nextCfg.ilinkBot != lastSavedIlink) {
                lastSavedIlink = nextCfg.ilinkBot
                WeChatIlinkBotClient.notifyConfigChanged()
            } else {
                lastSavedIlink = nextCfg.ilinkBot
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }

        root.addView(TextView(activity).apply {
            text = "直连腾讯官方微信接口，不经第三方平台、不装额外 App。推送卡片点开直达青芽在线远程控制台一键加时或锁屏。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(10))
        })

        val swEnabled = Switch(activity).apply {
            text = "开启微信官方测试号推送（推荐）"
            textSize = 14.5f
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
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(tvStatusBanner)

        val btnScanBind = Button(activity).apply {
            text = "微信扫码绑定家长（扫一下自动完成）"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        root.addView(btnScanBind)

        val quickOfficialRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val btnSyncFollowers = Button(activity).apply {
            text = "同步已关注家长"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val btnConfigSandbox = Button(activity).apply {
            text = "配置测试号凭据"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        quickOfficialRow.addView(btnSyncFollowers)
        quickOfficialRow.addView(btnConfigSandbox)
        root.addView(quickOfficialRow)

        val llParentsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        root.addView(llParentsBox)

        val cbBonus = CheckBox(activity).apply {
            text = "孩子拦截页申请加时通知"
            textSize = 13.5f
            isChecked = cfg.notifyBonusRequest
        }
        val cbSecurity = CheckBox(activity).apply {
            text = "安全告警（急救页 / 密码连错 / MQTT 熔断）"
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
            setPadding(dp(30), dp(2), 0, dp(10))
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

        val testRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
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
        testRow.addView(btnTestPush)
        testRow.addView(btnSendReportNow)
        root.addView(testRow)

        // -------- 方案 B：收纳于可折叠高级区（微信官方 iLink Bot 双向控制） --------
        val divider = View(activity).apply {
            setBackgroundColor(Color.parseColor("#E5E5EA"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(4)
                bottomMargin = dp(8)
            }
        }
        root.addView(divider)

        val btnToggleIlink = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        root.addView(btnToggleIlink)

        val llIlinkBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#F8F8FA"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        root.addView(llIlinkBox)

        val tvIlinkWarn = TextView(activity).apply {
            text = "方案 B（免网页建号 · 微信内打字双向控制）：\n" +
                "• 扫码后在个人微信「微信Clawbot」直接发「状态 / 加时 B站 15 / 写作业 / 停用 / 锁屏」即可遥控平板。\n" +
                "• 注意 1：单微信号仅可绑 1 个 Clawbot，若该微信已绑 Hermes / OpenClaw 会被顶掉（建议用另一位家长微信）。\n" +
                "• 注意 2：超过 24 小时未给 Bot 发消息时主动提醒会暂停，发一句「状态」即可重新激活。"
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(Color.parseColor("#8A5300"))
            setPadding(0, 0, 0, dp(8))
        }
        val swIlinkEnabled = Switch(activity).apply {
            text = "开启 iLink Bot 双向通道"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = cfg.ilinkBot.enabled
            setPadding(0, dp(2), 0, dp(6))
        }
        val tvIlinkStatus = TextView(activity).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(8))
        }
        val ilinkBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val btnIlinkScan = Button(activity).apply {
            text = "微信扫码登录 iLink"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val btnIlinkUnbind = Button(activity).apply {
            text = "解绑"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        ilinkBtnRow.addView(btnIlinkScan)
        ilinkBtnRow.addView(btnIlinkUnbind)

        llIlinkBox.addView(tvIlinkWarn)
        llIlinkBox.addView(swIlinkEnabled)
        llIlinkBox.addView(tvIlinkStatus)
        llIlinkBox.addView(ilinkBtnRow)

        fun collectCurrentConfig(): WeChatPushConfig = cfg.copy(
            enabled = swEnabled.isChecked,
            notifyBonusRequest = cbBonus.isChecked,
            notifySecurityAlert = cbSecurity.isChecked,
            notifyDailyReport = cbDaily.isChecked,
            dailyReportHour = selectedHour,
            dailyReportMinute = selectedMinute,
            ilinkBot = cfg.ilinkBot.copy(enabled = swIlinkEnabled.isChecked)
        )

        fun refreshView() {
            val hasCreds = cfg.hasOfficialCredentials()
            val credSource = when {
                cfg.appId.isNotBlank() && cfg.appSecret.isNotBlank() ->
                    "手动配置（${WeChatPushConfig.maskSecret(cfg.appId)}）"
                cfg.isUsingBuiltInCredentials() ->
                    "已由构建环境变量安全注入（XOR 混淆）"
                else ->
                    "未配置（点「配置测试号凭据」填 AppID/Secret，或展开下方 iLink 免配置扫码）"
            }
            tvStatusBanner.text = "当前状态：${cfg.statusSummary()}\n测试号凭据：$credSource"
            btnScanBind.text = if (hasCreds) {
                "微信扫码绑定家长（官方测试号 · 扫一下完成）"
            } else {
                "先配置微信测试号凭据，开启扫码绑定"
            }

            llParentsBox.removeAllViews()
            if (cfg.parents.isNotEmpty()) {
                llParentsBox.addView(TextView(activity).apply {
                    text = "已绑定的官方测试号家长（爸爸/妈妈可同时接收）："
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
                        text = "${p.name}（${WeChatPushConfig.maskSecret(p.openId)}）"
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
                            cfg = collectCurrentConfig().removeParent(p.openId)
                            saveWeChatConfig(cfg)
                            onConfigChanged()
                            refreshView()
                            Toast.makeText(activity, "已解绑「${p.name}」", Toast.LENGTH_SHORT).show()
                        }
                    })
                    llParentsBox.addView(row)
                }
            }

            btnToggleIlink.text = if (showAdvancedIlink) {
                "▾ 收起高级通道：微信官方 iLink Bot（Clawbot 双向）"
            } else {
                "▸ 高级通道：微信官方 iLink Bot（免配置扫码双向控制）"
            }
            llIlinkBox.visibility = if (showAdvancedIlink) View.VISIBLE else View.GONE

            val bot = cfg.ilinkBot
            swIlinkEnabled.isChecked = bot.enabled
            tvIlinkStatus.text = if (bot.isBound()) {
                val ctxState = if (bot.hasFreshContextToken()) {
                    "24h 主动推送已激活"
                } else {
                    "请先在微信「微信Clawbot」发一句「状态」激活主动提醒"
                }
                "已绑定：${bot.parentName}（${WeChatPushConfig.maskSecret(bot.boundUserId)}）· $ctxState"
            } else {
                "尚未绑定 iLink Bot（点击下方按钮直接出码扫码，无需建测试号）"
            }
            btnIlinkUnbind.visibility = if (bot.isBound()) View.VISIBLE else View.GONE
        }

        btnToggleIlink.setOnClickListener {
            showAdvancedIlink = !showAdvancedIlink
            refreshView()
        }

        btnScanBind.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            if (!cfg.hasOfficialCredentials()) {
                showSandboxCredentialsDialog(activity, store) { updated ->
                    cfg = updated
                    swEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            } else {
                promptParentNameAndScanOfficialQr(activity, store, cfg) { updated ->
                    cfg = updated
                    swEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            }
        }

        btnSyncFollowers.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            if (!cfg.hasOfficialCredentials()) {
                Toast.makeText(activity, "请先配置微信官方测试号 AppID / AppSecret", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnSyncFollowers.isEnabled = false
            btnSyncFollowers.text = "拉取中..."
            Thread {
                val res = WeChatOfficialPushClient.listFollowerOpenIdsSync(
                    cfg.effectiveAppId(),
                    cfg.effectiveAppSecret()
                )
                activity.runOnUiThread {
                    btnSyncFollowers.isEnabled = true
                    btnSyncFollowers.text = "同步已关注家长"
                    if (res.isFailure) {
                        Toast.makeText(
                            activity,
                            "同步失败：${res.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                        return@runOnUiThread
                    }
                    val openIds = res.getOrDefault(emptyList())
                    if (openIds.isEmpty()) {
                        Toast.makeText(
                            activity,
                            "测试号暂无关注者，请点击上方「微信扫码绑定家长」扫码关注",
                            Toast.LENGTH_LONG
                        ).show()
                        return@runOnUiThread
                    }
                    val currentCfg = store.getWeChatPushConfig()
                    val boundIds = currentCfg.parents.map { it.openId }.toSet()
                    val unboundIds = openIds.distinct().filter { it !in boundIds }
                    if (unboundIds.isEmpty()) {
                        Toast.makeText(activity, "全部 ${openIds.size} 位关注者均已在绑定列表中", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    val displayItems = unboundIds.map { oid ->
                        "微信用户（OpenID：${WeChatPushConfig.maskSecret(oid)}）"
                    }.toTypedArray()
                    val checked = BooleanArray(unboundIds.size) { false }
                    AlertDialog.Builder(activity)
                        .setTitle("勾选属于本机家长的微信关注者")
                        .setMultiChoiceItems(displayItems, checked) { _, which, isChecked ->
                            checked[which] = isChecked
                        }
                        .setPositiveButton("确认添加") { _, _ ->
                            val selectedIds = unboundIds.indices
                                .filter { checked[it] }
                                .map { unboundIds[it] }
                            if (selectedIds.isEmpty()) {
                                Toast.makeText(activity, "未勾选任何关注者", Toast.LENGTH_SHORT).show()
                                return@setPositiveButton
                            }
                            val nowSec = System.currentTimeMillis() / 1000L
                            var updated = store.getWeChatPushConfig()
                            var added = 0
                            for (oid in selectedIds) {
                                if (updated.parents.none { it.openId == oid }) {
                                    val label = when (updated.parents.size) {
                                        0 -> "爸爸"
                                        1 -> "妈妈"
                                        else -> "家长${updated.parents.size + 1}"
                                    }
                                    updated = updated.upsertParent(oid, label, nowSec)
                                    added += 1
                                }
                            }
                            if (added > 0) {
                                updated = updated.copy(enabled = true)
                                saveWeChatConfig(updated)
                                cfg = updated
                                swEnabled.isChecked = true
                                AuditLogStore.get(activity).logEvent(
                                    AuditEventType.POLICY_CHANGE,
                                    "手动勾选同步已关注微信家长 $added 位",
                                    selectedIds.joinToString(",") { WeChatPushConfig.maskSecret(it) }
                                )
                                onConfigChanged()
                                refreshView()
                                Toast.makeText(activity, "已添加 $added 位已勾选家长！", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }.start()
        }

        btnConfigSandbox.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            showSandboxCredentialsDialog(activity, store) { updated ->
                cfg = updated
                swEnabled.isChecked = updated.enabled
                onConfigChanged()
                refreshView()
            }
        }

        btnTestPush.setOnClickListener {
            val current = collectCurrentConfig()
            saveWeChatConfig(current)
            cfg = current
            if (!current.isAnyPushChannelActive()) {
                Toast.makeText(activity, "请先绑定并开启官方测试号或 iLink Bot", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnTestPush.isEnabled = false
            btnTestPush.text = "发送中..."
            WeChatOfficialPushClient.sendTestMessageAsync(activity, current) { res ->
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
            saveWeChatConfig(current)
            cfg = current
            if (!current.isAnyPushChannelActive()) {
                Toast.makeText(activity, "请先绑定并开启至少一个微信推送通道", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnSendReportNow.isEnabled = false
            btnSendReportNow.text = "发送中..."
            WeChatOfficialPushClient.sendDailyReportAsync(activity, LocalDate.now().toString(), manual = true) { res ->
                btnSendReportNow.isEnabled = true
                btnSendReportNow.text = "推今日日报"
                if (res.isSuccess) {
                    Toast.makeText(activity, "今日用机日报已推到家长微信", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "推送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnIlinkScan.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            promptAndScanIlinkQr(activity, store) { updated ->
                cfg = updated
                lastSavedIlink = updated.ilinkBot
                onConfigChanged()
                refreshView()
            }
        }

        btnIlinkUnbind.setOnClickListener {
            cfg = collectCurrentConfig().copy(ilinkBot = WeChatIlinkBotConfig())
            saveWeChatConfig(cfg, forceNotifyIlink = true)
            onConfigChanged()
            refreshView()
            Toast.makeText(activity, "已解绑微信 iLink Bot", Toast.LENGTH_SHORT).show()
        }

        refreshView()

        AlertDialog.Builder(activity)
            .setTitle("微信官方消息推送")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val finalCfg = collectCurrentConfig()
                saveWeChatConfig(finalCfg, forceNotifyIlink = true)
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "保存微信官方推送配置",
                    finalCfg.statusSummary()
                )
                onConfigChanged()
                Toast.makeText(activity, "微信官方推送配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun promptParentNameAndScanOfficialQr(
        activity: Activity,
        store: PolicyStore,
        cfg: WeChatPushConfig,
        onBound: (WeChatPushConfig) -> Unit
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
            text = "选择即将扫码的家长称呼（支持爸爸和妈妈分别扫码绑定）："
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        })
        box.addView(etName)
        box.addView(quickRow)

        AlertDialog.Builder(activity)
            .setTitle("官方测试号扫码绑定")
            .setView(box)
            .setPositiveButton("生成微信二维码") { _, _ ->
                val label = etName.text?.toString()?.trim().orEmpty().ifBlank { defaultName }
                showOfficialQrPollingDialog(activity, store, cfg, label, onBound)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showOfficialQrPollingDialog(
        activity: Activity,
        store: PolicyStore,
        cfg: WeChatPushConfig,
        parentName: String,
        onBound: (WeChatPushConfig) -> Unit
    ) {
        val appId = cfg.effectiveAppId()
        val appSecret = cfg.effectiveAppSecret()
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val tvGuide = TextView(activity).apply {
            text = "正在直连腾讯微信官方接口生成专属二维码..."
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
                topMargin = dp(36)
                bottomMargin = dp(36)
            }
        }
        val ivQr = ImageView(activity).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(236), dp(236)).apply { bottomMargin = dp(12) }
        }
        val tvPoll = TextView(activity).apply {
            text = "若此前已关注该测试号，请关闭后点「同步已关注家长」直接导入"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
        }
        root.addView(tvGuide)
        root.addView(progress)
        root.addView(ivQr)
        root.addView(tvPoll)

        val active = AtomicBoolean(true)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("微信扫一扫绑定「$parentName」")
            .setView(root)
            .setNegativeButton("取消") { _, _ -> active.set(false) }
            .create()
        dialog.setOnDismissListener { active.set(false) }
        dialog.show()

        Thread {
            val sessionRes = WeChatOfficialPushClient.createBindQrSessionSync(appId, appSecret, parentName)
            if (!active.get() || activity.isFinishing) return@Thread
            if (sessionRes.isFailure) {
                val msg = sessionRes.exceptionOrNull()?.message ?: "申请二维码失败"
                activity.runOnUiThread {
                    if (!active.get()) return@runOnUiThread
                    progress.visibility = View.GONE
                    tvGuide.text = "生成二维码失败：$msg\n\n请核对微信官方测试号 AppID 与 AppSecret 是否正确。"
                }
                return@Thread
            }
            val session = sessionRes.getOrThrow()
            val bmp = QrCodeBitmapGenerator.generate(session.qrContentUrl, sizePx = dp(236).coerceAtLeast(480))
            if (!active.get() || activity.isFinishing) return@Thread
            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                progress.visibility = View.GONE
                if (bmp != null) {
                    ivQr.setImageBitmap(bmp)
                    ivQr.visibility = View.VISIBLE
                }
                tvGuide.text = "请用「$parentName」的微信扫一扫下方二维码并关注「公众平台测试帐号」，3~10 秒自动绑定完成"
            }

            val maxAttempts = 60
            for (attempt in 1..maxAttempts) {
                if (!active.get() || activity.isFinishing) break
                try {
                    Thread.sleep(3000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!active.get() || activity.isFinishing) break

                val listRes = WeChatOfficialPushClient.listFollowerOpenIdsSync(appId, appSecret)
                if (listRes.isSuccess) {
                    val followers = listRes.getOrDefault(emptyList())
                    val newlyAdded = followers.firstOrNull { candidate ->
                        candidate !in session.baselineOpenIds &&
                            WeChatOfficialPushClient.verifyCandidateFollowerSceneSync(
                                appId = appId,
                                appSecret = appSecret,
                                openId = candidate,
                                expectedScene = session.scene
                            )
                    }
                    if (newlyAdded != null) {
                        active.set(false)
                        val maskedId = WeChatPushConfig.maskSecret(newlyAdded)
                        activity.runOnUiThread {
                            runCatching { dialog.dismiss() }
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            AlertDialog.Builder(activity)
                                .setTitle("确认绑定微信家长")
                                .setMessage("检测到新关注微信用户（OpenID：$maskedId），确认将其绑定为本机家长「$parentName」接收通知吗？")
                                .setCancelable(false)
                                .setPositiveButton("确认绑定") { _, _ ->
                                    val nowSec = System.currentTimeMillis() / 1000L
                                    val updated = store.getWeChatPushConfig()
                                        .upsertParent(newlyAdded, parentName, nowSec)
                                        .copy(enabled = true)
                                    store.saveWeChatPushConfig(updated)
                                    AuditLogStore.get(activity).logEvent(
                                        AuditEventType.POLICY_CHANGE,
                                        "微信官方测试号扫码绑定「$parentName」",
                                        "OpenID=$maskedId"
                                    )
                                    WeChatOfficialPushClient.sendBindWelcomeAsync(activity, updated, parentName)
                                    Toast.makeText(
                                        activity,
                                        "绑定成功！「$parentName」的微信马上会收到原生卡片提醒",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    onBound(updated)
                                }
                                .setNegativeButton("取消", null)
                                .show()
                        }
                        return@Thread
                    }
                    val remainSec = (maxAttempts - attempt) * 3
                    activity.runOnUiThread {
                        if (active.get()) {
                            tvPoll.text = "等待微信扫码关注中...（剩余 ${remainSec} 秒，已关注可直接点「同步已关注家长」）"
                        }
                    }
                }
            }
            if (active.compareAndSet(true, false) && !activity.isFinishing) {
                activity.runOnUiThread {
                    tvPoll.text = "二维码已超时停止轮询，请关闭后重试或点「同步已关注家长」"
                }
            }
        }.apply {
            name = "SproutGuard-WxOfficialQrPoll"
            isDaemon = true
            start()
        }
    }

    private fun promptAndScanIlinkQr(
        activity: Activity,
        store: PolicyStore,
        onBound: (WeChatPushConfig) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val tvGuide = TextView(activity).apply {
            text = "正在向微信官方 iLink 接口申请扫码登录二维码..."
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
                topMargin = dp(36)
                bottomMargin = dp(36)
            }
        }
        val ivQr = ImageView(activity).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(236), dp(236)).apply { bottomMargin = dp(12) }
        }
        val tvPoll = TextView(activity).apply {
            text = "提醒：若该微信号已绑定 Hermes / OpenClaw 会被顶掉，建议使用未绑定的家长微信扫描"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#8A5300"))
        }
        root.addView(tvGuide)
        root.addView(progress)
        root.addView(ivQr)
        root.addView(tvPoll)

        val active = AtomicBoolean(true)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("微信扫码登录 iLink Bot")
            .setView(root)
            .setNegativeButton("取消") { _, _ -> active.set(false) }
            .create()
        dialog.setOnDismissListener { active.set(false) }
        dialog.show()

        Thread {
            val qrRes = WeChatIlinkBotClient.createQrLoginSessionSync()
            if (!active.get() || activity.isFinishing) return@Thread
            if (qrRes.isFailure) {
                val err = qrRes.exceptionOrNull()?.message ?: "申请 iLink 登录二维码失败"
                activity.runOnUiThread {
                    if (!active.get()) return@runOnUiThread
                    progress.visibility = View.GONE
                    tvGuide.text = "获取二维码失败：$err"
                }
                return@Thread
            }
            val session = qrRes.getOrThrow()
            val bmp = QrCodeBitmapGenerator.generate(session.qrContentUrl, sizePx = dp(236).coerceAtLeast(480))
            if (!active.get() || activity.isFinishing) return@Thread
            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                progress.visibility = View.GONE
                if (bmp != null) {
                    ivQr.setImageBitmap(bmp)
                    ivQr.visibility = View.VISIBLE
                }
                tvGuide.text = "请用个人微信扫一扫下方二维码并在手机上点确认，绑定后可在「微信Clawbot」直接发文字遥控平板"
            }

            // 最多轮询 8 次（每次长轮询最长 35s，约 4 分钟自动退出）
            for (attempt in 1..8) {
                if (!active.get() || activity.isFinishing) break
                when (val poll = WeChatIlinkBotClient.pollQrStatusSync(session.qrcode)) {
                    is WeChatIlinkBotClient.QrPollResult.Confirmed -> {
                        active.set(false)
                        val cur = store.getWeChatPushConfig()
                        val updated = cur.copy(
                            ilinkBot = WeChatIlinkBotConfig(
                                enabled = true,
                                botToken = poll.botToken,
                                baseUrl = poll.baseUrl,
                                botId = poll.botId,
                                boundUserId = poll.userId,
                                parentName = "微信家长"
                            )
                        )
                        store.saveWeChatPushConfig(updated)
                        WeChatIlinkBotClient.notifyConfigChanged()
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "微信 iLink Bot 扫码绑定成功",
                            "botId=${WeChatPushConfig.maskSecret(poll.botId)}"
                        )
                        activity.runOnUiThread {
                            runCatching { dialog.dismiss() }
                            Toast.makeText(
                                activity,
                                "iLink Bot 绑定成功！在微信「微信Clawbot」发一句「状态」即可开始对话控制",
                                Toast.LENGTH_LONG
                            ).show()
                            onBound(updated)
                        }
                        return@Thread
                    }
                    is WeChatIlinkBotClient.QrPollResult.Scanned -> {
                        activity.runOnUiThread {
                            if (active.get()) tvPoll.text = "已扫码，请在手机微信上点击「确认登录」..."
                        }
                    }
                    is WeChatIlinkBotClient.QrPollResult.Expired -> {
                        active.set(false)
                        activity.runOnUiThread {
                            tvPoll.text = "二维码已过期，请关闭窗口后重新点击「微信扫码登录 iLink」"
                        }
                        return@Thread
                    }
                    is WeChatIlinkBotClient.QrPollResult.Waiting -> {
                        activity.runOnUiThread {
                            if (active.get()) tvPoll.text = "等待微信扫码确认中...（第 $attempt/8 轮）"
                        }
                    }
                    is WeChatIlinkBotClient.QrPollResult.Error -> {
                        activity.runOnUiThread {
                            if (active.get()) tvPoll.text = "网络波动：${poll.message}，继续等待..."
                        }
                        try {
                            Thread.sleep(2000L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
            if (active.compareAndSet(true, false) && !activity.isFinishing) {
                activity.runOnUiThread {
                    tvPoll.text = "扫码等待已超时，请关闭后重试"
                }
            }
        }.apply {
            name = "SproutGuard-WxIlinkQrPoll"
            isDaemon = true
            start()
        }
    }

    private fun showSandboxCredentialsDialog(
        activity: Activity,
        store: PolicyStore,
        onSaved: (WeChatPushConfig) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val current = store.getWeChatPushConfig()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        root.addView(TextView(activity).apply {
            text = "1 分钟开通腾讯官方测试号（免认证、每日 10 万条免费）：\n" +
                "1) 浏览器打开 mp.weixin.qq.com/debug/cgi-bin/sandbox?t=sandbox/login 微信扫码登录；\n" +
                "2) 点「新增测试模板」，标题填「青芽守护提醒」，正文粘贴下方推荐模板；\n" +
                "3) 将页面顶部的 appID 与 appsecret 填进下方（或填进 GitLab CI 变量自动混淆打包），模板 ID 留空自动识别。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(10))
        })

        val etAppId = EditText(activity).apply {
            hint = if (current.isUsingBuiltInCredentials()) {
                "已内置构建注入的 AppID（留空即用内置）"
            } else {
                "微信测试号 AppID（wx 开头）"
            }
            setText(current.appId)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val etAppSecret = EditText(activity).apply {
            hint = if (current.isUsingBuiltInCredentials()) {
                "已内置构建注入的 AppSecret（留空即用内置）"
            } else {
                "微信测试号 AppSecret"
            }
            setText(current.appSecret)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val etTemplateId = EditText(activity).apply {
            hint = "模板 ID（可留空，自动匹配测试号首个模板）"
            setText(current.templateId)
        }

        root.addView(TextView(activity).apply { text = "测试号 AppID："; textSize = 12.5f })
        root.addView(etAppId)
        root.addView(TextView(activity).apply { text = "测试号 AppSecret："; textSize = 12.5f; setPadding(0, dp(6), 0, 0) })
        root.addView(etAppSecret)
        root.addView(TextView(activity).apply { text = "模板 ID（可选，推荐留空自动识别）："; textSize = 12.5f; setPadding(0, dp(6), 0, 0) })
        root.addView(etTemplateId)

        val helperRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        helperRow.addView(Button(activity).apply {
            text = "复制推荐模板正文"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val cm = activity.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(
                    ClipData.newPlainText("SproutGuardWeChatTemplate", WeChatOfficialPushClient.RECOMMENDED_TEMPLATE_BODY)
                )
                Toast.makeText(activity, "已复制推荐模板正文，粘贴到测试号「新增测试模板」即可", Toast.LENGTH_LONG).show()
            }
        })
        helperRow.addView(Button(activity).apply {
            text = "扫码打开测试号页"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                showHelpQrDialog(
                    activity,
                    title = "手机打开微信官方测试号页",
                    subtitle = "用电脑或手机浏览器打开后微信扫码登录，新建模板并复制 AppID / AppSecret",
                    url = WeChatOfficialPushClient.SANDBOX_LOGIN_URL
                )
            }
        })
        root.addView(helperRow)

        AlertDialog.Builder(activity)
            .setTitle("配置微信官方测试号凭据")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val rawId = etAppId.text?.toString()?.trim().orEmpty()
                val rawSecret = etAppSecret.text?.toString()?.trim().orEmpty()
                val rawTpl = etTemplateId.text?.toString()?.trim().orEmpty()
                val errId = WeChatPushConfig.validateAppId(rawId)
                if (errId != null) {
                    Toast.makeText(activity, errId, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val errSec = WeChatPushConfig.validateAppSecret(rawSecret)
                if (errSec != null) {
                    Toast.makeText(activity, errSec, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val updated = current.copy(appId = rawId, appSecret = rawSecret, templateId = rawTpl)
                store.saveWeChatPushConfig(updated)
                onSaved(updated)
                Toast.makeText(activity, "微信官方测试号凭据已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showHelpQrDialog(activity: Activity, title: String, subtitle: String, url: String) {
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
            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
        })
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("本机浏览器打开") { _, _ ->
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
