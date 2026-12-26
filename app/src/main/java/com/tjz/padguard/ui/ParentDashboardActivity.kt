package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.audit.LogExportScope
import com.tjz.padguard.audit.LogExporter
import com.tjz.padguard.audit.PreparedLogExport
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.CategoryPalette
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.QuotaPoolConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.policy.TimePreset
import com.tjz.padguard.policy.TimeWindow
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.MqttRemoteConfig
import com.tjz.padguard.remote.MqttRemoteWebExporter
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.ParentSessionGuard
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.security.TotpExtensionVerifier
import com.tjz.padguard.security.TotpWebExporter
import com.tjz.padguard.service.GuardAccessibilityService
import com.tjz.padguard.service.MediaControlNotificationListener
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Apple iPadOS 分栏设置风格家长管理台：
 * - 左侧固定 248dp 导航栏：今日概览 / 应用管理 / 分类与档位 / 情景与睡眠 / 系统与安全
 * - 右侧 #F2F2F7 画布 + 纯白 Inset Grouped 分组卡片，彻底告别多排杂乱按钮与嵌套菜单
 */
class ParentDashboardActivity : AppCompatActivity() {

    private enum class NavSection(val title: String, val subtitle: String) {
        OVERVIEW("今日概览", "实时守护状态、今日使用统计与高频快捷控制"),
        APPS("应用与分类", "统一管理分类、分类排序、白名单开放及分类内应用排序"),
        TIME_RULES("时间管理", "各分类时长总览、跨分类总上限池、情景、睡眠与专注"),
        SECURITY("安全与家长", "多家长刷脸、密码、离线口令、极致防破解与紧急逃生"),
        MAINTENANCE("通用与维护", "边缘手势、时钟联动、权限状态、配置备份、更新与诊断")
    }

    private lateinit var store: PolicyStore
    private lateinit var sessionGuard: ParentSessionGuard
    private lateinit var llSidebarNav: LinearLayout
    private lateinit var tvSidebarVersion: TextView
    private lateinit var btnBackToKidsHome: TextView
    private lateinit var tvPaneTitle: TextView
    private lateinit var tvPaneSubtitle: TextView
    private lateinit var btnPanePrimaryAction: TextView
    private lateinit var svSectionContainer: ScrollView
    private lateinit var llSectionContent: LinearLayout
    private lateinit var llAppsPane: LinearLayout
    private lateinit var llAppFilterChips: LinearLayout
    private lateinit var llSelectedCategoryBanner: LinearLayout
    private lateinit var rvAllInstalledApps: RecyclerView
    private lateinit var adapter: InstalledAppRuleAdapter
    private var llAppsLoadingView: LinearLayout? = null

    private val appLoadExecutor = Executors.newSingleThreadExecutor()
    private val appLoadSeq = AtomicInteger(0)
    @Volatile
    private var cachedScannedApps: List<Pair<String, String>>? = null
    private val appIconCache = ConcurrentHashMap<String, Drawable>()

    private var currentSection: NavSection = NavSection.OVERVIEW
    private var appFilterKey: String = "ALL" // ALL, OPEN, HIDDEN, or categoryId
    private var showAdvancedRemote: Boolean = false
    private var showAdvancedSecurity: Boolean = false
    private var showAdvancedMaintenance: Boolean = false

