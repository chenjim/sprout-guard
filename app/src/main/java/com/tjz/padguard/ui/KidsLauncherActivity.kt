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
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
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
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.policy.TotpVerifyOutcome
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.security.TripleBackExitDetector
import com.tjz.padguard.security.VolumeComboEscapeDetector
import com.tjz.padguard.service.GuardAccessibilityService
import com.tjz.padguard.service.MediaControlNotificationListener
import com.tjz.padguard.service.UsageMonitorService
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

class KidsLauncherActivity : AppCompatActivity() {

    private lateinit var store: PolicyStore
    private lateinit var rvKidApps: RecyclerView
    private lateinit var llEmptyState: LinearLayout
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptyHint: TextView
    private lateinit var btnEmptySmartScan: TextView
    private lateinit var btnEmptyOpenParent: TextView
    private lateinit var tvHeaderDate: TextView
    private lateinit var tvHeaderSubtitle: TextView
    private lateinit var ivStatusWifi: ImageView
    private lateinit var ivStatusBattery: ImageView
    private lateinit var tvStatusBattery: TextView
    private lateinit var tvHeaderVersion: TextView
    private lateinit var llStatusBanner: LinearLayout
    private lateinit var tvPermissionBanner: TextView
    private lateinit var btnBannerAction: TextView
    private lateinit var llCategoryDropdownTrigger: LinearLayout
    private lateinit var viewSelectedCatDot: View
    private lateinit var tvSelectedCatLabel: TextView
    private lateinit var ivSelectedCatChevron: ImageView
    private lateinit var llChildSwitchPill: LinearLayout
    private lateinit var tvChildSwitchLabel: TextView
    private lateinit var llScenarioQuickPill: LinearLayout
    private var visibleFilterCategories: List<CategoryConfig> = emptyList()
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
    private val tripleBackExitDetector = TripleBackExitDetector(windowMs = 2500L)
    private val volumeEscapeDetector = VolumeComboEscapeDetector(VolumeComboEscapeDetector.DEFAULT_HOLD_MS)
    private val localEscapeTimer = Runnable {
        if (volumeEscapeDetector.checkTimerElapsed(SystemClock.elapsedRealtime())) {
            KioskController.launchEmergencyRecovery(this, "物理双音量键同时长按 5 秒触发紧急逃生")
        }
    }
    private var selectedCategoryId: String? = null
    private lateinit var gridLayoutManager: GridLayoutManager
    private lateinit var adapter: KidAppGridAdapter
    private val appIconCache = HashMap<String, Drawable>()

    // 当前遮罩绑定的受限应用
    private var activeMaskPkg: String? = null
    private var activeMaskFallbackLabel: String = ""
    private var activeMaskFallbackReason: String = ""
    private var activeMaskSourcePkg: String? = null
    private var activeMaskSourceLabel: String = ""

    // 桌面编辑模式状态（密码解锁进入，必须主动退出；锁屏立即退出、闲置 5 分钟自动退出）
    private var isEditMode: Boolean = false
    private var editModeLastActivityMs: Long = 0L
    private var activeEditDialog: AlertDialog? = null

