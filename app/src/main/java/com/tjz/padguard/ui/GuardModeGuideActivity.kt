package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentSessionGuard
import com.tjz.padguard.service.GuardAccessibilityService

/**
 * 极简「守护模式选择与开启指南」页（无视频、无外链，手机与平板自适应）：
 * - 模式一：轻量辅助守护（免电脑，点哪步直接弹出对应系统设置页，返回自动刷新打勾）
 * - 模式二：企业级强力锁定（极简 3 步说明 + 一键复制 AI 助手指导 Prompt / 纯 ADB 激活命令）
 */
class GuardModeGuideActivity : AppCompatActivity() {

    private enum class GuideScreen { OVERVIEW, LIGHTWEIGHT, ENTERPRISE }

    private var currentScreen: GuideScreen = GuideScreen.OVERVIEW
    private lateinit var sessionGuard: ParentSessionGuard
    private lateinit var tvTopBack: TextView
    private lateinit var tvTopTitle: TextView
    private lateinit var llBody: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val initMode = intent?.getStringExtra(EXTRA_INITIAL_SCREEN)
        currentScreen = when (initMode) {
            SCREEN_LIGHTWEIGHT -> GuideScreen.LIGHTWEIGHT
            SCREEN_ENTERPRISE -> GuideScreen.ENTERPRISE
            else -> GuideScreen.OVERVIEW
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBack()
            }
        })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.bg_canvas))
        }

        // 顶部 iOS 风格导航栏
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(14), dp(8))
        }
        tvTopBack = TextView(this).apply {
            text = "‹ 返回"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.brand_primary))
            setPadding(dp(8), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { navigateBack() }
        }
        tvTopTitle = TextView(this).apply {
            text = "守护模式"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val rightSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(1))
        }
        topBar.addView(tvTopBack)
        topBar.addView(tvTopTitle)
        topBar.addView(rightSpacer)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val centerWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }
        llBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val maxW = if (OemCompatibility.isTablet(this@GuardModeGuideActivity)) {
                minOf(dp(560), (resources.displayMetrics.widthPixels * 0.86f).toInt())
            } else {
                ViewGroup.LayoutParams.MATCH_PARENT
            }
            layoutParams = LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        centerWrapper.addView(llBody)
        scroll.addView(centerWrapper)
        root.addView(scroll)

        setContentView(root)
        OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        sessionGuard = ParentSessionGuard(this).also { it.onCreate() }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (sessionGuard.onResume()) return
        render()
    }

    override fun onPause() {
        sessionGuard.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::sessionGuard.isInitialized) sessionGuard.onUserInteraction()
    }

    override fun onDestroy() {
        if (::sessionGuard.isInitialized) sessionGuard.onDestroy()
        super.onDestroy()
    }

    private fun navigateBack() {
        if (currentScreen != GuideScreen.OVERVIEW) {
            currentScreen = GuideScreen.OVERVIEW
            render()
        } else {
            finish()
        }
    }

    private fun render() {
        llBody.removeAllViews()
        when (currentScreen) {
            GuideScreen.OVERVIEW -> {
                tvTopBack.text = "‹ 返回"
                tvTopTitle.text = "选择守护模式"
                renderOverview()
            }
            GuideScreen.LIGHTWEIGHT -> {
                tvTopBack.text = "‹ 模式"
                tvTopTitle.text = "轻量辅助守护"
                renderLightweightGuide()
            }
            GuideScreen.ENTERPRISE -> {
                tvTopBack.text = "‹ 模式"
                tvTopTitle.text = "企业级强力锁定"
                renderEnterpriseGuide()
            }
        }
    }

    private fun renderOverview() {
        val tier = KioskController.resolveProtectionTier(this)
        val (statusTitle, statusDesc, bgHex, accentRes) = when (tier) {
            KioskController.ProtectionTier.ENTERPRISE_STRONG -> Quad(
                "当前状态：企业级强力锁定已生效",
                "硬件级防退桌面、防卸载、禁下拉通知栏与静默升级均已就绪。",
                "#E8F8ED",
                R.color.apple_green
            )
            KioskController.ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY -> Quad(
                "当前状态：轻量辅助守护运行中",
                "已支持控时、冷却与拦截未开放应用/系统设置；如需防卸载与禁下拉，可升级至企业级锁定。",
                "#FFF4E5",
                R.color.apple_orange
            )
            KioskController.ProtectionTier.NOT_READY -> Quad(
                "当前状态：尚未开启守护模式",
                "设备目前不具备锁定与计时拦截条件，请根据使用场景任选下方一档完成开启。",
                "#FDECEB",
                R.color.apple_red
            )
        }
        llBody.addView(buildStatusBanner(statusTitle, statusDesc, bgHex, accentRes))

        // 卡片 1：轻量辅助守护
        llBody.addView(
            buildModeCard(
                badge = "免电脑 · 30 秒开启",
                badgeBgHex = "#FFF4E5",
                badgeColorRes = R.color.apple_orange,
                title = "轻量辅助守护",
                subtitle = "适合家长手机临时借给孩子，或先快速体验不想连电脑",
                pros = listOf(
                    "完整 4D 计时、单次冷却、共享总时长池与睡眠时段",
                    "自动拦截未在白名单的应用，并阻止进入系统设置/安装器",
                    "纯手机端点击开启，无需电脑与数据线"
                ),
                limitation = "局限：无法禁止下拉通知栏与多任务切屏，也不防高年级孩子主动卸载。",
                ctaText = if (tier == KioskController.ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY) {
                    "查看权限状态 →"
                } else {
                    "立即开启轻量守护 →"
                },
                primaryCta = tier == KioskController.ProtectionTier.NOT_READY
            ) {
                currentScreen = GuideScreen.LIGHTWEIGHT
                render()
            }
        )

        // 卡片 2：企业级强力锁定
        llBody.addView(
            buildModeCard(
                badge = "孩子专机推荐 · 最高强度",
                badgeBgHex = "#E5F1FF",
                badgeColorRes = R.color.brand_primary,
                title = "企业级强力锁定（Device Owner）",
                subtitle = "适合孩子专用平板或严格管控手机，硬件级防破解",
                pros = listOf(
                    "硬件级 LockTask 锁定桌面，彻底防退回原桌面、防卸载",
                    "锁定态自动禁止下拉通知栏，到时系统级冻结挂起应用",
                    "支持静默 OTA 升级与可选「极致防破解模式（禁 USB 调试）」"
                ),
                limitation = "前提：首次需连电脑 USB 执行一次 ADB 激活（约 3 分钟，提供 AI 一键指导 Prompt）。",
                ctaText = if (tier == KioskController.ProtectionTier.ENTERPRISE_STRONG) {
                    "已激活 · 查看说明 →"
                } else {
                    "查看激活步骤与一键复制 →"
                },
                primaryCta = tier != KioskController.ProtectionTier.NOT_READY
            ) {
                currentScreen = GuideScreen.ENTERPRISE
                render()
            }
        )
    }

    private fun renderLightweightGuide() {
        val hasUsage = KioskController.hasUsageStatsPermission(this)
        val hasA11y = GuardAccessibilityService.isServiceConnected
        val isHome = KioskController.isDefaultHomeApp(this)
        val ready = hasUsage && hasA11y

        llBody.addView(
            buildStatusBanner(
                title = if (ready) "轻量辅助守护已生效 ✓" else "完成以下前 2 步即可生效",
                desc = if (ready) {
                    "青芽守护已开始按规则计时，并自动拦截未开放应用与系统设置。返回桌面即可使用。"
                } else {
                    "直接点击下方对应步骤，系统会弹出授权页，开启后返回本页会自动打勾。"
                },
                bgHex = if (ready) "#E8F8ED" else "#FFF4E5",
                accentRes = if (ready) R.color.apple_green else R.color.apple_orange
            )
        )

        val checklistCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        fun addStepRow(
            stepNo: String,
            title: String,
            desc: String,
            done: Boolean,
            optional: Boolean = false,
            addDivider: Boolean = false,
            onTap: () -> Unit
        ) {
            if (addDivider) {
                checklistCard.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(18)
                    }
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                isClickable = true
                isFocusable = true
                setOnClickListener { onTap() }
            }
            val badge = TextView(this).apply {
                text = if (done) "✓" else stepNo
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(
                    if (done) Color.WHITE else ContextCompat.getColor(
                        this@GuardModeGuideActivity,
                        if (optional) R.color.ink_secondary else R.color.brand_primary
                    )
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        ContextCompat.getColor(
                            this@GuardModeGuideActivity,
                            when {
                                done -> R.color.apple_green
                                optional -> R.color.bg_segment_track
                                else -> R.color.brand_primary_soft
                            }
                        )
                    )
                }
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = title
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
            })
            col.addView(TextView(this).apply {
                text = desc
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_secondary))
                setPadding(0, dp(3), dp(10), 0)
            })
            val actionPill = TextView(this).apply {
                text = if (done) "已开启" else "去开启"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setTextColor(
                    if (done) ContextCompat.getColor(this@GuardModeGuideActivity, R.color.apple_green)
                    else Color.WHITE
                )
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(
                        if (done) Color.parseColor("#E8F8ED")
                        else ContextCompat.getColor(
                            this@GuardModeGuideActivity,
                            if (optional) R.color.ink_secondary else R.color.brand_primary
                        )
                    )
                }
            }
            row.addView(badge)
            row.addView(col)
            row.addView(actionPill)
            checklistCard.addView(row)
        }

        addStepRow(
            stepNo = "1",
            title = "使用情况访问权限（必选）",
            desc = "在列表中找到「青芽守护」并打开开关，用于统计各应用时长与单次倒计时。",
            done = hasUsage
        ) {
            ParentAuthSessionManager.global.grantExternalSettingsGrace(SystemClock.elapsedRealtime())
            runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                .onFailure { Toast.makeText(this, "请手动前往系统设置开启使用情况访问权限", Toast.LENGTH_SHORT).show() }
        }

        addStepRow(
            stepNo = "2",
            title = "青芽守护无障碍守护服务（必选）",
            desc = "在「已下载的应用 / 无障碍」中找到「青芽守护（内置全面屏手势与防退保护）」并开启。",
            done = hasA11y,
            addDivider = true
        ) {
            ParentAuthSessionManager.global.grantExternalSettingsGrace(SystemClock.elapsedRealtime())
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { Toast.makeText(this, "请手动前往系统无障碍设置开启", Toast.LENGTH_SHORT).show() }
        }

        addStepRow(
            stepNo = "3",
            title = "设为系统默认桌面（可选增强）",
            desc = "将「默认主屏幕应用」设为青芽守护后，孩子按 Home 键或上滑都会直接回到青芽守护桌面。",
            done = isHome,
            optional = true,
            addDivider = true
        ) {
            ParentAuthSessionManager.global.grantExternalSettingsGrace(SystemClock.elapsedRealtime())
            runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                .onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                }
        }

        llBody.addView(checklistCard)

        llBody.addView(TextView(this).apply {
            text = "提示：轻量辅助模式受系统权限所限，无法阻止下拉通知栏或强制卸载；如需长期锁定孩子的专用设备，建议升级为「企业级强力锁定」。"
            textSize = 12.5f
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_muted))
            setPadding(dp(6), dp(14), dp(6), dp(4))
        })
    }

    private fun renderEnterpriseGuide() {
        val isDo = KioskController.isDeviceOwner(this)
        val hasUsage = KioskController.hasUsageStatsPermission(this)

        llBody.addView(
            buildStatusBanner(
                title = if (isDo) "Device Owner 企业级授权已激活 ✓" else "等待通过电脑 USB 激活 Device Owner",
                desc = if (isDo) {
                    if (hasUsage) "所有企业级硬件锁定能力已全部就绪。"
                    else "Device Owner 已激活，还差「使用情况访问权限」即可生效。"
                } else {
                    "只需在电脑上执行一次激活命令，后续拔线永久生效，重启不失效。"
                },
                bgHex = if (isDo) "#E8F8ED" else "#E5F1FF",
                accentRes = if (isDo) R.color.apple_green else R.color.brand_primary
            )
        )

        // 极简 3 步纯文说明卡片
        val docCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        docCard.addView(TextView(this).apply {
            text = "3 步完成激活（约 3 分钟）"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
        })

        val steps = listOf(
            "1. 设备准备" to "在手机/平板「设置 → 开发者选项」打开 USB 调试（小米设备需同时打开「USB 调试（安全设置）」）；然后暂时退出本机已登录的小米/谷歌/微信等系统账号（激活完即可立刻重新登录）。",
            "2. 电脑执行激活" to "用数据线将设备连接电脑。如果不熟悉命令行，直接点下方「一键复制 AI 助手指导 Prompt」，粘贴到电脑上的 WorkBuddy（或 Cursor / 其他桌面 AI 助手），让 AI 自动帮你安装 ADB 并一步步完成激活。",
            "3. 拔线生效" to "看到提示 Success: Device owner set 后即可拔掉数据线、重新登录账号，并在青芽守护中开启「使用情况访问权限」。"
        )
        steps.forEach { (head, detail) ->
            docCard.addView(TextView(this).apply {
                text = head
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
                setPadding(0, dp(14), 0, dp(3))
            })
            docCard.addView(TextView(this).apply {
                text = detail
                textSize = 13f
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_secondary))
            })
        }

        // ADB 命令预览框
        docCard.addView(TextView(this).apply {
            text = ADB_COMMAND
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.bg_canvas))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        })

        // 主按钮：一键复制 AI 助手完整 Prompt
        docCard.addView(TextView(this).apply {
            text = "一键复制 AI 助手指导 Prompt（推荐）"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.brand_primary))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(16) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                copyToClipboard("SproutGuard_AI_Prompt", AI_ASSISTANT_PROMPT)
                Toast.makeText(
                    this@GuardModeGuideActivity,
                    "已复制完整 Prompt，发到电脑端 WorkBuddy 或任意 AI 助手即可",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        // 次按钮：仅复制 ADB 命令
        docCard.addView(TextView(this).apply {
            text = "仅复制 ADB 激活命令"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                copyToClipboard("SproutGuard_ADB_Cmd", ADB_COMMAND)
                Toast.makeText(this@GuardModeGuideActivity, "已复制 ADB 激活命令", Toast.LENGTH_SHORT).show()
            }
        })

        if (isDo && !hasUsage) {
            docCard.addView(TextView(this).apply {
                text = "去开启「使用情况访问权限」→"
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.brand_primary))
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.brand_primary_soft))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(46)
                ).apply { topMargin = dp(10) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                }
            })
        }

        llBody.addView(docCard)
    }

    private fun buildStatusBanner(title: String, desc: String, bgHex: String, accentRes: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor(bgHex))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(TextView(this@GuardModeGuideActivity).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, accentRes))
            })
            addView(TextView(this@GuardModeGuideActivity).apply {
                text = desc
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
                setPadding(0, dp(4), 0, 0)
            })
        }
    }

    private fun buildModeCard(
        badge: String,
        badgeBgHex: String,
        badgeColorRes: Int,
        title: String,
        subtitle: String,
        pros: List<String>,
        limitation: String,
        ctaText: String,
        primaryCta: Boolean,
        onClick: () -> Unit
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        card.addView(TextView(this).apply {
            text = badge
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, badgeColorRes))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor(badgeBgHex))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        card.addView(TextView(this).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
            setPadding(0, dp(10), 0, dp(3))
        })
        card.addView(TextView(this).apply {
            text = subtitle
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(10))
        })
        pros.forEach { p ->
            card.addView(TextView(this).apply {
                text = "• $p"
                textSize = 13f
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_primary))
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        card.addView(TextView(this).apply {
            text = limitation
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(this@GuardModeGuideActivity, R.color.ink_muted))
            setPadding(0, dp(8), 0, dp(14))
        })
        card.addView(TextView(this).apply {
            text = ctaText
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(
                if (primaryCta) Color.WHITE
                else ContextCompat.getColor(this@GuardModeGuideActivity, R.color.brand_primary)
            )
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(
                    ContextCompat.getColor(
                        this@GuardModeGuideActivity,
                        if (primaryCta) R.color.brand_primary else R.color.brand_primary_soft
                    )
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            )
        })
        return card
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        const val EXTRA_INITIAL_SCREEN = "extra_initial_screen"
        const val SCREEN_LIGHTWEIGHT = "lightweight"
        const val SCREEN_ENTERPRISE = "enterprise"

        const val ADB_COMMAND =
            "adb shell dpm set-device-owner com.tjz.padguard/.admin.GuardDeviceAdminReceiver"

        val AI_ASSISTANT_PROMPT = """
请帮我为已安装「青芽守护（SproutGuard）」的 Android 手机或平板激活 Device Owner 企业级守护权限。
请按以下流程一步步引导并帮我在本机执行（假设我不太熟悉命令行，请尽量自动完成检查与安装）：

1. 检查我的电脑（Windows / macOS）是否已安装 adb；如果未安装，请直接帮我下载/安装 Android Platform Tools（adb）。
2. 指导我在 Android 设备上：
   - 开启「开发者选项」和「USB 调试」（如果是小米/红米设备，请提醒同时开启「USB 调试（安全设置）」）；
   - 暂时退出手机/平板上已登录的所有系统账号（小米账号、谷歌账号、工作资料/应用双开等，激活完成后可立刻重新登录）。
3. 让我用数据线连接电脑后，运行 `adb devices` 确认设备已授权连接。
4. 执行激活命令：
   adb shell dpm set-device-owner com.tjz.padguard/.admin.GuardDeviceAdminReceiver
5. 如果报错（例如提示已有账号或存在多用户/应用双开），请帮我用 `adb shell pm list users` 排查原因并给出最简单的解决步骤，直到命令返回 Success: Device owner set 为止。
        """.trimIndent()
    }
}
