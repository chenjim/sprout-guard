package com.tjz.padguard.ui

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.service.UsageMonitorService
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate
import java.time.LocalTime

class KidsLauncherActivity : AppCompatActivity() {

    private lateinit var store: PolicyStore
    private lateinit var rvKidApps: RecyclerView
    private lateinit var tvEmptyHint: TextView
    private lateinit var tvHeaderSubtitle: TextView
    private lateinit var tvPermissionBanner: TextView
    private lateinit var llCategoryFilterContainer: LinearLayout
    private lateinit var btnQuickReturnDesktop: Button
    private lateinit var tvQuickBarSummary: TextView
    private lateinit var btnQuickEditCategoryRule: Button
    private lateinit var btnQuickSingleFocus: Button

    private val uiHandler = Handler(Looper.getMainLooper())
    private var selectedCategoryId: String? = null
    private lateinit var adapter: KidAppGridAdapter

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
        tvHeaderSubtitle = findViewById(R.id.tvHeaderSubtitle)
        tvPermissionBanner = findViewById(R.id.tvPermissionBanner)
        llCategoryFilterContainer = findViewById(R.id.llCategoryFilterContainer)
        btnQuickReturnDesktop = findViewById(R.id.btnQuickReturnDesktop)
        tvQuickBarSummary = findViewById(R.id.tvQuickBarSummary)
        btnQuickEditCategoryRule = findViewById(R.id.btnQuickEditCategoryRule)
        btnQuickSingleFocus = findViewById(R.id.btnQuickSingleFocus)

        rvKidApps.layoutManager = GridLayoutManager(this, 5)
        adapter = KidAppGridAdapter { item -> onAppCardClicked(item) }
        rvKidApps.adapter = adapter

        findViewById<Button>(R.id.btnParentToken).setOnClickListener {
            showTotpUnlockDialog(targetRule = null)
        }