    private val editScreenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && isEditMode) {
                exitEditMode(reason = "锁屏已自动退出编辑模式", showToast = false)
            }
        }
    }

    private var pendingAuthPurpose: String = ""
    private var pendingAuthCallback: (() -> Unit)? = null
    private var pendingPostResumeAction: (() -> Unit)? = null
    private var pendingLaunchPkgAfterChildIdentify: String? = null

    private val childIdentifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pendingPkg = pendingLaunchPkgAfterChildIdentify
        pendingLaunchPkgAfterChildIdentify = null
        when (result.resultCode) {
            RESULT_OK -> {
                val childId = result.data?.getStringExtra(FaceAuthActivity.EXTRA_MATCHED_CHILD_ID)?.trim().orEmpty()
                val childName = result.data?.getStringExtra(FaceAuthActivity.EXTRA_MATCHED_NAME)?.trim().orEmpty()
                if (childId.isNotEmpty()) {
                    applyActiveChildAndMaybeLaunch(childId, childName, pendingPkg)
                }
            }
            FaceAuthActivity.RESULT_FALLBACK_PARENT_ASSIST -> {
                val assistAction: () -> Unit = { showParentAssistSelectChildDialog(pendingPkg) }
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    assistAction.invoke()
                } else {
                    pendingPostResumeAction = assistAction
                }
            }
        }
    }

    private val faceVerifyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingAuthCallback
        val purpose = pendingAuthPurpose
        pendingAuthCallback = null
        pendingAuthPurpose = ""

        val nextAction: (() -> Unit)? = when (result.resultCode) {
            RESULT_OK -> callback
            FaceAuthActivity.RESULT_FALLBACK_PIN -> {
                if (callback != null) {
                    { showPinInputDialog(purpose, callback) }
                } else {
                    null
                }
            }
            else -> null
        }

        if (nextAction != null) {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                nextAction.invoke()
            } else {
                // ActivityResult 在 ON_START 派发、早于 onResume()；
                // 推迟到 onResume() 执行完 revokeParentSession() 后再签发新会话并执行回调
                pendingPostResumeAction = nextAction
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
            if (isEditMode && editModeLastActivityMs > 0L) {
                val idleMs = SystemClock.elapsedRealtime() - editModeLastActivityMs
                if (idleMs >= EDIT_MODE_IDLE_TIMEOUT_MS) {
                    exitEditMode(reason = "闲置 5 分钟无操作，已自动退出编辑模式", showToast = true)
                }
            }
            refreshCards()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_kids_launcher)

        findViewById<View?>(R.id.llLauncherContentRoot)?.let { contentRoot ->
            if (OemCompatibility.shouldKeepTransparentStatusBarOnLauncher(this)) {
                OemCompatibility.applySafeAreaPadding(contentRoot, applyTop = true, applyBottom = false)
            }
        }

        store = PolicyStore.get(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (flBlockMaskOverlay.visibility == View.VISIBLE) {
                    hideBlockMask()
                    tripleBackExitDetector.reset()
                    return
                }
                if (isEditMode) {
                    exitEditMode(reason = "已退出桌面编辑模式", showToast = true)
                    tripleBackExitDetector.reset()
                    return
                }
                when (tripleBackExitDetector.onBackPressed(SystemClock.elapsedRealtime())) {
                    TripleBackExitDetector.Outcome.SHOW_HINT -> {
                        Toast.makeText(
                            this@KidsLauncherActivity,
                            "再返回一次，验证家长身份退出青芽",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    TripleBackExitDetector.Outcome.TRIGGER_EXIT -> {
                        verifyPinThen("退出青芽并返回系统桌面") {
                            KioskController.switchToDesktopUnlockOnce(this@KidsLauncherActivity)
                        }
                    }
                    TripleBackExitDetector.Outcome.NONE -> Unit
                }
            }
        })

        rvKidApps = findViewById(R.id.rvKidApps)
        llEmptyState = findViewById(R.id.llEmptyState)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        btnEmptySmartScan = findViewById(R.id.btnEmptySmartScan)
        btnEmptyOpenParent = findViewById(R.id.btnEmptyOpenParent)

        btnEmptySmartScan.setOnClickListener {
            if (store.isPinConfigured()) {
                verifyPinThen("智能扫描本机常用应用") {
                    SmartAppScanDialog.show(this) {
                        rebuildCategoryFilterBar()
                        refreshCards()
                    }
                }
            } else {
                SmartAppScanDialog.show(this) {
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
        }

        btnEmptyOpenParent.setOnClickListener {
            if (store.isPinConfigured()) {
                verifyPinThen("进入家长设置") {
                    openParentPage(Intent(this, ParentDashboardActivity::class.java))
                }
            } else {
                promptInitialPinSetup()
            }
        }
        tvHeaderDate = findViewById(R.id.tvHeaderDate)
        tvHeaderSubtitle = findViewById(R.id.tvHeaderSubtitle)
        ivStatusWifi = findViewById(R.id.ivStatusWifi)
        ivStatusBattery = findViewById(R.id.ivStatusBattery)
        tvStatusBattery = findViewById(R.id.tvStatusBattery)
        tvHeaderVersion = findViewById(R.id.tvHeaderVersion)
        val (_, verName) = SilentApkUpdater(this).localVersionInfo()
        tvHeaderVersion.text = "v$verName"

        findViewById<View>(R.id.llHeaderTimeArea).setOnClickListener {
            launchLinkedClockApp()
        }
        findViewById<View>(R.id.btnDeviceControls).setOnClickListener {
            DeviceControlCenterDialog.show(this)
        }
        llStatusBanner = findViewById(R.id.llStatusBanner)
        tvPermissionBanner = findViewById(R.id.tvPermissionBanner)
        btnBannerAction = findViewById(R.id.btnBannerAction)
        llCategoryDropdownTrigger = findViewById(R.id.llCategoryDropdownTrigger)
        viewSelectedCatDot = findViewById(R.id.viewSelectedCatDot)
        tvSelectedCatLabel = findViewById(R.id.tvSelectedCatLabel)
        ivSelectedCatChevron = findViewById(R.id.ivSelectedCatChevron)
        llChildSwitchPill = findViewById(R.id.llChildSwitchPill)
        tvChildSwitchLabel = findViewById(R.id.tvChildSwitchLabel)
        llScenarioQuickPill = findViewById(R.id.llScenarioQuickPill)
        llCategoryDropdownTrigger.setOnClickListener {
            showCategoryDropdownMenu()
        }
        llChildSwitchPill.setOnClickListener {
            onChildSwitchPillClicked()
        }
        llScenarioQuickPill.setOnClickListener {
            QuickPolicyDialogs.showSwitchScenarioDialog(
                activity = this,
                requireAuth = { purpose, onVerified -> verifyPinThen(purpose, onVerified) }
            ) {
                rebuildCategoryFilterBar()
                refreshCards()
            }
        }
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
        btnMaskEnterPin.text = "申请临时解锁"
        btnMaskEnterPin.setOnClickListener {
            val targetPkg = activeMaskPkg
            if (store.isAnyChildFaceActionRequired() ||
                (targetPkg != null && store.isPackageBlockedForActiveChild(targetPkg))
            ) {
                val renewal = store.isChildFaceRenewalRequired()
                hideBlockMask()
                startChildFaceIdentify(pendingLaunchPkg = targetPkg, isRenewal = renewal)
                return@setOnClickListener
            }
            val targetRule = targetPkg?.let { store.getAllRules()[it] }
            val targetLabel = targetRule?.appLabel?.ifBlank { activeMaskFallbackLabel }
                ?: activeMaskFallbackLabel.ifBlank { "当前应用" }
            if (targetPkg.isNullOrBlank()) {
                if (store.offlineTotpEnabled) {
                    showTotpUnlockDialog(targetRule)
                } else {
                    hideBlockMask()
                }
                return@setOnClickListener
            }
            // 未在白名单的非开放应用（如 Gemini 跳转 Google）：支持家长验证后一键添加为隐形伴生依赖
            if (targetRule == null || !targetRule.allowedInLauncher) {
                handleCompanionDependencyUnlockFromMask(targetPkg, targetLabel)
                return@setOnClickListener
            }
            TempUnlockChoiceDialog.show(
                activity = this,
                packageName = targetPkg,
                appLabel = targetLabel,
                onParentFaceOrPinUnlock = {
                    verifyPinThen("临时放行「$targetLabel」") {
                        ParentTempUnlockDialog.show(this, targetPkg, targetLabel) { _, _ ->
                            hideBlockMask()
                            KioskController.syncEnforcementPolicies(this)
                            refreshCards()
                            val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg)
                            if (launchIntent != null) {
                                UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
                                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                runCatching { startActivity(launchIntent) }
                            }
                        }
                    }
                },
                onTotpCodeUnlock = {
                    showTotpUnlockDialog(targetRule)
                },
                onConfigureWeChat = {
                    verifyPinThen("配置微信申请通知") {
                        openParentPage(Intent(this, ParentDashboardActivity::class.java))
                    }
                },
                onRemoteApproved = {
                    hideBlockMask()
                    KioskController.syncEnforcementPolicies(this)
                    refreshCards()
                    val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg)
                    if (launchIntent != null) {
                        UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        runCatching { startActivity(launchIntent) }
                    }
                }
            )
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
        (rvKidApps.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        rvKidApps.itemAnimator = null
        adapter = KidAppGridAdapter(
            onClick = { item ->
                if (isEditMode) {
                    touchEditModeActivity()
                    openQuickEditAppDialog(item.rule)
                } else {
                    onAppCardClicked(item)
                }
            },
            onLongClick = { item ->
                if (!isEditMode) {
                    showAppLongPressMenu(item.rule.packageName, item.rule.appLabel)
                    true
                } else {
                    false
                }
            },
            onDeleteInEditMode = { item ->
                touchEditModeActivity()
                removeAppFromDesktopInEditMode(item.rule)
            },
            onAddToCategoryInEditMode = { cat ->
                touchEditModeActivity()
                openQuickAddAppsDialog(cat)
            }
        )
        rvKidApps.adapter = adapter

        findViewById<View>(R.id.btnQuickHub).setOnClickListener {
            showParentQuickHubDialog()
        }

        btnBannerAction.setOnClickListener {
            if (isEditMode) {
                exitEditMode(reason = "已退出桌面编辑模式", showToast = true)
            } else if (store.isDeviceFrozenEffective() && !store.isPermanentUnlocked) {
                EmergencyCallDialog.showCallDialog(this, store)
            } else if (store.isPermanentUnlocked) {
                KioskController.setPermanentUnlocked(this, enabled = false)
                KioskController.ensureActivityLockedIfGuardActive(this)
                refreshCards()
                Toast.makeText(this, "已重新开启受控锁定模式", Toast.LENGTH_SHORT).show()
            } else if (KioskController.resolveProtectionTier(this) == KioskController.ProtectionTier.NOT_READY) {
                if (store.isPinConfigured()) {
                    verifyPinThen("选择守护模式") {
                        openParentPage(Intent(this, GuardModeGuideActivity::class.java))
                    }
                } else {
                    promptInitialPinSetup()
                }
            } else {
                verifyPinThen("进入家长设置") {
                    openParentPage(Intent(this, ParentDashboardActivity::class.java))
                }
            }
        }

        val editScreenFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(editScreenOffReceiver, editScreenFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(editScreenOffReceiver, editScreenFilter)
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
        val sourcePkg = intent.getStringExtra(EXTRA_MASK_SOURCE_PACKAGE).orEmpty()
        val sourceLabel = intent.getStringExtra(EXTRA_MASK_SOURCE_LABEL).orEmpty()
        intent.removeExtra(EXTRA_MASK_PACKAGE)
        intent.removeExtra(EXTRA_MASK_LABEL)
        intent.removeExtra(EXTRA_MASK_REASON)
        intent.removeExtra(EXTRA_MASK_SOURCE_PACKAGE)
        intent.removeExtra(EXTRA_MASK_SOURCE_LABEL)
        openBlockMask(pkg, label, reason, sourcePkg, sourceLabel)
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
        btnEmptySmartScan.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.brand_primary))
        }
        btnEmptyOpenParent.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.bg_segment_track))
        }
    }

    private fun openBlockMask(
        pkg: String,
        fallbackLabel: String,
        fallbackReason: String,
        sourcePkg: String = "",
        sourceLabel: String = ""
    ) {
        activeMaskPkg = pkg
        activeMaskFallbackLabel = fallbackLabel
        activeMaskFallbackReason = fallbackReason
        activeMaskSourcePkg = sourcePkg.takeIf { it.isNotBlank() }
        activeMaskSourceLabel = sourceLabel
        flBlockMaskOverlay.visibility = View.VISIBLE
        refreshBlockMaskIfVisible()
    }

    private fun hideBlockMask() {
        activeMaskPkg = null
        activeMaskSourcePkg = null
        activeMaskSourceLabel = ""
        flBlockMaskOverlay.visibility = View.GONE
    }

    private fun handleCompanionDependencyUnlockFromMask(targetPkg: String, targetLabel: String) {
        val srcPkg = activeMaskSourcePkg?.takeIf { it.isNotBlank() && it != targetPkg }
        if (srcPkg != null) {
            val srcLabel = activeMaskSourceLabel.ifBlank { store.getAllRules()[srcPkg]?.appLabel ?: srcPkg }
            verifyPinThen("将「$targetLabel」设为「$srcLabel」的伴生依赖") {
                val added = store.addCompanionDependency(targetPkg, targetLabel, srcPkg)
                if (added) {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "添加伴生依赖「$targetLabel」",
                        "由「$srcLabel」跳转触发，已设为隐形伴生依赖（不在桌面显示，跟随主应用计时）",
                        targetPkg
                    )
                    KioskController.syncEnforcementPolicies(this)
                    hideBlockMask()
                    refreshCards()
                    Toast.makeText(
                        this,
                        "已将「$targetLabel」设为「$srcLabel」的伴生依赖（隐藏运行、跟随计时）",
                        Toast.LENGTH_LONG
                    ).show()
                    val relaunch = packageManager.getLaunchIntentForPackage(srcPkg)
                    if (relaunch != null) {
                        UsageMonitorService.notifyLauncherAppLaunched(this, srcPkg)
                        relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        if (KioskController.isDeviceOwner(this) && store.isKioskLockedMode) {
                            val opts = ActivityOptions.makeBasic()
                            opts.setLockTaskEnabled(true)
                            runCatching { startActivity(relaunch, opts.toBundle()) }
                        } else {
                            runCatching { startActivity(relaunch) }
                        }
                    }
                } else {
                    Toast.makeText(this, "无法绑定伴生依赖，请确认主应用已开放", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        // 未捕捉到来源应用时，家长验证后可手动指定它归属哪个桌面主应用作为伴生依赖
        val allowlisted = store.getAllRules().values
            .filter { it.allowedInLauncher && it.packageName != packageName && it.packageName != targetPkg }
            .sortedBy { it.appLabel.lowercase() }
        if (allowlisted.isEmpty()) {
            Toast.makeText(this, "请先在桌面添加至少一个主应用", Toast.LENGTH_SHORT).show()
            return
        }
        verifyPinThen("将「$targetLabel」设为伴生依赖") {
            val labels = allowlisted.map { "绑定到「${it.appLabel}」" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("选择「$targetLabel」所属的主应用")
                .setItems(labels) { _, idx ->
                    val chosen = allowlisted.getOrNull(idx) ?: return@setItems
                    if (store.addCompanionDependency(targetPkg, targetLabel, chosen.packageName)) {
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "添加伴生依赖「$targetLabel」",
                            "绑定至主应用「${chosen.appLabel}」（不在桌面显示，跟随主应用计时）",
                            targetPkg
                        )
                        KioskController.syncEnforcementPolicies(this)
                        hideBlockMask()
                        refreshCards()
                        Toast.makeText(
                            this,
                            "已将「$targetLabel」设为「${chosen.appLabel}」的伴生依赖",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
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
        val effSchedule = rule?.let { store.resolveEffectiveAppRuleForActiveChild(it, cat, activeScenario, today, rewardOv) }
        val state = evalPair?.second?.updatedState

        val badgeText: String
        val badgeColorRes: Int
        val badgeBgColor: Int
        val countdownText: String?
        val statusDetail: String

        when (reason) {
            is BlockReason.ChildFaceRequired -> {
                badgeText = "待刷脸认人"
                badgeColorRes = R.color.brand_primary
                badgeBgColor = Color.parseColor("#E5F1FF")
                countdownText = null
                statusDetail = "已开启多孩子独立计时，请先刷脸识别当前使用设备的是哪位小朋友"
            }
            is BlockReason.ChildFaceRenewalRequired -> {
                badgeText = "待眨眼续期"
                badgeColorRes = R.color.apple_orange
                badgeBgColor = Color.parseColor("#FFF3E0")
                countdownText = null
                statusDetail = "「${reason.childName}」已连续使用满 ${reason.renewalMinutes} 分钟，请眨眼确认当前使用者"
            }
            is BlockReason.ChildAppRestricted -> {
                badgeText = "当前账号未开放"
                badgeColorRes = R.color.ink_secondary
                badgeBgColor = Color.parseColor("#E5E5EA")
                countdownText = null
                statusDetail = "家长已将此应用对「${reason.childName}」设为隐藏禁用；如换其他孩子使用请点下方刷脸切换"
            }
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
            is BlockReason.SharedPoolExhausted -> {
                badgeText = "共享总池已满"
                badgeColorRes = R.color.apple_red
                badgeBgColor = Color.parseColor("#FDECEB")
                countdownText = null
                statusDetail = "「${reason.poolName}」今日合计已满 ${reason.limitSec / 60} 分钟，明天 00:00 重置"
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
            is BlockReason.HomeworkStudyOnly -> {
                badgeText = "写作业专注中"
                badgeColorRes = R.color.apple_green
                badgeBgColor = Color.parseColor("#E8F8ED")
                countdownText = null
                statusDetail = "写作业时间，当前仅开放「学习」类应用，其它应用已暂停"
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
                statusDetail = if (!activeMaskSourcePkg.isNullOrBlank()) {
                    val srcName = activeMaskSourceLabel.ifBlank { activeMaskSourcePkg.orEmpty() }
                    "由「$srcName」跳转触发，该应用未在白名单；家长可一键设为伴生依赖"
                } else {
                    activeMaskFallbackReason.ifBlank { "当前应用暂不可用" }
                }
            }
        }

        tvMaskBadge.text = badgeText
        tvMaskBadge.setTextColor(ContextCompat.getColor(this, badgeColorRes))
        tvMaskBadge.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(badgeBgColor)
        }
        tvMaskTitle.text = when (reason) {
            is BlockReason.ChildFaceRequired -> "请先识别使用人后再打开「$appLabel」"
            is BlockReason.ChildFaceRenewalRequired -> "请眨眼确认后再继续使用「$appLabel」"
            is BlockReason.ChildAppRestricted -> "「$appLabel」未对「${reason.childName}」开放"
            else -> "「$appLabel」暂不可用"
        }
        val isNotAllowlistedMask = rule == null || !rule.allowedInLauncher
        btnMaskEnterPin.text = when {
            reason is BlockReason.ChildFaceRequired -> "立即刷脸识别使用人"
            reason is BlockReason.ChildFaceRenewalRequired -> "眨眼复核继续使用"
            reason is BlockReason.ChildAppRestricted -> "刷脸切换使用人"
            isNotAllowlistedMask && !activeMaskSourcePkg.isNullOrBlank() -> {
                val srcName = activeMaskSourceLabel.ifBlank { activeMaskSourcePkg.orEmpty() }
                "设为「$srcName」伴生依赖（家长解锁）"
            }
            isNotAllowlistedMask -> "设为伴生依赖（家长解锁）"
            else -> "申请临时解锁"
        }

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
        if (KioskController.isRecentlyExitedToDesktop() &&
            (store.guardMode == GuardMode.TEMP_DESKTOP_UNLOCKED ||
                store.guardMode == GuardMode.PERMANENT_UNLOCKED)
        ) {
            pendingPostResumeAction = null
            moveTaskToBack(true)
            return
        }
        hideNativeStatusBar()
        if (!isEditMode) {
            KioskController.revokeParentSession()
        }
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
        UsageMonitorService.notifyOwnLauncherResumed(this)

        val filter = IntentFilter(UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(tickReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(tickReceiver, filter)
        }

        val desiredSpan = computeGridSpanCount()
        if (::gridLayoutManager.isInitialized && gridLayoutManager.spanCount != desiredSpan) {
            gridLayoutManager.spanCount = desiredSpan
            adapter.notifyDataSetChanged()
        }
        rebuildCategoryFilterBar()
        uiHandler.removeCallbacks(periodicRefresh)
        uiHandler.post(periodicRefresh)
        refreshCards()

        val postResumeAction = pendingPostResumeAction
        if (postResumeAction != null) {
            pendingPostResumeAction = null
            postResumeAction.invoke()
        }
    }

    override fun onPause() {
        uiHandler.removeCallbacks(periodicRefresh)
        uiHandler.removeCallbacks(localEscapeTimer)
        volumeEscapeDetector.reset()
        runCatching { unregisterReceiver(tickReceiver) }
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(editScreenOffReceiver) }
        runCatching { activeEditDialog?.dismiss() }
        activeEditDialog = null
        super.onDestroy()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isEditMode && ev.action == MotionEvent.ACTION_DOWN) {
            touchEditModeActivity()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun enterEditMode() {
        isEditMode = true
        editModeLastActivityMs = SystemClock.elapsedRealtime()
        ParentAuthSessionManager.global.grantSession(editModeLastActivityMs)
        hideBlockMask()
        AuditLogStore.get(this).logEvent(
            AuditEventType.POLICY_CHANGE,
            "进入桌面编辑模式",
            "家长验证通过，已开启桌面编辑模式（锁屏或闲置 5 分钟自动退出）"
        )
        rebuildCategoryFilterBar()
        refreshCards()
    }

    private fun touchEditModeActivity() {
        if (isEditMode) {
            editModeLastActivityMs = SystemClock.elapsedRealtime()
        }
    }

    private fun exitEditMode(reason: String, showToast: Boolean) {
        if (!isEditMode) return
        isEditMode = false
        editModeLastActivityMs = 0L
        runCatching { activeEditDialog?.dismiss() }
        activeEditDialog = null
        KioskController.revokeParentSession()
        KioskController.syncEnforcementPolicies(this)
        rebuildCategoryFilterBar()
        refreshCards()
        if (showToast && reason.isNotBlank()) {
            Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openQuickAddAppsDialog(category: CategoryConfig) {
        runCatching { activeEditDialog?.dismiss() }
        activeEditDialog = DesktopEditDialogs.showQuickAddAppsToCategoryDialog(
            activity = this,
            store = store,
            targetCategory = category,
            onInteraction = { touchEditModeActivity() },
            onChanged = {
                rebuildCategoryFilterBar()
                refreshCards()
            }
        )
    }

    private fun openQuickEditAppDialog(rule: AppRule) {
        runCatching { activeEditDialog?.dismiss() }
        activeEditDialog = DesktopEditDialogs.showQuickEditAppDialog(
            activity = this,
            store = store,
            rule = rule,
            onInteraction = { touchEditModeActivity() },
            onChanged = {
                rebuildCategoryFilterBar()
                refreshCards()
            }
        )
    }

    private fun removeAppFromDesktopInEditMode(rule: AppRule) {
        store.saveRule(rule.copy(allowedInLauncher = false))
        AuditLogStore.get(this).logEvent(
            AuditEventType.POLICY_CHANGE,
            "编辑桌面移出「${rule.appLabel}」",
            "已点击角标移出受控桌面",
            rule.packageName
        )
        KioskController.syncEnforcementPolicies(this)
        rebuildCategoryFilterBar()
        refreshCards()
        Toast.makeText(this, "已移出「${rule.appLabel}」", Toast.LENGTH_SHORT).show()
    }

    private fun showAppLongPressMenu(pkg: String, appLabel: String) {
        val options = arrayOf(
            "调整剩余时长（家长验证）",
            "应用卡死了？强制结束进程"
        )
        AlertDialog.Builder(this)
            .setTitle("「$appLabel」")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> verifyPinThen("调整「$appLabel」剩余时长") {
                        ParentTempUnlockDialog.showAdjustRemaining(this, pkg, appLabel) { _, _ ->
                            refreshCards()
                        }
                    }
                    1 -> showForceStopSingleAppDialog(pkg, appLabel)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showForceStopSingleAppDialog(pkg: String, appLabel: String) {
        AlertDialog.Builder(this)
            .setTitle("「$appLabel」卡死了？")
            .setMessage("强制结束该应用进程可解决白屏或无响应，不会丢失数据，也不会影响青芽守护。")
            .setPositiveButton("结束并重开") { _, _ ->
                val ok = KioskController.forceStopApp(this, pkg)
                if (ok) {
                    Toast.makeText(this, "已结束「$appLabel」，正在重新打开...", Toast.LENGTH_SHORT).show()
                    uiHandler.postDelayed({
                        val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                        if (launchIntent != null) {
                            UsageMonitorService.notifyLauncherAppLaunched(this, pkg)
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            if (KioskController.isDeviceOwner(this) && store.isKioskLockedMode) {
                                val opts = ActivityOptions.makeBasic()
                                opts.setLockTaskEnabled(true)
                                runCatching { startActivity(launchIntent, opts.toBundle()) }
                            } else {
                                runCatching { startActivity(launchIntent) }
                            }
                        }
                    }, 380L)
                } else {
                    Toast.makeText(this, "无法结束该受保护组件", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("仅结束进程") { _, _ ->
                val ok = KioskController.forceStopApp(this, pkg)
                Toast.makeText(
                    this,
                    if (ok) "已强制结束「$appLabel」" else "无法结束该受保护组件",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isUp = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        val isDown = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (isUp || isDown) {
            val now = SystemClock.elapsedRealtime()
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    val fired = volumeEscapeDetector.onKeyDown(isUp, isDown, now)
                    if (fired) {
                        uiHandler.removeCallbacks(localEscapeTimer)
                        KioskController.launchEmergencyRecovery(this, "物理双音量键同时长按 5 秒触发紧急逃生")
                    } else if (volumeEscapeDetector.isBothHeld()) {
                        uiHandler.removeCallbacks(localEscapeTimer)
                        uiHandler.postDelayed(localEscapeTimer, VolumeComboEscapeDetector.DEFAULT_HOLD_MS)
                    }
                }
                KeyEvent.ACTION_UP -> {
                    volumeEscapeDetector.onKeyUp(isUp, isDown)
                    uiHandler.removeCallbacks(localEscapeTimer)
                }
            }
        }
        return super.dispatchKeyEvent(event)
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
            isLandscape -> 4
            else -> store.phoneGridColumns
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNativeStatusBar()
    }

    private fun hideNativeStatusBar() {
        val hideNavBar = store.guardMode == GuardMode.LOCKED &&
            GuardAccessibilityService.isEdgeGestureReady(this)
        OemCompatibility.applyLauncherWindowPolicy(this, hideNavBar = hideNavBar)
    }

    private fun refreshIntegratedStatusHeader(today: LocalDate) {
        val weekday = when (today.dayOfWeek!!) {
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

    private fun showAppleMenuDialog(
        title: String,
        actions: List<AppleMenuAction>,
        headerContent: View? = null
    ) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val isPhone = OemCompatibility.isPhone(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(Color.WHITE)
            }
            if (isPhone) {
                setPadding(0, dp(10), 0, dp(22))
            } else {
                setPadding(0, dp(16), 0, dp(10))
            }
        }

        if (isPhone) {
            card.addView(View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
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

        if (headerContent != null) {
            card.addView(headerContent)
            card.addView(View(this).apply {
                setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }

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
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.32f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val maxMenuWidth = minOf(dp(390), (resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(maxMenuWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun launchLinkedClockApp() {
        if (!store.clockAppEnabled) return
        val clockPkg = store.resolveEffectiveClockPackage(this)
        if (clockPkg.isNullOrBlank()) {
            Toast.makeText(this, "未找到可用的时钟应用，可在家长设置中指定", Toast.LENGTH_SHORT).show()
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(clockPkg)
        if (launchIntent == null) {
            Toast.makeText(this, "无法打开时钟应用，可在家长设置中重新选择", Toast.LENGTH_SHORT).show()
            return
        }
        KioskController.syncEnforcementPolicies(this)
        runCatching {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (KioskController.isDeviceOwner(this) && store.isKioskLockedMode) {
                val opts = ActivityOptions.makeBasic()
                opts.setLockTaskEnabled(true)
                startActivity(launchIntent, opts.toBundle())
            } else {
                startActivity(launchIntent)
            }
        }.onFailure {
            Toast.makeText(this, "打开时钟应用失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showParentQuickHubDialog() {
        val today = LocalDate.now()
        val unifiedModeDesc = QuickPolicyDialogs.describeUnifiedGuardStatus(store, today)

        // 固定、清爽的家长快捷菜单：「家长设置」永远第一位，不再机械堆砌零散按钮
        val actions = listOf(
            AppleMenuAction(
                title = "家长设置",
                iconRes = R.drawable.ic_parent_lock,
                iconBgColorRes = R.color.brand_primary,
                valueText = "完整配置"
            ) {
                verifyPinThen("进入家长设置") {
                    openParentPage(Intent(this, ParentDashboardActivity::class.java))
                }
            },
            AppleMenuAction(
                title = if (isEditMode) "退出编辑模式" else "编辑桌面",
                iconRes = R.drawable.ic_quick_sliders,
                iconBgColorRes = R.color.apple_green,
                subtitle = if (isEditMode) "恢复正常受控桌面" else "直接增删应用、调时长（锁屏或闲置 5 分钟自动退出）",
                valueText = if (isEditMode) "编辑中" else "快捷整理"
            ) {
                if (isEditMode) {
                    exitEditMode(reason = "已退出桌面编辑模式", showToast = true)
                } else {
                    verifyPinThen("进入桌面编辑模式") {
                        enterEditMode()
                    }
                }
            },
            AppleMenuAction(
                title = "切换守护模式",
                iconRes = R.drawable.ic_menu_scenario,
                iconBgColorRes = R.color.apple_indigo,
                valueText = unifiedModeDesc,
                valueColorRes = R.color.brand_primary
            ) {
                QuickPolicyDialogs.showUnifiedGuardModeDialog(
                    activity = this,
                    requireAuth = { purpose, onVerified -> verifyPinThen(purpose, onVerified) }
                ) {
                    rebuildCategoryFilterBar()
                    refreshCards()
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
                    subtitle = "临时解锁 · 锁屏或下次打开本应用自动重锁",
                    valueText = "临时解锁"
                ) {
                    verifyPinThen("临时解锁回桌面") {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面（锁屏后自动回到青芽）", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        showAppleMenuDialog("家长菜单", actions)
    }

    private fun rebuildCategoryFilterBar() {
        val allRules = store.getAllRules().values
        val activeVisibleCatIds = allRules
            .filter {
                it.allowedInLauncher &&
                    !it.hiddenFromLauncher &&
                    it.packageName != packageName &&
                    !store.isPackageBlockedForActiveChild(it.packageName)
            }
            .map { it.categoryId }
            .toSet()

        visibleFilterCategories = store.getCategories()
            .filter { !it.hiddenFromLauncher && activeVisibleCatIds.contains(it.id) }

        if (selectedCategoryId != null && visibleFilterCategories.none { it.id == selectedCategoryId }) {
            selectedCategoryId = null
        }

        // 少于 2 个可见分类时隐藏分类下拉按钮（保留旁边的情景快捷胶囊）
        if (visibleFilterCategories.size <= 1) {
            llCategoryDropdownTrigger.visibility = View.GONE
            return
        }
        llCategoryDropdownTrigger.visibility = View.VISIBLE

        val selectedCat = selectedCategoryId?.let { id ->
            visibleFilterCategories.firstOrNull { it.id == id }
        }
        if (selectedCat == null) {
            viewSelectedCatDot.visibility = View.GONE
            tvSelectedCatLabel.text = "全部分类"
            val accent = ContextCompat.getColor(this, R.color.brand_primary)
            tvSelectedCatLabel.setTextColor(accent)
            ivSelectedCatChevron.setColorFilter(accent)
            llCategoryDropdownTrigger.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.brand_primary_soft))
            }
        } else {
            val catTextColor = Color.parseColor(selectedCat.palette.textHex)
            val catBgColor = Color.parseColor(selectedCat.palette.bgHex)
            viewSelectedCatDot.visibility = View.VISIBLE
            viewSelectedCatDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(catTextColor)
            }
            tvSelectedCatLabel.text = selectedCat.name
            tvSelectedCatLabel.setTextColor(catTextColor)
            ivSelectedCatChevron.setColorFilter(catTextColor)
            llCategoryDropdownTrigger.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(catBgColor)
            }
        }
    }

    private fun showCategoryDropdownMenu() {
        if (visibleFilterCategories.isEmpty()) return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val menuCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
                setStroke(1, ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
            }
            setPadding(0, dp(6), 0, dp(6))
            elevation = dp(8).toFloat()
        }

        val popup = PopupWindow(
            menuCard,
            dp(208),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
        }

        fun addOptionRow(label: String, catId: String?, dotHex: String?, addTopDivider: Boolean) {
            if (addTopDivider) {
                menuCard.addView(View(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(14)
                        marginEnd = dp(14)
                    }
                })
            }
            val isSelected = selectedCategoryId == catId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedCategoryId = catId
                    popup.dismiss()
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
            if (dotHex != null) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(9) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(dotHex))
                    }
                })
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 14f
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(
                    ContextCompat.getColor(
                        this@KidsLauncherActivity,
                        if (isSelected) R.color.brand_primary else R.color.ink_primary
                    )
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (isSelected) {
                row.addView(TextView(this).apply {
                    text = "✓"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.brand_primary))
                })
            }
            menuCard.addView(row)
        }

        addOptionRow("全部分类", null, null, addTopDivider = false)
        visibleFilterCategories.forEach { cat ->
            addOptionRow(cat.name, cat.id, cat.palette.textHex, addTopDivider = true)
        }

        popup.showAsDropDown(llCategoryDropdownTrigger, 0, dp(6))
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
        val rawBaseRule = cat.ruleForScenario(scheduleKey)
        val activeChildOv = store.getActiveChildProfile()?.let { store.getChildPolicyOverride(it.id) }
        val baseRule = com.tjz.padguard.engine.MultiChildSessionPolicy.resolveEffectiveScheduleForChild(
            baseSchedule = rawBaseRule,
            categoryId = cat.id,
            packageName = "",
            override = activeChildOv,
            hasGlobalTodayRewardOverride = rewardOv != null
        )
        if (baseRule.blocked) {
            return "当前已禁玩" to R.color.apple_red
        }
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
        if (cdUntil > nowEpoch && catItems.none { it.isAllowedNow }) {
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

        val protectionTier = KioskController.resolveProtectionTier(this)
        val sleepCfg = store.resolveEffectiveSleepScheduleForActiveChild()
        val inSleep = sleepCfg.isInSleepWindow(minuteOfDay) && store.sleepBypassUntilEpochSec <= nowEpoch
        val singleFocus = store.getSingleAppFocus()

        val isFrozen = store.isDeviceFrozenEffective(nowEpoch)
        when {
            isEditMode -> {
                llStatusBanner.visibility = View.VISIBLE
                val remainSec = ((EDIT_MODE_IDLE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - editModeLastActivityMs)) / 1000L)
                    .coerceAtLeast(0L)
                val remainMin = ((remainSec + 59L) / 60L).coerceAtLeast(1L)
                tvPermissionBanner.text = "桌面编辑模式 · 点击应用可改规则，各分类末尾点「+」添加（闲置 5 分钟无操作自动退出，剩约 ${remainMin} 分 · 锁屏立即退出）"
                btnBannerAction.visibility = View.VISIBLE
                btnBannerAction.text = "退出编辑模式"
            }
            isFrozen && !store.isPermanentUnlocked -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "整机停用中（含学习已全锁）· 仅支持紧急呼叫，到点不自动解开"
                btnBannerAction.visibility = View.VISIBLE
                btnBannerAction.text = "紧急呼叫"
            }
            protectionTier == KioskController.ProtectionTier.NOT_READY && !store.isPermanentUnlocked -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "青芽守护尚未开启守护模式，点击选择「轻量辅助」或「企业强力锁定」。"
                btnBannerAction.visibility = View.VISIBLE
                btnBannerAction.text = "去选择"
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
            store.homeworkStudyOnlyEnabled -> {
                llStatusBanner.visibility = View.VISIBLE
                tvPermissionBanner.text = "写作业专注中：仅开放「学习」分类，其它应用已全部锁定"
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

        if (store.isMultiChildEffective() && !store.isPermanentUnlocked) {
            llChildSwitchPill.visibility = View.VISIBLE
            val activeChild = store.getActiveChildProfile()
            val renewalDue = store.isChildFaceRenewalRequired()
            if (renewalDue && activeChild != null) {
                tvChildSwitchLabel.text = "🔄 ${activeChild.name} · 眨眼续期"
                tvChildSwitchLabel.setTextColor(ContextCompat.getColor(this, R.color.apple_orange))
            } else if (activeChild != null) {
                tvChildSwitchLabel.text = "🧒 ${activeChild.name} · 换人"
                tvChildSwitchLabel.setTextColor(ContextCompat.getColor(this, R.color.apple_green))
            } else {
                tvChildSwitchLabel.text = "👤 刷脸认人"
                tvChildSwitchLabel.setTextColor(ContextCompat.getColor(this, R.color.brand_primary))
            }
        } else {
            llChildSwitchPill.visibility = View.GONE
        }

        val categoryList = store.getCategories()
        val categoryMap = categoryList.associateBy { it.id }
        val fallbackCategory = categoryList.first()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val pm = packageManager
        val states = store.getAllStates()
        val allRules = store.getAllRules()

        val sourceRules: List<AppRule> = if (isFrozen && !store.isPermanentUnlocked) {
            emptyList()
        } else if (singleFocus.active && singleFocus.packageName.isNotBlank() && !store.isPermanentUnlocked) {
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
                .filter { rule ->
                    val cat = categoryMap[rule.categoryId] ?: fallbackCategory
                    rule.allowedInLauncher &&
                        !rule.hiddenFromLauncher &&
                        !cat.hiddenFromLauncher &&
                        rule.packageName != packageName &&
                        !store.isPackageBlockedForActiveChild(rule.packageName)
                }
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
                    store.resolveEffectiveAppRuleForActiveChild(rule, cat, activeScenario, today, rewardOv)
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
                val cachedIcon = appIconCache.getOrPut(rule.packageName) {
                    appInfo.loadIcon(pm)
                }
                val bonusTotalSec = maxOf(
                    eval.updatedState.bonusGrantedTotalSec,
                    eval.updatedAppBonusState?.bonusGrantedTotalSec ?: 0
                )
                val bonusActiveNow = eval.updatedState.hasActiveBonus(nowEpoch) ||
                    (eval.updatedAppBonusState?.hasActiveBonus(nowEpoch) == true)
                KidCardUiModel(
                    rule = rule,
                    category = cat,
                    effectiveSchedule = effSchedule,
                    state = eval.updatedState,
                    isAllowedNow = eval.isAllowedNow,
                    blockReason = eval.blockReason,
                    effectiveRemainingSec = eval.effectiveRemainingSec,
                    bonusGrantedTotalSec = bonusTotalSec,
                    hasActiveBonus = bonusActiveNow,
                    icon = cachedIcon,
                    launchIntent = launchIntent
                )
            }
            .sortedWith(
                compareBy<KidCardUiModel>({ it.category.sortOrder }, { it.rule.sortOrder }, { it.rule.appLabel })
            )

        val displayRows = buildList<LauncherRow> {
            val showSections = isEditMode || !(singleFocus.active && !store.isPermanentUnlocked)
            if (showSections) {
                val grouped = items.groupBy { it.category.id }
                val targetCats = if (selectedCategoryId == null) {
                    categoryList.filter { !it.hiddenFromLauncher }
                } else {
                    categoryList.filter { it.id == selectedCategoryId && !it.hiddenFromLauncher }
                }
                targetCats.forEach { cat ->
                    val catItems = grouped[cat.id].orEmpty()
                    if (catItems.isNotEmpty() || isEditMode) {
                        val (usageText, usageColorRes) = if (catItems.isNotEmpty()) {
                            buildCategoryUsageSummary(
                                cat = cat,
                                catItems = catItems,
                                states = states,
                                activeScenario = activeScenario,
                                today = today,
                                nowEpoch = nowEpoch,
                                rewardOv = rewardOv
                            )
                        } else {
                            "点击下方 + 添加" to R.color.brand_primary
                        }
                        add(LauncherRow.CategoryHeader(cat, catItems.size, usageText, usageColorRes))
                        catItems.forEach { add(LauncherRow.AppCard(it)) }
                        if (isEditMode) {
                            add(LauncherRow.AddAppTile(cat))
                        }
                    }
                }
            } else {
                items.forEach { add(LauncherRow.AppCard(it)) }
            }
        }

        adapter.setEditMode(isEditMode)
        adapter.submitRows(displayRows)
        if (items.isEmpty() && !isEditMode) {
            llEmptyState.visibility = View.VISIBLE
            rvKidApps.visibility = View.GONE
            if (isFrozen && !store.isPermanentUnlocked) {
                tvEmptyTitle.text = "整机停用锁已开启"
                tvEmptyHint.text = "当前设备处于整机停用状态，所有应用均已暂停\n如需联系家长，请点上方「紧急联系」"
                btnEmptySmartScan.visibility = View.GONE
                btnEmptyOpenParent.visibility = View.GONE
            } else {
                tvEmptyTitle.text = if (selectedCategoryId == null) "桌面还没有开放应用" else "该分类还没有开放应用"
                tvEmptyHint.text = "可一键智能扫描本机常用应用并按需勾选，或进入家长设置手动添加"
                btnEmptySmartScan.visibility = View.VISIBLE
                btnEmptyOpenParent.visibility = View.VISIBLE
            }
        } else {
            llEmptyState.visibility = View.GONE
            rvKidApps.visibility = View.VISIBLE
        }
    }

    private fun startChildFaceIdentify(pendingLaunchPkg: String? = null, isRenewal: Boolean = false) {
        pendingLaunchPkgAfterChildIdentify = pendingLaunchPkg
        val expectedName = if (isRenewal) store.getActiveChildProfile()?.name.orEmpty() else ""
        val intent = Intent(this, FaceAuthActivity::class.java).apply {
            putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_CHILD_IDENTIFY)
            putExtra(FaceAuthActivity.EXTRA_IS_RENEWAL, isRenewal)
            if (expectedName.isNotBlank()) {
                putExtra(FaceAuthActivity.EXTRA_EXPECTED_CHILD_NAME, expectedName)
            }
        }
        childIdentifyLauncher.launch(intent)
    }

    private fun applyActiveChildAndMaybeLaunch(
        childId: String,
        childName: String,
        pendingPkg: String?
    ) {
        val prevId = store.getActiveChildProfile()?.id
        val wasRenewal = store.isChildFaceRenewalRequired()
        store.setActiveChild(childId)
        KioskController.syncEnforcementPolicies(this)
        hideBlockMask()
        rebuildCategoryFilterBar()
        refreshCards()
        val displayName = childName.ifBlank { store.getActiveChildProfile()?.name ?: "小朋友" }
        Toast.makeText(
            this,
            if (wasRenewal && prevId == childId) "「$displayName」复核通过，继续使用" else "已切换为「$displayName」独立计时",
            Toast.LENGTH_SHORT
        ).show()

        val targetPkg = pendingPkg?.takeIf { it.isNotBlank() } ?: return
        val rule = store.getAllRules()[targetPkg] ?: return
        val cat = store.getCategoryMap()[rule.categoryId]
        val nowEpoch = System.currentTimeMillis() / 1000L
        val nowTime = LocalTime.now()
        val (_, eval) = store.evaluateApp(
            rule = rule,
            category = cat,
            states = store.getAllStates(),
            nowEpochSec = nowEpoch,
            today = LocalDate.now(),
            minuteOfDay = nowTime.hour * 60 + nowTime.minute,
            isForegroundTick = false,
            deltaSec = 0
        )
        if (!eval.isAllowedNow && !store.isPermanentUnlocked) {
            openBlockMask(rule.packageName, rule.appLabel, "")
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg) ?: return
        UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
        runCatching {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (KioskController.isDeviceOwner(this) && store.isKioskLockedMode) {
                val opts = ActivityOptions.makeBasic()
                opts.setLockTaskEnabled(true)
                startActivity(launchIntent, opts.toBundle())
            } else {
                startActivity(launchIntent)
            }
        }
    }

    private fun onChildSwitchPillClicked() {
        val activeChild = store.getActiveChildProfile()
        if (activeChild == null) {
            startChildFaceIdentify(null, isRenewal = false)
            return
        }
        if (store.isChildFaceRenewalRequired()) {
            startChildFaceIdentify(null, isRenewal = true)
            return
        }
        val remainSec = store.getRemainingChildRenewalSec()
        val headerTitle = if (remainSec != null && remainSec > 0) {
            "当前独立计时：${activeChild.name}（约 ${(remainSec + 59) / 60} 分钟后复核）"
        } else {
            "当前独立计时：${activeChild.name}"
        }
        val options = arrayOf(
            "🔄 眨眼续期 / 换另一位小朋友",
            "🔑 光线太暗？请家长协助指定使用人",
            "🔒 结束「${activeChild.name}」本次使用（清除身份）"
        )
        AlertDialog.Builder(this)
            .setTitle(headerTitle)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startChildFaceIdentify(null, isRenewal = false)
                    1 -> showParentAssistSelectChildDialog(null)
                    2 -> {
                        store.setActiveChild(null)
                        KioskController.syncEnforcementPolicies(this)
                        rebuildCategoryFilterBar()
                        refreshCards()
                        Toast.makeText(this, "已结束「${activeChild.name}」本次使用，下次使用请重新刷脸", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showParentAssistSelectChildDialog(pendingPkg: String?) {
        val profiles = com.tjz.padguard.security.ChildFaceStore.get(this).getProfiles()
        if (profiles.isEmpty()) return
        verifyPinThen("协助指定当前使用的孩子") {
            val labels = profiles.map { "🧒 ${it.name}" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("家长指定当前使用人")
                .setItems(labels) { _, idx ->
                    val chosen = profiles.getOrNull(idx) ?: return@setItems
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "家长协助切换使用孩子为「${chosen.name}」",
                        "通过家长验证手动指定当前独立计时身份"
                    )
                    applyActiveChildAndMaybeLaunch(chosen.id, chosen.name, pendingPkg)
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun onAppCardClicked(item: KidCardUiModel) {
        if ((item.blockReason is BlockReason.ChildFaceRequired ||
                item.blockReason is BlockReason.ChildFaceRenewalRequired) &&
            !store.isPermanentUnlocked
        ) {
            startChildFaceIdentify(
                pendingLaunchPkg = item.rule.packageName,
                isRenewal = item.blockReason is BlockReason.ChildFaceRenewalRequired
            )
            return
        }
        if (!item.isAllowedNow && !store.isPermanentUnlocked) {
            if (item.blockReason is BlockReason.ScheduleBlocked && item.rule.isApprovalOnlyMode) {
                openDirectApprovalUnlockDialog(item.rule.packageName, item.rule.appLabel, item.rule)
                return
            }
            openBlockMask(item.rule.packageName, item.rule.appLabel, "")
            return
        }

        KioskController.syncEnforcementPolicies(this)
        UsageMonitorService.notifyLauncherAppLaunched(this, item.rule.packageName)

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

    private fun openDirectApprovalUnlockDialog(targetPkg: String, targetLabel: String, targetRule: AppRule) {
        TempUnlockChoiceDialog.show(
            activity = this,
            packageName = targetPkg,
            appLabel = targetLabel,
            onParentFaceOrPinUnlock = {
                verifyPinThen("临时放行「$targetLabel」") {
                    ParentTempUnlockDialog.show(this, targetPkg, targetLabel) { _, _ ->
                        hideBlockMask()
                        KioskController.syncEnforcementPolicies(this)
                        refreshCards()
                        val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg)
                        if (launchIntent != null) {
                            UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            runCatching { startActivity(launchIntent) }
                        }
                    }
                }
            },
            onTotpCodeUnlock = {
                showTotpUnlockDialog(targetRule)
            },
            onConfigureWeChat = {
                verifyPinThen("配置微信申请通知") {
                    openParentPage(Intent(this, ParentDashboardActivity::class.java))
                }
            },
            onRemoteApproved = {
                hideBlockMask()
                KioskController.syncEnforcementPolicies(this)
                refreshCards()
                val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg)
                if (launchIntent != null) {
                    UsageMonitorService.notifyLauncherAppLaunched(this, targetPkg)
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    runCatching { startActivity(launchIntent) }
                }
            }
        )
    }

    private fun showTotpUnlockDialog(targetRule: AppRule?) {
        if (!store.offlineTotpEnabled) {
            Toast.makeText(this, "离线口令未开启，可在家长设置「高级安全与急救」中开启", Toast.LENGTH_SHORT).show()
            return
        }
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
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        context = this,
                        alertKey = "totp_lockout_launcher",
                        title = "6 位离线口令连续输错已锁定",
                        detail = "受控桌面（${targetRule?.appLabel ?: "限制遮罩"}）连续输错口令触发 ${outcome.remainingSec} 秒冷却"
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

    private fun openParentPage(intent: Intent) {
        ParentAuthSessionManager.global.grantSession(SystemClock.elapsedRealtime())
        startActivity(intent)
    }

    private fun promptInitialPinSetup() {
        ParentPinSetupDialog.show(
            context = this,
            store = store,
            isInitialSetup = true
        ) {
            openParentPage(Intent(this, ParentDashboardActivity::class.java))
        }
    }

    private fun verifyPinThen(purpose: String, onVerified: () -> Unit) {
        if (!store.isPinConfigured()) {
            promptInitialPinSetup()
            return
        }
        if (store.parentFingerprintEnabled &&
            com.tjz.padguard.security.ParentBiometricHelper.canUseStrongHardwareBiometric(this)
        ) {
            com.tjz.padguard.security.ParentBiometricHelper.authenticateStrongBiometric(
                activity = this,
                title = "家长硬件指纹验证",
                subtitle = "操作：$purpose",
                onSuccess = {
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "家长硬件指纹验证通过",
                        "用途：$purpose（Class 3 纯硬件指纹）"
                    )
                    onVerified()
                },
                onFallbackPin = { reason ->
                    if (!reason.isNullOrBlank()) {
                        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    }
                    showPinInputDialog(purpose, onVerified)
                }
            )
            return
        }
        if (ParentFaceStore.get(this).isReadyForFaceUnlock()) {
            pendingAuthPurpose = purpose
            pendingAuthCallback = onVerified
            faceVerifyLauncher.launch(
                Intent(this, FaceAuthActivity::class.java).apply {
                    putExtra(FaceAuthActivity.EXTRA_MODE, FaceAuthActivity.MODE_VERIFY)
                    putExtra(FaceAuthActivity.EXTRA_PURPOSE, purpose)
                }
            )
            return
        }
        showPinInputDialog(purpose, onVerified)
    }

    private fun showPinInputDialog(purpose: String, onVerified: () -> Unit) {
        ApplePinDialog.showParentPinVerify(
            context = this,
            store = store,
            title = "验证家长身份",
            subtitle = "操作：$purpose",
            onForgotPin = {
                SecurityQuestionDialog.showRecoveryDialog(this, store) {
                    onVerified()
                }
            }
        ) { pin, dismiss, showError ->
            when (val outcome = store.verifyPinWithLockout(pin)) {
                is PinVerifyOutcome.Success -> {
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_SUCCESS, "家长密码验证通过", "用途：$purpose")
                    dismiss()
                    onVerified()
                }
                is PinVerifyOutcome.LockedOut -> {
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_FAIL, "家长密码连续输错已锁定", "用途：$purpose（剩余 ${outcome.remainingSec} 秒）")
                    WeChatOfficialPushClient.sendSecurityAlertAsync(
                        context = this,
                        alertKey = "pin_lockout_launcher",
                        title = "家长密码连续输错已锁定",
                        detail = "受控桌面「$purpose」连续输错密码触发 ${outcome.remainingSec} 秒冷却"
                    )
                    showError("连续输错过多，请 ${outcome.remainingSec} 秒后再试")
                }
                is PinVerifyOutcome.Invalid -> {
                    AuditLogStore.get(this).logEvent(AuditEventType.PIN_FAIL, "家长密码输入错误", "用途：$purpose（剩余 ${outcome.remainingAttempts} 次机会）")
                    showError("家长密码错误（还可重试 ${outcome.remainingAttempts} 次）")
                }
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
        val bonusGrantedTotalSec: Int = 0,
        val hasActiveBonus: Boolean = false,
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

        data class AddAppTile(val category: CategoryConfig) : LauncherRow()
    }

    private inner class KidAppGridAdapter(
        private val onClick: (KidCardUiModel) -> Unit,
        private val onLongClick: (KidCardUiModel) -> Boolean,
        private val onDeleteInEditMode: (KidCardUiModel) -> Unit,
        private val onAddToCategoryInEditMode: (CategoryConfig) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val rows = mutableListOf<LauncherRow>()
        private val grayFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        private var editModeActive: Boolean = false

        init {
            setHasStableIds(true)
        }

        fun setEditMode(enabled: Boolean) {
            if (editModeActive != enabled) {
                editModeActive = enabled
                notifyDataSetChanged()
            }
        }

        private fun stableKeyOf(row: LauncherRow): String = when (row) {
            is LauncherRow.CategoryHeader -> "H:${row.category.id}"
            is LauncherRow.AppCard -> "A:${row.model.rule.packageName}"
            is LauncherRow.AddAppTile -> "ADD:${row.category.id}"
        }

        private fun hasDisplayChanged(oldRow: LauncherRow, newRow: LauncherRow): Boolean {
            if (oldRow is LauncherRow.CategoryHeader && newRow is LauncherRow.CategoryHeader) {
                return oldRow.count != newRow.count ||
                    oldRow.usageSummary != newRow.usageSummary ||
                    oldRow.usageColorRes != newRow.usageColorRes ||
                    oldRow.category.name != newRow.category.name ||
                    oldRow.category.colorKey != newRow.category.colorKey
            }
            if (oldRow is LauncherRow.AppCard && newRow is LauncherRow.AppCard) {
                val a = oldRow.model
                val b = newRow.model
                return a.isAllowedNow != b.isAllowedNow ||
                    a.blockReason != b.blockReason ||
                    a.effectiveRemainingSec != b.effectiveRemainingSec ||
                    a.state.todayUsedSec != b.state.todayUsedSec ||
                    a.effectiveSchedule != b.effectiveSchedule ||
                    a.rule.appLabel != b.rule.appLabel ||
                    a.category.name != b.category.name ||
                    a.category.colorKey != b.category.colorKey
            }
            if (oldRow is LauncherRow.AddAppTile && newRow is LauncherRow.AddAppTile) {
                return oldRow.category.name != newRow.category.name
            }
            return true
        }

        fun submitRows(newRows: List<LauncherRow>) {
            val sameStructure = rows.size == newRows.size &&
                rows.indices.all { i -> stableKeyOf(rows[i]) == stableKeyOf(newRows[i]) }

            if (!sameStructure) {
                rows.clear()
                rows.addAll(newRows)
                notifyDataSetChanged()
                return
            }

            for (i in newRows.indices) {
                val oldRow = rows[i]
                val newRow = newRows[i]
                if (hasDisplayChanged(oldRow, newRow)) {
                    rows[i] = newRow
                    notifyItemChanged(i, PAYLOAD_DYNAMIC_TICK)
                } else {
                    rows[i] = newRow
                }
            }
        }

        fun isHeaderPosition(position: Int): Boolean {
            return position in rows.indices && rows[position] is LauncherRow.CategoryHeader
        }

        override fun getItemId(position: Int): Long = stableKeyOf(rows[position]).hashCode().toLong()

        override fun getItemViewType(position: Int): Int {
            return when (rows[position]) {
                is LauncherRow.CategoryHeader -> VIEW_TYPE_HEADER
                is LauncherRow.AddAppTile -> VIEW_TYPE_ADD_TILE
                is LauncherRow.AppCard -> {
                    if (OemCompatibility.isPhone(this@KidsLauncherActivity) && store.phoneGridColumns == 3) {
                        VIEW_TYPE_CARD_PHONE_COMPACT
                    } else {
                        VIEW_TYPE_CARD
                    }
                }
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
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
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
                }
                val tvUsage = TextView(parent.context).apply {
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(10), dp(3), dp(10), dp(3))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(10) }
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(Color.WHITE)
                    }
                }
                headerRow.addView(dot)
                headerRow.addView(tvTitle)
                headerRow.addView(tvCount)
                headerRow.addView(tvUsage)
                return HeaderVH(headerRow, dot, tvTitle, tvCount, tvUsage)
            }
            if (viewType == VIEW_TYPE_ADD_TILE) {
                val density = parent.context.resources.displayMetrics.density
                fun dp(v: Int) = (v * density + 0.5f).toInt()
                val isCompact = OemCompatibility.isPhone(this@KidsLauncherActivity) && store.phoneGridColumns == 3
                val tile = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    val margin = if (isCompact) dp(5) else dp(10)
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        if (isCompact) dp(122) else dp(176)
                    ).apply {
                        setMargins(margin, margin, margin, margin)
                    }
                    background = GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(ContextCompat.getColor(parent.context, R.color.brand_primary_soft))
                        setStroke(
                            dp(1),
                            ContextCompat.getColor(parent.context, R.color.brand_primary),
                            dp(6).toFloat(),
                            dp(4).toFloat()
                        )
                    }
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                }
                val tvPlus = TextView(parent.context).apply {
                    text = "+"
                    textSize = if (isCompact) 28f else 36f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(parent.context, R.color.brand_primary))
                    gravity = Gravity.CENTER
                }
                val tvHint = TextView(parent.context).apply {
                    text = "添加应用"
                    textSize = if (isCompact) 11.5f else 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(parent.context, R.color.brand_primary))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                }
                tile.addView(tvPlus)
                tile.addView(tvHint)
                return AddTileVH(tile, tvHint)
            }
            val layoutRes = if (viewType == VIEW_TYPE_CARD_PHONE_COMPACT) {
                R.layout.item_kid_app_card_phone
            } else {
                R.layout.item_kid_app_card
            }
            val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            if (payloads.isNotEmpty()) {
                when (val row = rows[position]) {
                    is LauncherRow.CategoryHeader -> bindHeader(holder as HeaderVH, row)
                    is LauncherRow.AppCard -> bindCardDynamic(holder as VH, row.model)
                    is LauncherRow.AddAppTile -> bindAddTile(holder as AddTileVH, row.category)
                }
                return
            }
            onBindViewHolder(holder, position)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is LauncherRow.CategoryHeader -> bindHeader(holder as HeaderVH, row)
                is LauncherRow.AppCard -> bindCardFull(holder as VH, row.model)
                is LauncherRow.AddAppTile -> bindAddTile(holder as AddTileVH, row.category)
            }
        }

        private fun bindAddTile(holder: AddTileVH, category: CategoryConfig) {
            holder.tvHint.text = "添加到${category.name}"
            holder.itemView.setOnClickListener { onAddToCategoryInEditMode(category) }
        }

        private fun bindHeader(h: HeaderVH, row: LauncherRow.CategoryHeader) {
            val palette = row.category.palette
            (h.dot.background as? GradientDrawable)?.setColor(Color.parseColor(palette.textHex))
            h.tvTitle.text = row.category.name
            h.tvCount.text = "${row.count}"
            h.tvUsage.text = row.usageSummary
            val usageColor = ContextCompat.getColor(this@KidsLauncherActivity, row.usageColorRes)
            h.tvUsage.setTextColor(usageColor)
        }

        private fun bindCardFull(holder: VH, item: KidCardUiModel) {
            if (holder.boundPackageName != item.rule.packageName) {
                holder.boundPackageName = item.rule.packageName
                holder.ivAppIcon.setImageDrawable(item.icon)
            }
            if (holder.tvAppName.text != item.rule.appLabel) {
                holder.tvAppName.text = item.rule.appLabel
            }
            bindCardDynamic(holder, item)
        }

        private fun bindCardDynamic(holder: VH, item: KidCardUiModel) {
            val effectivelyOpen = item.isAllowedNow || store.isPermanentUnlocked
            val desiredFilter = if (effectivelyOpen) null else grayFilter
            if (holder.ivAppIcon.colorFilter != desiredFilter) {
                holder.ivAppIcon.colorFilter = desiredFilter
            }
            val desiredAlpha = if (effectivelyOpen) 1.0f else 0.68f
            if (holder.cardRoot.alpha != desiredAlpha) {
                holder.cardRoot.alpha = desiredAlpha
            }

            val palette = item.category.palette
            val isApprovalOnlyLocked = !effectivelyOpen &&
                item.blockReason is BlockReason.ScheduleBlocked &&
                item.rule.isApprovalOnlyMode
            val dotColor = when {
                effectivelyOpen -> Color.parseColor(palette.textHex)
                isApprovalOnlyLocked -> ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_orange)
                else -> ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_red)
            }
            val dotBg = (holder.viewCategoryDot.background as? GradientDrawable)
                ?: GradientDrawable().apply { shape = GradientDrawable.OVAL }.also {
                    holder.viewCategoryDot.background = it
                }
            dotBg.setColor(dotColor)

            val badgeText = when {
                effectivelyOpen -> item.category.name
                isApprovalOnlyLocked -> "需申请"
                item.blockReason is BlockReason.SleepTime -> "睡眠中"
                else -> "休息中"
            }
            if (holder.tvCategoryBadge.text != badgeText) {
                holder.tvCategoryBadge.text = badgeText
            }

            val totalCapSec = when {
                item.hasActiveBonus && item.bonusGrantedTotalSec > 0 -> item.bonusGrantedTotalSec
                item.effectiveSchedule.singleSessionLimitSec > 0 -> item.effectiveSchedule.singleSessionLimitSec
                item.effectiveSchedule.dailyQuotaSec > 0 -> item.effectiveSchedule.dailyQuotaSec
                else -> 0
            }
            if (!effectivelyOpen) {
                holder.flProgressTrack.visibility = View.VISIBLE
                applyProgressFill(
                    holder,
                    ratio = 0.12f,
                    color = ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_red)
                )
            } else if (totalCapSec > 0 && item.effectiveRemainingSec != null) {
                val ratio = (item.effectiveRemainingSec.toFloat() / totalCapSec.toFloat()).coerceIn(0.06f, 1f)
                val barColor = when {
                    ratio <= 0.2f -> ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_orange)
                    else -> Color.parseColor(palette.textHex)
                }
                holder.flProgressTrack.visibility = View.VISIBLE
                applyProgressFill(holder, ratio = ratio, color = barColor)
            } else {
                holder.flProgressTrack.visibility = View.INVISIBLE
            }

            val isCompactPhone = OemCompatibility.isPhone(this@KidsLauncherActivity) && store.phoneGridColumns == 3
            val primaryText = if (effectivelyOpen) {
                val dailyQuota = item.effectiveSchedule.dailyQuotaSec
                when {
                    isCompactPhone && item.effectiveRemainingSec != null ->
                        "剩 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)}"
                    isCompactPhone ->
                        if (item.state.todayUsedSec >= 60) "已用 ${item.state.todayUsedSec / 60}分" else "自由专注"
                    item.effectiveRemainingSec != null && dailyQuota > 0 ->
                        "剩 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)} · 今日 ${item.state.todayUsedSec / 60}/${dailyQuota / 60}分"
                    item.effectiveRemainingSec != null ->
                        "本次剩 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)}"
                    else ->
                        "自由专注 · 今日 ${item.state.todayUsedSec / 60}分"
                }
            } else {
                when (val r = item.blockReason) {
                    is BlockReason.ChildFaceRequired -> if (isCompactPhone) "点此刷脸" else "点此刷脸识别使用人"
                    is BlockReason.SleepTime -> if (isCompactPhone) "睡眠时段" else "睡眠时段 ${r.windowDesc}"
                    is BlockReason.InCooldown -> "冷却 ${TimeFormatters.formatRemainShort(r.remainingCooldownSec)}"
                    is BlockReason.DailyQuotaExhausted -> if (isCompactPhone) "今日已满" else "今日额度已用满"
                    is BlockReason.SharedPoolExhausted -> if (isCompactPhone) "总池已满" else "「${r.poolName}」今日已满"
                    is BlockReason.HomeworkStudyOnly -> if (isCompactPhone) "写作业锁定" else "写作业仅留学习"
                    is BlockReason.OutsideTimeWindow -> if (isCompactPhone) "未到时段" else "开放 ${r.allowedDesc}"
                    is BlockReason.ScheduleBlocked -> when {
                        item.rule.isApprovalOnlyMode -> if (isCompactPhone) "点此申请" else "需家长审批 · 点此申请"
                        else -> if (isCompactPhone) "今日禁玩" else "当前日期禁止使用"
                    }
                    else -> if (isCompactPhone) "暂不可用" else "当前暂不可用"
                }
            }
            if (holder.tvPrimaryStatus.text != primaryText) {
                holder.tvPrimaryStatus.text = primaryText
            }

            holder.cardRoot.setOnClickListener { onClick(item) }
            if (editModeActive) {
                holder.tvEditDeleteBadge.visibility = View.VISIBLE
                holder.tvEditDeleteBadge.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(this@KidsLauncherActivity, R.color.apple_red))
                }
                holder.tvEditDeleteBadge.setOnClickListener { onDeleteInEditMode(item) }
                holder.cardRoot.setOnLongClickListener(null)
            } else {
                holder.tvEditDeleteBadge.visibility = View.GONE
                holder.tvEditDeleteBadge.setOnClickListener(null)
                holder.cardRoot.setOnLongClickListener { onLongClick(item) }
            }
        }

        private fun applyProgressFill(holder: VH, ratio: Float, color: Int) {
            val fillBg = (holder.viewProgressFill.background as? GradientDrawable)
                ?: GradientDrawable().apply { cornerRadius = 999f }.also {
                    holder.viewProgressFill.background = it
                }
            if (holder.lastFillColor != color) {
                holder.lastFillColor = color
                fillBg.setColor(color)
            }

            val trackWidth = holder.flProgressTrack.width
            if (trackWidth > 0) {
                val targetWidth = (trackWidth * ratio).toInt().coerceAtLeast(8)
                val lp = holder.viewProgressFill.layoutParams
                if (lp.width != targetWidth) {
                    lp.width = targetWidth
                    holder.viewProgressFill.layoutParams = lp
                }
            } else {
                holder.flProgressTrack.post {
                    val measured = holder.flProgressTrack.width
                    if (measured > 0) {
                        val targetWidth = (measured * ratio).toInt().coerceAtLeast(8)
                        val lp = holder.viewProgressFill.layoutParams
                        if (lp.width != targetWidth) {
                            lp.width = targetWidth
                            holder.viewProgressFill.layoutParams = lp
                        }
                    }
                }
            }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            var boundPackageName: String? = null
            var lastFillColor: Int = 0
            val cardRoot: View = view.findViewById(R.id.cardRoot)
            val viewCategoryDot: View = view.findViewById(R.id.viewCategoryDot)
            val tvCategoryBadge: TextView = view.findViewById(R.id.tvCategoryBadge)
            val ivAppIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvAppName: TextView = view.findViewById(R.id.tvAppName)
            val flProgressTrack: FrameLayout = view.findViewById(R.id.flProgressTrack)
            val viewProgressFill: View = view.findViewById(R.id.viewProgressFill)
            val tvPrimaryStatus: TextView = view.findViewById(R.id.tvPrimaryStatus)
            val tvEditDeleteBadge: TextView = view.findViewById(R.id.tvEditDeleteBadge)
        }

        inner class AddTileVH(
            view: View,
            val tvHint: TextView
        ) : RecyclerView.ViewHolder(view)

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
        const val EXTRA_MASK_SOURCE_PACKAGE = "extra_mask_source_package"
        const val EXTRA_MASK_SOURCE_LABEL = "extra_mask_source_label"

        private const val EDIT_MODE_IDLE_TIMEOUT_MS = 5 * 60 * 1000L

        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_CARD = 1
        private const val VIEW_TYPE_CARD_PHONE_COMPACT = 2
        private const val VIEW_TYPE_ADD_TILE = 3
        private const val PAYLOAD_DYNAMIC_TICK = "payload_dynamic_tick"
    }
}
