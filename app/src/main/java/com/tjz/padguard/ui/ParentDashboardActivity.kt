package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.CategoryPalette
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.policy.TimePreset
import com.tjz.padguard.policy.TimeWindow
import com.tjz.padguard.security.TotpAction
import com.tjz.padguard.security.TotpExtensionVerifier
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate
import java.time.LocalTime

class ParentDashboardActivity : AppCompatActivity() {

    private lateinit var store: PolicyStore
    private lateinit var tvSystemStatusSummary: TextView
    private lateinit var cbPermanentFreeDesktop: CheckBox
    private lateinit var btnGrantUsagePerm: Button
    private lateinit var btnReleaseDeviceOwner: Button
    private lateinit var rvAllInstalledApps: RecyclerView
    private lateinit var adapter: InstalledAppRuleAdapter
    private var isUpdatingSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_parent_dashboard)

        store = PolicyStore.get(this)

        tvSystemStatusSummary = findViewById(R.id.tvSystemStatusSummary)
        cbPermanentFreeDesktop = findViewById(R.id.cbPermanentFreeDesktop)
        btnGrantUsagePerm = findViewById(R.id.btnGrantUsagePerm)
        btnReleaseDeviceOwner = findViewById(R.id.btnReleaseDeviceOwner)
        rvAllInstalledApps = findViewById(R.id.rvAllInstalledApps)

        rvAllInstalledApps.layoutManager = LinearLayoutManager(this)
        adapter = InstalledAppRuleAdapter(
            onEdit = { item -> showRuleEditorDialog(item) },
            onQuickBonus15 = { item ->
                val now = System.currentTimeMillis() / 1000L
                store.grantTemporaryBonus(item.packageName, 15, now, LocalDate.now())
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "管理台临时加时「${item.label}」+15分",
                    "家长在管理台手动临时解封并增加 15 分钟",
                    item.packageName
                )
                KioskController.syncEnforcementPolicies(this)
                loadInstalledApps()
                Toast.makeText(this, "已为「${item.label}」临时解封并增加 15 分钟", Toast.LENGTH_SHORT).show()
            }
        )
        rvAllInstalledApps.adapter = adapter

        cbPermanentFreeDesktop.setOnCheckedChangeListener { _, checked ->
            if (isUpdatingSwitch) return@setOnCheckedChangeListener
            if (checked) {
                KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = false)
                refreshDiagnosticBar()
                Toast.makeText(this, "已永久解开管控（可随时取消勾选重新开启）", Toast.LENGTH_LONG).show()
            } else {
                store.guardMode = GuardMode.LOCKED
                AuditLogStore.get(this).logEvent(
                    AuditEventType.UNLOCK_MODE,
                    "管理台关闭永久解开开关",
                    "已恢复受控锁定模式"
                )
                KioskController.syncEnforcementPolicies(this)
                refreshDiagnosticBar()
                Toast.makeText(this, "已重新开启受控锁定模式", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnBackToKidsHome).setOnClickListener {
            if (!store.isPermanentUnlocked) {
                KioskController.activateChildGuardNow(this)
            }
            finish()
        }

        findViewById<Button>(R.id.btnUsageReport).setOnClickListener {
            startActivity(Intent(this, UsageReportActivity::class.java))
        }

        findViewById<Button>(R.id.btnScenarioAndSleep).setOnClickListener {
            showScenarioAndSleepHubDialog()
        }

        findViewById<Button>(R.id.btnManageCategories).setOnClickListener {
            showCategoryManagerDialog()
        }

        findViewById<Button>(R.id.btnAutoUpdate).setOnClickListener {
            showAutoUpdateDialog()
        }

        findViewById<Button>(R.id.btnSwitchParentDesktop).setOnClickListener {
            showReturnDesktopDialog()
        }

        findViewById<Button>(R.id.btnTotpKeyInfo).setOnClickListener {
            showTotpSecretDialog()
        }

        findViewById<Button>(R.id.btnChangePin).setOnClickListener {
            showChangePinDialog()
        }

        btnGrantUsagePerm.setOnClickListener {
            AuditLogStore.get(this).logEvent(
                AuditEventType.PERM_ACTION,
                "申请使用情况统计权限",
                "跳转系统使用情况访问设置页"
            )
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }

        btnReleaseDeviceOwner.setOnClickListener {
            confirmReleaseDeviceOwner()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnosticBar()
        loadInstalledApps()
    }

    private fun refreshDiagnosticBar() {
        val isDo = KioskController.isDeviceOwner(this)
        val hasUsage = KioskController.hasUsageStatsPermission(this)
        val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()
        val today = LocalDate.now()
        val nowEpoch = System.currentTimeMillis() / 1000L

        val guardStatusLabel = when (store.guardMode) {
            GuardMode.LOCKED -> "已锁定"
            GuardMode.TEMP_DESKTOP_KEEP_GUARD -> "原桌面管控中"
            GuardMode.TEMP_DESKTOP_UNLOCKED -> "临时解锁"
            GuardMode.PERMANENT_UNLOCKED -> "永久解开"
        }
        val sleepCfg = store.getSleepSchedule()
        val sleepDesc = when {
            !sleepCfg.enabled -> "未开启"
            store.sleepBypassUntilEpochSec > nowEpoch -> "${sleepCfg.formatDisplay()}(本次已跳过)"
            else -> sleepCfg.formatDisplay()
        }
        val singleFocus = store.getSingleAppFocus()

        tvSystemStatusSummary.text = buildString {
            append("v").append(verName).append("(").append(verCode).append(")")
            append("  |  管控: ").append(guardStatusLabel)
            append("  |  情景: ").append(store.describeActiveScenario(today))
            if (singleFocus.active) {
                append("  |  单应用锁定: ").append(singleFocus.appLabel)
            }
            append("  |  睡眠: ").append(sleepDesc)
            append("  |  DO: ").append(if (isDo) "已激活" else "未激活")
        }

        isUpdatingSwitch = true
        cbPermanentFreeDesktop.isChecked = store.isPermanentUnlocked
        isUpdatingSwitch = false

        btnGrantUsagePerm.visibility = if (hasUsage) View.GONE else View.VISIBLE
        btnReleaseDeviceOwner.visibility = if (isDo) View.VISIBLE else View.GONE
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
                        finish()
                    }
                    1 -> {
                        KioskController.switchToDesktopUnlockOnce(this)
                        Toast.makeText(this, "已临时解锁回桌面（下次进入本软件自动重新开启管控）", Toast.LENGTH_LONG).show()
                        finish()
                    }
                    else -> {
                        KioskController.setPermanentUnlocked(this, enabled = true, launchHomeIfEnabled = true)
                        Toast.makeText(this, "已永久解开管控（可随时在开关中重新开启）", Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---- 情景模式、睡眠作息与常用时间档位中心 ----

    private fun showScenarioAndSleepHubDialog() {
        val today = LocalDate.now()
        val sleepCfg = store.getSleepSchedule()
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)
        val singleFocus = store.getSingleAppFocus()

        val focusLabel = if (singleFocus.active) {
            "单应用专注锁定中：仅「${singleFocus.appLabel}」（点此结束或更换）"
        } else {
            "单应用专注锁定（只允许用某 1 个应用，其它全部禁止）"
        }

        val items = mutableListOf(
            "切换当前情景（当前：${store.describeActiveScenario(today)}）",
            focusLabel,
            "管理特殊情景档位（节假日居家 / 出行旅游 / 自定义）",
            "睡眠时间设置（${if (sleepCfg.enabled) sleepCfg.formatDisplay() else "未开启"}）",
            "管理常用时间档位预设（10/20、15/25、20/30 等）"
        )
        if (rewardOv != null) {
            val ovDesc = if (rewardOv == 0) "不限" else "${rewardOv / 60} 分钟"
            items.add("清除今日远程娱乐总限覆盖（当前：$ovDesc）")
        }

        AlertDialog.Builder(this)
            .setTitle("情景模式 · 单应用锁定 · 睡眠时间")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showSwitchActiveScenarioDialog()
                    1 -> showSingleAppFocusDialog()
                    2 -> showManageSpecialScenariosDialog()
                    3 -> showSleepScheduleDialog()
                    4 -> showManageTimePresetsDialog()
                    5 -> {
                        store.clearTodayRewardQuotaOverride()
                        AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "清除今日远程娱乐总限覆盖", "已恢复当前情景默认娱乐总时长")
                        KioskController.syncEnforcementPolicies(this)
                        refreshDiagnosticBar()
                        loadInstalledApps()
                        Toast.makeText(this, "已恢复当前情景的默认娱乐总时长", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showSingleAppFocusDialog() {
        val current = store.getSingleAppFocus()
        if (current.active) {
            val limitDesc = if (current.unlimitedDuringFocus) "专注期间不限时零遮拦" else "按该应用原控时规则计时"
            AlertDialog.Builder(this)
                .setTitle("单应用专注锁定中")
                .setMessage("当前仅允许使用「${current.appLabel}」（$limitDesc），其它所有应用均已禁止。")
                .setPositiveButton("结束单应用专注（恢复正常桌面）") { _, _ ->
                    store.clearSingleAppFocus()
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "结束单应用专注锁定",
                        "已解除「${current.appLabel}」独享锁定，恢复全部已开放应用",
                        current.packageName
                    )
                    KioskController.syncEnforcementPolicies(this)
                    refreshDiagnosticBar()
                    loadInstalledApps()
                    Toast.makeText(this, "已结束单应用专注，恢复正常受控桌面", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("更换锁定应用") { _, _ ->
                    showPickSingleFocusAppDialog()
                }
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
            .filter { it != packageName && it != "com.miui.home" }
            .mapNotNull { pkg ->
                val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                pkg to ai.loadLabel(pm).toString()
            }
            .sortedBy { it.second }

        if (apps.isEmpty()) return
        val labels = apps.map { it.second }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择唯一允许使用的应用（其它全部禁止）")
            .setItems(labels) { _, which ->
                val (pkg, label) = apps[which]
                confirmEnableSingleAppFocus(pkg, label)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmEnableSingleAppFocus(pkg: String, label: String) {
        val options = arrayOf(
            "开启单应用锁定（本次不限时 · 零遮拦，适合网课/作业）",
            "开启单应用锁定（仍按该应用原规则计时与休息）"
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
                refreshDiagnosticBar()
                loadInstalledApps()
                Toast.makeText(this, "已锁定为仅允许「$label」，其它软件全部禁止", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSwitchActiveScenarioDialog() {
        val specials = store.getSpecialScenarios()
        val ids = mutableListOf(SpecialScenario.ACTIVE_AUTO)
        val labels = mutableListOf("日常自动（周一~周五走工作日，周六日走周末）")
        specials.forEach { sp ->
            ids.add(sp.id)
            labels.add("特殊情景：${sp.name}")
        }
        val currentId = store.resolveEffectiveScenarioId(LocalDate.now())
        val checkedIdx = ids.indexOf(currentId).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("一键切换当前生效情景（原计划自动保留）")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                store.activeScenarioId = ids[which]
                store.clearTodayRewardQuotaOverride()
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "切换全局情景：${labels[which]}",
                    "scenarioId=${ids[which]}"
                )
                KioskController.syncEnforcementPolicies(this)
                refreshDiagnosticBar()
                loadInstalledApps()
                Toast.makeText(this, "已切换为：${labels[which]}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManageSpecialScenariosDialog() {
        val list = store.getSpecialScenarios()
        val labels = list.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("管理特殊情景（点击可改名或删除）")
            .setItems(labels) { _, which ->
                showEditSpecialScenarioDialog(list[which])
            }
            .setPositiveButton("新增特殊情景") { _, _ ->
                showEditSpecialScenarioDialog(null)
            }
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
                Toast.makeText(this, "已保存特殊情景「$name」（可在「管理分类」中为其配时长）", Toast.LENGTH_LONG).show()
                refreshDiagnosticBar()
            }
            .setNegativeButton("取消", null)

        if (existing != null &&
            existing.id != SpecialScenario.ID_HOLIDAY &&
            existing.id != SpecialScenario.ID_TRAVEL
        ) {
            builder.setNeutralButton("删除") { _, _ ->
                if (store.deleteSpecialScenario(existing.id)) {
                    Toast.makeText(this, "已删除「${existing.name}」", Toast.LENGTH_SHORT).show()
                    refreshDiagnosticBar()
                }
            }
        }
        builder.show()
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
            text = "开启全平板睡眠时间保护（睡眠时段内不可使用）"
            isChecked = current.enabled
            textSize = 15f
        }
        root.addView(cbEnabled)

        root.addView(TextView(ctx).apply {
            text = "睡眠起止时段（支持跨午夜，如 23:00-09:00）："
            textSize = 13f
            setPadding(0, 14, 0, 4)
        })
        val etWindow = EditText(ctx).apply {
            hint = "23:00-09:00"
            setText(current.formatDisplay())
        }
        root.addView(etWindow)

        val cbApplyUnlimited = CheckBox(ctx).apply {
            text = "睡眠时段同样限制「不限时/网课」软件（建议勾选）"
            isChecked = current.applyToUnlimitedApps
            setPadding(0, 10, 0, 10)
        }
        root.addView(cbApplyUnlimited)

        val btnToggleBypass = Button(ctx).apply {
            text = if (isBypassedNow) "恢复本次睡眠限制" else "临时关闭本次睡眠限制（天亮后自动恢复）"
            setOnClickListener {
                if (store.sleepBypassUntilEpochSec > System.currentTimeMillis() / 1000L) {
                    store.sleepBypassUntilEpochSec = 0L
                    AuditLogStore.get(ctx).logEvent(AuditEventType.POLICY_CHANGE, "恢复本次睡眠限制", "家长在管理台恢复睡眠时间保护")
                    KioskController.syncEnforcementPolicies(ctx)
                    refreshDiagnosticBar()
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
                    AuditLogStore.get(ctx).logEvent(AuditEventType.POLICY_CHANGE, "临时关闭本次睡眠限制", "睡眠时段 ${tmpCfg.formatDisplay()} 本次临时放行，天亮自动恢复")
                    KioskController.syncEnforcementPolicies(ctx)
                    refreshDiagnosticBar()
                    Toast.makeText(ctx, "已临时关闭本次睡眠限制（本次睡眠结束后自动恢复）", Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(btnToggleBypass)

        AlertDialog.Builder(ctx)
            .setTitle("睡眠时间设置")
            .setMessage("说明：睡眠期间家长发 1 个 6 位单次加时码即可同时绕过睡眠与冷却，或发 1 个「临时关睡眠」口令跳过今晚。")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val parsed = TimeWindow.parseSingle(etWindow.text.toString())
                if (cbEnabled.isChecked && parsed == null) {
                    Toast.makeText(ctx, "时间格式不正确，请按 23:00-09:00 格式填写", Toast.LENGTH_LONG).show()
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
                    "开关=${updated.enabled}，时段=${updated.formatDisplay()}，限制不限时应用=${updated.applyToUnlimitedApps}"
                )
                KioskController.syncEnforcementPolicies(ctx)
                refreshDiagnosticBar()
                loadInstalledApps()
                Toast.makeText(ctx, "睡眠时间设置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManageTimePresetsDialog() {
        val presets = store.getTimePresets()
        val labels = presets.map { p ->
            if (p.isUnlimited) "${p.name}（不限时）"
            else "${p.name}（单次 ${p.singleSessionLimitSec / 60}分 / 休 ${p.cooldownSec / 60}分）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("常用单次/休息档位预设（点击编辑或删除）")
            .setItems(labels) { _, which ->
                showEditTimePresetDialog(presets[which])
            }
            .setPositiveButton("新增档位") { _, _ ->
                showEditTimePresetDialog(null)
            }
            .setNegativeButton("完成", null)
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
            .setTitle(if (existing == null) "保存为常用时间档位" else "编辑时间档位")
            .setView(root)
            .setPositiveButton("保存档位") { _, _ ->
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
                Toast.makeText(ctx, "已保存档位「$finalName」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null && store.getTimePresets().size > 1) {
            builder.setNeutralButton("删除档位") { _, _ ->
                if (store.deleteTimePreset(existing.id)) {
                    Toast.makeText(ctx, "已删除档位「${existing.name}」", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    // ---- 动态分类管理器（含多情景时间配置与分类共享计时开关） ----

    private fun showCategoryManagerDialog() {
        val categories = store.getCategories()
        val labels = categories.map { cat ->
            val shareTag = if (cat.sharedTimingEnabled) "共享计时" else "单App独立"
            "${cat.name}（${cat.palette.displayName} · $shareTag）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("管理分类与情景规则（点击配置）")
            .setItems(labels) { _, which ->
                showCategoryEditDialog(categories[which])
            }
            .setPositiveButton("新增分类") { _, _ ->
                showCategoryEditDialog(null)
            }
            .setNegativeButton("完成", null)
            .show()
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
            text = "分类内所有应用共享计时与联动休息（娱乐/游戏建议开启，防换软件继续刷）"
            isChecked = existing?.sharedTimingEnabled ?: true
            setPadding(0, 12, 0, 8)
        }
        root.addView(cbShared)

        if (existing != null) {
            val btnEditSchedules = Button(ctx).apply {
                text = "配置本分类各情景时长（工作日 / 周末 / 特殊）"
                setOnClickListener {
                    val latest = store.getCategoryMap()[existing.id] ?: existing
                    showCategoryScenarioPickerDialog(latest)
                }
            }
            root.addView(btnEditSchedules)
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
                val target = latest?.copy(
                    name = name,
                    colorKey = chosenPalette.key,
                    sharedTimingEnabled = cbShared.isChecked
                ) ?: CategoryConfig(
                    id = newId,
                    name = name,
                    colorKey = chosenPalette.key,
                    sharedTimingEnabled = cbShared.isChecked,
                    scenarioRules = CategoryConfig.defaultScenarioRulesFor(newId)
                )
                store.upsertCategory(target)
                KioskController.syncEnforcementPolicies(ctx)
                loadInstalledApps()
                Toast.makeText(ctx, "已保存分类「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null && store.getCategories().size > 1) {
            builder.setNeutralButton("删除分类") { _, _ ->
                if (store.deleteCategory(existing.id)) {
                    KioskController.syncEnforcementPolicies(ctx)
                    loadInstalledApps()
                    Toast.makeText(ctx, "已删除「${existing.name}」，其下应用已自动移至首个分类", Toast.LENGTH_LONG).show()
                }
            }
        }
        builder.show()
    }

    private fun showCategoryScenarioPickerDialog(category: CategoryConfig) {
        val specials = store.getSpecialScenarios()
        val keys = mutableListOf(SpecialScenario.KEY_WEEKDAY, SpecialScenario.KEY_WEEKEND)
        val titles = mutableListOf("工作日（周一至周五）", "周末（周六、周日）")
        specials.forEach { sp ->
            keys.add(sp.id)
            titles.add("特殊情景：${sp.name}")
        }

        val labels = keys.mapIndexed { idx, key ->
            val r = category.ruleForScenario(key)
            val summary = if (r.isCompletelyUnlimited) {
                "不限时（零遮拦）"
            } else {
                val single = TimeFormatters.formatMinutesSummary(r.singleSessionLimitSec)
                val cd = if (r.singleSessionLimitSec > 0) "/休${r.cooldownSec / 60}分" else ""
                val daily = if (r.dailyQuotaSec > 0) " · 日限${TimeFormatters.formatMinutesSummary(r.dailyQuotaSec)}" else " · 日总量不限"
                "单次$single$cd$daily"
            }
            "${titles[idx]}  →  $summary"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("「${category.name}」各情景规则（自动保存）")
            .setItems(labels) { _, which ->
                showCategorySingleScheduleEditor(category, keys[which], titles[which])
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showCategorySingleScheduleEditor(
        category: CategoryConfig,
        scenarioKey: String,
        scenarioTitle: String
    ) {
        val ctx = this
        val cur = category.ruleForScenario(scenarioKey)
        val presets = store.getTimePresets()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 20, 52, 12)
        }

        root.addView(TextView(ctx).apply {
            text = "一键套用预设档位："
            textSize = 13f
            setPadding(0, 4, 0, 6)
        })

        val presetStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(HorizontalScrollView(ctx).apply { addView(presetStrip) })

        fun addField(label: String, initialMin: Int): EditText {
            root.addView(TextView(ctx).apply { text = label; textSize = 13f; setPadding(0, 10, 0, 2) })
            return EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMin.toString())
            }.also { root.addView(it) }
        }

        val etSingleMin = addField("单次最长可用时长（分钟，0 表示不限时）：", cur.singleSessionLimitSec / 60)
        val etCooldownMin = addField("单次用完后强制休息时长（分钟）：", cur.cooldownSec / 60)
        val etMergeMin = addField("防切桌面刷零合并窗口（分钟）：", cur.mergeWindowSec / 60)
        val etDailyMin = addField("本情景每日总时长上限（分钟，0 表示当日总量不限，如 120 = 2小时）：", cur.dailyQuotaSec / 60)

        root.addView(TextView(ctx).apply {
            text = "允许开放时段（如 18:30-21:00，留空表示全天开放）："
            textSize = 13f
            setPadding(0, 10, 0, 2)
        })
        val etWindows = EditText(ctx).apply {
            hint = "留空全天开放"
            setText(cur.formatWindowsInput())
        }
        root.addView(etWindows)

        presets.forEach { p ->
            presetStrip.addView(Button(ctx).apply {
                text = p.name
                textSize = 12f
                setOnClickListener {
                    etSingleMin.setText((p.singleSessionLimitSec / 60).toString())
                    etCooldownMin.setText((p.cooldownSec / 60).toString())
                    etMergeMin.setText((p.mergeWindowSec / 60).toString())
                    if (p.isUnlimited) {
                        etDailyMin.setText("0")
                        etWindows.setText("")
                    }
                }
            })
        }

        AlertDialog.Builder(ctx)
            .setTitle("「${category.name}」· $scenarioTitle")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val newRule = ScheduleRule(
                    singleSessionLimitSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    cooldownSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    mergeWindowSec = ((etMergeMin.text.toString().toIntOrNull() ?: 5).coerceAtLeast(1)) * 60,
                    dailyQuotaSec = (etDailyMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    allowedWindows = TimeWindow.parseList(etWindows.text.toString())
                )
                val latestCat = store.getCategoryMap()[category.id] ?: category
                val updatedMap = latestCat.scenarioRules.toMutableMap()
                updatedMap[scenarioKey] = newRule
                val updatedCat = latestCat.copy(scenarioRules = updatedMap)
                store.upsertCategory(updatedCat)
                KioskController.syncEnforcementPolicies(ctx)
                loadInstalledApps()
                Toast.makeText(ctx, "已自动保存「${category.name}」的 $scenarioTitle 规则", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("存为常用档位") { _, _ ->
                val sMin = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                val cMin = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                showEditTimePresetDialog(null, initialSingleMin = sMin, initialCooldownMin = cMin)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---- Device Owner 零弹窗静默自动更新面板 ----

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
            text = buildString {
                append("当前版本：v$verName ($verCode)\n")
                append(
                    if (isDo) {
                        "静默自更新状态：已就绪（已具备 Device Owner 权限，升级无需弹窗确认，完成后自动回到受控桌面）"
                    } else {
                        "静默自更新状态：未激活 Device Owner（更新时将弹出系统安装确认页）"
                    }
                )
            }
            textSize = 13f
        })

        root.addView(TextView(ctx).apply {
            text = "更新清单地址（version.json 公网 URL）："
            textSize = 13f
            setPadding(0, 16, 0, 4)
        })
        val etUrl = EditText(ctx).apply {
            hint = "https://你的域名/pad-time-guard/version.json"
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

        AlertDialog.Builder(ctx)
            .setTitle("应用内静默自动升级")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("保存并立即检查升级") { _, _ ->
                val url = etUrl.text?.toString()?.trim().orEmpty()
                store.updateManifestUrl = url
                store.autoSilentUpdateEnabled = cbAuto.isChecked
                runManualUpdateCheck(url)
            }
            .setNeutralButton("仅保存设置") { _, _ ->
                store.updateManifestUrl = etUrl.text?.toString()?.trim().orEmpty()
                store.autoSilentUpdateEnabled = cbAuto.isChecked
                Toast.makeText(ctx, "自动更新配置已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun runManualUpdateCheck(manifestUrl: String) {
        Toast.makeText(this, "正在检查新版本...", Toast.LENGTH_SHORT).show()
        Thread {
            val updater = SilentApkUpdater(applicationContext)
            when (val res = updater.checkUpdate(manifestUrl)) {
                is SilentApkUpdater.CheckResult.UpToDate -> runOnUiThread {
                    Toast.makeText(this, "当前已是最新版本 v${res.currentVersion} (${res.currentCode})", Toast.LENGTH_LONG).show()
                }
                is SilentApkUpdater.CheckResult.Error -> runOnUiThread {
                    Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
                is SilentApkUpdater.CheckResult.HasUpdate -> {
                    val dlRes = updater.downloadAndCommitInstall(res.info) { statusMsg ->
                        runOnUiThread {
                            Toast.makeText(this, statusMsg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (dlRes.isFailure) {
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                "下载或静默安装失败：${dlRes.exceptionOrNull()?.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }.start()
    }

    // ---- 应用列表与极简应用配置弹窗 ----

    private fun loadInstalledApps() {
        val pm = packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolves = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
        val existingRules = store.getAllRules()
        val states = store.getAllStates()
        val categoryMap = store.getCategoryMap()
        val fallbackCat = store.getCategories().first()
        val today = LocalDate.now()
        val todayKey = today.toString()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)

        val items = resolves
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName && it != "com.miui.home" }
            .mapNotNull { pkg ->
                val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                val label = appInfo.loadLabel(pm).toString()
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
                    icon = appInfo.loadIcon(pm),
                    rule = rule,
                    categoryName = cat.name,
                    effectiveSchedule = effSchedule,
                    usedTodayMinutes = usedTodayMin
                )
            }
            .sortedWith(compareByDescending<InstalledAppItem> { it.rule.allowedInLauncher }.thenBy { it.label })

        adapter.submitList(items)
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
            text = "允许显示在孩子受控桌面上（勾选即加入白名单）"
            isChecked = workingRule.allowedInLauncher
            textSize = 15f
        }
        rootLayout.addView(cbAllow)

        rootLayout.addView(Button(ctx).apply {
            text = "仅锁定在这 1 个应用（单应用专注模式，其它全禁）"
            textSize = 13f
            setOnClickListener {
                confirmEnableSingleAppFocus(item.packageName, item.label)
            }
        })

        rootLayout.addView(TextView(ctx).apply {
            text = "所属分类（分类规则自动保存，在「管理分类」中统一维护）："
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

        rootLayout.addView(TextView(ctx).apply {
            text = "时间规则生效方式："
            textSize = 13f
            setPadding(0, 10, 0, 4)
        })
        val rgPolicyMode = RadioGroup(ctx).apply { orientation = RadioGroup.VERTICAL }
        val rbFollow = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "跟随所属分类当前情景（推荐，免填时间）"
        }
        val rbOverrideSession = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "跟随分类总限，仅单独覆盖本应用单次/休息档位（适合游戏等特例）"
        }
        val rbStandalone = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "完全独立自定义本应用规则（不随分类情景变化）"
        }
        rgPolicyMode.addView(rbFollow)
        rgPolicyMode.addView(rbOverrideSession)
        rgPolicyMode.addView(rbStandalone)
        rgPolicyMode.check(
            when (workingRule.policyMode) {
                AppPolicyInheritance.FOLLOW_CATEGORY -> rbFollow.id
                AppPolicyInheritance.OVERRIDE_SESSION_ONLY -> rbOverrideSession.id
                AppPolicyInheritance.CUSTOM_STANDALONE -> rbStandalone.id
            }
        )
        rootLayout.addView(rgPolicyMode)

        // 覆盖单次/休息档位区块
        val sessionSection = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        sessionSection.addView(TextView(ctx).apply {
            text = "一键套用预设时间档位："
            textSize = 13f
            setPadding(0, 12, 0, 4)
        })
        val presetStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        sessionSection.addView(HorizontalScrollView(ctx).apply { addView(presetStrip) })

        fun buildNumberField(parent: LinearLayout, label: String, initialMinutes: Int): EditText {
            parent.addView(TextView(ctx).apply { text = label; textSize = 13f; setPadding(0, 10, 0, 2) })
            return EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMinutes.toString())
            }.also { parent.addView(it) }
        }

        val etSingleMin = buildNumberField(sessionSection, "单次最长可用时长（分钟，0 表示不限时）：", workingRule.singleSessionLimitSec / 60)
        val etCooldownMin = buildNumberField(sessionSection, "单次用完后强制冷却休息时长（分钟）：", workingRule.cooldownSec / 60)
        val etMergeMin = buildNumberField(sessionSection, "防切桌面刷零合并窗口（分钟）：", workingRule.mergeWindowSec / 60)
        rootLayout.addView(sessionSection)

        // 完全独立模式才显示的日限额与开放时段区块
        val standaloneSection = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val etWeekdayMin = buildNumberField(standaloneSection, "周一至周五每日总额度上限（分钟，0 表示不限）：", workingRule.weekdayDailyQuotaSec / 60)
        val etWeekendMin = buildNumberField(standaloneSection, "周末每日总额度上限（分钟，0 表示不限）：", workingRule.weekendDailyQuotaSec / 60)
        standaloneSection.addView(TextView(ctx).apply {
            text = "允许开放时间段（如 18:30-20:30，留空表示全天开放）："
            textSize = 13f
            setPadding(0, 10, 0, 2)
        })
        val etWindows = EditText(ctx).apply {
            hint = "留空全天开放"
            setText(workingRule.formatWindowsInput())
        }
        standaloneSection.addView(etWindows)
        rootLayout.addView(standaloneSection)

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
                        etWeekdayMin.setText("0")
                        etWeekendMin.setText("0")
                        etWindows.setText("")
                    }
                }
            })
        }

        fun updateSectionVisibility() {
            when (rgPolicyMode.checkedRadioButtonId) {
                rbFollow.id -> {
                    sessionSection.visibility = View.GONE
                    standaloneSection.visibility = View.GONE
                }
                rbOverrideSession.id -> {
                    sessionSection.visibility = View.VISIBLE
                    standaloneSection.visibility = View.GONE
                }
                else -> {
                    sessionSection.visibility = View.VISIBLE
                    standaloneSection.visibility = View.VISIBLE
                }
            }
        }
        updateSectionVisibility()
        rgPolicyMode.setOnCheckedChangeListener { _, _ -> updateSectionVisibility() }

        val scroll = ScrollView(ctx).apply { addView(rootLayout) }

        AlertDialog.Builder(ctx)
            .setTitle("配置「${item.label}」")
            .setView(scroll)
            .setPositiveButton("保存规则") { _, _ ->
                val chosenCatId = radioIdToCategoryId[rgCategory.checkedRadioButtonId]
                    ?: categories.first().id
                val chosenMode = when (rgPolicyMode.checkedRadioButtonId) {
                    rbFollow.id -> AppPolicyInheritance.FOLLOW_CATEGORY
                    rbOverrideSession.id -> AppPolicyInheritance.OVERRIDE_SESSION_ONLY
                    else -> AppPolicyInheritance.CUSTOM_STANDALONE
                }
                val singleSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val cdSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val mergeSec = ((etMergeMin.text.toString().toIntOrNull() ?: 5).coerceAtLeast(1)) * 60
                val wdSec = (etWeekdayMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val weSec = (etWeekendMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val parsedWindows = TimeWindow.parseList(etWindows.text.toString())

                workingRule = AppRule(
                    packageName = item.packageName,
                    appLabel = item.label,
                    allowedInLauncher = cbAllow.isChecked,
                    categoryId = chosenCatId,
                    policyMode = chosenMode,
                    singleSessionLimitSec = singleSec,
                    cooldownSec = cdSec,
                    mergeWindowSec = mergeSec,
                    weekdayDailyQuotaSec = wdSec,
                    weekendDailyQuotaSec = weSec,
                    allowedWindows = parsedWindows
                )
                store.saveRule(workingRule)
                AuditLogStore.get(ctx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "修改应用策略「${item.label}」",
                    "开放=${workingRule.allowedInLauncher}，模式=${workingRule.policyMode.name}",
                    item.packageName
                )
                KioskController.syncEnforcementPolicies(ctx)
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
            append("离线共享密钥（粘进手机浏览器打开的 parent_totp_keygen.html，无需服务器即可离线算码）：\n\n")
            append(secret).append("\n\n")
            append("当前 5 分钟窗口实时口令预览（一次解锁只需 1 个口令）：\n")
            append("• 单次放行 +10 分钟：").append(code(TotpAction.AppBonus(10))).append("\n")
            append("• 单次放行 +15 分钟：").append(code(TotpAction.AppBonus(15))).append("\n")
            append("• 单次放行 +20 分钟：").append(code(TotpAction.AppBonus(20))).append("\n")
            append("• 单次放行 +30 分钟：").append(code(TotpAction.AppBonus(30))).append("\n")
            append("• 临时关闭本次睡眠：").append(code(TotpAction.BypassSleepOnce)).append("\n")
            append("• 结束单应用专注锁定：").append(code(TotpAction.ExitSingleAppFocus)).append("\n")
            append("• 今日切「节假日居家」：").append(code(TotpAction.ScenarioHoliday)).append("\n")
            append("• 今日切「出行旅游」：").append(code(TotpAction.ScenarioTravel)).append("\n")
            append("• 今日娱乐总限 2 小时：").append(code(TotpAction.RewardDailyQuota(120)))
        }

        AlertDialog.Builder(this)
            .setTitle("离线远程 6 位口令密钥")
            .setMessage(msg)
            .setPositiveButton("复制密钥") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("PadGuardSecret", secret))
                Toast.makeText(this, "密钥已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("重置新密钥") { _, _ ->
                store.regenerateTotpSecret()
                AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "重置离线口令密钥", "旧 16 位共享密钥已作废")
                Toast.makeText(this, "已生成全新密钥，请同步更新家长手机上的密钥", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showChangePinDialog() {
        val input = EditText(this).apply {
            hint = "输入新的 4-8 位家长数字密码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("修改家长密码")
            .setView(box)
            .setPositiveButton("确认修改") { _, _ ->
                val newPin = input.text?.toString()?.trim().orEmpty()
                if (newPin.length !in 4..8 || newPin.any { !it.isDigit() }) {
                    Toast.makeText(this, "密码需为 4 到 8 位纯数字", Toast.LENGTH_SHORT).show()
                } else {
                    store.setupOrUpdatePin(newPin)
                    AuditLogStore.get(this).logEvent(AuditEventType.POLICY_CHANGE, "修改家长密码", "家长在管理台更新了 PIN 密码")
                    Toast.makeText(this, "家长密码已更新", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmReleaseDeviceOwner() {
        AlertDialog.Builder(this)
            .setTitle("确认解除 Device Owner 管控？")
            .setMessage("解除后将恢复全部挂起应用、释放默认桌面锁定并允许直接卸载本软件（后续若需重新激活需再次连接电脑运行 ADB 命令）。")
            .setPositiveButton("确认解除") { _, _ ->
                val ok = KioskController.releaseDeviceOwnerForUninstall(this)
                if (ok) {
                    Toast.makeText(this, "已彻底解除 Device Owner 管控，现在可自由卸载或还原平板", Toast.LENGTH_LONG).show()
                    refreshDiagnosticBar()
                } else {
                    Toast.makeText(this, "解除失败或当前非 Device Owner 状态", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private data class InstalledAppItem(
        val packageName: String,
        val label: String,
        val icon: Drawable,
        val rule: AppRule,
        val categoryName: String,
        val effectiveSchedule: ScheduleRule,
        val usedTodayMinutes: Int
    )

    private inner class InstalledAppRuleAdapter(
        private val onEdit: (InstalledAppItem) -> Unit,
        private val onQuickBonus15: (InstalledAppItem) -> Unit
    ) : RecyclerView.Adapter<InstalledAppRuleAdapter.VH>() {

        private val list = mutableListOf<InstalledAppItem>()

        fun submitList(items: List<InstalledAppItem>) {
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
            holder.ivRowIcon.setImageDrawable(item.icon)
            holder.tvRowAppName.text = item.label

            val r = item.rule
            val eff = item.effectiveSchedule
            holder.tvRowRuleDesc.text = if (!r.allowedInLauncher) {
                "未开放（受控桌面隐藏）"
            } else {
                buildString {
                    append("【").append(item.categoryName).append("】 ")
                    val modeTag = when (r.policyMode) {
                        AppPolicyInheritance.FOLLOW_CATEGORY -> "随分类"
                        AppPolicyInheritance.OVERRIDE_SESSION_ONLY -> "单次覆盖"
                        AppPolicyInheritance.CUSTOM_STANDALONE -> "独立"
                    }
                    append("[$modeTag] ")
                    if (eff.isCompletelyUnlimited) {
                        append("不限时 · 零遮拦")
                    } else {
                        append("单次: ").append(TimeFormatters.formatMinutesSummary(eff.singleSessionLimitSec))
                        if (eff.singleSessionLimitSec > 0) {
                            append(" / 休: ").append(TimeFormatters.formatMinutesSummary(eff.cooldownSec))
                        }
                        append(" / 今日上限: ").append(TimeFormatters.formatMinutesSummary(eff.dailyQuotaSec))
                        if (eff.allowedWindows.isNotEmpty()) {
                            append(" / 时段: ").append(eff.formatWindowsInput())
                        }
                    }
                    append("  (今日已用 ${item.usedTodayMinutes} 分钟)")
                }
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
            val btnQuickBonus15: Button = view.findViewById(R.id.btnQuickBonus15)
            val btnEditRule: Button = view.findViewById(R.id.btnEditRule)
        }
    }
}