        findViewById<Button>(R.id.btnQuickSwitchScenario).setOnClickListener {
            verifyPinThen("切换情景") {
                QuickPolicyDialogs.showSwitchScenarioDialog(this) {
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
        }

        btnQuickEditCategoryRule.setOnClickListener {
            val catName = selectedCategoryId?.let { id ->
                store.getCategoryMap()[id]?.name
            }
            val purpose = if (catName != null) "调整「$catName」规则" else "调整分类规则"
            verifyPinThen(purpose) {
                QuickPolicyDialogs.showQuickCategoryRulesEntry(this, selectedCategoryId) {
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
        }

        btnQuickSingleFocus.setOnClickListener {
            val purpose = if (store.getSingleAppFocus().active) "结束单应用锁定" else "开启单应用锁定"
            verifyPinThen(purpose) {
                QuickPolicyDialogs.showQuickSingleAppFocusDialog(this) {
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
        }

        findViewById<Button>(R.id.btnParentAdmin).setOnClickListener {
            verifyPinThen("进入家长管理") {
                startActivity(Intent(this, ParentDashboardActivity::class.java))
            }
        }

        btnQuickReturnDesktop.setOnClickListener {
            if (store.isPermanentUnlocked) {
                KioskController.setPermanentUnlocked(this, enabled = false)
                KioskController.ensureActivityLockedIfGuardActive(this)
                refreshCards()
                Toast.makeText(this, "已重新开启受控锁定模式", Toast.LENGTH_SHORT).show()
            } else {
                verifyPinThen("回原桌面") {
                    showReturnDesktopDialog()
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

    private fun rebuildCategoryFilterBar() {
        val categories = store.getCategories()
        if (selectedCategoryId != null && categories.none { it.id == selectedCategoryId }) {
            selectedCategoryId = null
        }

        llCategoryFilterContainer.removeAllViews()
        val activeBg = ContextCompat.getColor(this, R.color.brand_primary_soft)
        val activeText = ContextCompat.getColor(this, R.color.brand_primary)
        val normalText = ContextCompat.getColor(this, R.color.ink_secondary)

        fun addChip(label: String, catId: String?) {
            val isSelected = selectedCategoryId == catId
            val chip = TextView(this).apply {
                text = label
                textSize = 14f
                setPadding(28, 12, 28, 12)
                setTextColor(if (isSelected) activeText else normalText)
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (isSelected) activeBg else Color.TRANSPARENT)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener {
                    selectedCategoryId = catId
                    rebuildCategoryFilterBar()
                    refreshCards()
                }
            }
            llCategoryFilterContainer.addView(chip)
        }

        addChip("全部应用", null)
        categories.forEach { cat -> addChip(cat.name, cat.id) }
    }

    private fun showReturnDesktopDialog() {
        val options = arrayOf(
            "1. 临时回桌面（不会取消管控）",
            "2. 临时回桌面（会解锁，下次进入 App 自动重开管控）",
            "3. 永久解开（可随时通过开关重新开启）"
        )
        AlertDialog.Builder(this)
            .setTitle("返回小米原桌面")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        KioskController.switchToDesktopKeepGuard(this)
                        Toast.makeText(this, "已切回原桌面（控时与拦截管控继续生效）", Toast.LENGTH_LONG).show()
                    }
                    1 -> {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面（下次进入本软件自动重新开启管控）", Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = true)
                        Toast.makeText(this, "已永久解开管控（可随时在开关中重新开启）", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshCards() {
        val nowEpoch = System.currentTimeMillis() / 1000L
        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val hasUsagePerm = KioskController.hasUsageStatsPermission(this)
        val sleepCfg = store.getSleepSchedule()
        val inSleep = sleepCfg.isInSleepWindow(minuteOfDay) && store.sleepBypassUntilEpochSec <= nowEpoch
        val singleFocus = store.getSingleAppFocus()

        if (!hasUsagePerm) {
            tvPermissionBanner.visibility = View.VISIBLE
            tvPermissionBanner.text = "提示：尚未开启「使用情况访问权限」，点击右上角「家长管理」完成初始化设置。"
        } else if (singleFocus.active && !store.isPermanentUnlocked) {
            tvPermissionBanner.visibility = View.VISIBLE
            val limitDesc = if (singleFocus.unlimitedDuringFocus) "本次不限时零遮拦" else "按原规则计时"
            tvPermissionBanner.text = "单应用专注中：当前仅开放「${singleFocus.appLabel}」（$limitDesc），其它应用已暂停开放。"
        } else if (inSleep && !store.isPermanentUnlocked) {
            tvPermissionBanner.visibility = View.VISIBLE
            tvPermissionBanner.text = "睡眠休息时段（${sleepCfg.formatDisplay()}）：点右上角「临时申请」或点应用输入 6 位口令可临时放行。"
        } else {
            tvPermissionBanner.visibility = View.GONE
        }

        val scenarioDesc = store.describeActiveScenario(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)
        val ovSuffix = when {
            rewardOv == null -> ""
            rewardOv == 0 -> " · 今日娱乐总时不限"
            else -> " · 今日娱乐总限${rewardOv / 60}分"
        }
        val modeLabel = when {
            store.isPermanentUnlocked -> "已暂停管控（点右上角重新开启）"
            singleFocus.active -> "单应用专注 · 仅「${singleFocus.appLabel}」"
            else -> "专注守护中 · $scenarioDesc"
        }
        tvHeaderSubtitle.text = modeLabel
        btnQuickReturnDesktop.text = if (store.isPermanentUnlocked) {
            "开启管控"
        } else {
            "回原桌面"
        }

        val categoryList = store.getCategories()
        val categoryMap = categoryList.associateBy { it.id }
        val fallbackCategory = categoryList.first()
        val activeScenario = store.resolveEffectiveScenarioId(today)

        // 更新分类下方快捷条文案与按钮
        val selectedCat = selectedCategoryId?.let { categoryMap[it] }
        if (selectedCat != null) {
            val scheduleKey = com.tjz.padguard.policy.SpecialScenario.resolveScheduleKey(activeScenario, today)
            val catRule = selectedCat.ruleForScenario(scheduleKey)
            val ruleSummary = if (catRule.isCompletelyUnlimited) {
                "不限时 · 零遮拦"
            } else {
                val single = TimeFormatters.formatMinutesSummary(catRule.singleSessionLimitSec)
                val cd = if (catRule.singleSessionLimitSec > 0) "/休${catRule.cooldownSec / 60}分" else ""
                val effectiveDaily = if (rewardOv != null && selectedCat.id != CategoryConfig.ID_STUDY) rewardOv else catRule.dailyQuotaSec
                val daily = if (effectiveDaily > 0) " · 今日上限${TimeFormatters.formatMinutesSummary(effectiveDaily)}" else " · 日总量不限"
                "单次$single$cd$daily"
            }
            val shareDesc = if (selectedCat.sharedTimingEnabled) "共享计时" else "独立计时"
            tvQuickBarSummary.text = "【${selectedCat.name}】$scenarioDesc · $ruleSummary（$shareDesc）"
            btnQuickEditCategoryRule.text = "调整「${selectedCat.name}」规则"
        } else {
            tvQuickBarSummary.text = "当前情景：$scenarioDesc$ovSuffix"
            btnQuickEditCategoryRule.text = "调整分类规则"
        }
        btnQuickSingleFocus.text = if (singleFocus.active) "结束单应用锁定" else "单应用锁定"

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
                .filter { it.allowedInLauncher && it.packageName != packageName }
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

        adapter.submitList(items)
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
            // 使用 REORDER_TO_FRONT 保证网课/学习软件从桌面点回时秒回原界面不掉线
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
            hint = "输入家长 6 位离线口令"
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 18f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        val title = if (targetRule != null) {
            "「${targetRule.appLabel}」临时申请"
        } else {
            "临时申请（输入 6 位口令）"
        }
        val msg = if (targetRule != null) {
            "只需 1 个 6 位口令即可解锁：支持单次加时（同时绕过睡眠与冷却）、临时关睡眠或调整今日娱乐时长。"
        } else {
            "请输入家长提供的 6 位口令：支持单次临时访问（+10/15/20/30分）、临时关闭本次睡眠、切换情景或调整今日娱乐总时长。"
        }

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
                                Toast.makeText(
                                    this,
                                    "验证成功！已为「${targetRule.appLabel}」临时放行 ${action.minutes} 分钟",
                                    Toast.LENGTH_LONG
                                ).show()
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
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("首次使用：设置家长管理密码")
            .setMessage("请设置一个只有家长知道的 4-8 位数字密码，用于修改应用单次时长或切回原系统桌面。")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("保存并进入管理台", null)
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
        val input = EditText(this).apply {
            hint = "请输入家长密码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("验证家长身份（$purpose）")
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

    private inner class KidAppGridAdapter(
        private val onClick: (KidCardUiModel) -> Unit
    ) : RecyclerView.Adapter<KidAppGridAdapter.VH>() {

        private val data = mutableListOf<KidCardUiModel>()
        private val grayFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

        fun submitList(newItems: List<KidCardUiModel>) {
            data.clear()
            data.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_kid_app_card, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = data[position]
            holder.tvAppName.text = item.rule.appLabel
            holder.ivAppIcon.setImageDrawable(item.icon)

            val effectivelyOpen = item.isAllowedNow || store.isPermanentUnlocked
            holder.ivAppIcon.colorFilter = if (effectivelyOpen) null else grayFilter
            holder.cardRoot.alpha = if (effectivelyOpen) 1.0f else 0.72f

            val palette = item.category.palette
            val badgeBgColor = if (effectivelyOpen) {
                Color.parseColor(palette.bgHex)
            } else {
                ContextCompat.getColor(this@KidsLauncherActivity, R.color.tag_locked_bg)
            }
            val badgeTextColor = if (effectivelyOpen) {
                Color.parseColor(palette.textHex)
            } else {
                ContextCompat.getColor(this@KidsLauncherActivity, R.color.tag_locked_text)
            }

            holder.tvCategoryBadge.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(badgeBgColor)
            }
            holder.tvCategoryBadge.setTextColor(badgeTextColor)
            holder.tvCategoryBadge.text = when {
                effectivelyOpen -> item.category.name
                item.blockReason is BlockReason.SleepTime -> "睡眠休息中"
                else -> "锁定休息中"
            }

            holder.tvPrimaryStatus.text = if (effectivelyOpen) {
                if (item.effectiveRemainingSec != null) {
                    "本次可用 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)}"
                } else {
                    "不限时 · 零遮拦专注"
                }
            } else {
                when (val r = item.blockReason) {
                    is BlockReason.SleepTime ->
                        "睡眠时段 ${r.windowDesc}"
                    is BlockReason.InCooldown ->
                        "冷却剩余 ${TimeFormatters.formatRemainShort(r.remainingCooldownSec)}"
                    is BlockReason.DailyQuotaExhausted ->
                        "今日额度已用满"
                    is BlockReason.OutsideTimeWindow ->
                        "开放时段 ${r.allowedDesc}"
                    else -> "当前暂不可用"
                }
            }

            val dailyQuota = item.effectiveSchedule.dailyQuotaSec
            val shareTag = if (item.category.sharedTimingEnabled) "类计 " else ""
            holder.tvSecondaryQuota.text = if (dailyQuota > 0) {
                "${shareTag}今日 ${item.state.todayUsedSec / 60}/${dailyQuota / 60} 分钟"
            } else {
                "${shareTag}今日已用 ${item.state.todayUsedSec / 60} 分钟"
            }

            holder.cardRoot.setOnClickListener { onClick(item) }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cardRoot: View = view.findViewById(R.id.cardRoot)
            val tvCategoryBadge: TextView = view.findViewById(R.id.tvCategoryBadge)
            val ivAppIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvAppName: TextView = view.findViewById(R.id.tvAppName)
            val tvPrimaryStatus: TextView = view.findViewById(R.id.tvPrimaryStatus)
            val tvSecondaryQuota: TextView = view.findViewById(R.id.tvSecondaryQuota)
        }
    }
}
