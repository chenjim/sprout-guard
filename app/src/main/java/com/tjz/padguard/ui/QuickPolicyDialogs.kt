package com.tjz.padguard.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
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
        val today = LocalDate.now()
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val activeKey = SpecialScenario.resolveScheduleKey(activeScenario, today)
        val curRule = latestCat.ruleForScenario(activeKey)
        val presets = store.getTimePresets()
        val specials = store.getSpecialScenarios()

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        var useUnifiedMode = latestCat.unifiedRuleEnabled || store.isCategoryAllScenariosUnlimited(latestCat)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        // 顶部 2 选 1 分段开关：全情景统一时长 vs 按情景分别设置
        val segTrack = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_segment_track))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val tabUnified = TextView(activity).apply {
            text = "全情景统一（推荐）"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabPerScenario = TextView(activity).apply {
            text = "按情景分别设置"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        segTrack.addView(tabUnified)
        segTrack.addView(tabPerScenario)
        root.addView(segTrack)

        // ==================== 模式 A：全情景统一时长（一步搞定） ====================
        val unifiedPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        unifiedPane.addView(TextView(activity).apply {
            text = "改一次即对工作日、周末、节假日等所有情景生效："
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(8))
        })

        val presetStrip = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        unifiedPane.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetStrip)
        })

        fun addUnifiedField(label: String, initialMin: Int): EditText {
            unifiedPane.addView(TextView(activity).apply {
                text = label
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
                setPadding(0, dp(10), 0, dp(2))
            })
            return EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initialMin.toString())
            }.also { unifiedPane.addView(it) }
        }

        val etSingleMin = addUnifiedField("单次最长可用时长（分钟，0 表示不限时）：", curRule.singleSessionLimitSec / 60)
        val etCooldownMin = addUnifiedField("单次用完后强制休息（分钟）：", curRule.cooldownSec / 60)
        val etDailyMin = addUnifiedField("每日总时长上限（分钟，0 表示当日总量不限）：", curRule.dailyQuotaSec / 60)
        unifiedPane.addView(TextView(activity).apply {
            text = "允许开放时段（如 18:30-21:00，留空表示全天开放）："
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(10), 0, dp(2))
        })
        val etWindows = EditText(activity).apply {
            hint = "留空全天开放"
            setText(curRule.formatWindowsInput())
        }
        unifiedPane.addView(etWindows)

        val cbSharedUnified = CheckBox(activity).apply {
            text = "分类内应用共享计时与联动休息（防换软件继续刷）"
            isChecked = latestCat.sharedTimingEnabled
            textSize = 13f
            setPadding(0, dp(10), 0, dp(4))
        }
        unifiedPane.addView(cbSharedUnified)

        presets.forEach { p ->
            presetStrip.addView(Button(activity).apply {
                text = p.name
                textSize = 12f
                setOnClickListener {
                    etSingleMin.setText((p.singleSessionLimitSec / 60).toString())
                    etCooldownMin.setText((p.cooldownSec / 60).toString())
                    if (p.isUnlimited) {
                        etDailyMin.setText("0")
                        etWindows.setText("")
                        cbSharedUnified.isChecked = false
                    }
                }
            })
        }
        root.addView(unifiedPane)

        // ==================== 模式 B：按情景分别设置 ====================
        val perScenarioPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        perScenarioPane.addView(TextView(activity).apply {
            text = "点选下方具体情景单独设置（未单独设置的情景自动沿用默认规则）："
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, 0, 0, dp(8))
        })

        val keys = mutableListOf(SpecialScenario.KEY_WEEKDAY, SpecialScenario.KEY_WEEKEND)
        val titles = mutableListOf("工作日（周一至周五）", "周末（周六、周日）")
        specials.forEach { sp ->
            keys.add(sp.id)
            titles.add("特殊情景：${sp.name}")
        }

        val scenarioListBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
        }
        var dialogRef: AlertDialog? = null
        keys.forEachIndexed { idx, key ->
            if (idx > 0) {
                scenarioListBox.addView(View(activity).apply {
                    setBackgroundColor(ContextCompat.getColor(activity, R.color.divider_line))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(14)
                    }
                })
            }
            val r = latestCat.ruleForScenario(key)
            val summary = if (r.isCompletelyUnlimited) {
                "不限时（零遮拦）"
            } else {
                val single = TimeFormatters.formatMinutesSummary(r.singleSessionLimitSec)
                val cd = if (r.singleSessionLimitSec > 0) "/休${r.cooldownSec / 60}分" else ""
                val daily = if (r.dailyQuotaSec > 0) " · 日限${TimeFormatters.formatMinutesSummary(r.dailyQuotaSec)}" else " · 日总量不限"
                "单次$single$cd$daily"
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialogRef?.dismiss()
                    // 点击某个情景编辑时，自动切为按情景模式
                    val perModeCat = latestCat.copy(unifiedRuleEnabled = false)
                    store.upsertCategory(perModeCat)
                    showCategorySingleScheduleEditor(activity, perModeCat, key, titles[idx], onUpdated)
                }
            }
            row.addView(TextView(activity).apply {
                text = titles[idx]
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
            })
            row.addView(TextView(activity).apply {
                text = summary
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
                setPadding(0, dp(2), 0, 0)
            })
            scenarioListBox.addView(row)
        }
        perScenarioPane.addView(scenarioListBox)

        val cbSharedPer = CheckBox(activity).apply {
            text = "分类内应用共享计时与联动休息"
            isChecked = latestCat.sharedTimingEnabled
            textSize = 13f
            setPadding(0, dp(10), 0, dp(4))
        }
        perScenarioPane.addView(cbSharedPer)
        root.addView(perScenarioPane)

        fun syncTabsUi() {
            val activeText = ContextCompat.getColor(activity, R.color.ink_primary)
            val idleText = ContextCompat.getColor(activity, R.color.ink_secondary)
            fun styleTab(tv: TextView, selected: Boolean) {
                tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.setTextColor(if (selected) activeText else idleText)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (selected) Color.WHITE else Color.TRANSPARENT)
                }
            }
            styleTab(tabUnified, useUnifiedMode)
            styleTab(tabPerScenario, !useUnifiedMode)
            unifiedPane.visibility = if (useUnifiedMode) View.VISIBLE else View.GONE
            perScenarioPane.visibility = if (useUnifiedMode) View.GONE else View.VISIBLE
        }
        syncTabsUi()
        tabUnified.setOnClickListener {
            useUnifiedMode = true
            cbSharedUnified.isChecked = cbSharedPer.isChecked
            syncTabsUi()
        }
        tabPerScenario.setOnClickListener {
            useUnifiedMode = false
            cbSharedPer.isChecked = cbSharedUnified.isChecked
            syncTabsUi()
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle("调整「${latestCat.name}」时长规则")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val freshCat = store.getCategoryMap()[latestCat.id] ?: latestCat
                if (useUnifiedMode) {
                    val newRule = ScheduleRule(
                        singleSessionLimitSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                        cooldownSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                        mergeWindowSec = curRule.mergeWindowSec.coerceAtLeast(60),
                        dailyQuotaSec = (etDailyMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                        allowedWindows = TimeWindow.parseList(etWindows.text.toString())
                    )
                    val updated = freshCat.copy(
                        unifiedRuleEnabled = true,
                        sharedTimingEnabled = cbSharedUnified.isChecked,
                        scenarioRules = store.buildUnifiedScenarioRules(newRule)
                    )
                    store.upsertCategory(updated)
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "更新分类「${updated.name}」全情景统一时长",
                        "单次=${newRule.singleSessionLimitSec / 60}分，休息=${newRule.cooldownSec / 60}分，日限=${newRule.dailyQuotaSec / 60}分"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已保存「${updated.name}」统一时长（全情景生效）", Toast.LENGTH_SHORT).show()
                } else {
                    val updated = freshCat.copy(
                        unifiedRuleEnabled = false,
                        sharedTimingEnabled = cbSharedPer.isChecked
                    )
                    store.upsertCategory(updated)
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已保存「${updated.name}」按情景设置", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialogRef = dialog
        dialog.show()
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
