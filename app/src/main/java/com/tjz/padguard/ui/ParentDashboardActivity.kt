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
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.CategoryPalette
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.TotpExtensionVerifier
import com.tjz.padguard.updater.SilentApkUpdater
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate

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
        val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()

        val guardStatusLabel = when (store.guardMode) {
            GuardMode.LOCKED -> "已锁定"
            GuardMode.TEMP_DESKTOP_KEEP_GUARD -> "原桌面管控中"
            GuardMode.TEMP_DESKTOP_UNLOCKED -> "临时解锁"
            GuardMode.PERMANENT_UNLOCKED -> "永久解开"
        }

        tvSystemStatusSummary.text = buildString {
            append("版本: v").append(verName).append(" (").append(verCode).append(")")
            append("   |   管控: ").append(guardStatusLabel)
            append("   |   Device Owner: ").append(if (isDo) "已激活" else "未激活")
            append("   |   使用统计: ").append(if (hasUsage) "已开启" else "未开启")
            append("   |   默认桌面: ").append(if (isHome) "已接管" else "未接管")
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

    // ---- 动态分类管理器（支持自定义增、删、改名、选色） ----

    private fun showCategoryManagerDialog() {
        val categories = store.getCategories()
        val labels = categories.map { "${it.name}（${it.palette.displayName}）" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("管理自定义分类（点击可编辑或删除）")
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
            hint = "输入分类名称，如 语文英语 / 绘本阅读 / 周末动画"
            setText(existing?.name.orEmpty())
        }
        root.addView(TextView(ctx).apply {
            text = "分类名称："
            textSize = 13f
        })
        root.addView(etName)

        root.addView(TextView(ctx).apply {
            text = "标签配色："
            textSize = 13f
            setPadding(0, 16, 0, 6)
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
                val target = existing?.copy(name = name, colorKey = chosenPalette.key)
                    ?: CategoryConfig(
                        id = "cat_${System.currentTimeMillis()}",
                        name = name,
                        colorKey = chosenPalette.key
                    )
                store.upsertCategory(target)
                loadInstalledApps()
                Toast.makeText(ctx, "已保存分类「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)

        if (existing != null && store.getCategories().size > 1) {
            builder.setNeutralButton("删除分类") { _, _ ->
                if (store.deleteCategory(existing.id)) {
                    loadInstalledApps()
                    Toast.makeText(ctx, "已删除「${existing.name}」，其下应用已自动移至首个分类", Toast.LENGTH_LONG).show()
                }
            }
        }
        builder.show()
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
            hint = "https://gitlab.com/你的用户名/仓库/-/releases/permalink/latest/downloads/version.json"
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

    private fun loadInstalledApps() {
        val pm = packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolves = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
        val existingRules = store.getAllRules()
        val states = store.getAllStates()
        val categoryMap = store.getCategoryMap()
        val fallbackCat = store.getCategories().first()
        val todayKey = LocalDate.now().toString()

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
                    categoryId = fallbackCat.id
                )
                val catName = categoryMap[rule.categoryId]?.name ?: fallbackCat.name
                val usedTodayMin = states[pkg]?.takeIf { it.dateKey == todayKey }?.todayUsedSec?.div(60) ?: 0
                InstalledAppItem(
                    packageName = pkg,
                    label = label,
                    icon = appInfo.loadIcon(pm),
                    rule = rule,
                    categoryName = catName,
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

        // 动态自定义分类单选组
        rootLayout.addView(TextView(ctx).apply {
            text = "所属桌面分类（可在顶部「管理分类」中自由增删）："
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
                text = "${cat.name}（${cat.palette.displayName}）"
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

        fun applyTimingPreset(preset: AppRule) {
            cbAllow.isChecked = preset.allowedInLauncher
            etSingleMin.setText((preset.singleSessionLimitSec / 60).toString())
            etCooldownMin.setText((preset.cooldownSec / 60).toString())
            etMergeMin.setText((preset.mergeWindowSec / 60).toString())
            etWeekdayMin.setText((preset.weekdayDailyQuotaSec / 60).toString())
            etWeekendMin.setText((preset.weekendDailyQuotaSec / 60).toString())
            etWindows.setText(preset.formatWindowsInput())
        }

        presetRow.addView(Button(ctx).apply {
            text = "预设：不限时"
            textSize = 12f
            setOnClickListener { applyTimingPreset(AppRule.presetUnlimitedStudy(item.packageName, item.label)) }
        })
        presetRow.addView(Button(ctx).apply {
            text = "预设：护眼40分/休10分"
            textSize = 12f
            setOnClickListener { applyTimingPreset(AppRule.presetEyeCareStudy(item.packageName, item.label)) }
        })
        presetRow.addView(Button(ctx).apply {
            text = "预设：娱乐15分/休45分"
            textSize = 12f
            setOnClickListener { applyTimingPreset(AppRule.presetStrictReward(item.packageName, item.label)) }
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
                val chosenCategoryId = radioIdToCategoryId[rgCategory.checkedRadioButtonId]
                    ?: categories.first().id

                workingRule = AppRule(
                    packageName = item.packageName,
                    appLabel = item.label,
                    allowedInLauncher = cbAllow.isChecked,
                    categoryId = chosenCategoryId,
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
        val categoryName: String,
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
                    append("【").append(item.categoryName).append("】 ")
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
