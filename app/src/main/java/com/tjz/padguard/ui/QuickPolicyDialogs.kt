package com.tjz.padguard.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.policy.TimePreset
import com.tjz.padguard.policy.TimeWindow
import com.tjz.padguard.util.TimeFormatters
import java.time.LocalDate

/**
 * 供孩子首页快捷入口与家长管理台共用的分类规则 / 情景 / 单应用专注弹窗
 */
object QuickPolicyDialogs {

    fun showSwitchScenarioDialog(activity: Activity, onUpdated: () -> Unit) {
        val store = PolicyStore.get(activity)
        val specials = store.getSpecialScenarios()
        val ids = mutableListOf(SpecialScenario.ACTIVE_AUTO)
        val labels = mutableListOf("日常自动（周一~周五工作日 / 周六日周末）")
        specials.forEach { sp ->
            ids.add(sp.id)
            labels.add("特殊情景：${sp.name}")
        }
        val currentId = store.resolveEffectiveScenarioId(LocalDate.now())
        val checkedIdx = ids.indexOf(currentId).coerceAtLeast(0)

        AlertDialog.Builder(activity)
            .setTitle("切换当前情景（原计划自动保留）")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                store.activeScenarioId = ids[which]
                store.clearTodayRewardQuotaOverride()
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "首页快捷切换情景：${labels[which]}",
                    "scenarioId=${ids[which]}"
                )
                KioskController.syncEnforcementPolicies(activity)
                onUpdated()
                Toast.makeText(activity, "已切换为：${labels[which]}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showQuickCategoryRulesEntry(
        activity: Activity,
        selectedCategoryId: String?,
        onUpdated: () -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val categories = store.getCategories()
        val targetCat = selectedCategoryId?.let { id -> categories.firstOrNull { it.id == id } }
        if (targetCat != null) {
            showCategoryScenarioRulesDialog(activity, targetCat, onUpdated)
            return
        }

        val labels = categories.map { cat ->
            val shareTag = if (cat.sharedTimingEnabled) "共享计时" else "独立计时"
            "${cat.name}（$shareTag）"
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("选择要调整规则的分类")
            .setItems(labels) { _, which ->
                showCategoryScenarioRulesDialog(activity, categories[which], onUpdated)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showCategoryScenarioRulesDialog(
        activity: Activity,
        category: CategoryConfig,
        onUpdated: () -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val latestCat = store.getCategoryMap()[category.id] ?: category
        val specials = store.getSpecialScenarios()

        val keys = mutableListOf(SpecialScenario.KEY_WEEKDAY, SpecialScenario.KEY_WEEKEND)
        val titles = mutableListOf("工作日（周一至周五）", "周末（周六、周日）")
        specials.forEach { sp ->
            keys.add(sp.id)
            titles.add("特殊情景：${sp.name}")
        }

        val items = mutableListOf<String>()
        keys.forEachIndexed { idx, key ->
            val r = latestCat.ruleForScenario(key)
            val summary = if (r.isCompletelyUnlimited) {
                "不限时（零遮拦）"
            } else {
                val single = TimeFormatters.formatMinutesSummary(r.singleSessionLimitSec)
                val cd = if (r.singleSessionLimitSec > 0) "/休${r.cooldownSec / 60}分" else ""
                val daily = if (r.dailyQuotaSec > 0) " · 日限${TimeFormatters.formatMinutesSummary(r.dailyQuotaSec)}" else " · 日总量不限"
                "单次$single$cd$daily"
            }
            items.add("${titles[idx]}  →  $summary")
        }
        val shareStateText = if (latestCat.sharedTimingEnabled) "已开启（点此改为单 App 独立）" else "未开启（点此改为分类共享联动休息）"
        items.add("分类共享计时与联动休息：$shareStateText")
        items.add("⚡ 一键将全部情景设为不限时（像学习网课一样零遮拦）")

        AlertDialog.Builder(activity)
            .setTitle("调整「${latestCat.name}」规则与情景")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < keys.size) {
                    showCategorySingleScheduleEditor(activity, latestCat, keys[which], titles[which], onUpdated)
                } else if (which == keys.size) {
                    val toggled = latestCat.copy(sharedTimingEnabled = !latestCat.sharedTimingEnabled)
                    store.upsertCategory(toggled)
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "切换分类共享计时「${toggled.name}」",
                        "sharedTimingEnabled=${toggled.sharedTimingEnabled}"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(
                        activity,
                        if (toggled.sharedTimingEnabled) "已开启「${toggled.name}」共享计时与联动休息" else "已关闭「${toggled.name}」共享计时",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    val unlimitedCat = latestCat.copy(
                        scenarioRules = store.buildUnlimitedScenarioRules()
                    )
                    store.upsertCategory(unlimitedCat)
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "一键设分类「${unlimitedCat.name}」全情景不限时",
                        "工作日、周末及全部特殊情景均设为不限时零遮拦"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已将「${unlimitedCat.name}」全部情景设为不限时", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showCategorySingleScheduleEditor(
        activity: Activity,
        category: CategoryConfig,
        scenarioKey: String,
        scenarioTitle: String,
        onUpdated: () -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val cur = category.ruleForScenario(scenarioKey)
        val presets = store.getTimePresets()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 20, 52, 12)
        }

        root.addView(TextView(activity).apply {
            text = "一键套用预设档位："
            textSize = 13f
            setPadding(0, 4, 0, 6)
        })

        val presetStrip = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(HorizontalScrollView(activity).apply { addView(presetStrip) })

        fun addField(label: String, initialMin: Int): EditText {
            root.addView(TextView(activity).apply { text = label; textSize = 13f; setPadding(0, 10, 0, 2) })
            return EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMin.toString())
            }.also { root.addView(it) }
        }

        val etSingleMin = addField("单次最长可用时长（分钟，0 表示不限时）：", cur.singleSessionLimitSec / 60)
        val etCooldownMin = addField("单次用完后强制休息时长（分钟）：", cur.cooldownSec / 60)
        val etMergeMin = addField("防切桌面刷零合并窗口（分钟）：", cur.mergeWindowSec / 60)
        val etDailyMin = addField("本情景每日总时长上限（分钟，0 表示当日总量不限，如 120 = 2小时）：", cur.dailyQuotaSec / 60)

        root.addView(TextView(activity).apply {
            text = "允许开放时段（如 18:30-21:00，留空表示全天开放）："
            textSize = 13f
            setPadding(0, 10, 0, 2)
        })
        val etWindows = EditText(activity).apply {
            hint = "留空全天开放"
            setText(cur.formatWindowsInput())
        }
        root.addView(etWindows)

        presets.forEach { p ->
            presetStrip.addView(Button(activity).apply {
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

        AlertDialog.Builder(activity)
            .setTitle("「${category.name}」· $scenarioTitle")
            .setView(ScrollView(activity).apply { addView(root) })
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
                store.upsertCategory(latestCat.copy(scenarioRules = updatedMap))
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "修改分类规则「${category.name}」($scenarioTitle)",
                    "单次=${newRule.singleSessionLimitSec / 60}分，休息=${newRule.cooldownSec / 60}分，日限=${newRule.dailyQuotaSec / 60}分"
                )
                KioskController.syncEnforcementPolicies(activity)
                onUpdated()
                Toast.makeText(activity, "已保存「${category.name}」的 $scenarioTitle 规则", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("存为常用档位") { _, _ ->
                val sMin = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                val cMin = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0)
                val presetName = if (sMin == 0) "不限时" else "${sMin}分 / 休${cMin}分"
                store.upsertTimePreset(
                    TimePreset(
                        id = "preset_${System.currentTimeMillis()}",
                        name = presetName,
                        singleSessionLimitSec = sMin * 60,
                        cooldownSec = cMin * 60
                    )
                )
                Toast.makeText(activity, "已存为常用档位「$presetName」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun showQuickSingleAppFocusDialog(activity: Activity, onUpdated: () -> Unit) {
        val store = PolicyStore.get(activity)
        val current = store.getSingleAppFocus()
        if (current.active) {
            val limitDesc = if (current.unlimitedDuringFocus) "本次不限时零遮拦" else "按原规则计时"
            AlertDialog.Builder(activity)
                .setTitle("单应用专注锁定中")
                .setMessage("当前仅允许使用「${current.appLabel}」（$limitDesc），其它应用均已禁止。")
                .setPositiveButton("结束单应用锁定") { _, _ ->
                    store.clearSingleAppFocus()
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "结束单应用专注锁定",
                        "已解除「${current.appLabel}」独享锁定，恢复正常桌面",
                        current.packageName
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已结束单应用专注锁定", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("更换锁定应用") { _, _ ->
                    showPickSingleFocusAppDialog(activity, onUpdated)
                }
                .setNegativeButton("取消", null)
                .show()
        } else {
            showPickSingleFocusAppDialog(activity, onUpdated)
        }
    }

    private fun showPickSingleFocusAppDialog(activity: Activity, onUpdated: () -> Unit) {
        val pm = activity.packageManager
        val launcherQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherQuery, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != activity.packageName && !OemCompatibility.isSystemHomePackage(activity, it) }
            .mapNotNull { pkg ->
                val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                pkg to ai.loadLabel(pm).toString()
            }
            .sortedBy { it.second }

        if (apps.isEmpty()) return
        val labels = apps.map { it.second }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle("选择唯一允许使用的应用")
            .setItems(labels) { _, which ->
                val (pkg, label) = apps[which]
                val options = arrayOf(
                    "开启单应用锁定（本次不限时 · 零遮拦）",
                    "开启单应用锁定（按该应用原规则计时）"
                )
                AlertDialog.Builder(activity)
                    .setTitle("仅允许使用「$label」")
                    .setItems(options) { _, optIdx ->
                        val unlimited = (optIdx == 0)
                        PolicyStore.get(activity).enableSingleAppFocus(pkg, label, unlimited)
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "首页快捷开启单应用锁定「$label」",
                            if (unlimited) "本次不限时零遮拦" else "按原规则计时",
                            pkg
                        )
                        KioskController.syncEnforcementPolicies(activity)
                        onUpdated()
                        Toast.makeText(activity, "已锁定仅允许「$label」", Toast.LENGTH_LONG).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
