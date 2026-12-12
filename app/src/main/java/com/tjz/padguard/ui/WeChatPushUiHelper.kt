package com.tjz.padguard.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WeChatIlinkBotClient
import com.tjz.padguard.remote.WeChatIlinkBotConfig
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.remote.WeChatPushConfig
import com.tjz.padguard.util.QrCodeBitmapGenerator
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Apple 风格「微信消息通知」双通道独立配置弹窗：
 * - Tab 1（默认推荐）：微信测试号（步骤清晰：填凭据 → 扫码绑家长 → 独立测试）
 * - Tab 2（备用/进阶）：iLink 机器人（平板出码手机 10 秒扫码，独立开关与独立测试）
 * - 底部共用卡片：推送内容开关与晚间日报时间
 */
object WeChatPushUiHelper {

    private val DAILY_TIME_PRESETS = listOf(20 to 30, 21 to 0, 21 to 30, 22 to 0)

    fun showManageDialog(
        activity: Activity,
        store: PolicyStore,
        requireRemoteStepUp: (String, () -> Unit) -> Unit = { _, onGranted -> onGranted() },
        onConfigChanged: () -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)
        val colorGreen = ContextCompat.getColor(activity, R.color.apple_green)
        val colorOrange = ContextCompat.getColor(activity, R.color.apple_orange)
        val colorRed = ContextCompat.getColor(activity, R.color.apple_red)

        var cfg = store.getWeChatPushConfig()
        var lastSavedIlink = cfg.ilinkBot
        var ilinkExpanded = false

        fun saveWeChatConfig(nextCfg: WeChatPushConfig, forceNotifyIlink: Boolean = false) {
            store.saveWeChatPushConfig(nextCfg)
            if (forceNotifyIlink || nextCfg.ilinkBot != lastSavedIlink) {
                lastSavedIlink = nextCfg.ilinkBot
                WeChatIlinkBotClient.notifyConfigChanged()
            } else {
                lastSavedIlink = nextCfg.ilinkBot
            }
        }

