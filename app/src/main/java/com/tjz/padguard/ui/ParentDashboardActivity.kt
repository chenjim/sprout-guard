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
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.AppCategory
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.TotpExtensionVerifier
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate

class ParentDashboardActivity : AppCompatActivity() {

    private lateinit var store: PolicyStore
    private lateinit var tvSystemStatusSummary: TextView
    private lateinit var cbAutoRelockScreenOff: CheckBox
    private lateinit var btnGrantUsagePerm: Button
    private lateinit var btnReleaseDeviceOwner: Button
    private lateinit var rvAllInstalledApps: RecyclerView
    private lateinit var adapter: InstalledAppRuleAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_parent_dashboard)

        store = PolicyStore.get(this)

        tvSystemStatusSummary = findViewById(R.id.tvSystemStatusSummary)
        cbAutoRelockScreenOff = findViewById(R.id.cbAutoRelockScreenOff)
        btnGrantUsagePerm = findViewById(R.id.btnGrantUsagePerm)
        btnReleaseDeviceOwner = findViewById(R.id.btnReleaseDeviceOwner)
        rvAllInstalledApps = findViewById(R.id.rvAllInstalledApps)

        rvAllInstalledApps.layoutManager = LinearLayoutManager(this)
        adapter = InstalledAppRuleAdapter(
            onEdit = { item -> showRuleEditorDialog(item) },
            onQuickBonus15 = { item ->
                val now = System.currentTimeMillis() / 1000L
                store.grantTemporaryBonus(item.packageName, 15, now, LocalDate.now())
                KioskController.syncEnforcementPolicies(this)
                loadInstalledApps()
                Toast.makeText(this, "已为「${item.label}」临时解封并增加 15 分钟", Toast.LENGTH_SHORT).show()
            }
        )
        rvAllInstalledApps.adapter = adapter

        cbAutoRelockScreenOff.isChecked = store.autoRelockOnScreenOff
        cbAutoRelockScreenOff.setOnCheckedChangeListener { _, checked ->
            store.autoRelockOnScreenOff = checked
        }

        findViewById<Button>(R.id.btnBackToKidsHome).setOnClickListener {
            KioskController.activateChildGuardNow(this)
            finish()
        }

        findViewById<Button>(R.id.btnSwitchParentDesktop).setOnClickListener {
            KioskController.switchToParentFreeDesktop(this)
            val tip = if (store.autoRelockOnScreenOff) {
                "已切回原系统桌面（按电源键息屏后将自动恢复受控桌面）"
            } else {
                "已切回原系统桌面（请记得用完后重新打开平板专注守护）"
            }
            Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
            finish()
        }

        findViewById<Button>(R.id.btnTotpKeyInfo).setOnClickListener {
            showTotpSecretDialog()
        }

        findViewById<Button>(R.id.btnChangePin).setOnClickListener {
            showChangePinDialog()
        }

        btnGrantUsagePerm.setOnClickListener {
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
        val isHome = KioskController.isDefaultHomeApp(this)

        tvSystemStatusSummary.text = buildString {
            append("Device Owner: ").append(if (isDo) "已激活" else "未激活")
            append("   |   使用统计: ").append(if (hasUsage) "已开启" else "未开启")
            append("   |   默认桌面: ").append(if (isHome) "已接管" else "未接管")
        }

        btnGrantUsagePerm.visibility = if (hasUsage) View.GONE else View.VISIBLE
        btnReleaseDeviceOwner.visibility = if (isDo) View.VISIBLE else View.GONE
    }

    private fun loadInstalledApps() {
        val pm = packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolves = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
        val existingRules = store.getAllRules()
        val states = store.getAllStates()
        val todayKey = LocalDate.now().toString()

        val items = resolves
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName && it != "com.miui.home" }
            .mapNotNull { pkg ->
                val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                val label = appInfo.loadLabel(pm).toString()
                val rule = existingRules[pkg] ?: AppRule(packageName = pkg, appLabel = label, allowedInLauncher = false)
                val usedTodayMin = states[pkg]?.takeIf { it.dateKey == todayKey }?.todayUsedSec?.div(60) ?: 0
                InstalledAppItem(
                    packageName = pkg,
                    label = label,
                    icon = appInfo.loadIcon(pm),
                    rule = rule,
                    usedTodayMinutes = usedTodayMin
                )
            }
            .sortedWith(compareByDescending<InstalledAppItem> { it.rule.allowedInLauncher }.thenBy { it.label })

        adapter.submitList(items)
    }

    private fun showRuleEditorDialog(item: InstalledAppItem) {
        var workingRule = item.rule.copy(appLabel = item.label)
        val ctx = this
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

        val rgCategory = RadioGroup(ctx).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 12, 0, 12)
        }
        val rbStudy = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "学习专注"
        }
        val rbReward = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = "限时娱乐"
        }
        rgCategory.addView(rbStudy)
        rgCategory.addView(rbReward)
        rgCategory.check(if (workingRule.category == AppCategory.STUDY) rbStudy.id else rbReward.id)
        rootLayout.addView(rgCategory)

        fun buildLabeledNumberField(label: String, initialMinutes: Int): EditText {
            val tv = TextView(ctx).apply {
                text = label
                textSize = 13f
                setPadding(0, 10, 0, 2)
            }
            val et = EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMinutes.toString())
            }
            rootLayout.addView(tv)
            rootLayout.addView(et)
            return et
        }

        val etSingleMin = buildLabeledNumberField("单次最长可用时长（分钟，填 0 表示单次不限时）：", workingRule.singleSessionLimitSec / 60)
        val etCooldownMin = buildLabeledNumberField("单次用完后强制冷却休息时长（分钟）：", workingRule.cooldownSec / 60)
        val etMergeMin = buildLabeledNumberField("防切桌面刷零合并窗口（分钟，离开未满此时间重进继续扣减本次时长）：", workingRule.mergeWindowSec / 60)
        val etWeekdayMin = buildLabeledNumberField("周一至周五每日总额度上限（分钟，0 表示不限）：", workingRule.weekdayDailyQuotaSec / 60)
        val etWeekendMin = buildLabeledNumberField("周末每日总额度上限（分钟，0 表示不限）：", workingRule.weekendDailyQuotaSec / 60)

        val tvWin = TextView(ctx).apply {
            text = "允许开放的时间段（如 18:30-20:30，多个用逗号分隔；留空表示全天开放）："
            textSize = 13f
            setPadding(0, 10, 0, 2)
        }
        val etWindows = EditText(ctx).apply {
            hint = "留空全天开放，或如 18:30-20:30"
            setText(workingRule.formatWindowsInput())
        }
        rootLayout.addView(tvWin)
        rootLayout.addView(etWindows)

        val presetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 16, 0, 4)
        }

        fun applyPresetToFields(preset: AppRule) {
            cbAllow.isChecked = preset.allowedInLauncher
            rgCategory.check(if (preset.category == AppCategory.STUDY) rbStudy.id else rbReward.id)
            etSingleMin.setText((preset.singleSessionLimitSec / 60).toString())
            etCooldownMin.setText((preset.cooldownSec / 60).toString())
            etMergeMin.setText((preset.mergeWindowSec / 60).toString())
            etWeekdayMin.setText((preset.weekdayDailyQuotaSec / 60).toString())
            etWeekendMin.setText((preset.weekendDailyQuotaSec / 60).toString())
            etWindows.setText(preset.formatWindowsInput())
        }

        presetRow.addView(Button(ctx).apply {
            text = "预设：纯学习不限"
            textSize = 12f
            setOnClickListener { applyPresetToFields(AppRule.presetUnlimitedStudy(item.packageName, item.label)) }
        })
        presetRow.addView(Button(ctx).apply {
            text = "预设：护眼40分/休10分"
            textSize = 12f
            setOnClickListener { applyPresetToFields(AppRule.presetEyeCareStudy(item.packageName, item.label)) }
        })
        presetRow.addView(Button(ctx).apply {
            text = "预设：娱乐15分/休45分"
            textSize = 12f
            setOnClickListener { applyPresetToFields(AppRule.presetStrictReward(item.packageName, item.label)) }
        })
        rootLayout.addView(presetRow)

        val scroll = ScrollView(ctx).apply { addView(rootLayout) }

        AlertDialog.Builder(ctx)
            .setTitle("配置「${item.label}」")
            .setView(scroll)
            .setPositiveButton("保存规则") { _, _ ->
                val singleSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val cdSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val mergeSec = ((etMergeMin.text.toString().toIntOrNull() ?: 5).coerceAtLeast(1)) * 60
                val wdSec = (etWeekdayMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val weSec = (etWeekendMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60
                val parsedWindows = com.tjz.padguard.policy.TimeWindow.parseList(etWindows.text.toString())

                workingRule = AppRule(
                    packageName = item.packageName,
                    appLabel = item.label,
                    allowedInLauncher = cbAllow.isChecked,
                    category = if (rgCategory.checkedRadioButtonId == rbStudy.id) AppCategory.STUDY else AppCategory.REWARD,
                    singleSessionLimitSec = singleSec,
                    cooldownSec = cdSec,
                    mergeWindowSec = mergeSec,
                    weekdayDailyQuotaSec = wdSec,
                    weekendDailyQuotaSec = weSec,
                    allowedWindows = parsedWindows
                )
                store.saveRule(workingRule)
                KioskController.syncEnforcementPolicies(ctx)
                loadInstalledApps()
                Toast.makeText(ctx, "已保存「${item.label}」控时策略", Toast.LENGTH_SHORT).show()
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
        val c10 = TotpExtensionVerifier.generateCode(secret, 10, now)
        val c20 = TotpExtensionVerifier.generateCode(secret, 20, now)
        val c30 = TotpExtensionVerifier.generateCode(secret, 30, now)

        val msg = buildString {
            append("离线加时共享密钥（请填入你手机上的 parent_totp_keygen.html 工具中保存）：\n\n")
            append(secret).append("\n\n")
            append("当前 5 分钟窗口实时有效口令预览：\n")
            append("• 临时加 10 分钟：").append(c10).append("\n")
            append("• 临时加 20 分钟：").append(c20).append("\n")
            append("• 临时加 30 分钟：").append(c30)
        }

        AlertDialog.Builder(this)
            .setTitle("离线远程临时加时密钥")
            .setMessage(msg)
            .setPositiveButton("复制密钥") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("PadGuardSecret", secret))
                Toast.makeText(this, "密钥已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("重置新密钥") { _, _ ->
                store.regenerateTotpSecret()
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
            holder.tvRowRuleDesc.text = if (!r.allowedInLauncher) {
                "未开放（受控桌面隐藏）"
            } else {
                buildString {
                    append("【").append(r.category.label).append("】 ")
                    append("单次: ").append(TimeFormatters.formatMinutesSummary(r.singleSessionLimitSec))
                    if (r.singleSessionLimitSec > 0) {
                        append(" / 冷却: ").append(TimeFormatters.formatMinutesSummary(r.cooldownSec))
                    }
                    append(" / 工作日上限: ").append(TimeFormatters.formatMinutesSummary(r.weekdayDailyQuotaSec))
                    append(" / 周末上限: ").append(TimeFormatters.formatMinutesSummary(r.weekendDailyQuotaSec))
                    if (r.allowedWindows.isNotEmpty()) {
                        append(" / 时段: ").append(r.formatWindowsInput())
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
