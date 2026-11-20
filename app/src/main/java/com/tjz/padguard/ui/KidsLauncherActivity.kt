package com.tjz.padguard.ui

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.TotpVerifyOutcome
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.service.MediaControlNotificationListener
import com.tjz.padguard.service.UsageMonitorService
import com.tjz.padguard.util.TimeFormatters
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

class KidsLauncherActivity : AppCompatActivity() {

    private lateinit var store: PolicyStore
    private lateinit var rvKidApps: RecyclerView
    private lateinit var tvEmptyHint: TextView
    private lateinit var tvHeaderDate: TextView
    private lateinit var tvHeaderSubtitle: TextView
    private lateinit var ivStatusWifi: ImageView
    private lateinit var ivStatusBattery: ImageView
    private lateinit var tvStatusBattery: TextView
    private lateinit var llStatusBanner: LinearLayout
    private lateinit var tvPermissionBanner: TextView
    private lateinit var btnBannerAction: TextView
    private lateinit var llCategoryFilterContainer: LinearLayout
    private lateinit var tvParentHubLabel: TextView
    private lateinit var llNowPlayingBar: LinearLayout
    private lateinit var viewMediaPulseDot: View
    private lateinit var tvNowPlayingTitle: TextView
    private lateinit var tvNowPlayingArtist: TextView
    private lateinit var btnMediaPlayPause: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var selectedCategoryId: String? = null
    private lateinit var gridLayoutManager: GridLayoutManager
    private lateinit var adapter: KidAppGridAdapter

    private var pendingAuthPurpose: String = ""
    private var pendingAuthCallback: (() -> Unit)? = null

    private val faceVerifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingAuthCallback
        val purpose = pendingAuthPurpose
        pendingAuthCallback = null
        pendingAuthPurpose = ""

