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
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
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

        rvKidApps.layoutManager = GridLayoutManager(this, 5)
        adapter = KidAppGridAdapter { item -> onAppCardClicked(item) }
        rvKidApps.adapter = adapter

        findViewById<Button>(R.id.btnParentAdmin).setOnClickListener {
            verifyPinThen {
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
                verifyPinThen {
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
        val hasUsagePerm = KioskController.hasUsageStatsPermission(this)
        tvPermissionBanner.visibility = if (hasUsagePerm) View.GONE else View.VISIBLE

        val modeLabel = when {
            store.isPermanentUnlocked ->
                "管控已永久解开（点右上角可随时重新开启）"
            KioskController.isDeviceOwner(this) ->
                "硬件级锁定已激活 (Device Owner)"
            else ->
                "标准守护模式（连电脑执行一行 ADB 可升至硬件级防退）"
        }
        tvHeaderSubtitle.text = modeLabel
        btnQuickReturnDesktop.text = if (store.isPermanentUnlocked) {
            "开启管控锁定"
        } else {
            "回原桌面"
        }

        val nowEpoch = System.currentTimeMillis() / 1000L
        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val categoryList = store.getCategories()
        val categoryMap = categoryList.associateBy { it.id }
        val fallbackCategory = categoryList.first()

        val pm = packageManager
        val states = store.getAllStates()
        val items = store.getAllRules().values
            .filter { it.allowedInLauncher && it.packageName != packageName }
            .filter { selectedCategoryId == null || it.categoryId == selectedCategoryId }
            .mapNotNull { rule ->
                val launchIntent = pm.getLaunchIntentForPackage(rule.packageName) ?: return@mapNotNull null
                val appInfo = runCatching { pm.getApplicationInfo(rule.packageName, 0) }.getOrNull()
                    ?: return@mapNotNull null
                val rawState = states[rule.packageName] ?: AppRuntimeState(rule.packageName, today.toString())
                val eval = SessionStateMachine.evaluateAndStep(
                    rule = rule,
                    rawState = rawState,
                    nowEpochSec = nowEpoch,
                    today = today,
                    minuteOfDay = minuteOfDay,
                    isForegroundTick = false,
                    deltaSec = 0
                )
                val cat = categoryMap[rule.categoryId] ?: fallbackCategory
                KidCardUiModel(
                    rule = rule,
                    category = cat,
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
        if (!item.isAllowedNow) {
            showTotpUnlockDialog(item.rule)
            return
        }

        KioskController.syncEnforcementPolicies(this)

        runCatching {
            item.launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (KioskController.isDeviceOwner(this)) {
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

    private fun showTotpUnlockDialog(rule: AppRule) {
        val input = EditText(this).apply {
            hint = "请输入家长发放的 6 位加时数字码"
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 18f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("「${rule.appLabel}」当前休息锁定中")
            .setMessage("请让眼睛休息一会儿；若有特殊任务需要延时，可输入家长生成的 6 位动态加时口令：")
            .setView(container)
            .setPositiveButton("验证加时") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                val nowEpoch = System.currentTimeMillis() / 1000L
                val grantedMin = store.verifyAndConsumeTotp(code, nowEpoch)
                if (grantedMin != null) {
                    store.grantTemporaryBonus(rule.packageName, grantedMin, nowEpoch, LocalDate.now())
                    KioskController.syncEnforcementPolicies(this)
                    refreshCards()
                    Toast.makeText(
                        this,
                        "验证成功！已为「${rule.appLabel}」临时增加 $grantedMin 分钟",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "加时口令无效或已使用过", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("继续休息", null)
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
                    dialog.dismiss()
                    startActivity(Intent(this, ParentDashboardActivity::class.java))
                }
            }
        }
        dialog.show()
    }

    private fun verifyPinThen(onSuccess: () -> Unit) {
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
            .setTitle("验证家长身份")
            .setView(container)
            .setPositiveButton("确认") { _, _ ->
                val pin = input.text?.toString().orEmpty()
                if (store.verifyPin(pin)) {
                    onSuccess()
                } else {
                    Toast.makeText(this, "家长密码错误", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private data class KidCardUiModel(
        val rule: AppRule,
        val category: CategoryConfig,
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
            holder.ivAppIcon.colorFilter = if (item.isAllowedNow) null else grayFilter
            holder.cardRoot.alpha = if (item.isAllowedNow) 1.0f else 0.72f

            val palette = item.category.palette
            val bgColor = if (item.isAllowedNow) {
                Color.parseColor(palette.bgHex)
            } else {
                ContextCompat.getColor(this@KidsLauncherActivity, R.color.tag_locked_bg)
            }
            val txtColor = if (item.isAllowedNow) {
                Color.parseColor(palette.textHex)
            } else {
                ContextCompat.getColor(this@KidsLauncherActivity, R.color.tag_locked_text)
            }

            holder.tvCategoryBadge.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(bgColor)
            }
            holder.tvCategoryBadge.setTextColor(txtColor)
            holder.tvCategoryBadge.text = if (item.isAllowedNow) {
                item.category.name
            } else {
                "锁定休息中"
            }

            holder.tvPrimaryStatus.text = if (item.isAllowedNow) {
                if (item.effectiveRemainingSec != null) {
                    "本次可用 ${TimeFormatters.formatRemainShort(item.effectiveRemainingSec)}"
                } else {
                    "不限时长 · 自由专注"
                }
            } else {
                when (val r = item.blockReason) {
                    is BlockReason.InCooldown ->
                        "冷却剩余 ${TimeFormatters.formatRemainShort(r.remainingCooldownSec)}"
                    is BlockReason.DailyQuotaExhausted ->
                        "今日额度已用满"
                    is BlockReason.OutsideTimeWindow ->
                        "开放时段 ${r.allowedDesc}"
                    else -> "当前暂不可用"
                }
            }

            val dailyQuota = item.rule.dailyQuotaFor(LocalDate.now())
            holder.tvSecondaryQuota.text = if (dailyQuota > 0) {
                "今日已用 ${item.state.todayUsedSec / 60}/${dailyQuota / 60} 分钟"
            } else {
                "今日已专注 ${item.state.todayUsedSec / 60} 分钟"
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
