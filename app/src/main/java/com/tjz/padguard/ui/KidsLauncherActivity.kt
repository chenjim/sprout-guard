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
import com.tjz.padguard.policy.SpecialScenario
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
    private lateinit var llNowPlayingBar: LinearLayout
    private lateinit var viewMediaPulseDot: View
    private lateinit var tvNowPlayingTitle: TextView
    private lateinit var tvNowPlayingArtist: TextView
    private lateinit var btnMediaPlayPause: TextView

    // 主页 Apple 风格限制遮罩层
    private lateinit var flBlockMaskOverlay: FrameLayout
    private lateinit var ivMaskIcon: ImageView
    private lateinit var tvMaskBadge: TextView
    private lateinit var tvMaskTitle: TextView
    private lateinit var tvMaskCountdown: TextView
    private lateinit var llMaskInfoBox: LinearLayout
    private lateinit var tvMaskScenario: TextView
    private lateinit var tvMaskCategoryQuota: TextView
    private lateinit var tvMaskStatusDetail: TextView
    private lateinit var btnMaskEnterPin: TextView
    private lateinit var btnMaskDismiss: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var selectedCategoryId: String? = null
    private lateinit var gridLayoutManager: GridLayoutManager
    private lateinit var adapter: KidAppGridAdapter

    // 当前遮罩绑定的受限应用
    private var activeMaskPkg: String? = null
    private var activeMaskFallbackLabel: String = ""
    private var activeMaskFallbackReason: String = ""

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
            override fun handleOnBackPressed() {
                if (flBlockMaskOverlay.visibility == View.VISIBLE) {
                    hideBlockMask()
                }
            }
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
        llNowPlayingBar = findViewById(R.id.llNowPlayingBar)
        viewMediaPulseDot = findViewById(R.id.viewMediaPulseDot)
        tvNowPlayingTitle = findViewById(R.id.tvNowPlayingTitle)
        tvNowPlayingArtist = findViewById(R.id.tvNowPlayingArtist)
        btnMediaPlayPause = findViewById(R.id.btnMediaPlayPause)

        flBlockMaskOverlay = findViewById(R.id.flBlockMaskOverlay)
        ivMaskIcon = findViewById(R.id.ivMaskIcon)
        tvMaskBadge = findViewById(R.id.tvMaskBadge)
        tvMaskTitle = findViewById(R.id.tvMaskTitle)
        tvMaskCountdown = findViewById(R.id.tvMaskCountdown)
        llMaskInfoBox = findViewById(R.id.llMaskInfoBox)
        tvMaskScenario = findViewById(R.id.tvMaskScenario)
        tvMaskCategoryQuota = findViewById(R.id.tvMaskCategoryQuota)
        tvMaskStatusDetail = findViewById(R.id.tvMaskStatusDetail)
        btnMaskEnterPin = findViewById(R.id.btnMaskEnterPin)
        btnMaskDismiss = findViewById(R.id.btnMaskDismiss)

        styleMaskViews()

        flBlockMaskOverlay.setOnClickListener { hideBlockMask() }
        btnMaskDismiss.setOnClickListener { hideBlockMask() }
        btnMaskEnterPin.setOnClickListener {
            val targetRule = activeMaskPkg?.let { store.getAllRules()[it] }
            showTotpUnlockDialog(targetRule)
        }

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

        findViewById<View>(R.id.btnQuickHub).setOnClickListener {
            showParentQuickHubDialog()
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

        handleMaskIntentIfPresent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMaskIntentIfPresent(intent)
    }

    private fun handleMaskIntentIfPresent(intent: Intent?) {
        val pkg = intent?.getStringExtra(EXTRA_MASK_PACKAGE)?.takeIf { it.isNotBlank() } ?: return
        val label = intent.getStringExtra(EXTRA_MASK_LABEL).orEmpty()
        val reason = intent.getStringExtra(EXTRA_MASK_REASON).orEmpty()
        intent.removeExtra(EXTRA_MASK_PACKAGE)
        intent.removeExtra(EXTRA_MASK_LABEL)
        intent.removeExtra(EXTRA_MASK_REASON)
        openBlockMask(pkg, label, reason)
    }

    private fun styleMaskViews() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        llMaskInfoBox.background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.bg_canvas))
        }
        btnMaskEnterPin.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.bg_segment_track))
        }
        btnMaskDismiss.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.brand_primary))
        }
    }

    private fun openBlockMask(pkg: String, fallbackLabel: String, fallbackReason: String) {
        activeMaskPkg = pkg
        activeMaskFallbackLabel = fallbackLabel
        activeMaskFallbackReason = fallbackReason
        flBlockMaskOverlay.visibility = View.VISIBLE
        refreshBlockMaskIfVisible()
    }

    private fun hideBlockMask() {
        activeMaskPkg = null
        flBlockMaskOverlay.visibility = View.GONE
    }

    private fun refreshBlockMaskIfVisible() {
        val pkg = activeMaskPkg
        if (pkg == null || flBlockMaskOverlay.visibility != View.VISIBLE) return

        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val allRules = store.getAllRules()
        val states = store.getAllStates()
        val categoryMap = store.getCategoryMap()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val rule = allRules[pkg]
        val cat = rule?.let { categoryMap[it.categoryId] }
        val appLabel = rule?.appLabel?.ifBlank { activeMaskFallbackLabel }
            ?: activeMaskFallbackLabel.ifBlank { pkg }

        val iconDrawable = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
        if (iconDrawable != null) {
            ivMaskIcon.setImageDrawable(iconDrawable)
        } else {
            ivMaskIcon.setImageResource(R.drawable.ic_shield_logo)
        }

        val evalPair = if (rule != null) {
            store.evaluateApp(
                rule = rule,
                category = cat,
                states = states,
                nowEpochSec = nowEpoch,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
        } else null

        if (evalPair != null && evalPair.second.isAllowedNow) {
            hideBlockMask()
            return
        }

        val reason = evalPair?.second?.blockReason
        val effSchedule = rule?.resolveEffectiveRule(cat, activeScenario, today, rewardOv)
        val state = evalPair?.second?.updatedState

        val badgeText: String
        val badgeColorRes: Int
        val badgeBgColor: Int
        val countdownText: String?
        val statusDetail: String

        when (reason) {
            is BlockReason.InCooldown -> {
                badgeText = "冷却休息中"
                badgeColorRes = R.color.apple_orange
                badgeBgColor = Color.parseColor("#FFF3E0")
                countdownText = formatClockCountdown(reason.remainingCooldownSec)
                statusDetail = if (effSchedule != null && effSchedule.singleSessionLimitSec > 0) {
                    "休息结束后可再使用 ${effSchedule.singleSessionLimitSec / 60} 分钟"
                } else {
                    "休息倒计时结束后自动恢复"
                }
            }
            is BlockReason.DailyQuotaExhausted -> {
                badgeText = "今日额度已用完"
                badgeColorRes = R.color.apple_red
                badgeBgColor = Color.parseColor("#FDECEB")
                countdownText = null
                statusDetail = "今日累计已满 ${reason.quotaSec / 60} 分钟，明天 00:00 重置"
            }
            is BlockReason.SleepTime -> {
                badgeText = "睡眠保护时段"
                badgeColorRes = R.color.apple_indigo
                badgeBgColor = Color.parseColor("#EEF0FF")
                countdownText = null
                statusDetail = "睡眠时段 ${reason.windowDesc}，早点休息吧"
            }
            is BlockReason.OutsideTimeWindow -> {
                badgeText = "非开放时段"
                badgeColorRes = R.color.brand_primary
                badgeBgColor = Color.parseColor("#E5F1FF")
                countdownText = null
                statusDetail = "允许开放时段：${reason.allowedDesc}"
            }
            is BlockReason.SingleAppFocusOnly -> {
                badgeText = "单应用专注锁定"
                badgeColorRes = R.color.apple_green
                badgeBgColor = Color.parseColor("#E8F8ED")
                countdownText = null
                statusDetail = "当前仅开放「${reason.focusAppLabel}」"
            }
            else -> {
                badgeText = "暂未开放"
                badgeColorRes = R.color.ink_secondary
                badgeBgColor = Color.parseColor("#E5E5EA")
                countdownText = null
                statusDetail = activeMaskFallbackReason.ifBlank { "当前应用暂不可用" }
            }
        }

        val density = resources.displayMetrics.density
        tvMaskBadge.text = badgeText
        tvMaskBadge.setTextColor(ContextCompat.getColor(this, badgeColorRes))
        tvMaskBadge.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(badgeBgColor)
        }
        tvMaskTitle.text = "「$appLabel」暂不可用"

        if (countdownText != null) {
            tvMaskCountdown.visibility = View.VISIBLE
            tvMaskCountdown.text = countdownText
            tvMaskCountdown.setTextColor(ContextCompat.getColor(this, badgeColorRes))
        } else {
            tvMaskCountdown.visibility = View.GONE
        }

        tvMaskScenario.text = store.describeActiveScenario(today)
        tvMaskStatusDetail.text = statusDetail

        val catName = cat?.name ?: "未分组"
        val usedMin = (state?.todayUsedSec ?: 0) / 60
        val quotaSec = effSchedule?.dailyQuotaSec ?: 0
        tvMaskCategoryQuota.text = when {
            effSchedule == null -> catName
            effSchedule.isCompletelyUnlimited -> "$catName · 无限制"
            quotaSec > 0 -> {
                val remainMin = ((quotaSec - (state?.todayUsedSec ?: 0)).coerceAtLeast(0)) / 60
                "$catName · 已用 ${usedMin}分 / 剩 ${remainMin}分"
            }
            else -> "$catName · 今日已用 ${usedMin}分"
        }
    }

    private fun formatClockCountdown(sec: Int): String {
        val safe = sec.coerceAtLeast(0)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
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
        val iconRes: Int,
        val iconBgColorRes: Int,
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

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(16), dp(12))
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

        card.addView(View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        actions.forEachIndexed { idx, act ->
            if (idx > 0) {
                card.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(60)
                    }
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(16), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    act.onClick()
                }
            }

            // Apple iOS/iPadOS Settings 风格圆角图标徽章
            val iconBox = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                    marginEnd = dp(12)
                }
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(ContextCompat.getColor(this@KidsLauncherActivity, act.iconBgColorRes))
                }
            }
            iconBox.addView(ImageView(this).apply {
                setImageResource(act.iconRes)
                setColorFilter(Color.WHITE)
                layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
            })
            row.addView(iconBox)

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
                    textSize = 13.5f
                    setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, act.valueColorRes))
                    setPadding(dp(8), 0, dp(4), 0)
                })
            }
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
            card.addView(row)
        }

        dialog.show()
        val maxMenuWidth = minOf(dp(390), (resources.displayMetrics.widthPixels * 0.90f).toInt())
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
                title = "家长设置",
                iconRes = R.drawable.ic_parent_lock,
                iconBgColorRes = R.color.brand_primary,
                valueText = "完整配置"
            ) {
                verifyPinThen("进入家长设置") {
                    startActivity(Intent(this, ParentDashboardActivity::class.java))
                }
            },
            AppleMenuAction(
                title = "切换情景",
                iconRes = R.drawable.ic_menu_scenario,
                iconBgColorRes = R.color.apple_indigo,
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
                iconRes = R.drawable.ic_menu_timer,
                iconBgColorRes = R.color.apple_orange,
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
                iconRes = R.drawable.ic_menu_focus,
                iconBgColorRes = R.color.apple_green,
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
                    iconRes = R.drawable.ic_menu_home,
                    iconBgColorRes = R.color.apple_orange,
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
                    iconRes = R.drawable.ic_menu_home,
                    iconBgColorRes = R.color.ink_secondary,
                    valueText = "2 种模式"
                ) {
                    showReturnDesktopDialog()
                }
            }
        )

        showAppleMenuDialog("控制中心", actions)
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
                    iconRes = R.drawable.ic_menu_home,
                    iconBgColorRes = R.color.brand_primary,
                    subtitle = "下次打开本应用自动重锁"
                ) {
                    verifyPinThen("临时解锁回桌面") {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面", Toast.LENGTH_SHORT).show()
                    }
                },
                AppleMenuAction(
                    title = "永久解开",
                    iconRes = R.drawable.ic_parent_lock,
                    iconBgColorRes = R.color.apple_red,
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

    private fun buildCategoryUsageSummary(
        cat: CategoryConfig,
        catItems: List<KidCardUiModel>,
        states: Map<String, AppRuntimeState>,
        activeScenario: String,
        today: LocalDate,
        nowEpoch: Long,
        rewardOv: Int?
    ): Pair<String, Int> {
        val scheduleKey = SpecialScenario.resolveScheduleKey(activeScenario, today)
        val baseRule = cat.ruleForScenario(scheduleKey)
        val effQuotaSec = if (rewardOv != null && cat.id != CategoryConfig.ID_STUDY && cat.id != CategoryConfig.ID_AUDIO) {
            rewardOv.coerceAtLeast(0)
        } else {
            baseRule.dailyQuotaSec
        }

        if (baseRule.singleSessionLimitSec <= 0 && effQuotaSec <= 0 && baseRule.allowedWindows.isEmpty()) {
            val usedMin = catItems.sumOf { it.state.todayUsedSec } / 60
            return (if (usedMin > 0) "已用 ${usedMin}分 · 无限制" else "无限制") to R.color.apple_green
        }

        val todayKey = today.toString()
        val catState = if (cat.sharedTimingEnabled) {
            states[AppRuntimeState.categoryStateKey(cat.id)]?.takeIf { it.dateKey == todayKey }
        } else null

        val usedSec = catState?.todayUsedSec ?: catItems.sumOf { it.state.todayUsedSec }
        val usedMin = usedSec / 60

        val cdUntil = catState?.cooldownUntilEpochSec ?: 0L
        if (cdUntil > nowEpoch) {
            val cdRemain = TimeFormatters.formatRemainShort((cdUntil - nowEpoch).toInt())
            return "冷却中 剩 $cdRemain" to R.color.apple_orange
        }

        if (effQuotaSec > 0) {
            val remainSec = (effQuotaSec - usedSec).coerceAtLeast(0)
            if (remainSec <= 0) {
                return "已用 ${usedMin}分 · 今日已用完" to R.color.apple_red
            }
            val remainMin = (remainSec + 59) / 60
            return "已用 ${usedMin}分 · 剩 ${remainMin}分" to R.color.ink_secondary
        }

        return "已用 ${usedMin}分 · 单次 ${baseRule.singleSessionLimitSec / 60}分" to R.color.ink_secondary
    }

    private fun refreshCards() {
        val today = LocalDate.now()
        refreshIntegratedStatusHeader(today)
        refreshNowPlayingBar()
        refreshBlockMaskIfVisible()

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
                btnBannerAction.text = "恢复管控"
            }
            singleFocus.active -> {
                llStatusBanner.visibility = View.VISIBLE
                val limitDesc = if (singleFocus.unlimitedDuringFocus) "本次不限时" else "按原规则计时"
                tvPermissionBanner.text = "单应用专注中：仅开放「${singleFocus.appLabel}」（$limitDesc）"
                btnBannerAction.visibility = View.GONE
            }
            inSleep -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "睡眠休息时段（${sleepCfg.formatDisplay()}）· 点应用可输入 6 位口令临时放行"
                btnBannerAction.visibility = View.GONE
            }
            else -> {
                llStatusBanner.visibility = View.GONE
            }
        }

        val scenarioDesc = store.describeActiveScenario(today)
        tvHeaderSubtitle.text = when {
            store.isPermanentUnlocked -> "已解锁"
            singleFocus.active -> "专注 · ${singleFocus.appLabel}"
            else -> scenarioDesc
        }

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
            val showSections = !(singleFocus.active && !store.isPermanentUnlocked)
            if (showSections) {
                val grouped = items.groupBy { it.category.id }
                val targetCats = if (selectedCategoryId == null) {
                    categoryList
                } else {
                    categoryList.filter { it.id == selectedCategoryId }
                }
                targetCats.forEach { cat ->
                    val catItems = grouped[cat.id].orEmpty()
                    if (catItems.isNotEmpty()) {
                        val (usageText, usageColorRes) = buildCategoryUsageSummary(
                            cat = cat,
                            catItems = catItems,
                            states = states,
                            activeScenario = activeScenario,
                            today = today,
                            nowEpoch = nowEpoch,
                            rewardOv = rewardOv
                        )
                        add(LauncherRow.CategoryHeader(cat, catItems.size, usageText, usageColorRes))
                        catItems.forEach { add(LauncherRow.AppCard(it)) }
                    }
                }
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
            openBlockMask(item.rule.packageName, item.rule.appLabel, "")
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
        val title = if (targetRule != null) "「${targetRule.appLabel}」输入口令" else "输入 6 位口令"
        val subtitle = "支持 +10/15/20/30 分放行、跳过睡眠或切换情景"

        ApplePinDialog.show(
            context = this,
            title = title,
            subtitle = subtitle,
            fixedLength = 6,
            maskDigits = false
        ) { code, dismiss, showError ->
            val nowEpoch = System.currentTimeMillis() / 1000L
            val today = LocalDate.now()
            val nowTime = LocalTime.now()
            when (val outcome = store.verifyAndConsumeTotpAction(code, nowEpoch)) {
                is TotpVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.TOTP_FAIL,
                        "离线口令连续失败已锁定",
                        "入口：${targetRule?.appLabel ?: "限制遮罩"}（剩余冷却 ${outcome.remainingSec} 秒）",
                        targetRule?.packageName.orEmpty()
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is TotpVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.TOTP_FAIL,
                        "离线口令验证失败",
                        "入口：${targetRule?.appLabel ?: "限制遮罩"}（输入无效或已使用）",
                        targetRule?.packageName.orEmpty()
                    )
                    showError("口令无效或已使用过")
                }
                is TotpVerifyOutcome.Success -> {
                    dismiss()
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
                            hideBlockMask()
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
                        hideBlockMask()
                        refreshCards()
                        Toast.makeText(this, resultText, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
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
                    "从限制遮罩口令选择临时放行",
                    chosen.packageName
                )
                KioskController.syncEnforcementPolicies(this)
                hideBlockMask()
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
            .setMessage("请设置一个 4-8 位数字密码，用于进入家长设置与解锁（进入设置后可录入多位家长离线刷脸）。")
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
        ApplePinDialog.show(
            context = this,
            title = "验证家长身份",
            subtitle = "操作：$purpose",
            fixedLength = 6,
            maskDigits = true,
            minLength = 4,
            maxLength = 8
        ) { pin, dismiss, showError ->
            if (store.verifyPin(pin)) {
                AuditLogStore.get(this).logEvent(AuditEventType.PIN_SUCCESS, "家长密码验证通过", "用途：$purpose")
                dismiss()
                onVerified()
            } else {
                AuditLogStore.get(this).logEvent(AuditEventType.PIN_FAIL, "家长密码输入错误", "用途：$purpose（输入长度 ${pin.length} 位）")
                showError("家长密码错误，请重试")
            }
        }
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
        data class CategoryHeader(
            val category: CategoryConfig,
            val count: Int,
            val usageSummary: String,
            val usageColorRes: Int
        ) : LauncherRow()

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
                    setPadding(dp(6), 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvUsage = TextView(parent.context).apply {
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                }
                headerRow.addView(dot)
                headerRow.addView(tvTitle)
                headerRow.addView(tvCount)
                headerRow.addView(tvUsage)
                return HeaderVH(headerRow, dot, tvTitle, tvCount, tvUsage)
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
                    h.tvCount.text = "${row.count}"
                    h.tvUsage.text = row.usageSummary
                    val usageColor = ContextCompat.getColor(this@KidsLauncherActivity, row.usageColorRes)
                    h.tvUsage.setTextColor(usageColor)
                    h.tvUsage.background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(Color.WHITE)
                    }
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
            val tvCount: TextView,
            val tvUsage: TextView
        ) : RecyclerView.ViewHolder(view)
    }

    companion object {
        const val EXTRA_MASK_PACKAGE = "extra_mask_package"
        const val EXTRA_MASK_LABEL = "extra_mask_label"
        const val EXTRA_MASK_REASON = "extra_mask_reason"

        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_CARD = 1
    }
}