        when (result.resultCode) {
            RESULT_OK -> callback?.invoke()
            FaceAuthActivity.RESULT_FALLBACK_PIN -> {
                if (callback != null) {
                    showPinInputDialog(purpose, callback)
                }
            }
        }
    }

    private val tickReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshCards()
        }
    }

    private val periodicRefresh = object : Runnable {
        override fun run() {
            refreshCards()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_kids_launcher)

        store = PolicyStore.get(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })

        rvKidApps = findViewById(R.id.rvKidApps)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        tvHeaderDate = findViewById(R.id.tvHeaderDate)
        tvHeaderSubtitle = findViewById(R.id.tvHeaderSubtitle)
        ivStatusWifi = findViewById(R.id.ivStatusWifi)
        ivStatusBattery = findViewById(R.id.ivStatusBattery)
        tvStatusBattery = findViewById(R.id.tvStatusBattery)
        llStatusBanner = findViewById(R.id.llStatusBanner)
        tvPermissionBanner = findViewById(R.id.tvPermissionBanner)
        btnBannerAction = findViewById(R.id.btnBannerAction)
        llCategoryFilterContainer = findViewById(R.id.llCategoryFilterContainer)
        tvParentHubLabel = findViewById(R.id.tvParentHubLabel)
        llNowPlayingBar = findViewById(R.id.llNowPlayingBar)
        viewMediaPulseDot = findViewById(R.id.viewMediaPulseDot)
        tvNowPlayingTitle = findViewById(R.id.tvNowPlayingTitle)
        tvNowPlayingArtist = findViewById(R.id.tvNowPlayingArtist)
        btnMediaPlayPause = findViewById(R.id.btnMediaPlayPause)

        findViewById<View>(R.id.btnMediaPrev).setOnClickListener {
            MediaControlNotificationListener.dispatchCommand(this, MediaControlNotificationListener.MediaCommand.PREVIOUS)
            uiHandler.postDelayed({ refreshNowPlayingBar() }, 250L)
        }
        btnMediaPlayPause.setOnClickListener {
            MediaControlNotificationListener.dispatchCommand(this, MediaControlNotificationListener.MediaCommand.PLAY_PAUSE)
            uiHandler.postDelayed({ refreshNowPlayingBar() }, 250L)
        }
        findViewById<View>(R.id.btnMediaNext).setOnClickListener {
            MediaControlNotificationListener.dispatchCommand(this, MediaControlNotificationListener.MediaCommand.NEXT)
            uiHandler.postDelayed({ refreshNowPlayingBar() }, 250L)
        }

        gridLayoutManager = GridLayoutManager(this, computeGridSpanCount()).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (adapter.isHeaderPosition(position)) spanCount else 1
                }
            }
        }
        rvKidApps.layoutManager = gridLayoutManager
        adapter = KidAppGridAdapter { item -> onAppCardClicked(item) }
        rvKidApps.adapter = adapter

        findViewById<View>(R.id.btnParentToken).setOnClickListener {
            showTotpUnlockDialog(targetRule = null)
        }

        findViewById<View>(R.id.btnQuickHub).setOnClickListener {
            showParentQuickHubDialog()
        }

        findViewById<View>(R.id.btnParentHub).setOnClickListener {
            verifyPinThen("进入家长设置") {
                startActivity(Intent(this, ParentDashboardActivity::class.java))
            }
        }

        btnBannerAction.setOnClickListener {
            if (store.isPermanentUnlocked) {
                KioskController.setPermanentUnlocked(this, enabled = false)
                KioskController.ensureActivityLockedIfGuardActive(this)
                refreshCards()
                Toast.makeText(this, "已重新开启受控锁定模式", Toast.LENGTH_SHORT).show()
            } else {
                verifyPinThen("进入家长设置") {
                    startActivity(Intent(this, ParentDashboardActivity::class.java))
                }
            }
        }

        UsageMonitorService.start(this)

        if (!store.isPinConfigured()) {
            promptInitialPinSetup()
        }
    }

    override fun onResume() {
        super.onResume()
        hideNativeStatusBar()
        KioskController.isParentSessionActive = false
        if (KioskController.shouldAutoRelockOnLauncherResume(this)) {
            val prevMode = store.guardMode
            store.guardMode = GuardMode.LOCKED
            AuditLogStore.get(this).logEvent(
                AuditEventType.UNLOCK_MODE,
                "返回应用自动重锁",
                "从临时回桌面状态（${prevMode.name}）返回受控桌面，已自动重新开启硬件级锁定"
            )
            if (prevMode == GuardMode.TEMP_DESKTOP_UNLOCKED) {
                Toast.makeText(this, "已自动重新开启管控锁定", Toast.LENGTH_SHORT).show()
            }
        }
        KioskController.syncEnforcementPolicies(this)
        KioskController.ensureActivityLockedIfGuardActive(this)

        val filter = IntentFilter(UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(tickReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(tickReceiver, filter)
        }

        rebuildCategoryFilterBar()
        uiHandler.removeCallbacks(periodicRefresh)
        uiHandler.post(periodicRefresh)
        refreshCards()
    }

    override fun onPause() {
        uiHandler.removeCallbacks(periodicRefresh)
        runCatching { unregisterReceiver(tickReceiver) }
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::gridLayoutManager.isInitialized) {
            gridLayoutManager.spanCount = computeGridSpanCount()
            adapter.notifyDataSetChanged()
        }
    }

    private fun computeGridSpanCount(): Int {
        val cfg = resources.configuration
        val isTablet = cfg.smallestScreenWidthDp >= 600
        val isLandscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
        return when {
            isTablet && isLandscape -> 4
            isTablet -> 3
            isLandscape -> 3
            else -> 2
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNativeStatusBar()
    }

    private fun hideNativeStatusBar() {
        runCatching {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        }
    }

    private fun refreshIntegratedStatusHeader(today: LocalDate) {
        val weekday = when (today.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        tvHeaderDate.text = "${today.monthValue}月${today.dayOfMonth}日 $weekday"

        // Wi-Fi 状态
        val wifiConnected = runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
        ivStatusWifi.setColorFilter(
            ContextCompat.getColor(
                this,
                if (wifiConnected) R.color.ink_secondary else R.color.apple_red
            )
        )
        ivStatusWifi.alpha = if (wifiConnected) 1.0f else 0.45f

        // 电池电量与充电状态
        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else 100
        val batColor = ContextCompat.getColor(
            this,
            when {
                charging -> R.color.apple_green
                pct <= 20 -> R.color.apple_red
                else -> R.color.ink_secondary
            }
        )
        ivStatusBattery.setColorFilter(batColor)
        tvStatusBattery.setTextColor(batColor)
        tvStatusBattery.text = if (charging) "⚡$pct%" else "$pct%"
    }

    private data class AppleMenuAction(
        val title: String,
        val valueText: String? = null,
        val subtitle: String? = null,
        val valueColorRes: Int = R.color.ink_muted,
        val titleColorRes: Int = R.color.ink_primary,
        val onClick: () -> Unit
    )

    private fun showAppleMenuDialog(title: String, actions: List<AppleMenuAction>) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(0, dp(16), 0, dp(10))
        }

        val dialog = AlertDialog.Builder(this)
            .setView(card)
            .create()

        // 顶部标题栏 + 右上角极简关闭按钮
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(2), dp(16), dp(12))
        }
        header.addView(TextView(this).apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.ink_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.ink_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(header)

        // 顶部分割线
        card.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        actions.forEachIndexed { idx, act ->
            if (idx > 0) {
                card.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(22)
                    }
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(22), dp(15), dp(18), dp(15))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    act.onClick()
                }
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(this).apply {
                text = act.title
                textSize = 15.5f
                setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, act.titleColorRes))
            })
            if (!act.subtitle.isNullOrBlank()) {
                leftCol.addView(TextView(this).apply {
                    text = act.subtitle
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.ink_muted))
                    setPadding(0, dp(2), 0, 0)
                })
            }
            row.addView(leftCol)

            if (!act.valueText.isNullOrBlank()) {
                row.addView(TextView(this).apply {
                    text = act.valueText
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, act.valueColorRes))
                    setPadding(dp(10), 0, dp(4), 0)
                })
            }
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
            card.addView(row)
        }

        dialog.show()
        val maxMenuWidth = minOf(dp(380), (resources.displayMetrics.widthPixels * 0.90f).toInt())
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.28f)
            setLayout(maxMenuWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showParentQuickHubDialog() {
        val today = LocalDate.now()
        val singleFocus = store.getSingleAppFocus()
        val selectedCatName = selectedCategoryId?.let { store.getCategoryMap()[it]?.name } ?: "全部"
        val scenarioShort = store.describeActiveScenario(today)

        val actions = listOf(
            AppleMenuAction(
                title = "切换情景",
                valueText = scenarioShort,
                valueColorRes = R.color.brand_primary
            ) {
                verifyPinThen("切换情景") {
                    QuickPolicyDialogs.showSwitchScenarioDialog(this) {
                        rebuildCategoryFilterBar()
                        refreshCards()
                    }
                }
            },
            AppleMenuAction(
                title = "分类时长",
                valueText = selectedCatName
            ) {
                verifyPinThen("调整分类时长") {
                    QuickPolicyDialogs.showQuickCategoryRulesEntry(this, selectedCategoryId) {
                        rebuildCategoryFilterBar()
                        refreshCards()
                    }
                }
            },
            AppleMenuAction(
                title = "单应用专注",
                valueText = if (singleFocus.active) singleFocus.appLabel else "未开启",
                valueColorRes = if (singleFocus.active) R.color.apple_green else R.color.ink_muted
            ) {
                verifyPinThen("单应用专注") {
                    QuickPolicyDialogs.showQuickSingleAppFocusDialog(this) {
                        rebuildCategoryFilterBar()
                        refreshCards()
                    }
                }
            },
            if (store.isPermanentUnlocked) {
                AppleMenuAction(
                    title = "恢复桌面锁定",
                    valueText = "已解锁",
                    valueColorRes = R.color.apple_orange,
                    titleColorRes = R.color.brand_primary
                ) {
                    verifyPinThen("恢复桌面锁定") {
                        KioskController.setPermanentUnlocked(this, enabled = false)
                        KioskController.ensureActivityLockedIfGuardActive(this)
                        refreshCards()
                        Toast.makeText(this, "已恢复受控锁定", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                AppleMenuAction(
                    title = "返回原桌面",
                    valueText = "2 种模式"
                ) {
                    showReturnDesktopDialog()
                }
            }
        )

        showAppleMenuDialog("快捷控制", actions)
    }

    private fun rebuildCategoryFilterBar() {
        val categories = store.getCategories()
        if (selectedCategoryId != null && categories.none { it.id == selectedCategoryId }) {
            selectedCategoryId = null
        }

        llCategoryFilterContainer.removeAllViews()
        val activeText = ContextCompat.getColor(this, R.color.ink_primary)
        val normalText = ContextCompat.getColor(this, R.color.ink_secondary)

        fun addSegment(label: String, catId: String?) {
            val isSelected = selectedCategoryId == catId
            val chip = TextView(this).apply {
                text = label
                textSize = 14f
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(26, 10, 26, 10)
                setTextColor(if (isSelected) activeText else normalText)
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (isSelected) Color.WHITE else Color.TRANSPARENT)
                }
                elevation = if (isSelected) 2f else 0f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 2 }
                setOnClickListener {
                    selectedCategoryId = catId
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
            llCategoryFilterContainer.addView(chip)
        }

        addSegment("全部", null)
        categories.forEach { cat -> addSegment(cat.name, cat.id) }
    }

    private fun showReturnDesktopDialog() {
        showAppleMenuDialog(
            title = "返回原桌面",
            actions = listOf(
                AppleMenuAction(
                    title = "临时解锁",
                    subtitle = "下次打开本应用自动重锁"
                ) {
                    verifyPinThen("临时解锁回桌面") {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面", Toast.LENGTH_SHORT).show()
                    }
                },
                AppleMenuAction(
                    title = "永久解开",
                    subtitle = "暂停全部管控，可随时恢复",
                    titleColorRes = R.color.apple_red
                ) {
                    verifyPinThen("永久解开管控") {
                        KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = true)
                        Toast.makeText(this, "已永久解开管控", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        )
    }

    private fun refreshNowPlayingBar() {
        val snap = MediaControlNotificationListener.getActiveMediaSnapshot(this)
        if (snap == null) {
            llNowPlayingBar.visibility = View.GONE
            return
        }
        llNowPlayingBar.visibility = View.VISIBLE
        tvNowPlayingTitle.text = snap.title
        val statusPrefix = if (snap.isPlaying) "正在播放" else "已暂停"
        tvNowPlayingArtist.text = if (snap.artist.isNotBlank()) {
            "$statusPrefix · ${snap.artist}"
        } else {
            statusPrefix
        }
        btnMediaPlayPause.text = if (snap.isPlaying) "暂停" else "播放"
        viewMediaPulseDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                ContextCompat.getColor(
                    this@KidsLauncherActivity,
                    if (snap.isPlaying) R.color.apple_green else R.color.ink_muted
                )
            )
        }
    }

    private fun refreshCards() {
        val today = LocalDate.now()
        refreshIntegratedStatusHeader(today)
        refreshNowPlayingBar()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val hasUsagePerm = KioskController.hasUsageStatsPermission(this)
        val sleepCfg = store.getSleepSchedule()
        val inSleep = sleepCfg.isInSleepWindow(minuteOfDay) && store.sleepBypassUntilEpochSec <= nowEpoch
        val singleFocus = store.getSingleAppFocus()

        when {
            !hasUsagePerm -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "尚未开启「使用情况访问权限」，请前往家长设置完成初始化。"
                btnBannerAction.visibility = View.VISIBLE
                btnBannerAction.text = "去开启"
            }
            store.isPermanentUnlocked -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "当前处于「永久解开」状态，应用不限时且不锁桌面。"
                btnBannerAction.visibility = View.VISIBLE
                btnBannerAction.text = "重新开启管控"
            }
            singleFocus.active -> {
                llStatusBanner.visibility = View.VISIBLE
                val limitDesc = if (singleFocus.unlimitedDuringFocus) "本次不限时" else "按原规则计时"
                tvPermissionBanner.text = "单应用专注中：仅开放「${singleFocus.appLabel}」（$limitDesc）"
                btnBannerAction.visibility = View.GONE
            }
            inSleep -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "睡眠休息时段（${sleepCfg.formatDisplay()}）· 如需临时使用请点右上角「输入口令」"
                btnBannerAction.visibility = View.GONE
            }
            else -> {
                llStatusBanner.visibility = View.GONE
            }
        }

        val scenarioDesc = store.describeActiveScenario(today)
        tvHeaderSubtitle.text = when {
            store.isPermanentUnlocked -> "已暂停管控"
            singleFocus.active -> "单应用专注 · ${singleFocus.appLabel}"
            else -> scenarioDesc
        }
        tvParentHubLabel.text = if (store.isPermanentUnlocked) "已解锁" else "家长"

        val categoryList = store.getCategories()
        val categoryMap = categoryList.associateBy { it.id }
        val fallbackCategory = categoryList.first()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val pm = packageManager
        val states = store.getAllStates()
        val allRules = store.getAllRules()

        val sourceRules: List<AppRule> = if (singleFocus.active && singleFocus.packageName.isNotBlank() && !store.isPermanentUnlocked) {
            val existing = allRules[singleFocus.packageName]
            listOf(
                existing?.copy(allowedInLauncher = true) ?: AppRule(
                    packageName = singleFocus.packageName,
                    appLabel = singleFocus.appLabel,
                    allowedInLauncher = true,
                    categoryId = fallbackCategory.id
                )
            )
        } else {
            allRules.values
                .filter { it.allowedInLauncher && !it.hiddenFromLauncher && it.packageName != packageName }
                .filter { selectedCategoryId == null || it.categoryId == selectedCategoryId }
        }

        val items = sourceRules
            .mapNotNull { rule ->
                val launchIntent = pm.getLaunchIntentForPackage(rule.packageName) ?: return@mapNotNull null
                val appInfo = runCatching { pm.getApplicationInfo(rule.packageName, 0) }.getOrNull()
                    ?: return@mapNotNull null
                val cat = categoryMap[rule.categoryId] ?: fallbackCategory
                val effSchedule = if (singleFocus.active && rule.packageName == singleFocus.packageName && singleFocus.unlimitedDuringFocus) {
                    ScheduleRule.unlimited()
                } else {
                    rule.resolveEffectiveRule(cat, activeScenario, today, rewardOv)
                }
                val (_, eval) = store.evaluateApp(
                    rule = rule,
                    category = cat,
                    states = states,
                    nowEpochSec = nowEpoch,
                    today = today,
                    minuteOfDay = minuteOfDay,
                    isForegroundTick = false,
                    deltaSec = 0
                )
                KidCardUiModel(
                    rule = rule,
                    category = cat,
                    effectiveSchedule = effSchedule,
                    state = eval.updatedState,
                    isAllowedNow = eval.isAllowedNow,
                    blockReason = eval.blockReason,
                    effectiveRemainingSec = eval.effectiveRemainingSec,
                    icon = appInfo.loadIcon(pm),
                    launchIntent = launchIntent
                )
            }
            .sortedWith(
                compareBy<KidCardUiModel>({ it.category.sortOrder }, { !it.isAllowedNow }, { it.rule.appLabel })
            )

        val displayRows = buildList<LauncherRow> {
            val useCategorySections = selectedCategoryId == null &&
                !(singleFocus.active && !store.isPermanentUnlocked)
            if (useCategorySections) {
                val grouped = items.groupBy { it.category.id }
                categoryList.forEach { cat ->
                    val catItems = grouped[cat.id].orEmpty()
                    if (catItems.isNotEmpty()) {
                        add(LauncherRow.CategoryHeader(cat, catItems.size))
                        catItems.forEach { add(LauncherRow.AppCard(it)) }
                    }
                }
                val knownCatIds = categoryList.map { it.id }.toSet()
                items.filter { it.category.id !in knownCatIds }.forEach { add(LauncherRow.AppCard(it)) }
            } else {
                items.forEach { add(LauncherRow.AppCard(it)) }
            }
        }

        adapter.submitRows(displayRows)
        tvEmptyHint.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        rvKidApps.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun onAppCardClicked(item: KidCardUiModel) {
        if (!item.isAllowedNow && !store.isPermanentUnlocked) {
            showTotpUnlockDialog(item.rule)
            return
        }

        KioskController.syncEnforcementPolicies(this)

        runCatching {
            item.launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (KioskController.isDeviceOwner(this) && store.isKioskLockedMode) {
                val opts = ActivityOptions.makeBasic()
                opts.setLockTaskEnabled(true)
                startActivity(item.launchIntent, opts.toBundle())
            } else {
                startActivity(item.launchIntent)
            }
        }.onFailure {
            Toast.makeText(this, "暂时无法启动 ${item.rule.appLabel}，请稍后重试", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTotpUnlockDialog(targetRule: AppRule?) {
        val input = EditText(this).apply {
            hint = "输入 6 位离线口令"
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 18f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 12)
            addView(input)
        }

        val title = if (targetRule != null) "「${targetRule.appLabel}」临时申请" else "输入 6 位临时口令"
        val msg = "支持单次放行（+10/15/20/30分）、临时跳过睡眠、切换情景或调整今日娱乐时长。"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setView(container)
            .setPositiveButton("验证执行") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                val nowEpoch = System.currentTimeMillis() / 1000L
                val today = LocalDate.now()
                val nowTime = LocalTime.now()
                when (val outcome = store.verifyAndConsumeTotpAction(code, nowEpoch)) {
                    is TotpVerifyOutcome.LockedOut -> {
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.TOTP_FAIL,
                            "离线口令连续失败已锁定",
                            "入口：${targetRule?.appLabel ?: "主桌面临时申请"}（剩余冷却 ${outcome.remainingSec} 秒）",
                            targetRule?.packageName.orEmpty()
                        )
                        Toast.makeText(this, "连续输错次数过多，请 ${outcome.remainingSec} 秒后再试", Toast.LENGTH_LONG).show()
                    }
                    is TotpVerifyOutcome.Invalid -> {
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.TOTP_FAIL,
                            "离线口令验证失败",
                            "入口：${targetRule?.appLabel ?: "主桌面临时申请"}（输入无效或已重放）",
                            targetRule?.packageName.orEmpty()
                        )
                        Toast.makeText(this, "口令无效或已使用过", Toast.LENGTH_SHORT).show()
                    }
                    is TotpVerifyOutcome.Success -> {
                        val action = outcome.action
                        if (action is TotpAction.AppBonus) {
                            if (targetRule != null) {
                                store.grantTemporaryBonus(targetRule.packageName, action.minutes, nowEpoch, today)
                                AuditLogStore.get(this).logEvent(
                                    AuditEventType.TOTP_SUCCESS,
                                    "口令放行「${targetRule.appLabel}」+${action.minutes}分",
                                    "通过 6 位离线口令临时放行（同时绕过睡眠/冷却/日限额）",
                                    targetRule.packageName
                                )
                                KioskController.syncEnforcementPolicies(this)
                                refreshCards()
                                Toast.makeText(this, "已为「${targetRule.appLabel}」临时放行 ${action.minutes} 分钟", Toast.LENGTH_LONG).show()
                            } else {
                                showPickAppForBonusDialog(action.minutes, nowEpoch, today)
                            }
                        } else {
                            val resultText = store.applyGlobalTotpAction(action, nowEpoch, today, nowTime)
                            AuditLogStore.get(this).logEvent(
                                AuditEventType.TOTP_SUCCESS,
                                "离线指令生效：${action.displayLabel}",
                                resultText
                            )
                            KioskController.syncEnforcementPolicies(this)
                            refreshCards()
                            Toast.makeText(this, resultText, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPickAppForBonusDialog(minutes: Int, nowEpoch: Long, today: LocalDate) {
        val managed = store.getAllRules().values.filter { it.allowedInLauncher && it.packageName != packageName }
        if (managed.isEmpty()) {
            Toast.makeText(this, "尚未配置任何受控应用", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = managed.map { it.appLabel }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择要临时放行 $minutes 分钟的应用")
            .setItems(labels) { _, which ->
                val chosen = managed[which]
                store.grantTemporaryBonus(chosen.packageName, minutes, nowEpoch, today)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.TOTP_SUCCESS,
                    "口令放行「${chosen.appLabel}」+${minutes}分",
                    "从主桌面家长口令选择临时放行",
                    chosen.packageName
                )
                KioskController.syncEnforcementPolicies(this)
                refreshCards()
                Toast.makeText(this, "已为「${chosen.appLabel}」临时放行 $minutes 分钟", Toast.LENGTH_LONG).show()
            }
            .show()
    }

    private fun promptInitialPinSetup() {
        val input = EditText(this).apply {
            hint = "设置 4-8 位家长数字密码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 12)
            addView(input)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("欢迎使用 · 设置家长密码")
            .setMessage("请设置一个 4-8 位数字密码，用于管理应用时长与切回原桌面（进入设置后还可录入家长专属刷脸）。")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("保存并开始配置", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = input.text?.toString()?.trim().orEmpty()
                if (pin.length !in 4..8 || pin.any { !it.isDigit() }) {
                    Toast.makeText(this, "请输入 4 到 8 位纯数字密码", Toast.LENGTH_SHORT).show()
                } else {
                    store.setupOrUpdatePin(pin)
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_SUCCESS, "首次设置家长密码", "初始化完成并进入家长管理台")
                    dialog.dismiss()
                    startActivity(Intent(this, ParentDashboardActivity::class.java))
                }
            }
        }
        dialog.show()
    }

    /**
     * 若家长已录入离线人脸并开启刷脸，则优先唤起刷脸认证页（随时可点「改用密码验证」兜底）
     */
    private fun verifyPinThen(purpose: String, onVerified: () -> Unit) {
        if (!store.isPinConfigured()) {
            promptInitialPinSetup()
            return
        }
        if (ParentFaceStore.get(this).isReadyForFaceUnlock()) {
            pendingAuthPurpose = purpose
            pendingAuthCallback = onVerified
            val intent = Intent(this, FaceAuthActivity::class.java).apply {
                putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_VERIFY)
                putExtra(FaceAuthActivity.EXTRA_PURPOSE, purpose)
            }
            faceVerifyLauncher.launch(intent)
            return
        }
        showPinInputDialog(purpose, onVerified)
    }

    private fun showPinInputDialog(purpose: String, onVerified: () -> Unit) {
        val input = EditText(this).apply {
            hint = "输入家长数字密码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("验证家长身份")
            .setMessage("操作：$purpose")
            .setView(container)
            .setPositiveButton("确认") { _, _ ->
                val pin = input.text?.toString().orEmpty()
                if (store.verifyPin(pin)) {
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_SUCCESS, "家长密码验证通过", "用途：$purpose")
                    onVerified()
                } else {
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_FAIL, "家长密码输入错误", "用途：$purpose（输入长度 ${pin.length} 位）")
                    Toast.makeText(this, "家长密码错误", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private data class KidCardUiModel(
        val rule: AppRule,
        val category: CategoryConfig,
        val effectiveSchedule: ScheduleRule,
        val state: AppRuntimeState,
        val isAllowedNow: Boolean,
        val blockReason: BlockReason?,
        val effectiveRemainingSec: Int?,
        val icon: android.graphics.drawable.Drawable,
        val launchIntent: Intent
    )

    private sealed class LauncherRow {
        data class CategoryHeader(val category: CategoryConfig, val count: Int) : LauncherRow()
        data class AppCard(val model: KidCardUiModel) : LauncherRow()
    }

    private inner class KidAppGridAdapter(
        private val onClick: (KidCardUiModel) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val rows = mutableListOf<LauncherRow>()
        private val grayFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

        fun submitRows(newRows: List<LauncherRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        fun isHeaderPosition(position: Int): Boolean {
            return position in rows.indices && rows[position] is LauncherRow.CategoryHeader
        }

        override fun getItemViewType(position: Int): Int {
            return when (rows[position]) {
                is LauncherRow.CategoryHeader -> VIEW_TYPE_HEADER
                is LauncherRow.AppCard -> VIEW_TYPE_CARD
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == VIEW_TYPE_HEADER) {
                val density = parent.context.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()
                val headerRow = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(dp(10), dp(18), dp(10), dp(8))
                }
                val dot = View(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(8) }
                }
                val tvTitle = TextView(parent.context).apply {
                    textSize = 15.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(parent.context, R.color.ink_primary))
                }
                val tvCount = TextView(parent.context).apply {
                    textSize = 12.5f
                    setTextColor(ContextCompat.getColor(parent.context, R.color.ink_muted))
                    setPadding(dp(8), 0, 0, 0)
                }
                headerRow.addView(dot)
                headerRow.addView(tvTitle)
                headerRow.addView(tvCount)
                return HeaderVH(headerRow, dot, tvTitle, tvCount)
            }
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_kid_app_card, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is LauncherRow.CategoryHeader -> {
                    val h = holder as HeaderVH
                    val palette = row.category.palette
                    h.dot.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(palette.textHex))
                    }
                    h.tvTitle.text = row.category.name
                    h.tvCount.text = "${row.count} 个应用"
                }
                is LauncherRow.AppCard -> bindCard(holder as VH, row.model)
            }
        }

        private fun bindCard(holder: VH, item: KidCardUiModel) {
            holder.tvAppName.text = item.rule.appLabel
            holder.ivAppIcon.setImageDrawable(item.icon)

            val effectivelyOpen = item.isAllowedNow || store.isPermanentUnlocked
            holder.ivAppIcon.colorFilter = if (effectivelyOpen) null else grayFilter
            holder.cardRoot.alpha = if (effectivelyOpen) 1.0f else 0.68f

            val palette = item.category.palette
            val dotColor = if (effectivelyOpen) {
                Color.parseColor(palette.textHex)
            } else {
                ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_red)
            }
            holder.viewCategoryDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            holder.tvCategoryBadge.text = when {
                effectivelyOpen -> item.category.name
                item.blockReason is BlockReason.SleepTime -> "睡眠中"
                else -> "休息中"
            }

            val totalCapSec = when {
                item.effectiveSchedule.singleSessionLimitSec > 0 -> item.effectiveSchedule.singleSessionLimitSec
                item.effectiveSchedule.dailyQuotaSec > 0 -> item.effectiveSchedule.dailyQuotaSec
                else -> 0
            }
            if (!effectivelyOpen) {
                holder.flProgressTrack.visibility = View.VISIBLE
                holder.viewProgressFill.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_red))
                }
                holder.flProgressTrack.post {
                    val lp = holder.viewProgressFill.layoutParams
                    lp.width = (holder.flProgressTrack.width * 0.12f).toInt().coerceAtLeast(8)
                    holder.viewProgressFill.layoutParams = lp
                }
            } else if (totalCapSec > 0 && item.effectiveRemainingSec != null) {
                val ratio = (item.effectiveRemainingSec.toFloat() / totalCapSec.toFloat()).coerceIn(0.06f, 1f)
                val barColor = when {
                    ratio <= 0.2f -> ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_orange)
                    else -> Color.parseColor(palette.textHex)
                }
                holder.flProgressTrack.visibility = View.VISIBLE
                holder.viewProgressFill.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(barColor)
                }
                holder.flProgressTrack.post {
                    val lp = holder.viewProgressFill.layoutParams
                    lp.width = (holder.flProgressTrack.width * ratio).toInt().coerceAtLeast(8)
                    holder.viewProgressFill.layoutParams = lp
                }
            } else {
                holder.flProgressTrack.visibility = View.INVISIBLE
            }

            holder.tvPrimaryStatus.text = if (effectivelyOpen) {
                val dailyQuota = item.effectiveSchedule.dailyQuotaSec
                when {
                    item.effectiveRemainingSec != null && dailyQuota > 0 ->
                        "剩 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)} · 今日 ${item.state.todayUsedSec / 60}/${dailyQuota / 60}分"
                    item.effectiveRemainingSec != null ->
                        "本次剩 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)}"
                    else ->
                        "自由专注 · 今日 ${item.state.todayUsedSec / 60}分"
                }
            } else {
                when (val r = item.blockReason) {
                    is BlockReason.SleepTime -> "睡眠时段 ${r.windowDesc}"
                    is BlockReason.InCooldown -> "冷却剩 ${TimeFormatters.formatRemainShort(r.remainingCooldownSec)}"
                    is BlockReason.DailyQuotaExhausted -> "今日额度已用满"
                    is BlockReason.OutsideTimeWindow -> "开放 ${r.allowedDesc}"
                    else -> "当前暂不可用"
                }
            }

            holder.cardRoot.setOnClickListener { onClick(item) }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cardRoot: View = view.findViewById(R.id.cardRoot)
            val viewCategoryDot: View = view.findViewById(R.id.viewCategoryDot)
            val tvCategoryBadge: TextView = view.findViewById(R.id.tvCategoryBadge)
            val ivAppIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvAppName: TextView = view.findViewById(R.id.tvAppName)
            val flProgressTrack: FrameLayout = view.findViewById(R.id.flProgressTrack)
            val viewProgressFill: View = view.findViewById(R.id.viewProgressFill)
            val tvPrimaryStatus: TextView = view.findViewById(R.id.tvPrimaryStatus)
        }

        inner class HeaderVH(
            view: View,
            val dot: View,
            val tvTitle: TextView,
            val tvCount: TextView
        ) : RecyclerView.ViewHolder(view)
    }

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_CARD = 1
    }
}