        fun makePrimaryBtn(label: String): TextView = TextView(activity).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(colorBrand)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isFocusable = true
        }

        fun makeSecondaryBtn(label: String, textColor: Int = colorBrand): TextView = TextView(activity).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCard)
                setStroke(dp(1), colorDivider)
            }
            isClickable = true
            isFocusable = true
        }

        fun makeGroupCard(): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(colorCard)
            }
            if (isPhone) {
                setPadding(0, dp(10), 0, dp(20))
            } else {
                setPadding(0, dp(16), 0, dp(16))
            }
        }

        if (isPhone) {
            root.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(colorTrack)
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
        }

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        // 顶部标题栏
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(16), dp(12))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "微信消息通知"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "孩子申请加时、安全告警与晚间日报自动推送到家长微信"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkSecondary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorTrack)
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        root.addView(View(activity).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(6))
        }

        // ==================== 主渠道：微信测试号面板 ====================
        val officialPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val officialToggleCard = makeGroupCard()
        val swOfficialEnabled = Switch(activity).apply {
            text = "启用微信测试号推送"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            isChecked = cfg.enabled
        }
        officialToggleCard.addView(swOfficialEnabled)
        val tvOfficialTip = TextView(activity).apply {
            text = "免费稳定、支持爸妈多人同时接收，不与 OpenClaw / Hermes 冲突"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(4), 0, 0)
        }
        officialToggleCard.addView(tvOfficialTip)
        officialPane.addView(officialToggleCard)

        val tvMissingCredWarn = TextView(activity).apply {
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(colorOrange)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.argb(26, Color.red(colorOrange), Color.green(colorOrange), Color.blue(colorOrange)))
                setStroke(dp(1), colorOrange)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            visibility = View.GONE
        }
        officialPane.addView(tvMissingCredWarn)

        // 步骤 1：测试号凭据卡片
        val credCard = makeGroupCard()
        val credHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        credHeader.addView(TextView(activity).apply {
            text = "第 1 步 · 测试号凭据"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val tvCredBadge = TextView(activity).apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        credHeader.addView(tvCredBadge)
        credCard.addView(credHeader)

        val tvCredDesc = TextView(activity).apply {
            textSize = 12f
            setTextColor(colorInkSecondary)
            setPadding(0, dp(4), 0, dp(10))
        }
        credCard.addView(tvCredDesc)

        val btnAutoSetupSandbox = makePrimaryBtn("平板打开测试号（微信扫平板自动配置）").apply {
            (layoutParams as LinearLayout.LayoutParams).bottomMargin = dp(8)
        }
        credCard.addView(btnAutoSetupSandbox)

        val btnConfigSandbox = makeSecondaryBtn("手动填写 / 修改测试号凭据", colorInkPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        credCard.addView(btnConfigSandbox)
        officialPane.addView(credCard)

        // 步骤 2：家长微信账号卡片
        val parentsCard = makeGroupCard()
        parentsCard.addView(TextView(activity).apply {
            text = "第 2 步 · 家长微信账号"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            setPadding(0, 0, 0, dp(6))
        })
        val llParentsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        parentsCard.addView(llParentsBox)

        val btnScanBind = makePrimaryBtn("微信扫码绑定家长")
        parentsCard.addView(btnScanBind)

        val officialActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnSyncFollowers = makeSecondaryBtn("同步已关注", colorInkPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnTestOfficial = makeSecondaryBtn("发测试推送", colorBrand).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        officialActionRow.addView(btnSyncFollowers)
        officialActionRow.addView(btnTestOfficial)
        parentsCard.addView(officialActionRow)
        officialPane.addView(parentsCard)

        body.addView(officialPane)

        // ==================== 底部折叠进阶渠道：iLink 机器人面板 ====================
        val ilinkPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val ilinkCard = makeGroupCard()
        val swIlinkEnabled = Switch(activity).apply {
            text = "启用 iLink 机器人"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            isChecked = cfg.ilinkBot.enabled
        }
        ilinkCard.addView(swIlinkEnabled)

        ilinkCard.addView(TextView(activity).apply {
            text = "免电脑建号：平板出码、手机微信扫一下 10 秒完成，可在「微信Clawbot」直接发「状态 / 加时 / 锁屏」遥控。\n" +
                "注意：同微信号与 OpenClaw / Hermes 互斥；超过 24 小时未对话需发一句「状态」恢复主动提醒。"
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(colorInkSecondary)
            setPadding(0, dp(6), 0, dp(10))
        })

        val tvIlinkStatus = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(colorInkPrimary)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCard)
                setStroke(dp(1), colorDivider)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        ilinkCard.addView(tvIlinkStatus)

        val btnIlinkScan = makePrimaryBtn("微信扫码绑定 iLink")
        ilinkCard.addView(btnIlinkScan)

        val ilinkActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnTestIlink = makeSecondaryBtn("测试 iLink 推送", colorBrand).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnIlinkUnbind = makeSecondaryBtn("解绑", colorRed).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        ilinkActionRow.addView(btnTestIlink)
        ilinkActionRow.addView(btnIlinkUnbind)
        ilinkCard.addView(ilinkActionRow)
        ilinkPane.addView(ilinkCard)

        // ==================== 底部共用卡片：推送内容与日报 ====================
        val sharedCard = makeGroupCard()
        sharedCard.addView(TextView(activity).apply {
            text = "推送内容与晚间日报"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            setPadding(0, 0, 0, dp(6))
        })
        val cbBonus = CheckBox(activity).apply {
            text = "孩子申请临时加时通知"
            textSize = 13.5f
            setTextColor(colorInkPrimary)
            isChecked = cfg.notifyBonusRequest
        }
        val cbSecurity = CheckBox(activity).apply {
            text = "安全告警（急救页 / 密码连错等）"
            textSize = 13.5f
            setTextColor(colorInkPrimary)
            isChecked = cfg.notifySecurityAlert
        }
        val cbDaily = CheckBox(activity).apply {
            text = "每日晚间用机日报（${cfg.dailyReportTimeText()}）"
            textSize = 13.5f
            setTextColor(colorInkPrimary)
            isChecked = cfg.notifyDailyReport
        }
        sharedCard.addView(cbBonus)
        sharedCard.addView(cbSecurity)
        sharedCard.addView(cbDaily)

        var selectedHour = cfg.dailyReportHour
        var selectedMinute = cfg.dailyReportMinute

        val reportRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnCycleTime = makeSecondaryBtn("日报时间 ${cfg.dailyReportTimeText()} ▾", colorInkPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val curIdx = DAILY_TIME_PRESETS.indexOfFirst { it.first == selectedHour && it.second == selectedMinute }
                val next = DAILY_TIME_PRESETS[(curIdx + 1) % DAILY_TIME_PRESETS.size]
                selectedHour = next.first
                selectedMinute = next.second
                val t = String.format("%02d:%02d", selectedHour, selectedMinute)
                cbDaily.text = "每日晚间用机日报（$t）"
                text = "日报时间 $t ▾"
            }
        }
        val btnSendReportNow = makeSecondaryBtn("立即推今日日报", colorBrand).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        reportRow.addView(btnCycleTime)
        reportRow.addView(btnSendReportNow)
        sharedCard.addView(reportRow)
        body.addView(sharedCard)

        val btnSaveAll = makePrimaryBtn("保存配置").apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(2)
        }
        body.addView(btnSaveAll)

        // 通用开源网关 / Webhook（HookLink v1 免密配对，兼容家庭网关/HA/自定义接收端）
        val btnHookLinkManage = makeSecondaryBtn("通用网关 / Webhook（局域网免密一键配对）", colorBrand).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                requireRemoteStepUp("配置通用网关与免密反向控制授权") {
                    HookLinkUiHelper.showManageDialog(activity, store) {
                        onConfigChanged()
                        val hc = store.getHookLinkConfig()
                        text = if (hc.isActive()) {
                            "通用网关 / Webhook（${hc.statusSummary()}）"
                        } else {
                            "通用网关 / Webhook（局域网免密一键配对）"
                        }
                    }
                }
            }
        }
        val initHook = store.getHookLinkConfig()
        if (initHook.isActive()) {
            btnHookLinkManage.text = "通用网关 / Webhook（${initHook.statusSummary()}）"
        }
        body.addView(btnHookLinkManage)

        // 底部折叠「更多通知渠道」（默认收起，已用测试号时不打扰家长）
        val tvMoreIlinkToggle = TextView(activity).apply {
            text = "▸ 更多通知渠道（进阶：iLink 机器人）"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkMuted)
            setPadding(dp(8), dp(14), dp(8), dp(8))
            isClickable = true
            isFocusable = true
        }
        body.addView(tvMoreIlinkToggle)
        body.addView(ilinkPane)

        root.addView(ScrollView(activity).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        fun collectCurrentConfig(): WeChatPushConfig = cfg.copy(
            enabled = swOfficialEnabled.isChecked,
            notifyBonusRequest = cbBonus.isChecked,
            notifySecurityAlert = cbSecurity.isChecked,
            notifyDailyReport = cbDaily.isChecked,
            dailyReportHour = selectedHour,
            dailyReportMinute = selectedMinute,
            ilinkBot = cfg.ilinkBot.copy(enabled = swIlinkEnabled.isChecked)
        )

        fun refreshView() {
            val botActiveBadge = if (cfg.ilinkBot.enabled && cfg.ilinkBot.isBound()) " · 已启用" else ""
            tvMoreIlinkToggle.text = (if (ilinkExpanded) "▾ " else "▸ ") +
                "更多通知渠道（进阶：iLink 机器人$botActiveBadge）"
            ilinkPane.visibility = if (ilinkExpanded) View.VISIBLE else View.GONE

            val hasCreds = cfg.hasOfficialCredentials()
            if (hasCreds) {
                tvCredBadge.text = "已配置"
                tvCredBadge.setTextColor(colorGreen)
                tvCredBadge.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.argb(28, Color.red(colorGreen), Color.green(colorGreen), Color.blue(colorGreen)))
                }
                tvCredDesc.text = "AppID：${WeChatPushConfig.maskSecret(cfg.appId)}（仅保存在本机）"
                btnConfigSandbox.text = "修改测试号凭据"
                tvMissingCredWarn.visibility = View.GONE
            } else {
                tvCredBadge.text = "待填写"
                tvCredBadge.setTextColor(colorOrange)
                tvCredBadge.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.argb(28, Color.red(colorOrange), Color.green(colorOrange), Color.blue(colorOrange)))
                }
                tvCredDesc.text = "需先填入您自己的微信测试号 AppID 与 AppSecret（免费、每日 10 万条）"
                btnConfigSandbox.text = "填写测试号凭据"
                if (cfg.parents.isNotEmpty()) {
                    tvMissingCredWarn.visibility = View.VISIBLE
                    tvMissingCredWarn.text = "提示：已检测到您此前绑定的家长账号，但新版已移除内置公共测试号凭据。请点击下方「填写测试号凭据」填入您自己的 AppID 与 AppSecret，保存后即可恢复推送。"
                } else {
                    tvMissingCredWarn.visibility = View.GONE
                }
            }

            llParentsBox.removeAllViews()
            if (cfg.parents.isEmpty()) {
                llParentsBox.addView(TextView(activity).apply {
                    text = "暂未绑定家长微信，点击下方按钮扫码即可添加（支持爸爸、妈妈同时接收）"
                    textSize = 12f
                    setTextColor(colorInkMuted)
                    setPadding(0, dp(2), 0, dp(2))
                })
            } else {
                for (p in cfg.parents) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(9), dp(10), dp(9))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(colorCard)
                            setStroke(dp(1), colorDivider)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    row.addView(TextView(activity).apply {
                        text = "${p.name}（${WeChatPushConfig.maskSecret(p.openId)}）"
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(colorInkPrimary)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(TextView(activity).apply {
                        text = "解绑"
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(colorRed)
                        setPadding(dp(10), dp(4), dp(4), dp(4))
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

            val bot = cfg.ilinkBot
            swIlinkEnabled.isChecked = bot.enabled
            tvIlinkStatus.text = if (bot.isBound()) {
                val ctxState = if (bot.hasFreshContextToken()) {
                    "24h 主动提醒已激活"
                } else {
                    "请在微信「微信Clawbot」发一句「状态」激活主动提醒"
                }
                "已绑定：${bot.parentName}（${WeChatPushConfig.maskSecret(bot.boundUserId)}）\n$ctxState"
            } else {
                "当前未绑定 iLink 机器人"
            }
            btnIlinkUnbind.visibility = if (bot.isBound()) View.VISIBLE else View.GONE
        }

        tvMoreIlinkToggle.setOnClickListener {
            ilinkExpanded = !ilinkExpanded
            refreshView()
        }

        btnAutoSetupSandbox.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            dialog.dismiss()
            activity.startActivity(android.content.Intent(activity, WeChatSandboxAutoSetupActivity::class.java))
        }

        btnConfigSandbox.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            showSandboxCredentialsDialog(activity, store) { updated ->
                cfg = updated
                swOfficialEnabled.isChecked = updated.enabled
                onConfigChanged()
                refreshView()
            }
        }

        btnScanBind.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            if (!cfg.hasOfficialCredentials()) {
                Toast.makeText(activity, "请先完成第 1 步：填写微信测试号凭据", Toast.LENGTH_SHORT).show()
                showSandboxCredentialsDialog(activity, store) { updated ->
                    cfg = updated
                    swOfficialEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            } else {
                promptParentNameAndScanOfficialQr(activity, store, cfg) { updated ->
                    cfg = updated
                    swOfficialEnabled.isChecked = updated.enabled
                    onConfigChanged()
                    refreshView()
                }
            }
        }

        btnSyncFollowers.setOnClickListener {
            cfg = collectCurrentConfig()
            saveWeChatConfig(cfg)
            if (!cfg.hasOfficialCredentials()) {
                Toast.makeText(activity, "请先填写微信测试号 AppID 与 AppSecret", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnSyncFollowers.isEnabled = false
            btnSyncFollowers.text = "同步中..."
            Thread {
                val res = WeChatOfficialPushClient.listFollowerOpenIdsSync(
                    cfg.effectiveAppId(),
                    cfg.effectiveAppSecret()
                )
                activity.runOnUiThread {
                    btnSyncFollowers.isEnabled = true
                    btnSyncFollowers.text = "同步已关注"
                    if (res.isFailure) {
                        Toast.makeText(activity, "同步失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val openIds = res.getOrDefault(emptyList()).distinct()
                    if (openIds.isEmpty()) {
                        Toast.makeText(activity, "测试号暂无关注者，请点「微信扫码绑定家长」扫码关注", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val currentCfg = store.getWeChatPushConfig()
                    val nowSec = System.currentTimeMillis() / 1000L
                    var updated = currentCfg
                    var added = 0
                    for (oid in openIds) {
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
                    updated = updated.copy(enabled = true)
                    saveWeChatConfig(updated)
                    cfg = updated
                    swOfficialEnabled.isChecked = true
                    onConfigChanged()
                    refreshView()
                    WeChatOfficialPushClient.sendOfficialTestMessageAsync(activity, updated) { pushRes ->
                        val msg = if (pushRes.isSuccess) {
                            if (added > 0) "已自动绑定 $added 位家长并发送测试卡片，请看手机微信" else "已向全部已绑定家长发送测试卡片，请看手机微信"
                        } else {
                            if (added > 0) "已绑定 $added 位家长（发测试卡片失败：${pushRes.exceptionOrNull()?.message}）" else "发送失败：${pushRes.exceptionOrNull()?.message}"
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        // 测试号专属测试按钮（绝不误提 iLink Bot）
        btnTestOfficial.setOnClickListener {
            val current = collectCurrentConfig().copy(enabled = true)
            swOfficialEnabled.isChecked = true
            saveWeChatConfig(current)
            cfg = current
            if (!current.hasOfficialCredentials()) {
                Toast.makeText(activity, "请先完成第 1 步：填写您自己的测试号 AppID 与 AppSecret", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (current.parents.isEmpty()) {
                Toast.makeText(activity, "请先完成第 2 步：微信扫码绑定至少一位家长", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnTestOfficial.isEnabled = false
            btnTestOfficial.text = "发送中..."
            WeChatOfficialPushClient.sendOfficialTestMessageAsync(activity, current) { res ->
                btnTestOfficial.isEnabled = true
                btnTestOfficial.text = "发测试推送"
                if (res.isSuccess) {
                    Toast.makeText(activity, "${res.getOrNull()}，请查看家长微信", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "测试失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        // iLink 专属测试按钮
        btnTestIlink.setOnClickListener {
            val current = collectCurrentConfig()
            saveWeChatConfig(current)
            cfg = current
            if (!current.ilinkBot.isBound()) {
                Toast.makeText(activity, "请先点击「微信扫码绑定 iLink」完成绑定", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnTestIlink.isEnabled = false
            btnTestIlink.text = "发送中..."
            WeChatOfficialPushClient.sendIlinkTestMessageAsync(activity, current) { res ->
                btnTestIlink.isEnabled = true
                btnTestIlink.text = "测试 iLink 推送"
                if (res.isSuccess) {
                    Toast.makeText(activity, "${res.getOrNull()}，请查看微信「微信Clawbot」", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "发送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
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
            Toast.makeText(activity, "已解绑 iLink 机器人", Toast.LENGTH_SHORT).show()
        }

        btnSendReportNow.setOnClickListener {
            val current = collectCurrentConfig()
            saveWeChatConfig(current)
            cfg = current
            if (!current.isAnyPushChannelActive() && !store.getHookLinkConfig().isActive()) {
                val hint = if (!current.hasOfficialCredentials()) {
                    "请先配对通用网关，或完成第 1 步配置微信测试号凭据"
                } else if (current.parents.isEmpty()) {
                    "请先配对通用网关，或扫码绑定至少一位家长微信"
                } else {
                    "请先启用通用网关或微信测试号推送开关"
                }
                Toast.makeText(activity, hint, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            btnSendReportNow.isEnabled = false
            btnSendReportNow.text = "发送中..."
            WeChatOfficialPushClient.sendDailyReportAsync(activity, LocalDate.now().toString(), manual = true) { res ->
                btnSendReportNow.isEnabled = true
                btnSendReportNow.text = "立即推今日日报"
                if (res.isSuccess) {
                    Toast.makeText(activity, "今日用机日报已发送到家长微信", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(activity, "推送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnSaveAll.setOnClickListener {
            val finalCfg = collectCurrentConfig()
            saveWeChatConfig(finalCfg, forceNotifyIlink = true)
            AuditLogStore.get(activity).logEvent(
                AuditEventType.POLICY_CHANGE,
                "保存微信消息通知配置",
                finalCfg.statusSummary()
            )
            onConfigChanged()
            dialog.dismiss()
            Toast.makeText(activity, "微信消息通知配置已保存", Toast.LENGTH_SHORT).show()
        }

        refreshView()

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(440), (activity.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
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
        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val etName = EditText(activity).apply {
            hint = "家长称呼（如 爸爸 / 妈妈）"
            setText(defaultName)
            setSelection(text.length)
            textSize = 14.5f
            setTextColor(colorInkPrimary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCanvas)
                setStroke(dp(1), colorDivider)
            }
        }
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        for (preset in listOf("爸爸", "妈妈", "爷爷/奶奶")) {
            quickRow.addView(TextView(activity).apply {
                text = preset
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(colorBrand)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(colorCard)
                    setStroke(dp(1), colorDivider)
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    etName.setText(preset)
                    etName.setSelection(preset.length)
                }
            })
        }
        box.addView(TextView(activity).apply {
            text = "选择即将扫码的家长称呼（支持多位家长分别扫码）："
            textSize = 13f
            setTextColor(colorInkSecondary)
            setPadding(0, 0, 0, dp(8))
        })
        box.addView(etName)
        box.addView(quickRow)

        AlertDialog.Builder(activity)
            .setTitle("微信测试号扫码绑定")
            .setView(box)
            .setPositiveButton("生成绑定二维码") { _, _ ->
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
            text = "正在向微信生成专属关注二维码..."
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
            text = "等待手机微信扫码关注，关注后将自动绑定并发送测试卡片"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
        }
        val btnSendVerifyToExisting = TextView(activity).apply {
            text = "已关注过？直接绑定并发测试卡片"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.apple_green))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
            visibility = View.GONE
        }

        // 绑定成功状态卡（在原弹窗原地展示，不自动闪关，等待家长确认收到微信卡片后手动点完成）
        val successBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(10), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
        }
        successBox.addView(TextView(activity).apply {
            text = "✅"
            textSize = 38f
            gravity = Gravity.CENTER
        })
        val tvSuccessTitle = TextView(activity).apply {
            text = "绑定成功"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
            setPadding(0, dp(8), 0, dp(6))
        }
        val tvSuccessMsg = TextView(activity).apply {
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(16))
        }
        val btnResendSuccessTest = TextView(activity).apply {
            text = "没收到？重发测试卡片"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
                setStroke(dp(1), ContextCompat.getColor(activity, R.color.divider_line))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val btnCloseSuccess = TextView(activity).apply {
            text = "完成了，关闭"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.apple_green))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        successBox.addView(tvSuccessTitle)
        successBox.addView(tvSuccessMsg)
        successBox.addView(btnResendSuccessTest)
        successBox.addView(btnCloseSuccess)

        root.addView(tvGuide)
        root.addView(progress)
        root.addView(ivQr)
        root.addView(tvPoll)
        root.addView(btnSendVerifyToExisting)
        root.addView(successBox)

        val active = AtomicBoolean(true)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("微信扫一扫绑定「$parentName」")
            .setView(root)
            .setNegativeButton("取消") { _, _ -> active.set(false) }
            .create()
        dialog.setOnDismissListener { active.set(false) }
        btnCloseSuccess.setOnClickListener { runCatching { dialog.dismiss() } }
        dialog.show()

        fun showBoundSuccessState(updatedCfg: WeChatPushConfig, boundSummary: String) {
            tvGuide.visibility = View.GONE
            progress.visibility = View.GONE
            ivQr.visibility = View.GONE
            tvPoll.visibility = View.GONE
            btnSendVerifyToExisting.visibility = View.GONE
            successBox.visibility = View.VISIBLE
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.visibility = View.GONE
            tvSuccessTitle.text = "绑定成功（$boundSummary）"
            tvSuccessMsg.text = "正在向手机微信发送测试卡片，请稍候..."
            btnResendSuccessTest.setOnClickListener {
                btnResendSuccessTest.isEnabled = false
                btnResendSuccessTest.text = "正在重新发送..."
                WeChatOfficialPushClient.sendOfficialTestMessageAsync(activity, updatedCfg) { pushRes ->
                    btnResendSuccessTest.isEnabled = true
                    btnResendSuccessTest.text = "没收到？重发测试卡片"
                    tvSuccessMsg.text = if (pushRes.isSuccess) {
                        "已重新发送微信测试卡片！请查看手机微信，确认收到后点下方「完成了，关闭」。"
                    } else {
                        "重发失败：${pushRes.exceptionOrNull()?.message}"
                    }
                }
            }
            WeChatOfficialPushClient.sendOfficialTestMessageAsync(activity, updatedCfg) { pushRes ->
                if (activity.isFinishing || activity.isDestroyed) return@sendOfficialTestMessageAsync
                tvSuccessMsg.text = if (pushRes.isSuccess) {
                    "已向手机微信发送测试卡片！请查看手机确认收到，再点击下方「完成了，关闭」。"
                } else {
                    "账号已绑定成功，但测试卡片发送失败（${pushRes.exceptionOrNull()?.message}），可点下方重试。"
                }
            }
        }

        Thread {
            val sessionRes = WeChatOfficialPushClient.createBindQrSessionSync(appId, appSecret, parentName)
            if (!active.get() || activity.isFinishing) return@Thread
            if (sessionRes.isFailure) {
                val msg = sessionRes.exceptionOrNull()?.message ?: "申请二维码失败"
                activity.runOnUiThread {
                    if (!active.get()) return@runOnUiThread
                    progress.visibility = View.GONE
                    tvGuide.text = "生成二维码失败：$msg\n\n请核对微信测试号 AppID 与 AppSecret 是否正确。"
                }
                return@Thread
            }
            val session = sessionRes.getOrThrow()
            val alreadyBoundIds = store.getWeChatPushConfig().parents.map { it.openId }.toSet()
            val unboundExisting = session.baselineOpenIds.filter { it !in alreadyBoundIds }

            val bmp = QrCodeBitmapGenerator.generate(session.qrContentUrl, sizePx = dp(236).coerceAtLeast(480))
            if (!active.get() || activity.isFinishing) return@Thread
            activity.runOnUiThread {
                if (!active.get()) return@runOnUiThread
                progress.visibility = View.GONE
                if (bmp != null) {
                    ivQr.setImageBitmap(bmp)
                    ivQr.visibility = View.VISIBLE
                }
                tvGuide.text = "请用「$parentName」的微信扫一扫下方二维码并点关注，关注后将自动绑定并立刻发测试卡片"

                if (unboundExisting.isNotEmpty()) {
                    btnSendVerifyToExisting.visibility = View.VISIBLE
                    btnSendVerifyToExisting.text = "已关注过？直接绑定并发测试卡片（${unboundExisting.size} 人）"
                    btnSendVerifyToExisting.setOnClickListener {
                        active.set(false)
                        val nowSec = System.currentTimeMillis() / 1000L
                        var updated = store.getWeChatPushConfig()
                        val boundNames = mutableListOf<String>()
                        unboundExisting.forEachIndexed { idx, oid ->
                            val label = if (idx == 0) parentName else when (updated.parents.size) {
                                0 -> "爸爸"
                                1 -> "妈妈"
                                else -> "家长${updated.parents.size + 1}"
                            }
                            updated = updated.upsertParent(oid, label, nowSec)
                            boundNames.add(label)
                        }
                        updated = updated.copy(enabled = true)
                        store.saveWeChatPushConfig(updated)
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "一键绑定已关注家长（${unboundExisting.size} 位）",
                            unboundExisting.joinToString(",") { WeChatPushConfig.maskSecret(it) }
                        )
                        onBound(updated)
                        showBoundSuccessState(updated, boundNames.joinToString("、"))
                    }
                }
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
                    val currentBound = store.getWeChatPushConfig().parents.map { it.openId }.toSet()
                    val newlyAdded = followers.firstOrNull { candidate ->
                        candidate !in session.baselineOpenIds && candidate !in currentBound
                    }
                    if (newlyAdded != null) {
                        active.set(false)
                        val nowSec = System.currentTimeMillis() / 1000L
                        val updated = store.getWeChatPushConfig()
                            .upsertParent(newlyAdded, parentName, nowSec)
                            .copy(enabled = true)
                        store.saveWeChatPushConfig(updated)
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "微信扫码自动绑定「$parentName」",
                            "OpenID=${WeChatPushConfig.maskSecret(newlyAdded)}"
                        )
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            onBound(updated)
                            showBoundSuccessState(updated, parentName)
                        }
                        return@Thread
                    }
                    val remainSec = (maxAttempts - attempt) * 3
                    activity.runOnUiThread {
                        if (active.get()) {
                            tvPoll.text = "等待微信扫码关注中...（剩余 ${remainSec} 秒）"
                        }
                    }
                }
            }
            if (active.compareAndSet(true, false) && !activity.isFinishing) {
                activity.runOnUiThread {
                    tvPoll.text = "二维码已超时，请关闭后重试或点上方按钮发验证卡片"
                }
            }
        }.apply {
            name = "SproutGuard-WxOfficialQrPoll"
            isDaemon = true
            start()
        }
    }

    /**
     * 方案 2 核心流程：向候选微信号逐一发送带 4 位随机验证码的微信模板消息卡片，
     * 家长看自己手机微信收到哪个验证码，在平板点对应按钮即可精准绑定并同步验证推送已通。
     */
    private fun startVerifyCardBindingFlow(
        activity: Activity,
        store: PolicyStore,
        cfg: WeChatPushConfig,
        parentName: String,
        candidateOpenIds: List<String>,
        onBound: (WeChatPushConfig) -> Unit
    ) {
        if (candidateOpenIds.isEmpty()) return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)
        val colorRed = ContextCompat.getColor(activity, R.color.apple_red)

        val progressBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(22), dp(24), dp(20))
        }
        progressBox.addView(ProgressBar(activity))
        progressBox.addView(TextView(activity).apply {
            text = "正在向 ${candidateOpenIds.size} 位已关注微信发送验证卡片..."
            textSize = 13.5f
            setTextColor(colorInkSecondary)
            setPadding(0, dp(12), 0, 0)
        })
        val loadingDlg = AlertDialog.Builder(activity)
            .setView(progressBox)
            .setCancelable(false)
            .create()
        loadingDlg.show()

        val rng = java.security.SecureRandom()
        val usedCodes = hashSetOf<String>()
        val targets = candidateOpenIds.take(8).map { oid ->
            var code: String
            do {
                code = String.format("%04d", 1000 + rng.nextInt(9000))
            } while (!usedCodes.add(code))
            oid to code
        }
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()

        Thread {
            val sentItems = mutableListOf<Pair<String, String>>()
            val failures = mutableListOf<String>()
            for ((oid, code) in targets) {
                val res = WeChatOfficialPushClient.sendVerificationCardToOpenIdSync(
                    cfg = cfg,
                    openId = oid,
                    parentName = parentName,
                    verifyCode = code,
                    consoleBaseUrl = consoleUrl
                )
                if (res.isSuccess) {
                    sentItems.add(oid to code)
                } else {
                    failures.add(res.exceptionOrNull()?.message ?: "发送失败")
                }
            }
            activity.runOnUiThread {
                runCatching { loadingDlg.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (sentItems.isEmpty()) {
                    AlertDialog.Builder(activity)
                        .setTitle("发送验证卡片失败")
                        .setMessage("未能成功发送验证卡片：${failures.firstOrNull() ?: "未知错误"}\n\n请检查测试号是否已创建消息模板，以及网络是否正常。")
                        .setPositiveButton("知道了", null)
                        .show()
                    return@runOnUiThread
                }

                val body = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(14), dp(20), dp(10))
                }
                body.addView(TextView(activity).apply {
                    text = if (sentItems.size == 1) {
                        "已向微信发送验证卡片！请查看「$parentName」的微信，确认收到下方验证码后点击确认绑定："
                    } else {
                        "已向测试号内的 ${sentItems.size} 个微信号分别发送了不同验证码的卡片！请看「$parentName」的微信收到了哪一个，点击对应卡片即可精准绑定："
                    }
                    textSize = 13f
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setTextColor(colorInkSecondary)
                    setPadding(0, 0, 0, dp(12))
                })

                var confirmDlg: AlertDialog? = null
                for ((oid, code) in sentItems) {
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(14), dp(12), dp(14), dp(12))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(12).toFloat()
                            setColor(colorCanvas)
                            setStroke(dp(1), colorDivider)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            runCatching { confirmDlg?.dismiss() }
                            val nowSec = System.currentTimeMillis() / 1000L
                            val updated = store.getWeChatPushConfig()
                                .upsertParent(oid, parentName, nowSec)
                                .copy(enabled = true)
                            store.saveWeChatPushConfig(updated)
                            AuditLogStore.get(activity).logEvent(
                                AuditEventType.POLICY_CHANGE,
                                "微信验证卡片确认绑定「$parentName」",
                                "OpenID=${WeChatPushConfig.maskSecret(oid)} · code=$code"
                            )
                            Toast.makeText(activity, "已绑定「$parentName」且微信推送已连通！", Toast.LENGTH_LONG).show()
                            onBound(updated)
                        }
                    }
                    val leftCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    leftCol.addView(TextView(activity).apply {
                        text = "验证码 $code"
                        textSize = 17f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(colorInkPrimary)
                    })
                    leftCol.addView(TextView(activity).apply {
                        text = "账号 ${WeChatPushConfig.maskSecret(oid)}"
                        textSize = 12f
                        setTextColor(colorInkSecondary)
                        setPadding(0, dp(2), 0, 0)
                    })
                    card.addView(leftCol)
                    card.addView(TextView(activity).apply {
                        text = "收到此码 · 绑定"
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(9).toFloat()
                            setColor(colorBrand)
                        }
                    })
                    body.addView(card)
                }

                if (failures.isNotEmpty()) {
                    body.addView(TextView(activity).apply {
                        text = "注：另有 ${failures.size} 个账号发送失败（${failures.first()}）"
                        textSize = 11.5f
                        setTextColor(colorRed)
                        setPadding(0, dp(4), 0, 0)
                    })
                }

                confirmDlg = AlertDialog.Builder(activity)
                    .setTitle("确认微信验证卡片")
                    .setView(ScrollView(activity).apply { addView(body) })
                    .setNegativeButton("取消", null)
                    .create()
                confirmDlg?.show()
            }
        }.apply {
            name = "SproutGuard-WxVerifyCard"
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
            text = "正在向微信 iLink 申请扫码登录二维码..."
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
            text = "提醒：若该微信号已绑定 Hermes / OpenClaw 会被顶掉"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.apple_orange))
        }
        root.addView(tvGuide)
        root.addView(progress)
        root.addView(ivQr)
        root.addView(tvPoll)

        val active = AtomicBoolean(true)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("微信扫码绑定 iLink 机器人")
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
                tvGuide.text = "请用手机微信扫一扫下方二维码并点确认，绑定后可在「微信Clawbot」直接发文字遥控"
            }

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
                            "微信 iLink 机器人扫码绑定成功",
                            "botId=${WeChatPushConfig.maskSecret(poll.botId)}"
                        )
                        activity.runOnUiThread {
                            runCatching { dialog.dismiss() }
                            Toast.makeText(
                                activity,
                                "绑定成功！在微信「微信Clawbot」发一句「状态」即可开始控制",
                                Toast.LENGTH_LONG
                            ).show()
                            onBound(updated)
                        }
                        return@Thread
                    }
                    is WeChatIlinkBotClient.QrPollResult.Scanned -> {
                        activity.runOnUiThread {
                            if (active.get()) tvPoll.text = "已扫码，请在手机微信上点「确认登录」..."
                        }
                    }
                    is WeChatIlinkBotClient.QrPollResult.Expired -> {
                        active.set(false)
                        activity.runOnUiThread {
                            tvPoll.text = "二维码已过期，请关闭后重新扫码"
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

        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)

        fun styledInput(hintText: String, initialValue: String, visiblePass: Boolean = true): EditText =
            EditText(activity).apply {
                hint = hintText
                setText(initialValue)
                textSize = 14f
                setTextColor(colorInkPrimary)
                setHintTextColor(colorInkMuted)
                if (visiblePass) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                }
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(colorCanvas)
                    setStroke(dp(1), colorDivider)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4); bottomMargin = dp(10) }
            }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        root.addView(TextView(activity).apply {
            text = "1 分钟免费开通自己的微信测试号（凭据仅存本机）：\n" +
                "1) 请在电脑浏览器（或另一台设备）打开测试号网址，用家长微信扫码登录（微信内直接打开无法自己扫自己）；\n" +
                "2) 下滑点「新增测试模板」，标题填「青芽守护提醒」，正文粘贴下方推荐模板；\n" +
                "3) 将页面顶部的 appID 与 appsecret 填到下方保存即可。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(colorInkSecondary)
            setPadding(0, 0, 0, dp(10))
        })

        val etAppId = styledInput("微信测试号 AppID（wx 开头）", current.appId)
        val etAppSecret = styledInput("微信测试号 AppSecret", current.appSecret)
        val etTemplateId = styledInput("模板 ID（推荐留空自动识别）", current.templateId, visiblePass = false)

        root.addView(TextView(activity).apply { text = "测试号 AppID"; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(colorInkPrimary) })
        root.addView(etAppId)
        root.addView(TextView(activity).apply { text = "测试号 AppSecret"; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(colorInkPrimary) })
        root.addView(etAppSecret)
        root.addView(TextView(activity).apply { text = "模板 ID（可选）"; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(colorInkPrimary) })
        root.addView(etTemplateId)

        val helperRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        fun helperBtn(label: String, onTap: () -> Unit): TextView = TextView(activity).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCard)
                setStroke(dp(1), colorDivider)
            }
            setOnClickListener { onTap() }
        }
        helperRow.addView(helperBtn("复制测试号网址") {
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("WeChatSandboxUrl", WeChatOfficialPushClient.SANDBOX_LOGIN_URL))
            Toast.makeText(activity, "已复制测试号网址，请在电脑浏览器打开并微信扫码", Toast.LENGTH_LONG).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        })
        helperRow.addView(helperBtn("复制推荐模板正文") {
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("SproutGuardWeChatTemplate", WeChatOfficialPushClient.RECOMMENDED_TEMPLATE_BODY))
            Toast.makeText(activity, "已复制模板正文，粘贴到「新增测试模板」即可", Toast.LENGTH_LONG).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        root.addView(helperRow)

        AlertDialog.Builder(activity)
            .setTitle("配置微信测试号凭据")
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
                Toast.makeText(activity, "微信测试号凭据已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