    private val exportBackupDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            val json = store.exportConfigBackupJson()
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("无法打开目标文件写入流")
        }.onSuccess {
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                "导出配置备份文件",
                "已保存全部策略配置为 JSON 文件"
            )
            Toast.makeText(this, "配置备份已成功导出为 JSON 文件", Toast.LENGTH_LONG).show()
        }.onFailure { e ->
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private var pendingTotpWebHtml: String? = null
    private var pendingMqttWebHtml: String? = null
    private var pendingLogExport: PreparedLogExport? = null

    private val exportLogFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingLogExport
        pendingLogExport = null
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        if (uri == null || pending == null) return@registerForActivityResult
        LogExporter.writeTextToUri(this, uri, pending.content)
            .onSuccess {
                val displayName = LogExporter.resolveDisplayName(this, uri) ?: pending.fileName
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "导出日志文件",
                    "${pending.summaryLabel} → $displayName"
                )
                Toast.makeText(this, "日志已保存：$displayName", Toast.LENGTH_LONG).show()
            }
            .onFailure { e ->
                Toast.makeText(this, "保存日志失败：${e.message}", Toast.LENGTH_LONG).show()
            }
    }

    private val exportMqttHtmlLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/html")
    ) { uri ->
        val html = pendingMqttWebHtml
        pendingMqttWebHtml = null
        if (uri == null || html.isNullOrBlank()) return@registerForActivityResult
        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(html.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("无法打开目标文件写入流")
        }.onSuccess {
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                "导出公网 MQTT 远程控制台网页",
                "已导出单文件 .html 公网 E2EE 远程网页（不含明文密码）"
            )
            Toast.makeText(this, "公网远程网页已导出，发到手机浏览器即可 4G/5G 远程控制", Toast.LENGTH_LONG).show()
        }.onFailure { e ->
            Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private val exportTotpHtmlLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/html")
    ) { uri ->
        val html = pendingTotpWebHtml
        pendingTotpWebHtml = null
        if (uri == null || html.isNullOrBlank()) return@registerForActivityResult
        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_TOTP_SECRET)) {
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(html.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("无法打开目标文件写入流")
        }.onSuccess {
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                "导出离线口令生成器网页",
                "已导出家长密码加密绑定的 .html 离线口令网页"
            )
            Toast.makeText(this, "离线口令网页已导出，传到手机浏览器即可离线使用", Toast.LENGTH_LONG).show()
        }.onFailure { e ->
            Toast.makeText(this, "导出网页失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private val importBackupDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        if (!ParentAuthSessionManager.global.canExecuteHighRiskAction(
                ParentAuthSessionManager.HighRiskAction.IMPORT_CONFIG_BACKUP,
                SystemClock.elapsedRealtime()
            )
        ) {
            Toast.makeText(this, "安全验证已过期，请重新验证当前家长密码", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        runCatching {
            contentResolver.openInputStream(uri)?.use { ins ->
                String(ins.readBytes(), Charsets.UTF_8)
            } ?: throw IllegalStateException("无法读取所选文件")
        }.onSuccess { raw ->
            confirmAndImportBackupJson(raw)
        }.onFailure { e ->
            Toast.makeText(this, "读取备份文件失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionGuard = ParentSessionGuard(this).also { it.onCreate() }
        if (isFinishing) return
        setContentView(R.layout.activity_parent_dashboard)

        findViewById<View?>(R.id.llDashboardRoot)?.let { root ->
            OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        }

        store = PolicyStore.get(this)

        llSidebarNav = findViewById(R.id.llSidebarNav)
        tvSidebarVersion = findViewById(R.id.tvSidebarVersion)
        btnBackToKidsHome = findViewById(R.id.btnBackToKidsHome)
        tvPaneTitle = findViewById(R.id.tvPaneTitle)
        tvPaneSubtitle = findViewById(R.id.tvPaneSubtitle)
        btnPanePrimaryAction = findViewById(R.id.btnPanePrimaryAction)
        svSectionContainer = findViewById(R.id.svSectionContainer)
        llSectionContent = findViewById(R.id.llSectionContent)
        llAppsPane = findViewById(R.id.llAppsPane)
        llAppFilterChips = findViewById(R.id.llAppFilterChips)
        llSelectedCategoryBanner = findViewById(R.id.llSelectedCategoryBanner)
        rvAllInstalledApps = findViewById(R.id.rvAllInstalledApps)

        val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()
        tvSidebarVersion.text = if (OemCompatibility.isPhone(this)) {
            "青芽守护 · v$verName"
        } else {
            "v$verName ($verCode)"
        }

        btnBackToKidsHome.background = GradientDrawable().apply {
            cornerRadius = if (OemCompatibility.isPhone(this@ParentDashboardActivity)) 999f else dp(12).toFloat()
            setColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary))
        }
        btnBackToKidsHome.setOnClickListener {
            if (!store.isPermanentUnlocked) {
                KioskController.activateChildGuardNow(this)
            }
            finish()
        }

        rvAllInstalledApps.layoutManager = LinearLayoutManager(this)
        adapter = InstalledAppRuleAdapter(
            onEdit = { item -> showRuleEditorDialog(item) },
            onQuickBonus15 = { item ->
                ParentTempUnlockDialog.showAdjustRemaining(this, item.packageName, item.label) { _, _ ->
                    loadInstalledApps()
                }
            },
            onMoveOrder = { item, direction, orderedPkgs ->
                if (store.moveAppOrderInCategory(item.rule.categoryId, item.packageName, orderedPkgs, direction)) {
                    loadInstalledApps()
                }
            }
        )
        rvAllInstalledApps.adapter = adapter

        // 在应用列表容器内插入原生感「加载中」占位提示（手机与平板均自动生效，零阻塞主线程）
        llAppsLoadingView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(ProgressBar(this@ParentDashboardActivity).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary)
                )
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            })
            addView(TextView(this@ParentDashboardActivity).apply {
                text = "正在加载应用列表…"
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
        }
        val rvIdx = llAppsPane.indexOfChild(rvAllInstalledApps)
        if (rvIdx >= 0) {
            llAppsPane.addView(llAppsLoadingView, rvIdx)
        } else {
            llAppsPane.addView(llAppsLoadingView)
        }

        renderCurrentSection()
    }

    override fun onDestroy() {
        if (::sessionGuard.isInitialized) sessionGuard.onDestroy()
        appLoadExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (sessionGuard.onResume()) return
        renderCurrentSection()
    }

    override fun onPause() {
        sessionGuard.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::sessionGuard.isInitialized) sessionGuard.onUserInteraction()
    }

    private fun renderCurrentSection() {
        rebuildSidebar()
        tvPaneTitle.text = currentSection.title
        tvPaneSubtitle.text = currentSection.subtitle
        btnPanePrimaryAction.visibility = View.GONE
        btnPanePrimaryAction.setOnClickListener(null)

        if (currentSection == NavSection.APPS) {
            btnPanePrimaryAction.visibility = View.VISIBLE
            btnPanePrimaryAction.text = "+ 新增分类"
            btnPanePrimaryAction.setOnClickListener { showCategoryEditDialog(null) }
            svSectionContainer.visibility = View.GONE
            llAppsPane.visibility = View.VISIBLE
            rebuildAppFilterChips()
            renderSelectedCategoryBanner()
            loadInstalledApps()
            return
        }

        llAppsPane.visibility = View.GONE
        svSectionContainer.visibility = View.VISIBLE
        llSectionContent.removeAllViews()

        when (currentSection) {
            NavSection.OVERVIEW -> renderOverviewSection()
            NavSection.TIME_RULES -> renderTimeManagementSection()
            NavSection.SECURITY -> renderSecuritySection()
            NavSection.MAINTENANCE -> renderMaintenanceSection()
            NavSection.APPS -> Unit
        }
    }

    private fun rebuildSidebar() {
        llSidebarNav.removeAllViews()
        val activeBg = ContextCompat.getColor(this, R.color.brand_primary_soft)
        val activeText = ContextCompat.getColor(this, R.color.brand_primary)
        val normalText = ContextCompat.getColor(this, R.color.ink_primary)
        val mutedText = ContextCompat.getColor(this, R.color.ink_muted)
        val isTablet = OemCompatibility.isTablet(this)

        if (!isTablet) {
            // 手机端 iPhone 风格底部 5 Tab Bar
            NavSection.entries.forEach { section ->
                val selected = section == currentSection
                val (shortLabel, iconRes) = when (section) {
                    NavSection.OVERVIEW -> "概览" to R.drawable.ic_tab_overview
                    NavSection.APPS -> "应用" to R.drawable.ic_tab_apps
                    NavSection.TIME_RULES -> "时间" to R.drawable.ic_tab_time
                    NavSection.SECURITY -> "安全" to R.drawable.ic_tab_security
                    NavSection.MAINTENANCE -> "通用" to R.drawable.ic_tab_general
                }
                val tintColor = if (selected) activeText else mutedText
                val tab = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(2), dp(5), dp(2), dp(3))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (currentSection != section) {
                            currentSection = section
                            renderCurrentSection()
                        }
                    }
                }
                tab.addView(ImageView(this).apply {
                    setImageResource(iconRes)
                    setColorFilter(tintColor)
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                })
                tab.addView(TextView(this).apply {
                    text = shortLabel
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(tintColor)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = dp(2)
                    }
                })
                llSidebarNav.addView(tab)
            }
            return
        }

        NavSection.entries.forEach { section ->
            val selected = section == currentSection
            val item = TextView(this).apply {
                text = section.title
                textSize = 15f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) activeText else normalText)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (selected) activeBg else Color.TRANSPARENT)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                setOnClickListener {
                    if (currentSection != section) {
                        currentSection = section
                        renderCurrentSection()
                    }
                }
            }
            llSidebarNav.addView(item)
        }
    }

    // ==================== Apple Inset Grouped UI 积木 ====================

    private fun addSectionHeader(text: String) {
        llSectionContent.addView(TextView(this).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
            setPadding(dp(8), dp(16), dp(8), dp(8))
        })
    }

    private fun createGroupedCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }.also { llSectionContent.addView(it) }
    }

    private fun addCardDivider(card: LinearLayout) {
        card.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.divider_line))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1
            ).apply { marginStart = dp(18) }
        })
    }

    private fun addCardActionRow(
        card: LinearLayout,
        title: String,
        subtitle: String? = null,
        trailingText: String? = null,
        destructive: Boolean = false,
        showChevron: Boolean = true,
        addTopDivider: Boolean = false,
        onClick: () -> Unit
    ) {
        if (addTopDivider) addCardDivider(card)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(15), dp(16), dp(15))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(
                ContextCompat.getColor(
                    this@ParentDashboardActivity,
                    if (destructive) R.color.apple_red else R.color.ink_primary
                )
            )
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(this).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_muted))
                setPadding(0, dp(3), 0, 0)
            })
        }
        row.addView(textCol)
        if (!trailingText.isNullOrBlank()) {
            row.addView(TextView(this).apply {
                text = trailingText
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_muted))
                setPadding(dp(8), 0, dp(4), 0)
            })
        }
        if (showChevron) {
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            })
        }
        card.addView(row)
    }

    private fun addCardSwitchRow(
        card: LinearLayout,
        title: String,
        subtitle: String,
        checked: Boolean,
        addTopDivider: Boolean = false,
        badgeText: String? = null,
        onChanged: (Boolean) -> Unit
    ) {
        if (addTopDivider) addCardDivider(card)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(16), dp(14))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        if (badgeText.isNullOrBlank()) {
            textCol.addView(TextView(this).apply {
                text = title
                textSize = 15.5f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
            })
        } else {
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(this).apply {
                text = title
                textSize = 15.5f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
            })
            titleRow.addView(TextView(this).apply {
                text = badgeText
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#B45309"))
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#FEF3C7"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(7) }
            })
            textCol.addView(titleRow)
        }
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_muted))
            setPadding(0, dp(3), dp(12), 0)
        })
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        }
        row.addView(textCol)
        row.addView(sw)
        card.addView(row)
    }

    /**
     * 高对比度可折叠抽屉组件（解决高级项展开后与普通白底行同色、滑到底部找不到折叠入口的问题）：
     * - 收起态：右侧展示浅蓝胶囊「展开 ▾」；
     * - 展开态：顶栏切换为醒目浅蓝底条 + 实心品牌蓝「收起 ▴」胶囊，内容区使用浅蓝灰内凹底色 + 左侧 3dp 蓝色导轨线，
     *   并在内容区底部附带全宽「▴ 收起『...』」快捷条，无论在顶部还是滚到底部都可一眼定位并一键收起。
     */
    private fun addCollapsibleDrawer(
        parentCard: LinearLayout? = null,
        title: String,
        subtitle: String,
        expanded: Boolean,
        addTopDivider: Boolean = false,
        onToggle: () -> Unit,
        populateExpandedBody: (LinearLayout) -> Unit
    ) {
        val hostCard = parentCard ?: createGroupedCard()
        if (addTopDivider) addCardDivider(hostCard)

        val cornerR = dp(16).toFloat()
        val isStandalone = parentCard == null
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(14))
            isClickable = true
            isFocusable = true
            if (expanded) {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EAF3FF"))
                    if (isStandalone) {
                        cornerRadii = floatArrayOf(cornerR, cornerR, cornerR, cornerR, 0f, 0f, 0f, 0f)
                    }
                }
            }
            setOnClickListener { onToggle() }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            typeface = if (expanded) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(
                if (expanded) Color.parseColor("#005EC4")
                else ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary)
            )
        })
        textCol.addView(TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(
                if (expanded) Color.parseColor("#476B94")
                else ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_muted)
            )
            setPadding(0, dp(3), dp(10), 0)
        })
        headerRow.addView(textCol)

        headerRow.addView(TextView(this).apply {
            text = if (expanded) "收起 ▴" else "展开 ▾"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextColor(
                if (expanded) Color.WHITE
                else ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary)
            )
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(
                    if (expanded) ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary)
                    else Color.parseColor("#E5F1FF")
                )
            }
        })
        hostCard.addView(headerRow)

        if (!expanded) return

        hostCard.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#C7DDFC"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val railRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F4F8FD"))
            }
        }
        railRow.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary))
            layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT)
        })
        val bodyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        populateExpandedBody(bodyCol)
        railRow.addView(bodyCol)
        hostCard.addView(railRow)

        hostCard.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#C7DDFC"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        hostCard.addView(TextView(this).apply {
            text = "▴ 收起「$title」"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(11), dp(16), dp(11))
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EAF3FF"))
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, cornerR, cornerR, cornerR, cornerR)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onToggle() }
        })
    }

    private fun addDrawerSubHeader(drawerBody: LinearLayout, text: String, addTopDivider: Boolean = false) {
        if (addTopDivider) {
            drawerBody.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#DCE7F5"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }
        drawerBody.addView(TextView(this).apply {
            this.text = text
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3B6998"))
            setPadding(dp(18), dp(12), dp(16), dp(4))
        })
    }

    // ==================== 1. 今日概览面板 ====================

    private fun renderOverviewSection() {
        val today = LocalDate.now()
        val auditStore = AuditLogStore.get(this)
        val report = auditStore.getDailyReport(today.toString())
        val todayEvents = auditStore.getEventsForDate(today.toString())
        val securityAlerts = todayEvents.count {
            it.type == AuditEventType.PIN_FAIL || it.type == AuditEventType.TOTP_FAIL
        }
        val tier = KioskController.resolveProtectionTier(this)
        val isPhone = OemCompatibility.isPhone(this)

        // 顶部一体化三列对齐汇总白卡（iPhone 屏幕使用时间风格，严格单行对齐不折行）
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(4), if (isPhone) dp(15) else dp(18), dp(4), if (isPhone) dp(15) else dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(10) }
        }
        fun addSummaryColumn(
            label: String,
            value: String,
            accentRes: Int,
            addLeftDivider: Boolean = false,
            onClick: (() -> Unit)? = null
        ) {
            if (addLeftDivider) {
                summaryCard.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(1, dp(34))
                })
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (onClick != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onClick() }
                }
            }
            col.addView(TextView(this).apply {
                text = label
                textSize = if (isPhone) 11.5f else 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
            })
            col.addView(TextView(this).apply {
                text = value
                textSize = if (isPhone) 17.5f else 22f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, accentRes))
                setPadding(0, dp(5), 0, 0)
            })
            summaryCard.addView(col)
        }
        val (tierLabel, tierColorRes) = when (tier) {
            KioskController.ProtectionTier.ENTERPRISE_STRONG -> "强力锁定" to R.color.apple_green
            KioskController.ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY -> "轻量辅助" to R.color.apple_orange
            KioskController.ProtectionTier.NOT_READY -> "未就绪" to R.color.apple_red
        }
        addSummaryColumn(
            label = "今日使用",
            value = auditStore.formatDurationDetail(report.totalUsageSec),
            accentRes = R.color.brand_primary
        )
        addSummaryColumn(
            label = "启动 · 拦截",
            value = "${report.totalLaunches} / ${report.totalBlocks}",
            accentRes = R.color.ink_primary,
            addLeftDivider = true
        )
        addSummaryColumn(
            label = "守护等级",
            value = tierLabel,
            accentRes = tierColorRes,
            addLeftDivider = true
        ) {
            startInternalParentActivity(Intent(this, GuardModeGuideActivity::class.java))
        }
        llSectionContent.addView(summaryCard)

        // 仅当多孩子独立计时开关实际生效时才在概览展示分孩卡，关闭后恢复 100% 纯净单人概览
        if (store.isMultiChildEffective()) {
            val enrolledPairs = com.tjz.padguard.security.ChildFaceStore.get(this).getProfiles().map { it.id to it.name }
            val perChild = report.perChildTotals(enrolledPairs)
            if (perChild.isNotEmpty()) {
                val activeId = store.getActiveChildProfile()?.id
                addSectionHeader("今日各孩子独立用时 · Beta")
                val childSummaryCard = createGroupedCard()
                perChild.forEach { c ->
                    val statusBadge = if (activeId == c.childId) " · 当前使用中" else ""
                    val topText = if (c.topApps.isNotEmpty()) {
                        " · 常玩：" + c.topApps.take(2).joinToString("、") { it.appLabel }
                    } else ""
                    addCardActionRow(
                        childSummaryCard,
                        title = "🧒 ${c.childName}$statusBadge",
                        subtitle = "启动 ${c.totalLaunches} 次 · 拦截 ${c.totalBlocks} 次$topText",
                        trailingText = if (c.totalUsageSec > 0) auditStore.formatDurationDetail(c.totalUsageSec) else "今日未用"
                    ) {
                        startInternalParentActivity(
                            Intent(this, UsageReportActivity::class.java)
                                .putExtra(UsageReportActivity.EXTRA_INITIAL_CHILD_ID, c.childId)
                        )
                    }
                }
            }
        }

        // 未达强力锁定时，显式展示防护提醒横幅卡片（绝不误导家长以为已锁牢）
        if (tier != KioskController.ProtectionTier.ENTERPRISE_STRONG) {
            val isNotReady = tier == KioskController.ProtectionTier.NOT_READY
            val banner = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.parseColor(if (isNotReady) "#FDECEB" else "#FFF4E5"))
                }
                setPadding(dp(15), dp(13), dp(14), dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    startInternalParentActivity(Intent(this@ParentDashboardActivity, GuardModeGuideActivity::class.java))
                }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = if (isNotReady) "当前尚未开启守护模式" else "当前为轻量辅助守护（未激活企业锁定）"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(
                    ContextCompat.getColor(
                        this@ParentDashboardActivity,
                        if (isNotReady) R.color.apple_red else R.color.apple_orange
                    )
                )
            })
            textCol.addView(TextView(this).apply {
                text = if (isNotReady) {
                    "设备目前不具备计时与拦截条件，点击选择「轻量辅助」或「企业强力锁定」"
                } else {
                    "支持控时与拦截未开放应用/设置，但不防卸载与下拉；点击查看详情或升级"
                }
                textSize = 12f
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
                setPadding(0, dp(3), dp(10), 0)
            })
            val actionBtn = TextView(this).apply {
                text = if (isNotReady) "选择模式" else "详情 / 升级"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(
                        ContextCompat.getColor(
                            this@ParentDashboardActivity,
                            if (isNotReady) R.color.apple_red else R.color.apple_orange
                        )
                    )
                }
            }
            banner.addView(textCol)
            banner.addView(actionBtn)
            llSectionContent.addView(banner)
        }

        // 当天真有密码/口令输错时才弹出安全告警条，平时不占版面
        if (securityAlerts > 0) {
            val alertBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor("#FDECEB"))
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    startInternalParentActivity(Intent(this@ParentDashboardActivity, UsageReportActivity::class.java))
                }
            }
            alertBar.addView(TextView(this).apply {
                text = "安全提醒：今日检测到 $securityAlerts 次密码或口令输错记录，点击查看审计日志 ›"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.apple_red))
            })
            llSectionContent.addView(alertBar)
        }

        // 高频快捷操作分组卡
        addSectionHeader("高频快捷")
        val quickCard = createGroupedCard()

        addCardActionRow(
            quickCard,
            title = "使用报告与日志",
            subtitle = "每日分类时长、应用明细与安全审计记录",
            trailingText = "${todayEvents.size} 条"
        ) {
            startInternalParentActivity(Intent(this, UsageReportActivity::class.java))
        }
        addCardActionRow(
            quickCard,
            title = "返回系统原桌面",
            subtitle = "临时解锁一次或永久解开",
            trailingText = when (store.guardMode) {
                GuardMode.LOCKED -> "锁定中"
                GuardMode.TEMP_DESKTOP_UNLOCKED -> "临时解锁"
                GuardMode.PERMANENT_UNLOCKED -> "永久解开"
            },
            addTopDivider = true
        ) {
            showReturnDesktopDialog()
        }
        addCardActionRow(
            quickCard,
            title = "切换守护模式",
            subtitle = "日常自动、写作业、单应用专注、整机停用与情景",
            trailingText = QuickPolicyDialogs.describeUnifiedGuardStatus(store, today),
            addTopDivider = true
        ) {
            QuickPolicyDialogs.showUnifiedGuardModeDialog(this) {
                renderCurrentSection()
            }
        }
        val remoteReady = store.lanRemoteEnabled || store.getMqttRemoteConfig().enabled
        addCardActionRow(
            quickCard,
            title = "手机远程控制",
            subtitle = "家里 Wi-Fi 与出门 4G/5G 一码通用，网页顶部可互切",
            trailingText = if (remoteReady) "扫码绑定" else "一键开启",
            addTopDivider = true
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                "开启或查看手机远程控制配对码"
            ) {
                showUnifiedRemoteQrFlow()
            }
        }
        val emergencyContacts = store.getEmergencyContacts()
        addCardActionRow(
            quickCard,
            title = "紧急联系人",
            subtitle = if (emergencyContacts.isEmpty()) {
                "整机停用时可用的亲情号与 SOS 110/120/119"
            } else {
                "已预设：${emergencyContacts.joinToString("、") { "${it.name}(${it.phone})" }} + SOS"
            },
            trailingText = "${emergencyContacts.size} 位",
            addTopDivider = true
        ) {
            EmergencyCallDialog.showConfigContactsDialog(this, store) {
                renderCurrentSection()
            }
        }
    }

    // ==================== 2. 应用与分类统一管理面板 ====================

    private fun rebuildAppFilterChips() {
        llAppFilterChips.removeAllViews()
        val categories = store.getCategories()
        val rules = store.getAllRules().values
        if (appFilterKey != "ALL" && appFilterKey != "OPEN" && appFilterKey != "HIDDEN" &&
            categories.none { it.id == appFilterKey }
        ) {
            appFilterKey = "ALL"
        }

        val activeBg = ContextCompat.getColor(this, R.color.brand_primary)
        val idleBg = Color.WHITE
        val idleText = ContextCompat.getColor(this, R.color.ink_secondary)

        // 最左侧快捷「智能扫描」入口胶囊（一键扫描并按需勾选添加常用应用）
        val scanChip = TextView(this).apply {
            text = "智能扫描"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(activeBg)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary_soft))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                SmartAppScanDialog.show(this@ParentDashboardActivity) {
                    rebuildAppFilterChips()
                    renderSelectedCategoryBanner()
                    loadInstalledApps()
                }
            }
        }
        llAppFilterChips.addView(scanChip)

        fun addChip(key: String, label: String, dotHex: String? = null) {
            val selected = appFilterKey == key
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (selected) activeBg else idleBg)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    appFilterKey = key
                    rebuildAppFilterChips()
                    renderSelectedCategoryBanner()
                    loadInstalledApps()
                }
            }
            if (dotHex != null) {
                chip.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (selected) Color.WHITE else Color.parseColor(dotHex))
                    }
                })
            }
            chip.addView(TextView(this).apply {
                text = label
                textSize = 13.5f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) Color.WHITE else idleText)
            })
            llAppFilterChips.addView(chip)
        }

        addChip("ALL", "全部应用")
        addChip("OPEN", "已开放")
        addChip("HIDDEN", "未开放")
        categories.forEach { cat ->
            val count = rules.count { it.allowedInLauncher && it.categoryId == cat.id }
            val suffix = if (cat.hiddenFromLauncher) "·隐" else ""
            addChip(cat.id, "${cat.name}($count)$suffix", cat.palette.textHex)
        }
    }

    /** 选中具体分类时，在应用列表上方展示该分类的上下文管理卡片（调序 / 调时长 / 编辑） */
    private fun renderSelectedCategoryBanner() {
        llSelectedCategoryBanner.removeAllViews()
        val categories = store.getCategories()
        val catIdx = categories.indexOfFirst { it.id == appFilterKey }
        if (catIdx < 0) {
            llSelectedCategoryBanner.visibility = View.GONE
            return
        }
        llSelectedCategoryBanner.visibility = View.VISIBLE
        val cat = categories[catIdx]
        val today = LocalDate.now()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val scheduleKey = SpecialScenario.resolveScheduleKey(activeScenario, today)
        val r = cat.ruleForScenario(scheduleKey)
        val ruleDesc = if (r.isCompletelyUnlimited) {
            "不限时 · 零遮拦"
        } else {
            val single = TimeFormatters.formatMinutesSummary(r.singleSessionLimitSec)
            val cd = if (r.singleSessionLimitSec > 0) "/休${r.cooldownSec / 60}分" else ""
            val daily = if (r.dailyQuotaSec > 0) " · 日限${TimeFormatters.formatMinutesSummary(r.dailyQuotaSec)}" else " · 日总量不限"
            "单次$single$cd$daily"
        }
        val shareDesc = if (cat.sharedTimingEnabled) "共享计时" else "独立计时"
        val hiddenTag = if (cat.hiddenFromLauncher) "桌面隐藏 · " else ""

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(16), dp(13), dp(14), dp(13))
        }

        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(cat.palette.textHex))
            }
        })

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = "${cat.name}（第 ${catIdx + 1}/${categories.size} 位 · 点下方 ↑/↓ 可排应用顺序）"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
        })
        textCol.addView(TextView(this).apply {
            text = "$hiddenTag$shareDesc · 当前情景：$ruleDesc"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
            setPadding(0, dp(2), dp(8), 0)
        })
        card.addView(textCol)

        fun buildActionPill(textStr: String, enabled: Boolean = true, accent: Boolean = false, onTap: () -> Unit): TextView {
            return TextView(this).apply {
                text = textStr
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setTextColor(
                    ContextCompat.getColor(
                        this@ParentDashboardActivity,
                        when {
                            !enabled -> R.color.ink_muted
                            accent -> R.color.brand_primary
                            else -> R.color.ink_primary
                        }
                    )
                )
                alpha = if (enabled) 1.0f else 0.35f
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(
                        ContextCompat.getColor(
                            this@ParentDashboardActivity,
                            if (accent) R.color.brand_primary_soft else R.color.bg_canvas
                        )
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
                isEnabled = enabled
                if (enabled) setOnClickListener { onTap() }
            }
        }

        card.addView(buildActionPill("←", enabled = catIdx > 0) {
            if (store.moveCategoryOrder(cat.id, -1)) {
                rebuildAppFilterChips()
                renderSelectedCategoryBanner()
            }
        })
        card.addView(buildActionPill("→", enabled = catIdx < categories.lastIndex) {
            if (store.moveCategoryOrder(cat.id, +1)) {
                rebuildAppFilterChips()
                renderSelectedCategoryBanner()
            }
        })
        card.addView(buildActionPill("调时长", accent = true) {
            QuickPolicyDialogs.showCategoryScenarioRulesDialog(this, cat) {
                rebuildAppFilterChips()
                renderSelectedCategoryBanner()
                loadInstalledApps()
            }
        })
        card.addView(buildActionPill("编辑") {
            showCategoryEditDialog(cat)
        })

        llSelectedCategoryBanner.addView(card)
    }

    private fun loadInstalledApps() {
        val seq = appLoadSeq.incrementAndGet()
        val filterKeySnapshot = appFilterKey
        val isSpecificCategory = filterKeySnapshot != "ALL" &&
            filterKeySnapshot != "OPEN" &&
            filterKeySnapshot != "HIDDEN"

        val existingRules = store.getAllRules()
        val states = store.getAllStates()
        val categoryMap = store.getCategoryMap()
        val fallbackCat = store.getCategories().first()
        val today = LocalDate.now()
        val todayKey = today.toString()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        fun buildItemsFromScanned(scanned: List<Pair<String, String>>): List<InstalledAppItem> {
            return scanned.map { (pkg, label) ->
                val rule = existingRules[pkg] ?: AppRule(
                    packageName = pkg,
                    appLabel = label,
                    allowedInLauncher = false,
                    categoryId = fallbackCat.id,
                    policyMode = AppPolicyInheritance.FOLLOW_CATEGORY
                )
                val cat = categoryMap[rule.categoryId] ?: fallbackCat
                val effSchedule = rule.resolveEffectiveRule(cat, activeScenario, today, rewardOv)
                val stateKey = store.stateKeyFor(rule, cat)
                val usedTodayMin = states[stateKey]?.takeIf { it.dateKey == todayKey }?.todayUsedSec?.div(60) ?: 0
                InstalledAppItem(
                    packageName = pkg,
                    label = label,
                    icon = appIconCache[pkg],
                    rule = rule,
                    categoryName = cat.name,
                    effectiveSchedule = effSchedule,
                    usedTodayMinutes = usedTodayMin
                )
            }
                .filter { item ->
                    when (filterKeySnapshot) {
                        "ALL" -> true
                        "OPEN" -> item.rule.allowedInLauncher
                        "HIDDEN" -> !item.rule.allowedInLauncher
                        else -> item.rule.allowedInLauncher && item.rule.categoryId == filterKeySnapshot
                    }
                }
                .let { list ->
                    if (isSpecificCategory) {
                        list.sortedWith(compareBy<InstalledAppItem>({ it.rule.sortOrder }, { it.label }))
                    } else {
                        list.sortedWith(compareByDescending<InstalledAppItem> { it.rule.allowedInLauncher }.thenBy { it.label })
                    }
                }
        }

        val cached = cachedScannedApps
        if (cached != null) {
            llAppsLoadingView?.visibility = View.GONE
            rvAllInstalledApps.visibility = View.VISIBLE
            adapter.submitList(buildItemsFromScanned(cached), showSortControls = isSpecificCategory)
            return
        }

        // 首次进入「应用与分类」：立即展示加载提示，后台线程扫描已安装应用，彻底消除主线程卡顿
        llAppsLoadingView?.visibility = View.VISIBLE
        rvAllInstalledApps.visibility = View.GONE

        val appCtx = applicationContext
        val selfPkg = packageName
        appLoadExecutor.execute {
            val pm = appCtx.packageManager
            val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolves = runCatching {
                pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
            }.getOrDefault(emptyList())

            val scanned = resolves
                .map { it.activityInfo.packageName }
                .distinct()
                .filter { it != selfPkg && !OemCompatibility.isSystemHomePackage(appCtx, it) }
                .mapNotNull { pkg ->
                    val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                    val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkg)
                    pkg to label
                }
            cachedScannedApps = scanned
            val items = buildItemsFromScanned(scanned)

            runOnUiThread {
                if (isFinishing || isDestroyed || appLoadSeq.get() != seq) return@runOnUiThread
                llAppsLoadingView?.visibility = View.GONE
                rvAllInstalledApps.visibility = View.VISIBLE
                adapter.submitList(items, showSortControls = isSpecificCategory)
            }
        }
    }

    // ==================== 3. 时间管理面板（各分类时长总览 / 情景 / 睡眠 / 专注 / 常用时间模板） ====================

    private var timeAdvancedExpanded: Boolean = false

    private fun renderTimeManagementSection() {
        btnPanePrimaryAction.visibility = View.GONE

        val today = LocalDate.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val sleepCfg = store.getSleepSchedule()
        val isSleepBypassed = store.sleepBypassUntilEpochSec > nowEpoch
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val categories = store.getCategories()

        addSectionHeader("各分类时长")
        val catOverviewCard = createGroupedCard()

        categories.forEachIndexed { idx, cat ->
            if (idx > 0) addCardDivider(catOverviewCard)
            val wd = cat.ruleForScenario(SpecialScenario.KEY_WEEKDAY)
            val we = cat.ruleForScenario(SpecialScenario.KEY_WEEKEND)
            val ruleDesc = if (cat.unifiedRuleEnabled || wd == we) {
                "每天：${wd.describeShort()}"
            } else {
                "工作日：${wd.describeShort()}  ·  周末：${we.describeShort()}"
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    QuickPolicyDialogs.showCategoryScenarioRulesDialog(this@ParentDashboardActivity, cat) {
                        renderCurrentSection()
                    }
                }
            }
            row.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(10) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(cat.palette.textHex))
                }
            })
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = if (cat.hiddenFromLauncher) "${cat.name}（桌面隐藏）" else cat.name
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
            })
            textCol.addView(TextView(this).apply {
                text = ruleDesc
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
                setPadding(0, dp(2), dp(8), 0)
            })
            row.addView(textCol)
            row.addView(TextView(this).apply {
                text = "设置"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary))
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary_soft))
                }
            })
            catOverviewCard.addView(row)
        }

        addSectionHeader("睡眠保护")
        val sleepCard = createGroupedCard()
        addCardActionRow(
            sleepCard,
            title = "睡眠休息时段",
            subtitle = if (sleepCfg.enabled) {
                "每日 ${sleepCfg.formatDisplay()} 暂停使用" + if (isSleepBypassed) "（今晚已跳过）" else ""
            } else {
                "当前未开启睡眠时段保护"
            },
            trailingText = if (sleepCfg.enabled) sleepCfg.formatDisplay() else "未开启"
        ) {
            showSleepScheduleDialog()
        }

        val bonusBufMin = store.bonusExpiryBufferMinutes
        val bonusBufLabel = if (bonusBufMin > 0) "+${bonusBufMin} 分钟" else "当日有效"
        addCardActionRow(
            sleepCard,
            title = "临时解锁有效期",
            subtitle = if (bonusBufMin > 0) {
                "未用完的临时加时将在「剩余时长 + ${bonusBufMin} 分钟」后自动过期清零"
            } else {
                "未用完的临时加时当日有效，至次日 00:30 自动清零"
            },
            trailingText = bonusBufLabel,
            addTopDivider = true
        ) {
            showBonusExpiryBufferDialog()
        }

        // 80% 低频高阶能力默认折叠：总时长池 / 特殊情景 / 常用模板管理
        addSectionHeader("高阶时间配置")
        addCollapsibleDrawer(
            title = "高级时间管理",
            subtitle = "跨分类总上限池、节假日/旅游特殊情景与预设模板",
            expanded = timeAdvancedExpanded,
            onToggle = {
                timeAdvancedExpanded = !timeAdvancedExpanded
                renderCurrentSection()
            }
        ) { advBody ->
            addDrawerSubHeader(advBody, "跨分类总上限（可选）")
            val pools = store.getQuotaPools()
            val catMap = store.getCategoryMap()
            val states = store.getAllStates()
            val todayKey = today.toString()
            pools.forEachIndexed { idx, pool ->
                val catNames = pool.categoryIds.mapNotNull { catMap[it]?.name }.joinToString(" + ").ifBlank { "未选分类" }
                val usedMin = store.computeQuotaPoolUsedSec(pool, states, todayKey) / 60
                val statusStr = if (pool.enabled) "今日已用 ${usedMin}/${pool.dailyLimitSec / 60} 分" else "已暂停"
                addCardActionRow(
                    advBody,
                    title = "${pool.name}（上限 ${pool.dailyLimitSec / 60} 分钟）",
                    subtitle = "包含分类：$catNames · $statusStr",
                    trailingText = if (pool.enabled) "已开启" else "未开启",
                    addTopDivider = idx > 0
                ) {
                    showEditQuotaPoolDialog(pool)
                }
            }
            addCardActionRow(
                advBody,
                title = "添加总上限组合",
                subtitle = "例如：视频 + 游戏合计每天最多 40 分钟",
                showChevron = false,
                addTopDivider = pools.isNotEmpty()
            ) {
                showEditQuotaPoolDialog(null)
            }

            addDrawerSubHeader(advBody, "特殊情景管理", addTopDivider = true)
            addCardActionRow(
                advBody,
                title = "特殊情景方案",
                subtitle = "自定义寒暑假、节假日居家、出行旅游等专属时间方案",
                trailingText = "${store.getSpecialScenarios().size} 个情景"
            ) {
                showManageSpecialScenariosDialog()
            }
            if (rewardOv != null) {
                val ovDesc = if (rewardOv == 0) "今日不限" else "今日限 ${rewardOv / 60} 分钟"
                addCardActionRow(
                    advBody,
                    title = "恢复今日默认限额",
                    subtitle = "当前临时覆盖：$ovDesc，点击恢复默认情景额度",
                    destructive = true,
                    addTopDivider = true
                ) {
                    store.clearTodayRewardQuotaOverride()
                    AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "清除今日远程娱乐总限覆盖", "已恢复当前情景默认娱乐总时长")
                    KioskController.syncEnforcementPolicies(this)
                    renderCurrentSection()
                    Toast.makeText(this, "已恢复默认娱乐总时长", Toast.LENGTH_SHORT).show()
                }
            }

            addDrawerSubHeader(advBody, "常用时长模板", addTopDivider = true)
            val presets = store.getTimePresets()
            presets.forEachIndexed { idx, p ->
                val desc = if (p.isUnlimited) "不限时" else "单次 ${p.singleSessionLimitSec / 60} 分钟 / 强制休息 ${p.cooldownSec / 60} 分钟"
                addCardActionRow(
                    advBody,
                    title = p.name,
                    subtitle = desc,
                    addTopDivider = idx > 0
                ) {
                    showEditTimePresetDialog(p)
                }
            }
            addCardActionRow(
                advBody,
                title = "添加时长模板",
                showChevron = false,
                addTopDivider = presets.isNotEmpty()
            ) {
                showEditTimePresetDialog(null)
            }
        }
    }

    // ==================== 4. 安全与家长面板（身份 / 口令 / 防破解 / 高危解绑） ====================

    private fun renderSecuritySection() {
        val isDo = KioskController.isDeviceOwner(this)
        val faceStore = ParentFaceStore.get(this)
        val profiles = faceStore.getProfiles()
        val mqttCfg = store.getMqttRemoteConfig()
        val remoteOn = store.lanRemoteEnabled || mqttCfg.enabled

        addSectionHeader("手机远程控制")
        val remoteCard = createGroupedCard()
        addCardSwitchRow(
            remoteCard,
            title = "手机远程管理",
            subtitle = "启用家里局域网与外出公网双通道，需密码确认开启",
            checked = remoteOn
        ) { checked ->
            if (checked) {
                renderCurrentSection()
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                    "开启手机远程控制通道"
                ) {
                    if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                        return@requireHighRiskStepUp
                    }
                    store.lanRemoteEnabled = true
                    var nextMqtt = store.getMqttRemoteConfig().copy(enabled = true)
                    if (!nextMqtt.hasHardenedPassphrase()) {
                        val autoPass = MqttRemoteConfig.generateStrongPassphrase(12)
                        val ck = nextMqtt.channelKey.ifBlank { MqttRemoteConfig.generateChannelKey256Hex() }
                        val salt = nextMqtt.passphraseSalt.ifBlank { com.tjz.padguard.remote.LanRemoteCrypto.randomHex(16) }
                        val keyHex = com.tjz.padguard.remote.LanRemoteCrypto.bytesToHex(
                            MqttRemoteConfig.deriveHardenedE2eeKey(autoPass, salt, ck, nextMqtt.kdfIterations)
                        )
                        nextMqtt = nextMqtt.copy(channelKey = ck, passphraseSalt = salt, e2eeKeyHex = keyHex, remotePassphrase = autoPass)
                    }
                    store.saveMqttRemoteConfig(nextMqtt)
                    regrantForegroundParentSessionAfterCredentialUpdate()
                    com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(this)
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "开启手机远程控制（双通道）",
                        "局域网:${store.lanRemotePort} + ${nextMqtt.presetName}"
                    )
                    Toast.makeText(
                        this,
                        "手机远程控制已开启，点击下方「扫码绑定手机」即可连接",
                        Toast.LENGTH_SHORT
                    ).show()
                    renderCurrentSection()
                }
            } else {
                store.lanRemoteEnabled = false
                val nextMqtt = store.getMqttRemoteConfig().copy(enabled = false)
                store.saveMqttRemoteConfig(nextMqtt)
                com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(this)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "关闭手机远程控制",
                    "已停用局域网与公网远程服务"
                )
                Toast.makeText(this, "已关闭手机远程控制", Toast.LENGTH_SHORT).show()
                renderCurrentSection()
            }
        }
        addCardActionRow(
            remoteCard,
            title = "扫码绑定手机",
            subtitle = "生成一次性二维码，手机扫码免密连接（可添加到桌面作为独立应用，5 分钟有效）",
            trailingText = "展示二维码",
            addTopDivider = true
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                "生成手机远程一次性配对码"
            ) {
                showUnifiedRemoteQrFlow()
            }
        }
        val topActiveGrants = store.listPairedRemoteGrants()
        addCardActionRow(
            remoteCard,
            title = "已授权遥控设备",
            subtitle = if (topActiveGrants.isEmpty()) {
                "当前无已授权的扫码设备（最多 5 台，随时可单点吊销）"
            } else {
                "当前已授权 ${topActiveGrants.size} 台设备 · 点击查看列表或单独吊销"
            },
            trailingText = "${topActiveGrants.size} 台",
            addTopDivider = true
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                "查看或吊销已授权遥控设备"
            ) {
                showManagePairedRemoteGrantsDialog()
            }
        }
        addCollapsibleDrawer(
            parentCard = remoteCard,
            title = "高级远程设置",
            subtitle = "电脑反向扫码登录、12 位远程口令、MQTT 服务器、局域网地址与离线网页",
            expanded = showAdvancedRemote,
            addTopDivider = true,
            onToggle = {
                showAdvancedRemote = !showAdvancedRemote
                renderCurrentSection()
            }
        ) { advRemoteBody ->
            if (com.tjz.padguard.BuildConfig.FACE_EDITION_ENABLED) {
                addCardActionRow(
                    advRemoteBody,
                    title = "扫电脑二维码登录",
                    subtitle = "电脑浏览器点「反向扫码登录」后签发 7 天可单点撤销的短期授权",
                    trailingText = "立即扫码"
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                        "扫电脑二维码签发远程授权"
                    ) {
                        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                            return@requireHighRiskStepUp
                        }
                        startInternalParentActivity(Intent(this, ScanWebLoginQrActivity::class.java))
                    }
                }
            } else {
                addCardActionRow(
                    advRemoteBody,
                    title = "扫电脑二维码登录",
                    subtitle = "当前轻量版不含相机组件 · 点击应用内下载升级至人脸版后即可扫码",
                    trailingText = "需人脸版"
                ) {
                    showUpgradeToFaceEditionDialog("扫电脑二维码登录")
                }
            }
            addCardActionRow(
                advRemoteBody,
                title = "远程访问口令",
                subtitle = if (mqttCfg.hasHardenedPassphrase()) {
                    "12 位独立加密口令，用于手机远程登录"
                } else {
                    "首次扫码将自动生成 12 位独立口令，也可手动自定义"
                },
                trailingText = if (mqttCfg.hasHardenedPassphrase()) "已加固" else "去设置",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                    "修改或轮换远程访问口令"
                ) {
                    showMqttHardenedPassphraseDialog(mqttCfg)
                }
            }
            addCardActionRow(
                advRemoteBody,
                title = "远程服务器",
                subtitle = "${mqttCfg.presetName} · ${mqttCfg.effectiveConsoleBaseUrl()}",
                trailingText = "配置",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                    "修改远程服务器与控制台网址"
                ) {
                    showMqttConfigDialog(mqttCfg)
                }
            }
            val ips = LanRemoteServer.listLocalAccessIps()
            val primaryIp = ips.firstOrNull()?.second
            val discoveredPeers = com.tjz.padguard.remote.LanNsdDiscoveryManager.listPeers()
            addCardActionRow(
                advRemoteBody,
                title = "局域网直连",
                subtitle = if (!store.lanRemoteEnabled) {
                    "同 Wi-Fi 下的本地直连地址（当前未开启）"
                } else if (primaryIp != null) {
                    "http://$primaryIp:${store.lanRemotePort} · 同 Wi-Fi 已发现 ${discoveredPeers.size} 台"
                } else {
                    "暂未检测到局域网 IP，请确认已连接 Wi-Fi"
                },
                trailingText = "查看",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                    "查看或重置局域网访问密钥"
                ) {
                    showLanRemoteInfoDialog(ips, store.lanRemotePort, store.getLanRemoteSecret())
                }
            }
            addCardActionRow(
                advRemoteBody,
                title = "导出离线远程网页",
                subtitle = "零依赖 .html 单文件本地备份（不含明文密码）",
                trailingText = "导出",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                    "导出离线远程网页"
                ) {
                    val saltAndHash = store.getPinSaltAndHash()
                    if (saltAndHash == null) {
                        Toast.makeText(this, "请先设置家长管理密码后再导出远程网页", Toast.LENGTH_LONG).show()
                    } else if (!mqttCfg.hasHardenedPassphrase()) {
                        Toast.makeText(this, "请先在「扫码绑定手机」中生成 12 位专属远程口令后再导出", Toast.LENGTH_LONG).show()
                    } else {
                        pendingMqttWebHtml = MqttRemoteWebExporter.buildStandaloneHtml(mqttCfg, saltAndHash.first)
                        grantExternalMaintenanceWindow()
                        runCatching {
                            exportMqttHtmlLauncher.launch("青芽守护-公网远程控制台.html")
                        }.onFailure {
                            pendingMqttWebHtml = null
                            Toast.makeText(this, "无法调起系统保存器：${it.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        addSectionHeader("远程通知与审批")
        val notifyCard = createGroupedCard()
        val hookCfg = store.getHookLinkConfig()
        addCardActionRow(
            notifyCard,
            title = "通用网关 / Webhook",
            subtitle = if (hookCfg.isActive()) {
                "已连接 · ${hookCfg.statusSummary()}（支持免密审批与防双推）"
            } else {
                "局域网免密配对 Halo / Home Assistant / 自定义审批端"
            },
            trailingText = if (hookCfg.isActive()) "已连接" else "去配对",
            addTopDivider = false
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                "配置通用网关与免密反向控制授权"
            ) {
                HookLinkUiHelper.showManageDialog(this, store) {
                    com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(this)
                    renderCurrentSection()
                }
            }
        }
        val wxCfg = store.getWeChatPushConfig()
        addCardActionRow(
            notifyCard,
            title = "微信消息通知",
            subtitle = if (wxCfg.isAnyPushChannelActive()) {
                "已开启 · ${wxCfg.statusSummary()}"
            } else {
                "通过微信官方测试号或 iLink 机器人接收审批与日报"
            },
            trailingText = if (wxCfg.isAnyPushChannelActive()) "已开启" else "去绑定",
            addTopDivider = true
        ) {
            WeChatPushUiHelper.showManageDialog(
                activity = this,
                store = store,
                requireRemoteStepUp = { reason, onGranted ->
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET,
                        reason,
                        onGranted
                    )
                }
            ) {
                com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(this)
                renderCurrentSection()
            }
        }

        addSectionHeader("AI 助手配置")
        val aiCard = createGroupedCard()
        val mcpSt = com.tjz.padguard.remote.McpSessionManager.global.status()
        val mcpActive = mcpSt.state != com.tjz.padguard.remote.McpSessionManager.SessionState.IDLE
        addCardActionRow(
            aiCard,
            title = "AI 助手托管配置",
            subtitle = if (mcpActive) {
                val modeText = if (mcpSt.allowLan) "局域网加密" else "仅 USB 本机"
                "$modeText 授权生效中 · 点击查看配对码或一键吊销"
            } else {
                "支持局域网加密配对与 USB 直连，用 AI 一句话配好规则"
            },
            trailingText = if (mcpActive) "已授权" else "去开启",
            addTopDivider = false
        ) {
            startActivity(Intent(this, McpAuthConfirmActivity::class.java))
        }

        addSectionHeader("家长与密码")
        val secCard = createGroupedCard()
        val pinModeDesc = if (store.getPinInputMode() == com.tjz.padguard.security.PinInputMode.CUSTOM) {
            "当前：自定义字符密码"
        } else {
            "当前：6 位数字 PIN（输满自动解锁）"
        }
        addCardActionRow(
            secCard,
            title = "家长管理密码",
            subtitle = "$pinModeDesc · 错 5 次锁定 60 秒",
            addTopDivider = false
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.CHANGE_PIN,
                "修改家长管理密码"
            ) {
                showChangePinDialog()
            }
        }
        val hasStrongBio = com.tjz.padguard.security.ParentBiometricHelper.canUseStrongHardwareBiometric(this)
        addCardSwitchRow(
            secCard,
            title = "指纹解锁",
            subtitle = if (hasStrongBio) {
                "仅认设备硬件指纹，失败自动回退家长密码"
            } else {
                com.tjz.padguard.security.ParentBiometricHelper.describeAvailability(this)
            },
            checked = hasStrongBio && store.parentFingerprintEnabled,
            addTopDivider = true
        ) { checked ->
            if (!hasStrongBio) {
                Toast.makeText(this, com.tjz.padguard.security.ParentBiometricHelper.describeAvailability(this), Toast.LENGTH_LONG).show()
                renderCurrentSection()
                return@addCardSwitchRow
            }
            store.parentFingerprintEnabled = checked
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                if (checked) "开启家长硬件指纹免密" else "关闭家长硬件指纹免密",
                "仅允许 BIOMETRIC_STRONG 硬件指纹，不接受系统锁屏密码"
            )
            renderCurrentSection()
        }

        if (com.tjz.padguard.BuildConfig.FACE_EDITION_ENABLED) {
            addCardSwitchRow(
                secCard,
                title = "人脸解锁",
                subtitle = when {
                    profiles.isEmpty() && faceStore.hasLegacyHogProfiles() ->
                        "人脸引擎已升级，旧版人脸数据已失效，请重新录入"
                    profiles.isEmpty() ->
                        "离线活体识别，防照片与防误认；连错 2 次锁定 30 分钟"
                    faceStore.isTemporarilyLockedOut() ->
                        "连续 2 次刷脸失败锁定中（剩约 ${(faceStore.remainingLockoutSec() + 59) / 60} 分钟）"
                    else ->
                        "已录入 ${profiles.size} 位家长 · 活体识别 · 严格度：${faceStore.describeThreshold()}"
                },
                checked = faceStore.faceUnlockEnabled && profiles.isNotEmpty(),
                addTopDivider = true
            ) { checked ->
                if (checked && profiles.isEmpty()) {
                    renderCurrentSection()
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                        "录入家长人脸"
                    ) {
                        showAddParentFaceDialog()
                    }
                } else {
                    faceStore.faceUnlockEnabled = checked
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        if (checked) "开启家长人脸解锁" else "关闭家长人脸解锁",
                        "离线活体识别"
                    )
                    renderCurrentSection()
                }
            }
            profiles.forEach { fp ->
                addCardActionRow(
                    secCard,
                    title = "👤 ${fp.name}",
                    subtitle = "离线人脸档案 · 已采集 ${fp.templates.size} 组样本",
                    trailingText = "管理",
                    addTopDivider = true
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                        "管理家长人脸（${fp.name}）"
                    ) {
                        showManageFaceProfileDialog(fp)
                    }
                }
            }
            addCardActionRow(
                secCard,
                title = if (profiles.isEmpty()) "录入家长人脸" else "添加家长人脸",
                subtitle = "仅保存在本机不存原图，验证时需配合转头/眨眼",
                trailingText = if (profiles.isEmpty()) "去录入" else "共 ${profiles.size} 位",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                    "录入家长人脸"
                ) {
                    showAddParentFaceDialog()
                }
            }
            if (profiles.isNotEmpty()) {
                addCardActionRow(
                    secCard,
                    title = "识别严格度",
                    subtitle = "当前：${faceStore.describeThreshold()}（调高可进一步防止亲属误认）",
                    trailingText = faceStore.describeThreshold(),
                    addTopDivider = true
                ) {
                    val opts = arrayOf("严格（推荐，更防亲属误认）", "标准（平衡速度与安全）", "宽松（暗光更易通过）")
                    AlertDialog.Builder(this)
                        .setTitle("选择人脸识别严格度")
                        .setItems(opts) { _, which ->
                            faceStore.matchThreshold = when (which) {
                                0 -> ParentFaceStore.THRESHOLD_STRICT
                                2 -> ParentFaceStore.THRESHOLD_RELAXED
                                else -> ParentFaceStore.THRESHOLD_STANDARD
                            }
                            renderCurrentSection()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        } else {
            addCardActionRow(
                secCard,
                title = "人脸解锁",
                subtitle = "轻量版不含人脸模块，点击应用内升级为人脸版（无损保留配置）",
                trailingText = "需人脸版",
                addTopDivider = true
            ) {
                showUpgradeToFaceEditionDialog("人脸解锁")
            }
        }
        val secQConfigured = store.isSecurityQuestionsConfigured()
        addCardActionRow(
            secCard,
            title = "密保问题",
            subtitle = if (secQConfigured) {
                "已设 2 道密保问题，用于忘记家长密码时重置"
            } else {
                "设置 2 道仅大人知晓的密保问题；无后门防破解必填"
            },
            trailingText = if (secQConfigured) "已设置" else "去设置",
            addTopDivider = true
        ) {
            requireHighRiskStepUp(
                ParentAuthSessionManager.HighRiskAction.CHANGE_SECURITY_QUESTIONS,
                "配置或修改安全问题"
            ) {
                SecurityQuestionDialog.showSetupDialog(
                    context = this,
                    store = store,
                    requireStepUpConsume = true
                ) {
                    regrantForegroundParentSessionAfterCredentialUpdate()
                    renderCurrentSection()
                }
            }
        }

        addSectionHeader("守护总控")
        val guardCard = createGroupedCard()
        addCardSwitchRow(
            guardCard,
            title = "永久解开管控",
            subtitle = "暂停锁屏与时长拦截（高危操作需验证当前家长密码）",
            checked = store.isPermanentUnlocked
        ) { checked ->
            if (checked) {
                renderCurrentSection()
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.ENABLE_PERMANENT_UNLOCK,
                    "开启永久解开管控"
                ) {
                    if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.ENABLE_PERMANENT_UNLOCK)) {
                        return@requireHighRiskStepUp
                    }
                    KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = false)
                    Toast.makeText(this, "已永久解开管控", Toast.LENGTH_SHORT).show()
                    renderCurrentSection()
                }
            } else {
                store.guardMode = GuardMode.LOCKED
                AuditLogStore.get(this).logEvent(AuditEventType.UNLOCK_MODE, "管理台关闭永久解开开关", "已恢复受控锁定模式")
                KioskController.syncEnforcementPolicies(this)
                Toast.makeText(this, "已恢复受控锁定模式", Toast.LENGTH_SHORT).show()
                renderCurrentSection()
            }
        }

        if (com.tjz.padguard.BuildConfig.FACE_EDITION_ENABLED) {
            val childFaceStore = com.tjz.padguard.security.ChildFaceStore.get(this)
            val childProfiles = childFaceStore.getProfiles()
            val multiChildOn = store.multiChildModeEnabled
            val renMin = store.multiChildRenewalMinutes
            val catLookup = store.getCategoryMap()
            addSectionHeader("多孩子管理")
            val childCard = createGroupedCard()
            addCardSwitchRow(
                childCard,
                title = "多孩子分账计时",
                subtitle = when {
                    !multiChildOn -> "通过人脸区分不同孩子，各自独立统计时长与限额（单孩家庭保持关闭即可）"
                    childProfiles.isEmpty() -> "已开启 · 请点击下方录入至少 1 位孩子人脸后生效"
                    else -> {
                        val renLabel = if (renMin <= 0) "息屏 15 秒重刷" else "每 ${renMin} 分钟复核 + 息屏 15 秒重刷"
                        "运行中（共 ${childProfiles.size} 位孩子）· $renLabel"
                    }
                },
                checked = multiChildOn,
                badgeText = "Beta"
            ) { checked ->
                renderCurrentSection()
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                    if (checked) "开启多孩子独立计时（Beta）" else "关闭多孩子独立计时"
                ) {
                    if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                        return@requireHighRiskStepUp
                    }
                    store.multiChildModeEnabled = checked
                    KioskController.syncEnforcementPolicies(this)
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        if (checked) "开启多孩子人脸独立计时（Beta）" else "关闭多孩子人脸独立计时",
                        if (checked) "当前已录入 ${childProfiles.size} 位孩子档案" else "已切回默认单人计时账本"
                    )
                    Toast.makeText(
                        this,
                        if (checked) {
                            if (childProfiles.isEmpty()) "已开启，请继续录入孩子人脸档案" else "多孩子独立计时（Beta）已生效"
                        } else {
                            "已切回单人模式"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                    renderCurrentSection()
                }
            }
            if (multiChildOn || childProfiles.isNotEmpty()) {
                addCardActionRow(
                    childCard,
                    title = "防代玩复核",
                    subtitle = "防止中途不锁屏递给其他孩子玩，到点自动重刷",
                    trailingText = if (renMin <= 0) "仅息屏重刷" else "每 ${renMin} 分钟",
                    addTopDivider = true
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                        "修改连续使用复核间隔"
                    ) {
                        showMultiChildRenewalPickerDialog()
                    }
                }
                val activeChildId = store.getActiveChildProfile()?.id
                childProfiles.forEach { cp ->
                    val ovDesc = store.getChildPolicyOverride(cp.id)
                        ?.describeShort { catLookup[it]?.name }
                        .orEmpty()
                    addCardActionRow(
                        childCard,
                        title = if (cp.id == activeChildId) "🧒 ${cp.name}（当前使用中）" else "🧒 ${cp.name}",
                        subtitle = if (ovDesc.isNotBlank()) {
                            "$ovDesc · 已录 ${cp.templates.size} 帧"
                        } else {
                            "默认跟随全局配额 · 已录 ${cp.templates.size} 帧特征（点击可设专属配额）"
                        },
                        trailingText = if (ovDesc.isNotBlank()) "专属配额" else "管理",
                        addTopDivider = true
                    ) {
                        requireHighRiskStepUp(
                            ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                            "管理孩子档案与专属配额（${cp.name}）"
                        ) {
                            showManageChildFaceProfileDialog(cp)
                        }
                    }
                }
                addCardActionRow(
                    childCard,
                    title = if (childProfiles.isEmpty()) "录入第一位孩子人脸" else "+ 添加孩子人脸",
                    subtitle = "与家长权限库 100% 物理隔离，仅用于区分哪位孩子使用设备",
                    trailingText = if (childProfiles.isEmpty()) "去录入" else "共 ${childProfiles.size} 位",
                    addTopDivider = true
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                        "录入孩子人脸档案"
                    ) {
                        showAddChildFaceDialog()
                    }
                }
            }
        } else {
            addSectionHeader("多孩子管理")
            val childCard = createGroupedCard()
            addCardActionRow(
                childCard,
                title = "多孩子分账计时",
                subtitle = "需人脸识别区分不同孩子并独立分账计时，点击应用内升级为人脸版",
                trailingText = "需人脸版"
            ) {
                showUpgradeToFaceEditionDialog("多孩子分账计时")
            }
        }

        addSectionHeader("高级安全与急救")
        addCollapsibleDrawer(
            title = "高级安全与急救",
            subtitle = "离线动态口令、无后门防破解、紧急逃生与解除深度守护",
            expanded = showAdvancedSecurity,
            onToggle = {
                showAdvancedSecurity = !showAdvancedSecurity
                renderCurrentSection()
            }
        ) { advSecBody ->
            addCardSwitchRow(
                advSecBody,
                title = "启用离线口令",
                subtitle = "默认关闭；开启后，申请临时解锁时才会显示「离线口令」入口",
                checked = store.offlineTotpEnabled,
                addTopDivider = false
            ) { checked ->
                store.offlineTotpEnabled = checked
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    if (checked) "开启离线动态口令" else "关闭离线动态口令",
                    if (checked) "申请临时解锁弹窗将显示 6 位离线口令入口" else "已隐藏离线口令入口并停用 6 位离线口令校验"
                )
                Toast.makeText(
                    this,
                    if (checked) "已开启离线动态口令，可在下方查看密钥或导出网页" else "已关闭离线动态口令，申请解锁时不再显示",
                    Toast.LENGTH_SHORT
                ).show()
                renderCurrentSection()
            }
            if (store.offlineTotpEnabled) {
                addCardActionRow(
                    advSecBody,
                    title = "离线口令密钥",
                    subtitle = "无网时用 6 位动态码临时放行或调整限额",
                    addTopDivider = true
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_TOTP_SECRET,
                        "查看或重置离线口令密钥"
                    ) {
                        showTotpSecretDialog()
                    }
                }
                addCardActionRow(
                    advSecBody,
                    title = "离线口令工具",
                    subtitle = "导出单页网页到家长手机，断网也能生成动态码",
                    trailingText = "导出",
                    addTopDivider = true
                ) {
                    requireHighRiskStepUp(
                        ParentAuthSessionManager.HighRiskAction.MANAGE_TOTP_SECRET,
                        "导出离线口令生成器网页"
                    ) {
                        startExportTotpWebPageFlow()
                    }
                }
            }
            addCardSwitchRow(
                advSecBody,
                title = "无后门防破解",
                subtitle = "锁定时禁用 USB 调试与外接存储，开启前需先设密保",
                checked = store.strictAntiBypassEnabled,
                addTopDivider = true
            ) { checked ->
                if (checked && !store.isSecurityQuestionsConfigured()) {
                    renderCurrentSection()
                    AlertDialog.Builder(this)
                        .setTitle("开启无后门模式前必须设置安全问题")
                        .setMessage("「极致防破解（无后门模式）」会禁用 USB 调试与外部后门通道。\n\n为防止日后忘记家长密码导致无法管理平板，请先设置 2 道只有大人知道的安全问题。")
                        .setPositiveButton("立即设置安全问题") { _, _ ->
                            requireHighRiskStepUp(
                                ParentAuthSessionManager.HighRiskAction.CHANGE_SECURITY_QUESTIONS,
                                "配置安全问题并开启无后门模式"
                            ) {
                                SecurityQuestionDialog.showSetupDialog(
                                    context = this,
                                    store = store,
                                    mandatoryReason = "无后门模式强制要求：请先完成 2 道安全问题配置，保存后将自动为您开启极致防破解模式。",
                                    requireStepUpConsume = true
                                ) {
                                    regrantForegroundParentSessionAfterCredentialUpdate()
                                    store.strictAntiBypassEnabled = true
                                    KioskController.syncEnforcementPolicies(this)
                                    AuditLogStore.get(this).logEvent(
                                        AuditEventType.POLICY_CHANGE,
                                        "开启极致防破解模式（无后门）",
                                        "已完成安全问题前置校验，锁定态已禁用 USB 调试与外接存储"
                                    )
                                    Toast.makeText(
                                        this,
                                        "已开启极致防破解模式（紧急时可同时长按音量上下 5 秒逃生）",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    renderCurrentSection()
                                }
                            }
                        }
                        .setNegativeButton("暂不开启", null)
                        .show()
                    return@addCardSwitchRow
                }
                store.strictAntiBypassEnabled = checked
                KioskController.syncEnforcementPolicies(this)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    if (checked) "开启极致防破解模式" else "关闭极致防破解模式",
                    if (checked) "锁定态已禁用 USB 调试、USB 传输与外接存储" else "已恢复默认 ADB 急救调试通道"
                )
                Toast.makeText(
                    this,
                    if (checked) "已开启极致防破解模式（紧急时可同时长按音量上下 5 秒逃生）" else "已关闭极致防破解模式",
                    Toast.LENGTH_LONG
                ).show()
            }
            addCardActionRow(
                advSecBody,
                title = "紧急逃生入口",
                subtitle = "任意界面同时长按音量上下 5 秒或连续崩溃 3 次，自动弹出急救页",
                trailingText = "测试",
                addTopDivider = true
            ) {
                KioskController.launchEmergencyRecovery(this, "家长手动预览测试紧急逃生页")
            }
            if (isDo) {
                addCardActionRow(
                    advSecBody,
                    title = "解除深度守护",
                    subtitle = "解除系统级管理权限（Device Owner）以允许卸载，之后须重连电脑激活",
                    destructive = true,
                    addTopDivider = true
                ) {
                    confirmReleaseDeviceOwner()
                }
            }
        }
    }

    private fun showUnifiedRemoteQrFlow() {
        val saltAndHash = store.getPinSaltAndHash()
        if (saltAndHash == null) {
            Toast.makeText(this, "请先设置家长管理密码后再使用手机远程控制", Toast.LENGTH_LONG).show()
            return
        }
        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
            return
        }
        var mqttCfg = store.getMqttRemoteConfig()
        var generatedPassphrase: String? = null
        var changed = false
        if (!mqttCfg.enabled) {
            mqttCfg = mqttCfg.copy(enabled = true)
            changed = true
        }
        if (!mqttCfg.hasHardenedPassphrase()) {
            val autoPass = MqttRemoteConfig.generateStrongPassphrase(12)
            val ck = mqttCfg.channelKey.ifBlank { MqttRemoteConfig.generateChannelKey256Hex() }
            val salt = mqttCfg.passphraseSalt.ifBlank { com.tjz.padguard.remote.LanRemoteCrypto.randomHex(16) }
            val keyHex = com.tjz.padguard.remote.LanRemoteCrypto.bytesToHex(
                MqttRemoteConfig.deriveHardenedE2eeKey(autoPass, salt, ck, mqttCfg.kdfIterations)
            )
            mqttCfg = mqttCfg.copy(channelKey = ck, passphraseSalt = salt, e2eeKeyHex = keyHex, remotePassphrase = autoPass)
            generatedPassphrase = autoPass
            changed = true
        }
        val displayPassphrase = generatedPassphrase ?: mqttCfg.remotePassphrase.ifBlank { null }
        if (changed) {
            store.saveMqttRemoteConfig(mqttCfg)
            regrantForegroundParentSessionAfterCredentialUpdate()
            com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(this)
            renderCurrentSection()
        }

        val ips = if (store.lanRemoteEnabled) LanRemoteServer.listLocalAccessIps() else emptyList()
        val primaryIp = ips.firstOrNull()?.second
        val port = store.lanRemotePort
        val secret = store.getLanRemoteSecret()
        val lanUrl = if (primaryIp != null) "http://$primaryIp:$port/#k=$secret" else ""

        val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()
        val pairingHost = com.tjz.padguard.remote.OneTimeQrPairingHost(
            appContext = applicationContext,
            cfg = mqttCfg,
            pinSalt = saltAndHash.first,
            pinMode = store.getPinInputMode().name,
            appVersion = "v$verName",
            versionCode = verCode,
            lanUrl = lanUrl,
            onStatus = { msg -> QrCodeDialog.activeOneTimePairStatusUpdater?.invoke(msg) },
            onPaired = { grant -> QrCodeDialog.activeOneTimePairSuccessHandler?.invoke(grant) }
        )
        val boundNow = store.listPairedRemoteGrants().size
        QrCodeDialog.showOneTimePairQr(
            activity = this,
            pairingHost = pairingHost,
            boundCountNow = boundNow
        ) { grant ->
            val totalNow = store.listPairedRemoteGrants().size
            Toast.makeText(
                this,
                "「${grant.deviceLabel}」已绑定成功！当前共授权 $totalNow 台设备",
                Toast.LENGTH_LONG
            ).show()
            renderCurrentSection()
        }
    }

    // ==================== 5. 通用与维护面板（手势 / 时钟 / 权限 / 备份 / 升级 / 诊断） ====================

    private fun renderMaintenanceSection() {
        val isDo = KioskController.isDeviceOwner(this)
        val hasUsage = KioskController.hasUsageStatsPermission(this)
        val hasMediaAccess = MediaControlNotificationListener.isNotificationAccessEnabled(this)
        val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()
        val a11yRunning = GuardAccessibilityService.isServiceConnected

        addSectionHeader("桌面与更新")
        val gestureCard = createGroupedCard()
        if (OemCompatibility.isPhone(this)) {
            val cols = store.phoneGridColumns
            addCardActionRow(
                gestureCard,
                title = "手机每行应用列数",
                subtitle = "3 列紧凑图标网格或 2 列大卡片（不影响平板端）",
                trailingText = if (cols == 3) "3 列" else "2 列"
            ) {
                val nextCols = if (store.phoneGridColumns == 3) 2 else 3
                store.phoneGridColumns = nextCols
                Toast.makeText(
                    this,
                    if (nextCols == 3) "已切换为 3 列紧凑图标排版" else "已切换为 2 列大卡片排版",
                    Toast.LENGTH_SHORT
                ).show()
                renderCurrentSection()
            }
            addCardDivider(gestureCard)
        }
        addCardSwitchRow(
            gestureCard,
            title = "内置边缘手势",
            subtitle = "隐藏底部导航键，支持侧滑返回与底部上滑回桌面",
            checked = store.edgeGestureInLockedMode
        ) { checked ->
            store.edgeGestureInLockedMode = checked
            KioskController.syncNavigationMode(this)
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                if (checked) "开启受控内置边缘手势" else "关闭受控内置边缘手势",
                if (checked) "LockTask 锁定下启用左右侧滑返回与底部上滑回桌面" else "恢复底部返回+主页两键导航"
            )
            val tip = when {
                !checked -> "已切回底部「返回 + 主页」安全两键"
                a11yRunning -> "已开启全屏边缘手势（左右侧滑返回，底部上滑回桌面）"
                else -> "开关已开，请在下方权限状态中开启「无障碍服务」后即生效"
            }
            Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
            renderCurrentSection()
        }
        val effectiveClockPkg = store.resolveEffectiveClockPackage(this)
        val clockLabel = when {
            !store.clockAppEnabled -> "已关闭"
            effectiveClockPkg != null -> {
                val appName = runCatching {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(effectiveClockPkg, 0)).toString()
                }.getOrDefault(effectiveClockPkg)
                if (store.clockAppPackageName.isBlank()) "$appName（自动）" else appName
            }
            else -> "未检测到"
        }
        addCardActionRow(
            gestureCard,
            title = "首页时钟联动",
            subtitle = "点击首页时间打开时钟 App（闹钟与番茄钟）",
            trailingText = clockLabel,
            addTopDivider = true
        ) {
            showClockAppPickerDialog()
        }
        addCardActionRow(
            gestureCard,
            title = "检查更新",
            subtitle = if (isDo) "已就绪后台自动静默升级（Device Owner）" else "未激活深度守护，升级时将弹出系统安装页",
            trailingText = "v$verName ($verCode)",
            addTopDivider = true
        ) {
            showAutoUpdateDialog()
        }

        addSectionHeader("系统权限")
        val sysCard = createGroupedCard()
        addCardActionRow(
            sysCard,
            title = "深度守护权限",
            subtitle = if (isDo) "已激活（Device Owner），支持锁桌面、防卸载与静默更新" else "未激活，连电脑执行激活脚本开启（Device Owner）",
            trailingText = if (isDo) "已激活" else "未激活",
            showChevron = false
        ) {}
        addCardActionRow(
            sysCard,
            title = "使用情况访问",
            subtitle = if (hasUsage) "已开启，正在精准采集前台时长" else "未开启，点击跳转系统设置勾选",
            trailingText = if (hasUsage) "已开启" else "去开启",
            showChevron = !hasUsage,
            addTopDivider = true
        ) {
            if (!hasUsage) {
                AuditLogStore.get(this).logEvent(AuditEventType.PERM_ACTION, "申请使用情况统计权限", "跳转系统使用情况访问设置页（3分钟维护宽限）")
                grantExternalMaintenanceWindow()
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }
        addCardActionRow(
            sysCard,
            title = "无障碍服务",
            subtitle = if (a11yRunning) "运行中 · 支持边缘手势与双音量键逃生（不读屏）" else "未开启，点击跳转系统无障碍开启「青芽守护」",
            trailingText = if (a11yRunning) "运行中" else "去开启",
            showChevron = !a11yRunning,
            addTopDivider = true
        ) {
            if (!a11yRunning) {
                AuditLogStore.get(this).logEvent(AuditEventType.PERM_ACTION, "申请开启内置边缘手势无障碍服务", "临时放行并跳转系统无障碍设置页（3分钟维护宽限）")
                grantExternalMaintenanceWindow()
                if (KioskController.isInLockTaskMode(this)) {
                    KioskController.switchToDesktopUnlockOnce(this)
                }
                Toast.makeText(this, "请在 3 分钟内开启「青芽守护」无障碍，完成后返回即自动恢复锁定", Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }
        addCardActionRow(
            sysCard,
            title = "通知使用权",
            subtitle = if (hasMediaAccess) "已开启 · 桌面播控条显示当前歌名" else "仅读媒体播控信息，不读聊天通知",
            trailingText = if (hasMediaAccess) "已开启" else "去开启",
            showChevron = !hasMediaAccess,
            addTopDivider = true
        ) {
            if (!hasMediaAccess) {
                AuditLogStore.get(this).logEvent(AuditEventType.PERM_ACTION, "申请通知使用权", "跳转系统通知使用权页以启用歌名显示（3分钟维护宽限）")
                grantExternalMaintenanceWindow()
                if (KioskController.isInLockTaskMode(this)) {
                    KioskController.switchToDesktopUnlockOnce(this)
                }
                Toast.makeText(this, "请在 3 分钟内勾选「青芽守护（后台歌名与播控）」，完成后返回本软件", Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            }
        }

        addSectionHeader("高级维护与诊断")
        addCollapsibleDrawer(
            title = "高级维护与诊断",
            subtitle = "配置导出/导入、崩溃日志与模拟超时测试",
            expanded = showAdvancedMaintenance,
            onToggle = {
                showAdvancedMaintenance = !showAdvancedMaintenance
                renderCurrentSection()
            }
        ) { advMaintBody ->
            addCardActionRow(
                advMaintBody,
                title = "导出全部设置",
                subtitle = "导出分类、排序、总上限池、白名单与情景（不含密码与人脸）",
                trailingText = "导出"
            ) {
                showExportBackupDialog()
            }
            addCardActionRow(
                advMaintBody,
                title = "导入恢复设置",
                subtitle = "从 .json 备份文件或剪贴板恢复全部策略（高危操作需验证密码）",
                trailingText = "导入",
                addTopDivider = true
            ) {
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.IMPORT_CONFIG_BACKUP,
                    "导入并恢复策略备份"
                ) {
                    showImportBackupDialog()
                }
            }
            val hasSimBackup = store.hasSimulationBackup(LocalDate.now())
            val crashRecords = CrashLogStore.get(this).getRecords()
            addCardActionRow(
                advMaintBody,
                title = "崩溃日志与健康",
                subtitle = if (crashRecords.isEmpty()) {
                    "运行稳定 · 已启用自愈重锁与 3 次崩溃熔断保护"
                } else {
                    "最近：${crashRecords.first().timestamp} · ${crashRecords.first().summary}"
                },
                trailingText = if (crashRecords.isEmpty()) "0 异常" else "${crashRecords.size} 条",
                addTopDivider = true
            ) {
                showCrashLogsDialog()
            }
            addCardActionRow(
                advMaintBody,
                title = "导出日志",
                subtitle = "导出全部历史审计日志与崩溃诊断日志（默认存下载目录，可自选位置）",
                trailingText = "导出",
                addTopDivider = true
            ) {
                showLogExportDialog(defaultScope = LogExportScope.ALL_LOGS)
            }
            addCardActionRow(
                advMaintBody,
                title = "模拟临近超时",
                subtitle = "将指定应用拨至仅剩 30 秒或 1 分钟以便实测提醒",
                trailingText = "模拟",
                addTopDivider = true
            ) {
                showSimulateNearTimeoutDialog()
            }
            addCardActionRow(
                advMaintBody,
                title = "清理模拟数据",
                subtitle = if (hasSimBackup) {
                    "检测到模拟前快照，可一键还原真实计时"
                } else {
                    "清空今日全部已用时长与冷却状态"
                },
                trailingText = if (hasSimBackup) "可还原" else "清理",
                addTopDivider = true
            ) {
                showCleanupSimulationDialog()
            }
        }
    }

    // ==================== 复用弹窗与编辑逻辑（100% 保留全部能力） ====================

    private fun showReturnDesktopDialog() {
        val options = arrayOf(
            "临时解锁回桌面（下次进入本应用自动重锁）",
            "永久解开管控（可随时通过开关重新开启）"
        )
        AlertDialog.Builder(this)
            .setTitle("返回系统原桌面")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面（锁屏或下次进入自动重锁）", Toast.LENGTH_LONG).show()
                        finish()
                    }
                    else -> {
                        requireHighRiskStepUp(
                            ParentAuthSessionManager.HighRiskAction.ENABLE_PERMANENT_UNLOCK,
                            "永久解开管控并返回系统桌面"
                        ) {
                            if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.ENABLE_PERMANENT_UNLOCK)) {
                                return@requireHighRiskStepUp
                            }
                            KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = true)
                            Toast.makeText(this, "已永久解开管控", Toast.LENGTH_LONG).show()
                            finish()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSingleAppFocusDialog() {
        val current = store.getSingleAppFocus()
        if (current.active) {
            val limitDesc = if (current.unlimitedDuringFocus) "专注期间不限时零遮拦" else "按该应用原控时规则计时"
            AlertDialog.Builder(this)
                .setTitle("单应用专注锁定中")
                .setMessage("当前仅允许使用「${current.appLabel}」（$limitDesc），其它所有应用均已禁止。")
                .setPositiveButton("结束单应用专注") { _, _ ->
                    store.clearSingleAppFocus()
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "结束单应用专注锁定",
                        "已解除「${current.appLabel}」独享锁定，恢复全部已开放应用",
                        current.packageName
                    )
                    KioskController.syncEnforcementPolicies(this)
                    renderCurrentSection()
                    Toast.makeText(this, "已结束单应用专注", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("更换锁定应用") { _, _ -> showPickSingleFocusAppDialog() }
                .setNegativeButton("取消", null)
                .show()
        } else {
            showPickSingleFocusAppDialog()
        }
    }

    private fun showPickSingleFocusAppDialog() {
        val pm = packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName && !OemCompatibility.isSystemHomePackage(this, it) }
            .mapNotNull { pkg ->
                val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                pkg to ai.loadLabel(pm).toString()
            }
            .sortedBy { it.second }

        if (apps.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("选择唯一允许使用的应用")
            .setItems(apps.map { it.second }.toTypedArray()) { _, which ->
                val (pkg, label) = apps[which]
                confirmEnableSingleAppFocus(pkg, label)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmEnableSingleAppFocus(pkg: String, label: String) {
        val options = arrayOf(
            "开启单应用锁定（本次不限时 · 适合网课/作业）",
            "开启单应用锁定（仍按原规则计时与休息）"
        )
        AlertDialog.Builder(this)
            .setTitle("仅允许使用「$label」")
            .setItems(options) { _, which ->
                val unlimited = (which == 0)
                store.enableSingleAppFocus(pkg, label, unlimited)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "开启单应用专注锁定「$label」",
                    if (unlimited) "仅开放此应用，本次不限时零遮拦" else "仅开放此应用，按原规则计时",
                    pkg
                )
                KioskController.syncEnforcementPolicies(this)
                renderCurrentSection()
                Toast.makeText(this, "已锁定仅允许「$label」", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSwitchActiveScenarioDialog() {
        val specials = store.getSpecialScenarios()
        val ids = mutableListOf(SpecialScenario.ACTIVE_AUTO)
        val labels = mutableListOf("日常自动（周一~周五工作日 / 周六日周末）")
        specials.forEach { sp ->
            ids.add(sp.id)
            labels.add("特殊情景：${sp.name}")
        }
        val currentId = store.resolveEffectiveScenarioId(LocalDate.now())
        val checkedIdx = ids.indexOf(currentId).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("切换当前生效情景")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                store.activeScenarioId = ids[which]
                store.clearTodayRewardQuotaOverride()
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "切换全局情景：${labels[which]}",
                    "scenarioId=${ids[which]}"
                )
                KioskController.syncEnforcementPolicies(this)
                renderCurrentSection()
                Toast.makeText(this, "已切换为：${labels[which]}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManageSpecialScenariosDialog() {
        val list = store.getSpecialScenarios()
        AlertDialog.Builder(this)
            .setTitle("管理特殊情景（点击改名或删除）")
            .setItems(list.map { it.name }.toTypedArray()) { _, which ->
                showEditSpecialScenarioDialog(list[which])
            }
            .setPositiveButton("新增特殊情景") { _, _ -> showEditSpecialScenarioDialog(null) }
            .setNegativeButton("完成", null)
            .show()
    }

    private fun showEditSpecialScenarioDialog(existing: SpecialScenario?) {
        val etName = EditText(this).apply {
            hint = "例如：寒暑假 / 生病休养 / 考试周"
            setText(existing?.name.orEmpty())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
            addView(etName)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "新增特殊情景" else "编辑特殊情景")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) {
                    Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val target = existing?.copy(name = name)
                    ?: SpecialScenario(id = "SPECIAL_${System.currentTimeMillis()}", name = name)
                store.upsertSpecialScenario(target)
                renderCurrentSection()
                Toast.makeText(this, "已保存特殊情景「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null &&
            existing.id != SpecialScenario.ID_HOLIDAY &&
            existing.id != SpecialScenario.ID_TRAVEL
        ) {
            builder.setNeutralButton("删除") { _, _ ->
                if (store.deleteSpecialScenario(existing.id)) {
                    renderCurrentSection()
                    Toast.makeText(this, "已删除「${existing.name}」", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    private fun showBonusExpiryBufferDialog() {
        val options = listOf(
            15 to "+15 分钟（紧凑防残留）",
            30 to "+30 分钟（默认推荐）",
            60 to "+60 分钟（宽松缓冲）",
            0 to "当日有效（至次日 00:30）"
        )
        val current = store.bonusExpiryBufferMinutes
        val checkedIdx = options.indexOfFirst { it.first == current }.let { if (it >= 0) it else 1 }
        AlertDialog.Builder(this)
            .setTitle("临时解锁有效期缓冲")
            .setSingleChoiceItems(options.map { it.second }.toTypedArray(), checkedIdx) { dlg, which ->
                val chosenMin = options[which].first
                store.bonusExpiryBufferMinutes = chosenMin
                val desc = if (chosenMin > 0) "剩余时长 + ${chosenMin} 分钟后自动过期" else "当日有效（至次日 00:30）"
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "修改临时解锁有效期缓冲",
                    desc
                )
                Toast.makeText(this, "已设为：$desc", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
                renderCurrentSection()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSleepScheduleDialog() {
        val ctx = this
        val current = store.getSleepSchedule()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val isBypassedNow = store.sleepBypassUntilEpochSec > nowEpoch

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }

        val cbEnabled = CheckBox(ctx).apply {
            text = "开启全平板睡眠时间保护"
            isChecked = current.enabled
            textSize = 15f
        }
        root.addView(cbEnabled)

        root.addView(TextView(ctx).apply {
            text = "睡眠起止时段（如 23:00-09:00）："
            textSize = 13f
            setPadding(0, 14, 0, 4)
        })
        val etWindow = EditText(ctx).apply {
            hint = "23:00-09:00"
            setText(current.formatDisplay())
        }
        root.addView(etWindow)

        val cbApplyUnlimited = CheckBox(ctx).apply {
            text = "睡眠时段同样限制不限时应用（建议勾选）"
            isChecked = current.applyToUnlimitedApps
            setPadding(0, 10, 0, 12)
        }
        root.addView(cbApplyUnlimited)

        val btnToggleBypass = Button(ctx).apply {
            text = if (isBypassedNow) "恢复本次睡眠限制" else "临时跳过今晚睡眠（天亮自动恢复）"
            setOnClickListener {
                if (store.sleepBypassUntilEpochSec > System.currentTimeMillis() / 1000L) {
                    store.sleepBypassUntilEpochSec = 0L
                    AuditLogStore.get(ctx).logEvent(AuditEventType.POLICY_CHANGE, "恢复本次睡眠限制", "家长在管理台恢复睡眠时间保护")
                    KioskController.syncEnforcementPolicies(ctx)
                    renderCurrentSection()
                    Toast.makeText(ctx, "已恢复本次睡眠限制", Toast.LENGTH_SHORT).show()
                } else {
                    val parsed = TimeWindow.parseSingle(etWindow.text.toString())
                    val tmpCfg = SleepScheduleConfig(
                        enabled = true,
                        startMinuteOfDay = parsed?.startMinuteOfDay ?: current.startMinuteOfDay,
                        endMinuteOfDay = parsed?.endMinuteOfDay ?: current.endMinuteOfDay,
                        applyToUnlimitedApps = cbApplyUnlimited.isChecked
                    )
                    val endEpoch = tmpCfg.computeCurrentWindowEndEpochSec(LocalDate.now(), LocalTime.now())
                    store.sleepBypassUntilEpochSec = maxOf(endEpoch, System.currentTimeMillis() / 1000L + 3600L)
                    AuditLogStore.get(ctx).logEvent(AuditEventType.POLICY_CHANGE, "临时关闭本次睡眠限制", "睡眠时段 ${tmpCfg.formatDisplay()} 本次临时放行")
                    KioskController.syncEnforcementPolicies(ctx)
                    renderCurrentSection()
                    Toast.makeText(ctx, "已临时跳过本次睡眠限制", Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(btnToggleBypass)

        AlertDialog.Builder(ctx)
            .setTitle("睡眠时间设置")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val parsed = TimeWindow.parseSingle(etWindow.text.toString())
                if (cbEnabled.isChecked && parsed == null) {
                    Toast.makeText(ctx, "时间格式不正确，请按 23:00-09:00 填写", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val updated = SleepScheduleConfig(
                    enabled = cbEnabled.isChecked,
                    startMinuteOfDay = parsed?.startMinuteOfDay ?: current.startMinuteOfDay,
                    endMinuteOfDay = parsed?.endMinuteOfDay ?: current.endMinuteOfDay,
                    applyToUnlimitedApps = cbApplyUnlimited.isChecked
                )
                store.saveSleepSchedule(updated)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新睡眠时间配置",
                    "开关=${updated.enabled}，时段=${updated.formatDisplay()}"
                )
                KioskController.syncEnforcementPolicies(ctx)
                renderCurrentSection()
                Toast.makeText(ctx, "睡眠时间设置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditTimePresetDialog(existing: TimePreset?, initialSingleMin: Int? = null, initialCooldownMin: Int? = null) {
        val ctx = this
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }
        val etName = EditText(ctx).apply {
            hint = "档位名称，如 25分/休15分"
            setText(existing?.name.orEmpty())
        }
        val etSingle = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((initialSingleMin ?: (existing?.singleSessionLimitSec?.div(60) ?: 15)).toString())
        }
        val etCooldown = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((initialCooldownMin ?: (existing?.cooldownSec?.div(60) ?: 25)).toString())
        }
        root.addView(TextView(ctx).apply { text = "档位名称："; textSize = 13f })
        root.addView(etName)
        root.addView(TextView(ctx).apply { text = "单次最长可用时长（分钟，0 表示不限时）："; textSize = 13f; setPadding(0, 12, 0, 2) })
        root.addView(etSingle)
        root.addView(TextView(ctx).apply { text = "单次用完后强制休息时长（分钟）："; textSize = 13f; setPadding(0, 12, 0, 2) })
        root.addView(etCooldown)

        val builder = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新增常用时间档位" else "编辑时间档位")
            .setView(root)
            .setPositiveButton("保存") { _, _ ->
                val singleMin = (etSingle.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                val cdMin = (etCooldown.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                val rawName = etName.text?.toString()?.trim().orEmpty()
                val finalName = rawName.ifBlank {
                    if (singleMin == 0) "不限时" else "${singleMin}分 / 休${cdMin}分"
                }
                val preset = TimePreset(
                    id = existing?.id ?: "preset_${System.currentTimeMillis()}",
                    name = finalName,
                    singleSessionLimitSec = singleMin * 60,
                    cooldownSec = cdMin * 60,
                    mergeWindowSec = existing?.mergeWindowSec ?: 300
                )
                store.upsertTimePreset(preset)
                renderCurrentSection()
                Toast.makeText(ctx, "已保存档位「$finalName」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null && store.getTimePresets().size > 1) {
            builder.setNeutralButton("删除") { _, _ ->
                if (store.deleteTimePreset(existing.id)) {
                    renderCurrentSection()
                    Toast.makeText(ctx, "已删除档位「${existing.name}」", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    private fun showCategoryEditDialog(existing: CategoryConfig?) {
        val ctx = this
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }
        val etName = EditText(ctx).apply {
            hint = "输入分类名称，如 学习网课 / 限时娱乐 / 休闲游戏"
            setText(existing?.name.orEmpty())
        }
        root.addView(TextView(ctx).apply { text = "分类名称："; textSize = 13f })
        root.addView(etName)

        val cbShared = CheckBox(ctx).apply {
            text = "分类内应用共享计时与联动休息（防换软件继续刷）"
            isChecked = existing?.sharedTimingEnabled ?: true
            setPadding(0, 12, 0, 4)
        }
        root.addView(cbShared)

        val cbHiddenCategory = CheckBox(ctx).apply {
            text = "不在儿童桌面显示此分类（分类下应用仍允许后台/分享调用，如打印服务、工具）"
            isChecked = existing?.hiddenFromLauncher ?: false
            setPadding(0, 4, 0, 4)
        }
        root.addView(cbHiddenCategory)

        val wasAllUnlimited = existing?.let { store.isCategoryAllScenariosUnlimited(it) } ?: false
        val cbAllUnlimited = CheckBox(ctx).apply {
            text = "全情景不限时（像学习网课一样，零遮拦不限时长）"
            isChecked = wasAllUnlimited
            setPadding(0, 4, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    cbShared.isChecked = false
                }
            }
        }
        root.addView(cbAllUnlimited)

        if (existing != null) {
            root.addView(Button(ctx).apply {
                text = "按情景单独微调时长（工作日 / 周末 / 特殊）"
                setOnClickListener {
                    val latest = store.getCategoryMap()[existing.id] ?: existing
                    QuickPolicyDialogs.showCategoryScenarioRulesDialog(ctx, latest) {
                        renderCurrentSection()
                    }
                }
            })
        }

        root.addView(TextView(ctx).apply {
            text = "标签配色："
            textSize = 13f
            setPadding(0, 14, 0, 6)
        })
        val rgColor = RadioGroup(ctx).apply { orientation = RadioGroup.VERTICAL }
        val paletteRadioMap = linkedMapOf<Int, CategoryPalette>()
        val selectedKey = existing?.colorKey ?: CategoryPalette.BLUE.key
        CategoryPalette.entries.forEach { pal ->
            val rb = RadioButton(ctx).apply {
                id = View.generateViewId()
                text = pal.displayName
            }
            paletteRadioMap[rb.id] = pal
            rgColor.addView(rb)
            if (pal.key == selectedKey) rgColor.check(rb.id)
        }
        root.addView(rgColor)

        val builder = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新增分类" else "编辑分类「${existing.name}」")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(ctx, "分类名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val chosenPalette = paletteRadioMap[rgColor.checkedRadioButtonId] ?: CategoryPalette.BLUE
                val latest = existing?.let { store.getCategoryMap()[it.id] ?: it }
                val newId = latest?.id ?: "cat_${System.currentTimeMillis()}"
                val resolvedUnified = when {
                    cbAllUnlimited.isChecked -> true
                    latest != null -> latest.unifiedRuleEnabled
                    else -> true
                }
                val resolvedScenarioRules = when {
                    cbAllUnlimited.isChecked -> store.buildUnlimitedScenarioRules()
                    latest != null && wasAllUnlimited -> store.buildUnifiedScenarioRules(ScheduleRule(15 * 60, 25 * 60, 300, 30 * 60))
                    latest != null -> latest.scenarioRules
                    else -> store.buildUnifiedScenarioRules(ScheduleRule(15 * 60, 25 * 60, 300, 30 * 60))
                }
                val target = latest?.copy(
                    name = name,
                    colorKey = chosenPalette.key,
                    sharedTimingEnabled = cbShared.isChecked,
                    hiddenFromLauncher = cbHiddenCategory.isChecked,
                    unifiedRuleEnabled = resolvedUnified,
                    scenarioRules = resolvedScenarioRules
                ) ?: CategoryConfig(
                    id = newId,
                    name = name,
                    colorKey = chosenPalette.key,
                    sharedTimingEnabled = cbShared.isChecked,
                    hiddenFromLauncher = cbHiddenCategory.isChecked,
                    unifiedRuleEnabled = true,
                    scenarioRules = resolvedScenarioRules
                )
                store.upsertCategory(target)
                KioskController.syncEnforcementPolicies(ctx)
                renderCurrentSection()
                Toast.makeText(ctx, "已保存分类「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null && store.getCategories().size > 1) {
            builder.setNeutralButton("删除分类") { _, _ ->
                if (store.deleteCategory(existing.id)) {
                    KioskController.syncEnforcementPolicies(ctx)
                    renderCurrentSection()
                    Toast.makeText(ctx, "已删除「${existing.name}」", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    private fun showClockAppPickerDialog() {
        val pm = packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val allApps = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName && !OemCompatibility.isSystemHomePackage(this, it) }
            .mapNotNull { pkg ->
                val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                pkg to ai.loadLabel(pm).toString()
            }
            .sortedWith(
                compareByDescending<Pair<String, String>> { (pkg, name) ->
                    val l = (pkg + name).lowercase()
                    l.contains("clock") || l.contains("alarm") || l.contains("timer") || name.contains("时钟") || name.contains("闹钟")
                }.thenBy { it.second }
            )

        val autoPkg = OemCompatibility.resolveDefaultClockPackage(this)
        val autoLabel = autoPkg?.let { pkg ->
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        } ?: "未找到"

        val labels = mutableListOf(
            "自动识别系统时钟（当前：$autoLabel · 自动加入白名单）",
            "关闭点击时间联动"
        )
        allApps.forEach { (_, name) -> labels.add(name) }

        AlertDialog.Builder(this)
            .setTitle("选择点击首页时间打开的时钟 App")
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        store.clockAppEnabled = true
                        store.clockAppPackageName = ""
                        Toast.makeText(this, "已设为自动识别系统时钟并自动加入白名单", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        store.clockAppEnabled = false
                        Toast.makeText(this, "已关闭首页点击时间联动", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val (pkg, name) = allApps[which - 2]
                        store.clockAppEnabled = true
                        store.clockAppPackageName = pkg
                        Toast.makeText(this, "已绑定「$name」并自动加入白名单", Toast.LENGTH_SHORT).show()
                    }
                }
                KioskController.syncEnforcementPolicies(this)
                renderCurrentSection()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportBackupDialog() {
        val options = arrayOf(
            "保存为 .json 备份文件（推荐，可存到下载目录或网盘）",
            "复制配置文本到剪贴板（可粘贴到备忘录 / 微信保存）"
        )
        AlertDialog.Builder(this)
            .setTitle("导出全部设置")
            .setItems(options) { _, which ->
                if (which == 0) {
                    val filename = "padguard-backup-${LocalDate.now()}.json"
                    grantExternalMaintenanceWindow()
                    runCatching {
                        exportBackupDocLauncher.launch(filename)
                    }.onFailure {
                        copyBackupToClipboard()
                    }
                } else {
                    copyBackupToClipboard()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun copyBackupToClipboard() {
        val json = store.exportConfigBackupJson()
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("PadTimeGuardBackup", json))
        AuditLogStore.get(this).logEvent(
            AuditEventType.POLICY_CHANGE,
            "复制配置备份到剪贴板",
            "已复制 JSON 配置文本（${json.length} 字符）"
        )
        Toast.makeText(this, "全部设置已复制到剪贴板，请粘贴保存到备忘录或电脑", Toast.LENGTH_LONG).show()
    }

    private fun showImportBackupDialog() {
        val options = arrayOf(
            "从本地 .json 备份文件导入",
            "粘贴配置文本 / 从剪贴板导入"
        )
        AlertDialog.Builder(this)
            .setTitle("导入并恢复设置")
            .setItems(options) { _, which ->
                if (which == 0) {
                    grantExternalMaintenanceWindow()
                    runCatching {
                        importBackupDocLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }.onFailure {
                        showPasteBackupDialog()
                    }
                } else {
                    showPasteBackupDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPasteBackupDialog() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
        val prefill = if (clipText.startsWith("{") && clipText.contains("categories")) clipText else ""

        val etJson = EditText(this).apply {
            hint = "粘贴之前导出的 JSON 备份内容..."
            minLines = 6
            maxLines = 12
            gravity = Gravity.TOP or Gravity.START
            textSize = 12.5f
            setText(prefill)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
            addView(etJson)
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴配置文本导入")
            .setMessage(if (prefill.isNotEmpty()) "已自动识别剪贴板中的配置备份，点击下方校验并导入：" else "请粘贴之前导出的 JSON 配置文本：")
            .setView(box)
            .setPositiveButton("校验并导入") { _, _ ->
                confirmAndImportBackupJson(etJson.text?.toString().orEmpty())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmAndImportBackupJson(rawJson: String) {
        val previewRes = store.previewConfigBackup(rawJson)
        if (previewRes.isFailure) {
            Toast.makeText(
                this,
                "备份校验失败：${previewRes.exceptionOrNull()?.message}",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val summary = previewRes.getOrThrow()
        AlertDialog.Builder(this)
            .setTitle("确认恢复此份配置？")
            .setMessage(
                "备份日期：${summary.exportedAt}\n" +
                    "• 应用分类：${summary.categoryCount} 个\n" +
                    "• 应用策略：${summary.appRuleCount} 条（其中已开放 ${summary.allowedAppCount} 个）\n" +
                    "• 时间档位：${summary.presetCount} 个 · 特殊情景：${summary.scenarioCount} 个\n\n" +
                    "导入将覆盖当前分类与应用规则，但会保留本机的家长密码、人脸数据与 Device Owner 授权。"
            )
            .setPositiveButton("确认导入") { _, _ ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.IMPORT_CONFIG_BACKUP)) {
                    return@setPositiveButton
                }
                val importRes = store.importConfigBackupJson(rawJson)
                if (importRes.isSuccess) {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "导入恢复全部配置",
                        "已恢复 ${summary.categoryCount} 个分类、${summary.appRuleCount} 条应用规则（备份日期 ${summary.exportedAt}）"
                    )
                    KioskController.syncEnforcementPolicies(this)
                    renderCurrentSection()
                    Toast.makeText(
                        this,
                        "配置已恢复（${summary.categoryCount} 个分类，${summary.allowedAppCount} 个已开放应用）",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "导入失败：${importRes.exceptionOrNull()?.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAutoUpdateDialog() {
        val ctx = this
        val updater = SilentApkUpdater(ctx)
        val (verCode, verName) = updater.localVersionInfo()
        val isDo = KioskController.isDeviceOwner(ctx)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
        }

        root.addView(TextView(ctx).apply {
            text = "当前版本：v$verName ($verCode)\n" + if (isDo) {
                "已具备 Device Owner 权限，升级将全程静默覆盖并自动回到受控桌面。"
            } else {
                "未激活 Device Owner，升级时将弹出系统安装确认页。"
            }
            textSize = 13f
        })

        root.addView(TextView(ctx).apply {
            text = "局域网镜像源（可选，逗号或换行分隔，优先内网高速更新，连不上自动回退公网）："
            textSize = 13f
            setPadding(0, 16, 0, 4)
        })
        val etLanMirror = EditText(ctx).apply {
            hint = "留空仅用公网；可填如 http://192.168.x.x"
            setText(store.lanUpdateMirrorBases)
            textSize = 13f
        }
        root.addView(etLanMirror)

        root.addView(TextView(ctx).apply {
            text = "公网兜底清单地址（version.json HTTPS URL）："
            textSize = 13f
            setPadding(0, 12, 0, 4)
        })
        val etUrl = EditText(ctx).apply {
            hint = PolicyStore.DEFAULT_UPDATE_MANIFEST_URL
            setText(store.updateManifestUrl)
            textSize = 13f
        }
        root.addView(etUrl)

        val cbAuto = CheckBox(ctx).apply {
            text = "每 12 小时在主桌面后台静默检测并自动升级"
            isChecked = store.autoSilentUpdateEnabled
            setPadding(0, 12, 0, 4)
        }
        root.addView(cbAuto)

        fun validateLanInput(raw: String): Boolean {
            val tokens = raw.split(',', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }
            return tokens.all { SilentApkUpdater.isValidUpdateUrl(it) }
        }

        AlertDialog.Builder(ctx)
            .setTitle("应用内静默自动升级")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存并立即检查") { _, _ ->
                val url = etUrl.text?.toString()?.trim().orEmpty()
                val lanRaw = etLanMirror.text?.toString()?.trim().orEmpty()
                if (url.isNotEmpty() && !SilentApkUpdater.isValidUpdateUrl(url)) {
                    Toast.makeText(ctx, "公网清单地址必须以 https:// 开头（或私网 IP http://）", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (lanRaw.isNotEmpty() && !validateLanInput(lanRaw)) {
                    Toast.makeText(ctx, "局域网镜像仅支持私网 IP http:// 或 https:// 地址", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                store.lanUpdateMirrorBases = lanRaw
                store.updateManifestUrl = url
                store.autoSilentUpdateEnabled = cbAuto.isChecked
                runManualUpdateCheck(store.updateManifestUrl)
            }
            .setNeutralButton("仅保存") { _, _ ->
                val url = etUrl.text?.toString()?.trim().orEmpty()
                val lanRaw = etLanMirror.text?.toString()?.trim().orEmpty()
                if (url.isNotEmpty() && !SilentApkUpdater.isValidUpdateUrl(url)) {
                    Toast.makeText(ctx, "公网清单地址必须以 https:// 开头（或私网 IP http://）", Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                if (lanRaw.isNotEmpty() && !validateLanInput(lanRaw)) {
                    Toast.makeText(ctx, "局域网镜像仅支持私网 IP http:// 或 https:// 地址", Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                store.lanUpdateMirrorBases = lanRaw
                store.updateManifestUrl = url
                store.autoSilentUpdateEnabled = cbAuto.isChecked
                Toast.makeText(ctx, "自动更新配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showUpgradeToFaceEditionDialog(featureName: String) {
        val isDo = KioskController.isDeviceOwner(this)
        val installHint = if (isDo) {
            "• 已具备 Device Owner 权限，下载校验后将静默覆盖重装并自动重启"
        } else {
            "• 下载校验完成后将弹出系统安装确认页，点安装即可无损覆盖"
        }
        AlertDialog.Builder(this)
            .setTitle("需要升级至「人脸版」")
            .setMessage(
                "「$featureName」需要内置离线人脸识别与相机组件，当前安装的「轻量版」不包含该模块。\n\n" +
                    "点击下方按钮可在应用内直接下载并升级为「人脸版」（约 17 MB）：\n" +
                    "• 同包名同签名，100% 保留现有白名单、策略与深度守护权限\n" +
                    "$installHint\n" +
                    "• 升级后后续 OTA 更新将自动跟随人脸版通道"
            )
            .setPositiveButton("下载并升级人脸版") { _, _ ->
                if (store.updateManifestUrl == SilentApkUpdater.LITE_EDITION_MANIFEST_URL) {
                    store.updateManifestUrl = ""
                }
                runManualUpdateCheck(
                    manifestUrl = SilentApkUpdater.FACE_EDITION_MANIFEST_URL,
                    allowSameVersion = true,
                    titleOverride = "正在升级至人脸版"
                )
            }
            .setNegativeButton("暂不升级", null)
            .show()
    }

    private fun runManualUpdateCheck(
        manifestUrl: String,
        allowSameVersion: Boolean = false,
        titleOverride: String? = null
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(18))
        }
        val tvTitle = TextView(this).apply {
            text = titleOverride ?: "正在检查更新..."
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
        }
        val tvDetail = TextView(this).apply {
            text = if (allowSameVersion) "正在获取人脸版安装包信息..." else "正在连接更新清单服务器"
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_secondary))
            setPadding(0, dp(6), 0, dp(14))
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this@ParentDashboardActivity, R.color.brand_primary)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            )
        }
        val tvPercent = TextView(this).apply {
            text = ""
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_muted))
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        box.addView(tvTitle)
        box.addView(tvDetail)
        box.addView(progressBar)
        box.addView(tvPercent)

        val progressDialog = AlertDialog.Builder(this)
            .setView(box)
            .setCancelable(false)
            .create()
        progressDialog.show()

        fun formatMb(bytes: Long): String = String.format("%.1f MB", bytes / (1024.0 * 1024.0))

        Thread {
            val updater = SilentApkUpdater(applicationContext)
            val editionFile = if (manifestUrl.endsWith("version-face.json", ignoreCase = true) ||
                com.tjz.padguard.BuildConfig.FACE_EDITION_ENABLED
            ) {
                "version-face.json"
            } else {
                "version.json"
            }
            val candidates = store.resolveUpdateManifestCandidates(
                primaryUrl = manifestUrl,
                editionManifestFile = editionFile
            )
            when (val res = updater.checkUpdateWithFallbacks(candidates, allowSameVersion = allowSameVersion)) {
                is SilentApkUpdater.CheckResult.UpToDate -> runOnUiThread {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    Toast.makeText(this, "当前已是最新版本 v${res.currentVersion} (${res.currentCode})", Toast.LENGTH_LONG).show()
                }
                is SilentApkUpdater.CheckResult.Error -> runOnUiThread {
                    if (progressDialog.isShowing) progressDialog.dismiss()
                    Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
                is SilentApkUpdater.CheckResult.HasUpdate -> {
                    runOnUiThread {
                        tvTitle.text = if (titleOverride != null) {
                            "$titleOverride v${res.info.versionName}"
                        } else {
                            "正在升级至 v${res.info.versionName}"
                        }
                        tvDetail.text = "准备下载安装包..."
                    }
                    val dlRes = updater.downloadAndCommitInstall(
                        info = res.info,
                        allowSameVersion = allowSameVersion,
                        onStatus = { statusMsg ->
                            runOnUiThread {
                                tvDetail.text = statusMsg
                                if (statusMsg.contains("校验") || statusMsg.contains("安装")) {
                                    progressBar.isIndeterminate = true
                                    tvPercent.text = ""
                                }
                            }
                        },
                        onProgress = { downloaded, total, pct ->
                            runOnUiThread {
                                if (pct >= 0 && total > 0L) {
                                    progressBar.isIndeterminate = false
                                    progressBar.progress = pct
                                    tvDetail.text = "正在下载安装包（${formatMb(downloaded)} / ${formatMb(total)}）"
                                    tvPercent.text = "$pct%"
                                } else {
                                    progressBar.isIndeterminate = true
                                    tvDetail.text = "已下载 ${formatMb(downloaded)}"
                                }
                            }
                        }
                    )
                    runOnUiThread {
                        if (dlRes.isFailure) {
                            if (progressDialog.isShowing) progressDialog.dismiss()
                            Toast.makeText(this, "更新失败：${dlRes.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                        } else {
                            tvTitle.text = "正在静默安装"
                            tvDetail.text = "安装已提交，完成后将自动重启回到桌面"
                            progressBar.isIndeterminate = true
                            tvPercent.text = "100%"
                        }
                    }
                }
            }
        }.start()
    }

    private fun showRuleEditorDialog(item: InstalledAppItem) {
        var workingRule = item.rule.copy(appLabel = item.label)
        val ctx = this
        val categories = store.getCategories()
        val presets = store.getTimePresets()

        val rootLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 24, 52, 16)
        }

        val cbAllow = CheckBox(ctx).apply {
            text = "允许运行此应用（加入白名单）"
            isChecked = workingRule.allowedInLauncher
            textSize = 15f
        }
        rootLayout.addView(cbAllow)

        val cbHiddenFromLauncher = CheckBox(ctx).apply {
            text = "不在儿童桌面显示图标（仅允许后台/分享调用，如佳能打印）"
            isChecked = workingRule.allowedInLauncher && workingRule.hiddenFromLauncher
            textSize = 13.5f
            setPadding(0, 4, 0, 4)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !cbAllow.isChecked) {
                    cbAllow.isChecked = true
                }
            }
        }
        val cbAllowBgAudio = CheckBox(ctx).apply {
            text = "允许后台播放（超时仅拦前台不冻结，适合 QQ 音乐/听书）"
            isChecked = workingRule.allowedInLauncher && workingRule.allowBackgroundAudio
            textSize = 13.5f
            setPadding(0, 2, 0, 4)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !cbAllow.isChecked) {
                    cbAllow.isChecked = true
                }
            }
        }
        val cbRequireApproval = CheckBox(ctx).apply {
            text = "默认锁定（需家长审批后使用，适合豆包/浏览器）"
            isChecked = workingRule.allowedInLauncher && workingRule.requireParentApproval
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 2, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !cbAllow.isChecked) {
                    cbAllow.isChecked = true
                }
            }
        }
        cbAllow.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked) {
                cbHiddenFromLauncher.isChecked = false
                cbAllowBgAudio.isChecked = false
                cbRequireApproval.isChecked = false
            }
        }
        rootLayout.addView(cbHiddenFromLauncher)
        rootLayout.addView(cbAllowBgAudio)
        rootLayout.addView(cbRequireApproval)

        rootLayout.addView(Button(ctx).apply {
            text = "仅锁定在这 1 个应用（单应用专注）"
            textSize = 13f
            setOnClickListener { confirmEnableSingleAppFocus(item.packageName, item.label) }
        })

        rootLayout.addView(TextView(ctx).apply {
            text = "所属分类："
            textSize = 13f
            setPadding(0, 12, 0, 4)
        })
        val rgCategory = RadioGroup(ctx).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, 0, 0, 8)
        }
        val radioIdToCategoryId = linkedMapOf<Int, String>()
        var matchedRadioId = -1
        categories.forEach { cat ->
            val rb = RadioButton(ctx).apply {
                id = View.generateViewId()
                text = "${cat.name}（${if (cat.sharedTimingEnabled) "共享计时" else "独立计时"}）"
            }
            radioIdToCategoryId[rb.id] = cat.id
            rgCategory.addView(rb)
            if (cat.id == workingRule.categoryId) matchedRadioId = rb.id
        }
        if (matchedRadioId != -1) {
            rgCategory.check(matchedRadioId)
        } else if (radioIdToCategoryId.isNotEmpty()) {
            rgCategory.check(radioIdToCategoryId.keys.first())
        }
        rootLayout.addView(rgCategory)

        // 极简单应用覆盖开关：默认跟随所属分类（零输入框），打开后才展开此应用的单独时长规则
        val cbCustomOverride = CheckBox(ctx).apply {
            text = "单独设定此应用时长（覆盖所属分类规则）"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = workingRule.policyMode != AppPolicyInheritance.FOLLOW_CATEGORY
            setPadding(0, dp(12), 0, dp(4))
        }
        rootLayout.addView(cbCustomOverride)

        val customOverrideBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val cbWeekdayBlocked = CheckBox(ctx).apply {
            text = "工作日（周一至周五）禁止使用此应用"
            textSize = 13f
            isChecked = workingRule.weekdayBlocked
            setPadding(0, dp(4), 0, dp(6))
        }
        customOverrideBox.addView(cbWeekdayBlocked)

        customOverrideBox.addView(TextView(ctx).apply { text = "快捷套用预设档位："; textSize = 12.5f; setPadding(0, dp(4), 0, dp(4)) })
        val presetStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        customOverrideBox.addView(HorizontalScrollView(ctx).apply { addView(presetStrip) })

        fun buildNumberField(parent: LinearLayout, label: String, initialMinutes: Int): EditText {
            parent.addView(TextView(ctx).apply { text = label; textSize = 12.5f; setPadding(0, dp(8), 0, dp(2)) })
            return EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMinutes.toString())
            }.also { parent.addView(it) }
        }

        val etSingleMin = buildNumberField(customOverrideBox, "单次最长可用（分钟，0 表示不限）：", workingRule.singleSessionLimitSec / 60)
        val etCooldownMin = buildNumberField(customOverrideBox, "单次用完强制休息（分钟）：", workingRule.cooldownSec / 60)
        val etWeekdayMin = buildNumberField(customOverrideBox, "工作日每日上限（分钟，0 表示不限）：", workingRule.weekdayDailyQuotaSec / 60)
        val etWeekendMin = buildNumberField(customOverrideBox, "周末每日上限（分钟，0 表示不限）：", workingRule.weekendDailyQuotaSec / 60)

        var appAdvExpanded = false
        val tvAppAdv = TextView(ctx).apply {
            text = "高级选项（开放时段 / 合并窗口） · 展开 ▾"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#EAF3FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        customOverrideBox.addView(tvAppAdv)
        val appAdvBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#F4F8FD"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val etMergeMin = buildNumberField(appAdvBox, "防切桌面刷零合并窗口（分钟）：", workingRule.mergeWindowSec / 60)
        appAdvBox.addView(TextView(ctx).apply { text = "独立开放时段（如 18:30-20:30，留空全天）："; textSize = 12.5f; setPadding(0, dp(8), 0, dp(2)) })
        val etWindows = EditText(ctx).apply { hint = "留空全天开放"; setText(workingRule.formatWindowsInput()) }
        appAdvBox.addView(etWindows)
        customOverrideBox.addView(appAdvBox)
        tvAppAdv.setOnClickListener {
            appAdvExpanded = !appAdvExpanded
            appAdvBox.visibility = if (appAdvExpanded) View.VISIBLE else View.GONE
            tvAppAdv.text = if (appAdvExpanded) "高级选项（开放时段 / 合并窗口） · 收起 ▴" else "高级选项（开放时段 / 合并窗口） · 展开 ▾"
        }
        rootLayout.addView(customOverrideBox)

        presets.forEach { p ->
            presetStrip.addView(Button(ctx).apply {
                text = p.name
                textSize = 12f
                setOnClickListener {
                    cbAllow.isChecked = true
                    etSingleMin.setText((p.singleSessionLimitSec / 60).toString())
                    etCooldownMin.setText((p.cooldownSec / 60).toString())
                    etMergeMin.setText((p.mergeWindowSec / 60).toString())
                    if (p.isUnlimited) {
                        cbWeekdayBlocked.isChecked = false
                        etWeekdayMin.setText("0")
                        etWeekendMin.setText("0")
                        etWindows.setText("")
                    }
                }
            })
        }

        fun updateOverrideVisibility() {
            customOverrideBox.visibility = if (cbCustomOverride.isChecked) View.VISIBLE else View.GONE
        }
        updateOverrideVisibility()
        cbCustomOverride.setOnCheckedChangeListener { _, _ -> updateOverrideVisibility() }

        AlertDialog.Builder(ctx)
            .setTitle("配置「${item.label}」")
            .setView(ScrollView(ctx).apply { addView(rootLayout) })
            .setPositiveButton("保存") { _, _ ->
                val chosenCatId = radioIdToCategoryId[rgCategory.checkedRadioButtonId] ?: categories.first().id
                val chosenMode = if (cbCustomOverride.isChecked) {
                    AppPolicyInheritance.CUSTOM_STANDALONE
                } else {
                    AppPolicyInheritance.FOLLOW_CATEGORY
                }
                workingRule = AppRule(
                    packageName = item.packageName,
                    appLabel = item.label,
                    allowedInLauncher = cbAllow.isChecked,
                    hiddenFromLauncher = cbAllow.isChecked && cbHiddenFromLauncher.isChecked,
                    allowBackgroundAudio = cbAllow.isChecked && cbAllowBgAudio.isChecked,
                    categoryId = chosenCatId,
                    sortOrder = item.rule.sortOrder,
                    policyMode = chosenMode,
                    singleSessionLimitSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    cooldownSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    mergeWindowSec = ((etMergeMin.text.toString().toIntOrNull() ?: 5).coerceAtLeast(1)) * 60,
                    weekdayDailyQuotaSec = (etWeekdayMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    weekendDailyQuotaSec = (etWeekendMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    allowedWindows = TimeWindow.parseList(etWindows.text.toString()),
                    weekdayBlocked = cbWeekdayBlocked.isChecked,
                    weekendBlocked = workingRule.weekendBlocked,
                    requireParentApproval = cbAllow.isChecked && cbRequireApproval.isChecked
                )
                store.saveRule(workingRule)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "修改应用策略「${item.label}」",
                    "开放=${workingRule.allowedInLauncher}，模式=${workingRule.policyMode.name}",
                    item.packageName
                )
                KioskController.syncEnforcementPolicies(ctx)
                rebuildAppFilterChips()
                renderSelectedCategoryBanner()
                loadInstalledApps()
                Toast.makeText(ctx, "已保存「${item.label}」策略", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("清零今日已用") { _, _ ->
                store.resetAppTodayState(item.packageName, LocalDate.now())
                KioskController.syncEnforcementPolicies(ctx)
                loadInstalledApps()
                Toast.makeText(ctx, "已清零今日计时并解除冷却", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTotpSecretDialog() {
        val secret = store.getTotpSecret()
        val now = System.currentTimeMillis() / 1000L
        fun code(action: TotpAction) = TotpExtensionVerifier.generateCodeForAction(secret, action, now)

        val msg = buildString {
            append("离线共享密钥（填入手机上的 parent_totp_keygen.html）：\n\n")
            append(secret).append("\n\n")
            append("当前 5 分钟窗口实时有效口令：\n")
            append("• 单次放行 +10 分钟：").append(code(TotpAction.AppBonus(10))).append("\n")
            append("• 单次放行 +15 分钟：").append(code(TotpAction.AppBonus(15))).append("\n")
            append("• 单次放行 +20 分钟：").append(code(TotpAction.AppBonus(20))).append("\n")
            append("• 单次放行 +30 分钟：").append(code(TotpAction.AppBonus(30))).append("\n")
            append("• 临时跳过本次睡眠：").append(code(TotpAction.BypassSleepOnce)).append("\n")
            append("• 结束单应用专注：").append(code(TotpAction.ExitSingleAppFocus)).append("\n")
            append("• 今日切「节假日居家」：").append(code(TotpAction.ScenarioHoliday)).append("\n")
            append("• 今日切「出行旅游」：").append(code(TotpAction.ScenarioTravel)).append("\n")
            append("• 今日娱乐总限 2 小时：").append(code(TotpAction.RewardDailyQuota(120)))
        }

        AlertDialog.Builder(this)
            .setTitle("离线远程 6 位口令密钥")
            .setMessage(msg)
            .setPositiveButton("导出离线口令网页") { _, _ ->
                startExportTotpWebPageFlow()
            }
            .setNeutralButton("复制密钥 / 重置") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("密钥操作")
                    .setItems(arrayOf("复制 16 位共享密钥", "重置为全新密钥（旧网页将失效）")) { _, which ->
                        if (which == 0) {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("PadGuardSecret", secret))
                            Toast.makeText(this, "密钥已复制到剪贴板", Toast.LENGTH_SHORT).show()
                        } else {
                            if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_TOTP_SECRET)) {
                                return@setItems
                            }
                            store.regenerateTotpSecret()
                            regrantForegroundParentSessionAfterCredentialUpdate()
                            AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "重置离线口令密钥", "旧 16 位共享密钥已作废")
                            Toast.makeText(this, "已生成全新密钥，请重新导出离线口令网页", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun startExportTotpWebPageFlow() {
        requireHighRiskStepUp(
            ParentAuthSessionManager.HighRiskAction.MANAGE_TOTP_SECRET,
            "导出离线口令生成器网页"
        ) {
            val ctx = this
            val (_, verName) = SilentApkUpdater(ctx).localVersionInfo()
            val generated = TotpWebExporter.generateExportPassphrase(12)

            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(8))
            }
            root.addView(TextView(ctx).apply {
                text = "安全要求：离线口令网页不再复用平板 6 位短密码，改为使用独立高熵导出保护口令（PBKDF2 15 万轮加密）。\n\n⚠️ 导出后请立即通过微信或隔空投送传到家长手机浏览器使用，切勿将此 .html 文件留在孩子平板本地！"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(ctx, R.color.ink_secondary))
                setPadding(0, 0, 0, dp(10))
            })
            val etPass = EditText(ctx).apply {
                hint = "10-32 位字母+数字独立导出保护口令"
                setText(generated)
                setSelection(generated.length)
                textSize = 15f
            }
            root.addView(etPass)

            val btnRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6); bottomMargin = dp(6) }
            }
            btnRow.addView(Button(ctx).apply {
                text = "重新随机生成"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                setOnClickListener {
                    val fresh = TotpWebExporter.generateExportPassphrase(12)
                    etPass.setText(fresh)
                    etPass.setSelection(fresh.length)
                }
            })
            btnRow.addView(Button(ctx).apply {
                text = "复制保护口令"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    val cur = etPass.text?.toString()?.trim().orEmpty()
                    if (cur.isNotEmpty()) {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("SproutTotpExportPass", cur))
                        Toast.makeText(ctx, "已复制独立导出保护口令，请存入手机密码管理器", Toast.LENGTH_LONG).show()
                    }
                }
            })
            root.addView(btnRow)

            val tvErr = TextView(ctx).apply {
                text = ""
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(ctx, R.color.apple_red))
            }
            root.addView(tvErr)

            val dialog = AlertDialog.Builder(ctx)
                .setTitle("加密导出离线口令网页（v$verName）")
                .setView(ScrollView(ctx).apply { addView(root) })
                .setPositiveButton("选择位置导出 (.html)", null)
                .setNegativeButton("取消", null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val pass = etPass.text?.toString()?.trim().orEmpty()
                    val err = TotpWebExporter.validateExportPassphrase(pass)
                    if (err != null) {
                        tvErr.text = err
                        return@setOnClickListener
                    }
                    val html = TotpWebExporter.buildStandaloneHtml(
                        secret = store.getTotpSecret(),
                        exportPassphrase = pass,
                        appVersionName = verName
                    )
                    dialog.dismiss()
                    pendingTotpWebHtml = html
                    grantExternalMaintenanceWindow()
                    runCatching {
                        exportTotpHtmlLauncher.launch("padguard-keygen-v$verName.html")
                    }.onFailure { e ->
                        pendingTotpWebHtml = null
                        Toast.makeText(ctx, "无法调起系统文件保存器：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            dialog.show()
        }
    }

    private fun showSimulateNearTimeoutDialog() {
        val today = LocalDate.now()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)
        val catMap = store.getCategoryMap()

        val timedRules = store.getAllRules().values
            .filter { it.allowedInLauncher && it.packageName != packageName }
            .filter { rule ->
                val eff = rule.resolveEffectiveRule(catMap[rule.categoryId], activeScenario, today, rewardOv)
                eff.singleSessionLimitSec > 0 || eff.dailyQuotaSec > 0
            }
            .sortedBy { it.appLabel }

        if (timedRules.isEmpty()) {
            Toast.makeText(this, "当前没有已开放的限时应用可供模拟", Toast.LENGTH_LONG).show()
            return
        }

        val labels = timedRules.map { rule ->
            val eff = rule.resolveEffectiveRule(catMap[rule.categoryId], activeScenario, today, rewardOv)
            val capDesc = if (eff.singleSessionLimitSec > 0) {
                "单次 ${eff.singleSessionLimitSec / 60} 分"
            } else {
                "日限 ${eff.dailyQuotaSec / 60} 分"
            }
            "${rule.appLabel}（$capDesc）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择要模拟临近超时的应用")
            .setItems(labels) { _, which ->
                val target = timedRules[which]
                val presets = arrayOf(
                    "预留 30 秒（如 15 分 → 已用 14分30秒）",
                    "预留 1 分钟（如 15 分 → 已用 14分00秒）"
                )
                AlertDialog.Builder(this)
                    .setTitle("模拟「${target.appLabel}」剩余时间")
                    .setItems(presets) { _, idx ->
                        val reserve = if (idx == 0) 30 else 60
                        val msg = store.simulateNearTimeout(
                            packageName = target.packageName,
                            reserveSec = reserve,
                            nowEpochSec = System.currentTimeMillis() / 1000L,
                            today = LocalDate.now()
                        )
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "调试模拟临近超时「${target.appLabel}」",
                            msg,
                            target.packageName
                        )
                        KioskController.syncEnforcementPolicies(this)
                        renderCurrentSection()
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCleanupSimulationDialog() {
        val today = LocalDate.now()
        val hasBackup = store.hasSimulationBackup(today)
        val options = if (hasBackup) {
            arrayOf(
                "还原到模拟前的真实计时与冷却状态（推荐）",
                "清空今日全部应用的计时与冷却（全部归零）"
            )
        } else {
            arrayOf(
                "清空今日全部应用的计时与冷却（全部归零）"
            )
        }

        AlertDialog.Builder(this)
            .setTitle("清理 / 还原模拟测试数据")
            .setItems(options) { _, which ->
                if (hasBackup && which == 0) {
                    val ok = store.restoreSimulationBackup(today)
                    if (ok) {
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "还原模拟前真实计时",
                            "已从模拟快照恢复今日真实计时与冷却状态"
                        )
                        KioskController.syncEnforcementPolicies(this)
                        renderCurrentSection()
                        Toast.makeText(this, "已还原到模拟前的真实计时状态", Toast.LENGTH_LONG).show()
                    }
                } else {
                    store.clearAllTodayStates()
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "清空今日全部测试计时与冷却",
                        "家长在调试菜单清空了今日所有应用的运行时长与冷却状态"
                    )
                    KioskController.syncEnforcementPolicies(this)
                    renderCurrentSection()
                    Toast.makeText(this, "已清空今日全部计时与冷却状态", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAddChildFaceDialog() {
        val childStore = com.tjz.padguard.security.ChildFaceStore.get(this)
        val defaultName = when (childStore.enrolledProfileCount()) {
            0 -> "大宝"
            1 -> "二宝"
            else -> "孩子 ${childStore.enrolledProfileCount() + 1}"
        }
        val input = EditText(this).apply {
            hint = "输入孩子昵称，如 哥哥 / 妹妹 / 大宝"
            setText(defaultName)
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 12)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("添加孩子人脸档案")
            .setMessage("输入孩子昵称后将采集 4 帧离线特征向量（不保存原图，且与家长权限库彻底隔离，孩子刷脸绝不会获得家长管理权限）。")
            .setView(box)
            .setPositiveButton("开始录入") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty().ifBlank { defaultName }
                val intent = Intent(this, FaceAuthActivity::class.java).apply {
                    putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_CHILD_ENROLL)
                    putExtra(FaceAuthActivity.EXTRA_PROFILE_NAME, name)
                }
                startInternalParentActivity(intent)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMultiChildRenewalPickerDialog() {
        val options = arrayOf(
            "每 15 分钟眨眼复核一次",
            "每 20 分钟眨眼复核一次（推荐 · 防中途递平板代玩）",
            "每 30 分钟眨眼复核一次",
            "关闭连续复核（仅息屏满 15 秒重刷）"
        )
        val values = intArrayOf(15, 20, 30, 0)
        val cur = store.multiChildRenewalMinutes
        val checkedIdx = values.indexOf(cur).takeIf { it >= 0 } ?: 1
        AlertDialog.Builder(this)
            .setTitle("连续使用自动人脸复核")
            .setSingleChoiceItems(options, checkedIdx) { dialog, which ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                    dialog.dismiss()
                    return@setSingleChoiceItems
                }
                val chosenMin = values[which]
                store.multiChildRenewalMinutes = chosenMin
                KioskController.syncEnforcementPolicies(this)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "调整多孩子连续使用复核周期",
                    if (chosenMin <= 0) "已关闭连续复核（仅息屏满 15 秒重刷）" else "每连续使用 $chosenMin 分钟眨眼复核"
                )
                dialog.dismiss()
                renderCurrentSection()
                Toast.makeText(
                    this,
                    if (chosenMin <= 0) "已设为仅息屏满 15 秒重刷" else "已设为每连续使用 $chosenMin 分钟复核",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditChildPolicyOverrideDialog(profile: com.tjz.padguard.security.ChildFaceProfile) {
        val ctx = this
        val existing = store.getChildPolicyOverride(profile.id)
        val categories = store.getCategories()
        val openApps = store.getAllRules().values
            .filter { it.allowedInLauncher && it.packageName != packageName }
            .sortedBy { it.appLabel }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(8))
        }
        root.addView(TextView(ctx).apply {
            text = "未勾选的项目默认 100% 跟随全局策略，仅需开启「${profile.name}」与全局不同的项目："
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(ctx, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(10))
        })

        // 1. 专属每日娱乐合计上限
        val cbEntCap = CheckBox(ctx).apply {
            text = "单独限制每日娱乐合计总上限（视频/游戏/工具合计）"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = (existing?.dailyEntertainmentQuotaMin ?: 0) > 0
        }
        root.addView(cbEntCap)
        val entBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), 0, dp(8))
        }
        val etEntMin = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "输入每日娱乐总分钟（如 30）"
            setText((existing?.dailyEntertainmentQuotaMin ?: 30).toString())
        }
        val entQuickRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(20, 30, 45, 60).forEach { m ->
            entQuickRow.addView(Button(ctx).apply {
                text = "${m}分"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
                setOnClickListener { etEntMin.setText(m.toString()) }
            })
        }
        entBox.addView(entQuickRow)
        entBox.addView(etEntMin)
        entBox.visibility = if (cbEntCap.isChecked) View.VISIBLE else View.GONE
        cbEntCap.setOnCheckedChangeListener { _, checked ->
            entBox.visibility = if (checked) View.VISIBLE else View.GONE
        }
        root.addView(entBox)

        // 2. 专属睡眠休息时段
        val cbSleep = CheckBox(ctx).apply {
            text = "单独设置「${profile.name}」睡眠休息时段"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            isChecked = existing?.sleepOverride != null
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(cbSleep)
        val sleepBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), 0, dp(8))
        }
        val etSleepWindow = EditText(ctx).apply {
            hint = "如 20:30-07:00"
            setText(existing?.sleepOverride?.formatDisplay() ?: "21:00-07:00")
        }
        sleepBox.addView(TextView(ctx).apply {
            text = "睡眠起止时间（格式 20:30-07:00）："
            textSize = 12.5f
        })
        sleepBox.addView(etSleepWindow)
        sleepBox.visibility = if (cbSleep.isChecked) View.VISIBLE else View.GONE
        cbSleep.setOnCheckedChangeListener { _, checked ->
            sleepBox.visibility = if (checked) View.VISIBLE else View.GONE
        }
        root.addView(sleepBox)

        // 3. 折叠区：按分类单独限额或禁玩
        val workingCatOverrides = LinkedHashMap<String, Int>().apply {
            existing?.categoryDailyQuotaMinOverrides?.let { putAll(it) }
        }
        fun formatCatOvLabel(v: Int?): String = when {
            v == null -> "跟随全局"
            v == com.tjz.padguard.engine.MultiChildSessionPolicy.CHILD_CATEGORY_BLOCKED -> "全天禁玩"
            v == 0 -> "不限日总长"
            else -> "日限 ${v} 分钟"
        }

        var catExpanded = workingCatOverrides.isNotEmpty()
        val tvCatToggle = TextView(ctx).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
            setPadding(0, dp(12), 0, dp(6))
        }
        val catBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (catExpanded) View.VISIBLE else View.GONE
        }
        fun refreshCatToggleText() {
            val prefix = if (catExpanded) "▾" else "▸"
            val suffix = if (workingCatOverrides.isEmpty()) "（跟随全局）" else "（已设 ${workingCatOverrides.size} 项）"
            tvCatToggle.text = "$prefix 按分类单独限额或禁玩$suffix"
        }
        refreshCatToggleText()
        tvCatToggle.setOnClickListener {
            catExpanded = !catExpanded
            catBox.visibility = if (catExpanded) View.VISIBLE else View.GONE
            refreshCatToggleText()
        }
        categories.forEach { cat ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(4), dp(8))
            }
            row.addView(TextView(ctx).apply {
                text = cat.name
                textSize = 14f
                setTextColor(ContextCompat.getColor(ctx, R.color.ink_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val tvVal = TextView(ctx).apply {
                text = formatCatOvLabel(workingCatOverrides[cat.id])
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(ContextCompat.getColor(ctx, R.color.brand_primary_soft))
                }
            }
            row.setOnClickListener {
                val labels = arrayOf(
                    "跟随全局设置（默认）",
                    "对此孩子全天禁止使用",
                    "每日上限 15 分钟",
                    "每日上限 30 分钟",
                    "每日上限 45 分钟",
                    "每日上限 60 分钟",
                    "每日上限 90 分钟",
                    "不限每日总时长（仅保留单次休息）"
                )
                val mappedValues: Array<Int?> = arrayOf(
                    null,
                    com.tjz.padguard.engine.MultiChildSessionPolicy.CHILD_CATEGORY_BLOCKED,
                    15,
                    30,
                    45,
                    60,
                    90,
                    0
                )
                AlertDialog.Builder(ctx)
                    .setTitle("「${profile.name}」· ${cat.name}分类配额")
                    .setItems(labels) { _, idx ->
                        val v = mappedValues[idx]
                        if (v == null) workingCatOverrides.remove(cat.id) else workingCatOverrides[cat.id] = v
                        tvVal.text = formatCatOvLabel(v)
                        refreshCatToggleText()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            row.addView(tvVal)
            catBox.addView(row)
        }
        root.addView(tvCatToggle)
        root.addView(catBox)

        // 4. 折叠区：对该孩子单独隐藏并禁用的应用
        val blockedCheckMap = LinkedHashMap<String, CheckBox>()
        val initialBlocked = existing?.blockedPackages ?: emptySet()
        var appExpanded = initialBlocked.isNotEmpty()
        val tvAppToggle = TextView(ctx).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(ctx, R.color.brand_primary))
            setPadding(0, dp(12), 0, dp(6))
        }
        val appBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (appExpanded) View.VISIBLE else View.GONE
        }
        fun refreshAppToggleText() {
            val count = blockedCheckMap.values.count { it.isChecked }
            val prefix = if (appExpanded) "▾" else "▸"
            val suffix = if (count == 0) "（未隐藏）" else "（已隐藏 $count 款）"
            tvAppToggle.text = "$prefix 对「${profile.name}」单独隐藏禁用的应用$suffix"
        }
        if (openApps.isEmpty()) {
            appBox.addView(TextView(ctx).apply {
                text = "当前桌面暂无已开放应用"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(ctx, R.color.ink_muted))
                setPadding(dp(6), dp(4), 0, dp(4))
            })
        } else {
            openApps.forEach { appRule ->
                val cb = CheckBox(ctx).apply {
                    text = "${appRule.appLabel}（勾选后对${profile.name}隐藏并禁用）"
                    textSize = 13.5f
                    isChecked = appRule.packageName in initialBlocked
                    setOnCheckedChangeListener { _, _ -> refreshAppToggleText() }
                }
                blockedCheckMap[appRule.packageName] = cb
                appBox.addView(cb)
            }
        }
        refreshAppToggleText()
        tvAppToggle.setOnClickListener {
            appExpanded = !appExpanded
            appBox.visibility = if (appExpanded) View.VISIBLE else View.GONE
            refreshAppToggleText()
        }
        root.addView(tvAppToggle)
        root.addView(appBox)

        val builder = AlertDialog.Builder(ctx)
            .setTitle("「${profile.name}」专属配额与禁用应用")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存专属配置", null)
            .setNegativeButton("取消", null)

        if (existing?.hasAnyOverride() == true) {
            builder.setNeutralButton("全部恢复跟随全局") { _, _ ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                    return@setNeutralButton
                }
                store.clearChildPolicyOverride(profile.id)
                KioskController.syncEnforcementPolicies(ctx)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "清除孩子专属差异化配额（${profile.name}）",
                    "已恢复全部跟随全局时间与应用策略"
                )
                renderCurrentSection()
                Toast.makeText(ctx, "「${profile.name}」已恢复跟随全局策略", Toast.LENGTH_SHORT).show()
            }
        }

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val entMin = if (cbEntCap.isChecked) {
                    val v = etEntMin.text?.toString()?.trim()?.toIntOrNull() ?: 0
                    if (v <= 0) {
                        Toast.makeText(ctx, "每日娱乐总上限请填写大于 0 的分钟数", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    v.coerceIn(1, 1440)
                } else null

                val sleepOv = if (cbSleep.isChecked) {
                    val parsed = TimeWindow.parseSingle(etSleepWindow.text?.toString().orEmpty())
                    if (parsed == null) {
                        Toast.makeText(ctx, "睡眠时段格式不正确，请按 20:30-07:00 填写", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    SleepScheduleConfig(
                        enabled = true,
                        startMinuteOfDay = parsed.startMinuteOfDay,
                        endMinuteOfDay = parsed.endMinuteOfDay,
                        applyToUnlimitedApps = true
                    )
                } else null

                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                    dialog.dismiss()
                    return@setOnClickListener
                }

                val blockedPkgs = blockedCheckMap.filterValues { it.isChecked }.keys.toSet()
                val updated = com.tjz.padguard.engine.MultiChildSessionPolicy.ChildPolicyOverride(
                    childId = profile.id,
                    dailyEntertainmentQuotaMin = entMin,
                    sleepOverride = sleepOv,
                    categoryDailyQuotaMinOverrides = workingCatOverrides.toMap(),
                    blockedPackages = blockedPkgs
                )
                store.saveChildPolicyOverride(updated)
                KioskController.syncEnforcementPolicies(ctx)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新孩子专属配额（${profile.name}）",
                    updated.describeShort { store.getCategoryMap()[it]?.name }.ifBlank { "全部跟随全局配额" }
                )
                dialog.dismiss()
                renderCurrentSection()
                Toast.makeText(ctx, "「${profile.name}」专属配额已生效", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun showManageChildFaceProfileDialog(profile: com.tjz.padguard.security.ChildFaceProfile) {
        val options = arrayOf(
            "配置「${profile.name}」专属配额与禁用应用",
            "重新录入「${profile.name}」人脸",
            "修改孩子昵称",
            "清空「${profile.name}」今日已用时长与冷却",
            "删除「${profile.name}」档案"
        )
        AlertDialog.Builder(this)
            .setTitle("管理孩子档案：${profile.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showEditChildPolicyOverrideDialog(profile)
                    1 -> {
                        val intent = Intent(this, FaceAuthActivity::class.java).apply {
                            putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_CHILD_ENROLL)
                            putExtra(FaceAuthActivity.EXTRA_PROFILE_ID, profile.id)
                            putExtra(FaceAuthActivity.EXTRA_PROFILE_NAME, profile.name)
                        }
                        startInternalParentActivity(intent)
                    }
                    2 -> {
                        val input = EditText(this).apply {
                            setText(profile.name)
                            setSelection(text.length)
                        }
                        val box = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(56, 24, 56, 12)
                            addView(input)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("修改孩子昵称")
                            .setView(box)
                            .setPositiveButton("保存") { _, _ ->
                                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                                    return@setPositiveButton
                                }
                                val newName = input.text?.toString()?.trim().orEmpty()
                                if (com.tjz.padguard.security.ChildFaceStore.get(this).renameProfile(profile.id, newName)) {
                                    renderCurrentSection()
                                    Toast.makeText(this, "已改名为「$newName」", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    3 -> {
                        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                            return@setItems
                        }
                        store.resetChildTodayStates(profile.id)
                        KioskController.syncEnforcementPolicies(this)
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "清空孩子今日计时账本（${profile.name}）",
                            "已清零该孩子今日累计已用时长与冷却时间"
                        )
                        Toast.makeText(this, "已清空「${profile.name}」今日已用时长与冷却", Toast.LENGTH_SHORT).show()
                    }
                    4 -> {
                        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                            return@setItems
                        }
                        com.tjz.padguard.security.ChildFaceStore.get(this).deleteProfile(profile.id)
                        store.deleteChildAllData(profile.id)
                        store.checkMultiChildLeaseTick(SystemClock.elapsedRealtime(), isInteractive = true)
                        KioskController.syncEnforcementPolicies(this)
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "删除孩子人脸档案（${profile.name}）",
                            "已从本地移除该孩子人脸特征与专属配额"
                        )
                        renderCurrentSection()
                        Toast.makeText(this, "已删除「${profile.name}」档案", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showAddParentFaceDialog() {
        val faceStore = ParentFaceStore.get(this)
        val defaultName = when (faceStore.enrolledProfileCount()) {
            0 -> "爸爸"
            1 -> "妈妈"
            else -> "家长 ${faceStore.enrolledProfileCount() + 1}"
        }
        val input = EditText(this).apply {
            hint = "输入家长称呼，如 爸爸 / 妈妈 / 爷爷"
            setText(defaultName)
            setSelection(text.length)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 12)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("添加家长人脸")
            .setMessage("输入称呼后将打开前置摄像头采集 4 帧离线特征，支持多位家长共同刷脸。")
            .setView(box)
            .setPositiveButton("开始录入") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty().ifBlank { defaultName }
                val intent = Intent(this, FaceAuthActivity::class.java).apply {
                    putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_ENROLL)
                    putExtra(FaceAuthActivity.EXTRA_PROFILE_NAME, name)
                }
                startInternalParentActivity(intent)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManageFaceProfileDialog(profile: com.tjz.padguard.security.ParentFaceProfile) {
        val options = arrayOf(
            "重新录入「${profile.name}」人脸",
            "修改家长称呼",
            "删除「${profile.name}」"
        )
        AlertDialog.Builder(this)
            .setTitle("管理家长人脸：${profile.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(this, FaceAuthActivity::class.java).apply {
                            putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_ENROLL)
                            putExtra(FaceAuthActivity.EXTRA_PROFILE_ID, profile.id)
                            putExtra(FaceAuthActivity.EXTRA_PROFILE_NAME, profile.name)
                        }
                        startInternalParentActivity(intent)
                    }
                    1 -> {
                        val input = EditText(this).apply {
                            setText(profile.name)
                            setSelection(text.length)
                        }
                        val box = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(56, 24, 56, 12)
                            addView(input)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("修改家长称呼")
                            .setView(box)
                            .setPositiveButton("保存") { _, _ ->
                                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                                    return@setPositiveButton
                                }
                                val newName = input.text?.toString()?.trim().orEmpty()
                                if (ParentFaceStore.get(this).renameProfile(profile.id, newName)) {
                                    renderCurrentSection()
                                    Toast.makeText(this, "已改名为「$newName」", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    2 -> {
                        if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE)) {
                            return@setItems
                        }
                        ParentFaceStore.get(this).deleteProfile(profile.id)
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "删除家长人脸（${profile.name}）",
                            "已从本地移除该家长人脸特征"
                        )
                        renderCurrentSection()
                        Toast.makeText(this, "已删除「${profile.name}」的人脸", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showChangePinDialog() {
        ParentPinSetupDialog.show(
            context = this,
            store = store,
            isInitialSetup = false
        ) {
            regrantForegroundParentSessionAfterCredentialUpdate()
            renderCurrentSection()
        }
    }

    private fun startInternalParentActivity(intent: Intent) {
        ParentAuthSessionManager.global.markInternalNavigation(SystemClock.elapsedRealtime())
        startActivity(intent)
    }

    private fun grantExternalMaintenanceWindow() {
        ParentAuthSessionManager.global.grantExternalSettingsGrace(SystemClock.elapsedRealtime())
    }

    private fun regrantForegroundParentSessionAfterCredentialUpdate() {
        ParentAuthSessionManager.global.grantSession(SystemClock.elapsedRealtime())
    }

    private fun showManagePairedRemoteGrantsDialog() {
        val grants = store.listPairedRemoteGrants()
        if (grants.isEmpty()) {
            Toast.makeText(this, "当前没有已签发的反向扫码客户端授权", Toast.LENGTH_SHORT).show()
            return
        }
        val nowSec = System.currentTimeMillis() / 1000L
        val labels = grants.map { g ->
            val remainHours = ((g.expiresAtEpochSec - nowSec).coerceAtLeast(0L) / 3600L)
            "${g.deviceLabel}（ID: ${g.grantId} · 剩约 ${remainHours}h）— 点击撤销"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("管理反向扫码短期授权（共 ${grants.size} 台）")
            .setItems(labels) { _, which ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                    return@setItems
                }
                val target = grants[which]
                if (store.revokePairedRemoteGrant(target.grantId)) {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "撤销远程扫码授权客户端",
                        "已踢出 ${target.deviceLabel}（grantId=${target.grantId}）"
                    )
                    renderCurrentSection()
                    Toast.makeText(this, "已踢出「${target.deviceLabel}」", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("一键清空全部") { _, _ ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                    return@setNeutralButton
                }
                store.clearAllPairedRemoteGrants()
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "清空全部远程扫码授权客户端",
                    "已撤销全部短期反向扫码授权记录"
                )
                renderCurrentSection()
                Toast.makeText(this, "已清空全部扫码授权客户端", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showEditQuotaPoolDialog(existing: QuotaPoolConfig?) {
        val ctx = this
        val categories = store.getCategories()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val etName = EditText(ctx).apply {
            hint = "例如：娱乐总时长池"
            setText(existing?.name ?: "娱乐总时长池")
        }
        val etLimitMin = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(((existing?.dailyLimitSec ?: (40 * 60)) / 60).toString())
        }
        val cbEnabled = CheckBox(ctx).apply {
            text = "启用此跨分类总时长上限池"
            isChecked = existing?.enabled ?: true
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(TextView(ctx).apply { text = "总池名称："; textSize = 13f })
        root.addView(etName)
        root.addView(TextView(ctx).apply {
            text = "池内分类每日合计上限（分钟）："
            textSize = 13f
            setPadding(0, dp(10), 0, dp(2))
        })
        root.addView(etLimitMin)
        root.addView(cbEnabled)
        root.addView(TextView(ctx).apply {
            text = "勾选要纳入此总上限池的分类（至少选 2 个）："
            textSize = 13f
            setPadding(0, dp(10), 0, dp(4))
        })

        val checkMap = linkedMapOf<String, CheckBox>()
        val selectedSet = existing?.categoryIds?.toSet() ?: emptySet()
        categories.forEach { cat ->
            val cb = CheckBox(ctx).apply {
                text = cat.name
                isChecked = cat.id in selectedSet
            }
            checkMap[cat.id] = cb
            root.addView(cb)
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新增跨分类总时长上限池" else "编辑「${existing.name}」")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty().ifBlank { "共享总时长池" }
                val limitMin = (etLimitMin.text.toString().toIntOrNull() ?: 40).coerceAtLeast(1)
                val chosenIds = checkMap.filterValues { it.isChecked }.keys.toList()
                if (chosenIds.size < 2) {
                    Toast.makeText(ctx, "请至少勾选 2 个分类组成共享总上限池", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val pool = QuotaPoolConfig(
                    id = existing?.id ?: "pool_${System.currentTimeMillis()}",
                    name = name,
                    categoryIds = chosenIds,
                    dailyLimitSec = limitMin * 60,
                    enabled = cbEnabled.isChecked
                )
                store.upsertQuotaPool(pool)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "保存跨分类总时长池「$name」",
                    "上限=${limitMin}分，启用=${pool.enabled}，分类=${chosenIds.joinToString(",")}"
                )
                KioskController.syncEnforcementPolicies(ctx)
                renderCurrentSection()
                Toast.makeText(ctx, "已保存总时长池「$name」（上限 ${limitMin} 分钟）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null) {
            builder.setNeutralButton("删除") { _, _ ->
                store.deleteQuotaPool(existing.id)
                KioskController.syncEnforcementPolicies(ctx)
                renderCurrentSection()
                Toast.makeText(ctx, "已删除总时长池「${existing.name}」", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun showMqttConfigDialog(current: MqttRemoteConfig) {
        val ctx = this
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val etHost = EditText(ctx).apply {
            hint = "Broker 主机名，如 broker.emqx.io"
            setText(current.host)
        }
        val etPort = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "TLS 端口（默认 8883）"
            setText(current.tcpPort.toString())
        }
        val etWss = EditText(ctx).apply {
            hint = "浏览器 WebSocket 地址（wss://...）"
            setText(current.wssUrl)
        }
        val etUser = EditText(ctx).apply {
            hint = "用户名（公共节点留空即可）"
            setText(current.username)
        }
        val etPass = EditText(ctx).apply {
            hint = "密码（公共节点留空即可）"
            setText(current.password)
        }
        val etConsoleUrl = EditText(ctx).apply {
            hint = "在线控制台网址（如 Cloudflare Pages / GitLab Pages / 自建 HTTPS）"
            setText(current.effectiveConsoleBaseUrl())
        }
        val cbTls = CheckBox(ctx).apply {
            text = "启用 TLS 加密连接（推荐，端口 8883）"
            isChecked = current.useTls
        }
        var chosenPreset = current.presetName

        val presetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        presetRow.addView(Button(ctx).apply {
            text = "EMQX 免费"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                chosenPreset = MqttRemoteConfig.PRESET_EMQX_NAME
                etHost.setText(MqttRemoteConfig.PRESET_EMQX_HOST)
                etPort.setText("8883")
                etWss.setText(MqttRemoteConfig.PRESET_EMQX_WSS)
                etUser.setText("")
                etPass.setText("")
                cbTls.isChecked = true
            }
        })
        presetRow.addView(Button(ctx).apply {
            text = "HiveMQ 免费"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                chosenPreset = MqttRemoteConfig.PRESET_HIVEMQ_NAME
                etHost.setText(MqttRemoteConfig.PRESET_HIVEMQ_HOST)
                etPort.setText("8883")
                etWss.setText(MqttRemoteConfig.PRESET_HIVEMQ_WSS)
                etUser.setText("")
                etPass.setText("")
                cbTls.isChecked = true
            }
        })
        root.addView(TextView(ctx).apply { text = "一键填入免费公共节点（或下方填自建地址）："; textSize = 12.5f })
        root.addView(presetRow)
        root.addView(TextView(ctx).apply { text = "MQTT 主机地址："; textSize = 12.5f })
        root.addView(etHost)
        root.addView(TextView(ctx).apply { text = "TCP/TLS 端口："; textSize = 12.5f })
        root.addView(etPort)
        root.addView(cbTls)
        root.addView(TextView(ctx).apply { text = "浏览器 WSS 地址（供网页直连）："; textSize = 12.5f })
        root.addView(etWss)
        root.addView(TextView(ctx).apply {
            text = "在线控制台托管网址（可自由换成 Cloudflare Pages / 自建域名）："
            textSize = 12.5f
            setPadding(0, dp(8), 0, 0)
        })
        root.addView(etConsoleUrl)
        root.addView(TextView(ctx).apply { text = "MQTT 账号 / 密码（公共节点留空）："; textSize = 12.5f })
        root.addView(etUser)
        root.addView(etPass)

        AlertDialog.Builder(ctx)
            .setTitle("配置 MQTT 节点与控制台网址")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存并重连") { _, _ ->
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                    return@setPositiveButton
                }
                val host = etHost.text?.toString()?.trim().orEmpty()
                val port = (etPort.text?.toString()?.toIntOrNull() ?: 8883).coerceIn(1, 65535)
                val wss = etWss.text?.toString()?.trim().orEmpty()
                val consoleUrl = etConsoleUrl.text?.toString()?.trim().orEmpty()
                    .ifBlank { MqttRemoteConfig.DEFAULT_CONSOLE_BASE_URL }
                val preset = if (host != MqttRemoteConfig.PRESET_EMQX_HOST && host != MqttRemoteConfig.PRESET_HIVEMQ_HOST) {
                    "自定义 MQTT 节点"
                } else {
                    chosenPreset
                }
                val updated = current.copy(
                    presetName = preset,
                    host = host,
                    tcpPort = port,
                    useTls = cbTls.isChecked,
                    wssUrl = wss,
                    username = etUser.text?.toString().orEmpty(),
                    password = etPass.text?.toString().orEmpty(),
                    consoleBaseUrl = consoleUrl
                )
                store.saveMqttRemoteConfig(updated)
                com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(ctx)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新公网 MQTT 与控制台网址",
                    "节点=$host:$port，控制台=$consoleUrl"
                )
                Toast.makeText(ctx, "公网远程配置已保存", Toast.LENGTH_SHORT).show()
                renderCurrentSection()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showMqttHardenedPassphraseDialog(current: MqttRemoteConfig) {
        val ctx = this
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        root.addView(TextView(ctx).apply {
            text = "为彻底杜绝 6 位数字 PIN 在公网被离线穷举，公网远程使用「独立强口令 + 256-bit 通道密钥 + PBKDF2 15 万轮」派生加密密钥。\n\n建议点击下方随机生成 12 位强口令并复制到手机密码管理器（Face ID / 指纹自动填充），本设备只保存派生密钥，不存明文口令。"
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(ctx, R.color.ink_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })
        val etPassphrase = EditText(ctx).apply {
            hint = "输入 10 位以上字母+数字强口令（不含空格）"
            textSize = 15f
        }
        root.addView(etPassphrase)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6); bottomMargin = dp(8) }
        }
        btnRow.addView(Button(ctx).apply {
            text = "随机生成 12 位强口令"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                val gen = MqttRemoteConfig.generateStrongPassphrase(12)
                etPassphrase.setText(gen)
                etPassphrase.setSelection(gen.length)
            }
        })
        btnRow.addView(Button(ctx).apply {
            text = "复制口令"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val v = etPassphrase.text?.toString()?.trim().orEmpty()
                if (v.isEmpty()) {
                    Toast.makeText(ctx, "请先输入或随机生成口令", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("SproutPublicRemotePass", v))
                    Toast.makeText(ctx, "已复制公网远程强口令，请保存到手机密码管理器", Toast.LENGTH_LONG).show()
                }
            }
        })
        root.addView(btnRow)

        val cbRotateChannel = CheckBox(ctx).apply {
            text = "同时重置 256-bit 通道密钥（立即作废此前所有旧二维码）"
            textSize = 12.5f
            isChecked = !current.hasHardenedPassphrase()
        }
        root.addView(cbRotateChannel)

        val tvErr = TextView(ctx).apply {
            text = ""
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(ctx, R.color.apple_red))
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(tvErr)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("设置独立公网远程强口令")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存并启用强加密", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pass = etPassphrase.text?.toString()?.trim().orEmpty()
                val err = MqttRemoteConfig.validateRemotePassphrase(pass)
                if (err != null) {
                    tvErr.text = err
                    return@setOnClickListener
                }
                if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val nextChannelKey = if (cbRotateChannel.isChecked || current.channelKey.length < 32) {
                    MqttRemoteConfig.generateChannelKey256Hex()
                } else {
                    current.channelKey
                }
                val nextSalt = com.tjz.padguard.remote.LanRemoteCrypto.randomHex(16)
                val derived = MqttRemoteConfig.deriveHardenedE2eeKey(
                    remotePassphrase = pass,
                    passphraseSalt = nextSalt,
                    channelKey = nextChannelKey,
                    iterations = MqttRemoteConfig.DEFAULT_KDF_ITERATIONS
                )
                val updated = current.copy(
                    channelKey = nextChannelKey,
                    passphraseSalt = nextSalt,
                    e2eeKeyHex = com.tjz.padguard.remote.LanRemoteCrypto.bytesToHex(derived),
                    kdfIterations = MqttRemoteConfig.DEFAULT_KDF_ITERATIONS,
                    remotePassphrase = ""
                )
                store.saveMqttRemoteConfig(updated)
                regrantForegroundParentSessionAfterCredentialUpdate()
                com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(ctx)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新公网远程强加密口令（PBKDF2 15万轮）",
                    if (cbRotateChannel.isChecked) "已同步重置 256-bit 通道密钥，旧二维码已吊销" else "已更新独立公网强口令"
                )
                dialog.dismiss()
                Toast.makeText(ctx, "公网强加密口令已生效，请重新扫码绑定手机", Toast.LENGTH_LONG).show()
                renderCurrentSection()
            }
        }
        dialog.show()
    }

    private fun showLanRemoteInfoDialog(
        ips: List<Pair<String, String>>,
        port: Int,
        secret: String
    ) {
        val urls = ips.map { (tag, ip) -> "$tag：\nhttp://$ip:$port/#k=$secret" }
        val primaryUrl = ips.firstOrNull()?.let { "http://${it.second}:$port/#k=$secret" }
            ?: "http://<设备IP>:$port/#k=$secret"
        val peers = com.tjz.padguard.remote.LanNsdDiscoveryManager.listPeers()
        val msg = buildString {
            append("在家长手机浏览器打开下方链接或直接扫码（同 Wi-Fi 下 #k=... 仅本地自动填密钥）：\n\n")
            if (urls.isEmpty()) {
                append("未检测到有效 Wi-Fi / Tailscale 地址，请联网后重试。\n")
            } else {
                append(urls.joinToString("\n\n"))
            }
            if (peers.isNotEmpty()) {
                append("\n\n同 Wi-Fi 自动发现的其他青芽设备：\n")
                peers.forEach { p ->
                    append("• ${p.deviceModel} ${p.appVersion}：${p.baseUrl()}\n")
                }
            }
            append("\n当前访问密钥：$secret")
        }
        AlertDialog.Builder(this)
            .setTitle("局域网 / Tailscale 远程控制台")
            .setMessage(msg)
            .setPositiveButton("展示扫码直连二维码") { _, _ ->
                QrCodeDialog.show(
                    context = this,
                    title = "局域网扫码直连",
                    subtitle = "家长手机连同一 Wi-Fi 后扫码直开本地控制台（自动填入访问密钥）",
                    url = primaryUrl,
                    extraInfo = "访问地址：$primaryUrl"
                )
            }
            .setNeutralButton("复制 / 重置密钥") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("局域网密钥操作")
                    .setItems(arrayOf("复制主链接", "重置局域网访问密钥（旧链接与会话立即失效）")) { _, which ->
                        if (which == 0) {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("SproutGuardRemoteUrl", primaryUrl))
                            Toast.makeText(this, "已复制远程控制链接（含自动配对密钥）", Toast.LENGTH_LONG).show()
                        } else {
                            if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.MANAGE_REMOTE_SECRET)) {
                                return@setItems
                            }
                            store.regenerateLanRemoteSecret()
                            regrantForegroundParentSessionAfterCredentialUpdate()
                            AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "重置局域网远程访问密钥", "旧密钥与已登录局域网会话已全部吊销")
                            renderCurrentSection()
                            Toast.makeText(this, "已重置局域网访问密钥，旧会话已吊销", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showLogExportDialog(defaultScope: LogExportScope = LogExportScope.ALL_LOGS) {
        LogExportDialogHelper.show(
            activity = this,
            defaultScope = defaultScope
        ) { prepared ->
            pendingLogExport = prepared
            grantExternalMaintenanceWindow()
            runCatching {
                exportLogFileLauncher.launch(LogExporter.createSaveDocumentIntent(prepared.fileName))
            }.onFailure {
                pendingLogExport = null
                LogExporter.saveToDownloadsDirectory(this, prepared.fileName, prepared.content)
                    .onSuccess { savedPath ->
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "导出日志文件",
                            "${prepared.summaryLabel} → $savedPath（文件选择器不可用，已回退下载目录）"
                        )
                        Toast.makeText(this, "系统文件选择器不可用，已自动保存至：$savedPath", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { e ->
                        Toast.makeText(this, "导出日志失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun showCrashLogsDialog() {
        val crashStore = CrashLogStore.get(this)
        val records = crashStore.getRecords()
        val msg = if (records.isEmpty()) {
            "当前运行健康，暂无崩溃或异常日志。\n\n" +
                "已启用三重加固保护：\n" +
                "• 安全加固：家长密码连错 5 次锁定 60 秒 + 禁止侧载未知来源 APK\n" +
                "• 防崩溃加固：全局未捕获异常持久化记录 + 监控服务异常隔离\n" +
                "• 崩溃自愈加固：异常闪退或进程被杀后 1.5 秒自动拉起并重锁受控桌面"
        } else {
            records.take(10).joinToString("\n\n") { r ->
                "[${r.level}] ${r.timestamp} (${r.appVersion})\n${r.summary}"
            }
        }
        AlertDialog.Builder(this)
            .setTitle("崩溃日志与运行健康（共 ${records.size} 条）")
            .setMessage(msg)
            .setPositiveButton("导出日志") { _, _ ->
                showLogExportDialog(defaultScope = LogExportScope.CRASH_LOGS)
            }
            .setNeutralButton("清空日志") { _, _ ->
                crashStore.clearAll()
                renderCurrentSection()
                Toast.makeText(this, "已清空崩溃日志", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun consumeStepUpOrToast(
        action: ParentAuthSessionManager.HighRiskAction,
        expiredMsg: String = "安全验证已过期，请重新验证当前家长密码"
    ): Boolean {
        val consumed = ParentAuthSessionManager.global.consumeHighRiskAction(
            action,
            SystemClock.elapsedRealtime()
        )
        if (!consumed) {
            Toast.makeText(this, expiredMsg, Toast.LENGTH_LONG).show()
        }
        return consumed
    }

    private fun requireHighRiskStepUp(
        action: ParentAuthSessionManager.HighRiskAction,
        purpose: String,
        onAuthorized: () -> Unit
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (ParentAuthSessionManager.global.canExecuteHighRiskAction(action, nowElapsed)) {
            onAuthorized()
            return
        }
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "高危操作二次验证",
            subtitle = "请输入当前家长密码确认：$purpose",
            allowForgotPassword = false
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    val ts = SystemClock.elapsedRealtime()
                    ParentAuthSessionManager.global.onUserInteraction(ts)
                    ParentAuthSessionManager.global.grantStepUpToken(action, ts)
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "高危操作二次验证通过",
                        "动作：${action.name}（$purpose）"
                    )
                    dismiss()
                    onAuthorized()
                }
                is PinVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "高危操作密码连错已锁定",
                        "动作：${action.name}（$purpose）"
                    )
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        context = this,
                        alertKey = "pin_lockout_high_risk_${action.name}",
                        title = "高危操作密码验证连错锁定",
                        detail = "家长后台尝试执行「$purpose」时密码连续错误，已锁定 ${outcome.remainingSec} 秒"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is PinVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_FAIL,
                        "高危操作二次验证失败",
                        "动作：${action.name}（$purpose）"
                    )
                    showError("家长密码错误（还可重试 ${outcome.remainingAttempts} 次）")
                }
            }
        }
    }

    private fun confirmReleaseDeviceOwner() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(8))
        }

        val warnBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#FDECEB"))
                setStroke(dp(1), ContextCompat.getColor(this@ParentDashboardActivity, R.color.apple_red))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        warnBanner.addView(TextView(this).apply {
            text = "高危警告：将清除 ADB 最高授权"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.apple_red))
        })
        warnBanner.addView(TextView(this).apply {
            text = "• 解除后无法在平板上直接重新开启，必须重新连电脑用 ADB 授权；\n" +
                "• 将释放默认桌面锁定、取消防卸载并恢复所有挂起应用；\n" +
                "• 如果只是想暂时自由使用原桌面，请改用「今日概览 → 永久解开管控」（不会掉授权）。"
            textSize = 13f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(this@ParentDashboardActivity, R.color.ink_primary))
            setPadding(0, dp(8), 0, 0)
        })
        box.addView(warnBanner)

        val dialog = AlertDialog.Builder(this)
            .setTitle("解除 Device Owner 管控？")
            .setView(box)
            .setPositiveButton("已知晓风险，密码确认") { _, _ ->
                requireHighRiskStepUp(
                    ParentAuthSessionManager.HighRiskAction.RELEASE_DEVICE_OWNER,
                    "解除 Device Owner 最高权限"
                ) {
                    if (!consumeStepUpOrToast(ParentAuthSessionManager.HighRiskAction.RELEASE_DEVICE_OWNER)) {
                        return@requireHighRiskStepUp
                    }
                    val ok = KioskController.releaseDeviceOwnerForUninstall(this)
                    if (ok) {
                        Toast.makeText(this, "已彻底解除管控，现在可自由卸载或还原平板", Toast.LENGTH_LONG).show()
                        renderCurrentSection()
                    } else {
                        Toast.makeText(this, "解除失败或当前非 Device Owner 状态", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
            ContextCompat.getColor(this, R.color.apple_red)
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private data class InstalledAppItem(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        val rule: AppRule,
        val categoryName: String,
        val effectiveSchedule: ScheduleRule,
        val usedTodayMinutes: Int
    )

    private inner class InstalledAppRuleAdapter(
        private val onEdit: (InstalledAppItem) -> Unit,
        private val onQuickBonus15: (InstalledAppItem) -> Unit,
        private val onMoveOrder: (InstalledAppItem, Int, List<String>) -> Unit
    ) : RecyclerView.Adapter<InstalledAppRuleAdapter.VH>() {

        private val list = mutableListOf<InstalledAppItem>()
        private var showSortControls = false

        fun submitList(items: List<InstalledAppItem>, showSortControls: Boolean = false) {
            this.showSortControls = showSortControls
            list.clear()
            list.addAll(items)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_parent_app_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = list.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = list[position]
            val pkg = item.packageName
            holder.ivRowIcon.tag = pkg
            val cachedIcon = item.icon ?: appIconCache[pkg]
            if (cachedIcon != null) {
                holder.ivRowIcon.setImageDrawable(cachedIcon)
            } else {
                holder.ivRowIcon.setImageResource(R.drawable.ic_shield_logo)
                appLoadExecutor.execute {
                    val loaded = runCatching {
                        applicationContext.packageManager.getApplicationIcon(pkg)
                    }.getOrNull() ?: return@execute
                    appIconCache[pkg] = loaded
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && holder.ivRowIcon.tag == pkg) {
                            holder.ivRowIcon.setImageDrawable(loaded)
                        }
                    }
                }
            }
            holder.tvRowAppName.text = item.label

            val r = item.rule
            val eff = item.effectiveSchedule
            holder.tvRowRuleDesc.text = if (!r.allowedInLauncher) {
                "未开放（受控桌面隐藏）"
            } else {
                buildString {
                    if (r.hiddenFromLauncher) {
                        append("仅后台/分享可用（桌面隐藏） · ")
                    }
                    if (r.allowBackgroundAudio) {
                        append("后台播歌不掐断 · ")
                    }
                    append(item.categoryName).append(" · ")
                    if (eff.isCompletelyUnlimited) {
                        append("自由不限时")
                    } else {
                        append("单次 ").append(TimeFormatters.formatMinutesSummary(eff.singleSessionLimitSec))
                        if (eff.singleSessionLimitSec > 0) {
                            append(" / 休 ").append(TimeFormatters.formatMinutesSummary(eff.cooldownSec))
                        }
                        if (eff.dailyQuotaSec > 0) {
                            append(" · 日限 ").append(TimeFormatters.formatMinutesSummary(eff.dailyQuotaSec))
                        }
                    }
                    append(" · 今日已用 ${item.usedTodayMinutes}分")
                }
            }

            if (showSortControls && list.size > 1) {
                val canUp = position > 0
                val canDown = position < list.lastIndex
                holder.btnMoveAppUp.visibility = View.VISIBLE
                holder.btnMoveAppDown.visibility = View.VISIBLE
                holder.btnMoveAppUp.alpha = if (canUp) 1.0f else 0.3f
                holder.btnMoveAppDown.alpha = if (canDown) 1.0f else 0.3f
                holder.btnMoveAppUp.isEnabled = canUp
                holder.btnMoveAppDown.isEnabled = canDown
                val orderedPkgs = list.map { it.packageName }
                holder.btnMoveAppUp.setOnClickListener { if (canUp) onMoveOrder(item, -1, orderedPkgs) }
                holder.btnMoveAppDown.setOnClickListener { if (canDown) onMoveOrder(item, +1, orderedPkgs) }
            } else {
                holder.btnMoveAppUp.visibility = View.GONE
                holder.btnMoveAppDown.visibility = View.GONE
            }

            holder.btnQuickBonus15.visibility = if (r.allowedInLauncher) View.VISIBLE else View.GONE
            holder.btnQuickBonus15.setOnClickListener { onQuickBonus15(item) }
            holder.btnEditRule.setOnClickListener { onEdit(item) }
            holder.itemView.setOnClickListener { onEdit(item) }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val ivRowIcon: ImageView = view.findViewById(R.id.ivRowIcon)
            val tvRowAppName: TextView = view.findViewById(R.id.tvRowAppName)
            val tvRowRuleDesc: TextView = view.findViewById(R.id.tvRowRuleDesc)
            val btnMoveAppUp: TextView = view.findViewById(R.id.btnMoveAppUp)
            val btnMoveAppDown: TextView = view.findViewById(R.id.btnMoveAppDown)
            val btnQuickBonus15: View = view.findViewById(R.id.btnQuickBonus15)
            val btnEditRule: View = view.findViewById(R.id.btnEditRule)
        }
    }
}
