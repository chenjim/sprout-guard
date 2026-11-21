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
 * 供孩子首页快捷入口与家长管理台共用的统一模式切换、极简分类时长与单应用专注弹窗
 */
object QuickPolicyDialogs {

    /** 统一描述当前最高优生效的守护模式（整机停用 / 单应用专注 / 写作业 / 情景） */
    fun describeUnifiedGuardStatus(store: PolicyStore, today: LocalDate = LocalDate.now()): String {
        val nowEpoch = System.currentTimeMillis() / 1000L
        if (store.isDeviceFrozenEffective(nowEpoch)) return "整机停用锁（仅紧急呼叫）"
        val singleFocus = store.getSingleAppFocus()
        if (singleFocus.active) return "单应用专注 · ${singleFocus.appLabel}"
        if (store.homeworkStudyOnlyEnabled) return "写作业模式（仅留学习）"
        return store.describeActiveScenario(today)
    }

    /**
     * 统一守护模式切换弹窗（图标式九宫格卡片）：
     * 将「日常自动 / 写作业 / 单应用专注 / 整机停用 / 特殊情景」收口到同一个清爽图标网格，
     * 正常短标题 + 灰色小字说明；支持传入 requireAuth 实现「先选目标模式、再验证家长身份」。
     */
    fun showUnifiedGuardModeDialog(
        activity: Activity,
        requireAuth: ((purpose: String, onVerified: () -> Unit) -> Unit)? = null,
        onUpdated: () -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val today = LocalDate.now()
        val nowEpoch = System.currentTimeMillis() / 1000L
        val isFrozen = store.isDeviceFrozenEffective(nowEpoch)
        val singleFocus = store.getSingleAppFocus()
        val homeworkOn = store.homeworkStudyOnlyEnabled
        val specials = store.getSpecialScenarios()
        val activeScenarioId = store.resolveEffectiveScenarioId(today)

        data class ModeTile(
            val id: String,
            val icon: String,
            val iconBgHex: String,
            val title: String,
            val subtitle: String,
            val active: Boolean
        )

        val tiles = mutableListOf(
            ModeTile(
                id = "AUTO",
                icon = "🛡️",
                iconBgHex = "#E8F2FF",
                title = "日常自动",
                subtitle = "按每日规则",
                active = !isFrozen && !singleFocus.active && !homeworkOn && activeScenarioId == SpecialScenario.ACTIVE_AUTO
            ),
            ModeTile(
                id = "HOMEWORK",
                icon = "📚",
                iconBgHex = "#E8F8ED",
                title = "写作业",
                subtitle = "仅留学习类",
                active = !isFrozen && !singleFocus.active && homeworkOn
            ),
            ModeTile(
                id = "SINGLE_FOCUS",
                icon = "🎯",
                iconBgHex = "#F2ECFF",
                title = "单应用专注",
                subtitle = if (singleFocus.active) singleFocus.appLabel else "仅留 1 个软件",
                active = !isFrozen && singleFocus.active
            ),
            ModeTile(
                id = "FREEZE",
                icon = "🔒",
                iconBgHex = "#FDECEB",
                title = "整机停用",
                subtitle = if (isFrozen) "已停用 · 点此解除" else "全锁 · 仅呼叫",
                active = isFrozen
            )
        )
        specials.forEach { sp ->
            val spIcon = when {
                sp.name.contains("旅") || sp.name.contains("游") || sp.name.contains("出") -> "✈️"
                sp.name.contains("假") || sp.name.contains("节") -> "🎉"
                sp.name.contains("暑") || sp.name.contains("寒") -> "☀️"
                else -> "✨"
            }
            tiles.add(
                ModeTile(
                    id = "SCENARIO:${sp.id}",
                    icon = spIcon,
                    iconBgHex = "#FFF4E5",
                    title = sp.name,
                    subtitle = "特殊情景",
                    active = !isFrozen && !singleFocus.active && !homeworkOn && activeScenarioId == sp.id
                )
            )
        }

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val brandBlue = ContextCompat.getColor(activity, R.color.brand_primary)
        val inkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val inkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val cols = if (OemCompatibility.isPhone(activity)) 2 else 3

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2F2F7"))
            setPadding(dp(16), dp(12), dp(16), dp(14))
        }

        root.addView(TextView(activity).apply {
            text = "当前：${describeUnifiedGuardStatus(store, today)}"
            textSize = 12f
            setTextColor(inkMuted)
            setPadding(dp(4), 0, dp(4), dp(10))
        })

        var dialogRef: AlertDialog? = null

        fun executeTileSwitch(chosen: ModeTile) {
            when {
                chosen.id == "AUTO" -> {
                    store.deviceFrozenEnabled = false
                    store.deviceFrozenAutoRelockEpochSec = 0L
                    store.homeworkStudyOnlyEnabled = false
                    store.clearSingleAppFocus()
                    store.activeScenarioId = SpecialScenario.ACTIVE_AUTO
                    store.clearTodayRewardQuotaOverride()
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "切换守护模式：日常自动",
                        "已恢复按工作日/周末分类规则运行"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已切换为：日常自动", Toast.LENGTH_SHORT).show()
                }
                chosen.id == "HOMEWORK" -> {
                    store.deviceFrozenEnabled = false
                    store.deviceFrozenAutoRelockEpochSec = 0L
                    store.clearSingleAppFocus()
                    store.homeworkStudyOnlyEnabled = true
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "切换守护模式：写作业模式（仅留学习）",
                        "仅开放「学习」分类，其它分类已锁定"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已开启写作业模式：仅开放「学习」", Toast.LENGTH_SHORT).show()
                }
                chosen.id == "SINGLE_FOCUS" -> {
                    store.deviceFrozenEnabled = false
                    store.deviceFrozenAutoRelockEpochSec = 0L
                    store.homeworkStudyOnlyEnabled = false
                    showQuickSingleAppFocusDialog(activity, onUpdated)
                }
                chosen.id == "FREEZE" -> {
                    if (isFrozen) {
                        val opts = arrayOf(
                            "一直解开（恢复日常管控）",
                            "外出临时启用 2 小时",
                            "外出临时启用 4 小时"
                        )
                        AlertDialog.Builder(activity)
                            .setTitle("解除整机停用锁")
                            .setItems(opts) { _, idx ->
                                store.deviceFrozenEnabled = false
                                val nowSec = System.currentTimeMillis() / 1000L
                                store.deviceFrozenAutoRelockEpochSec = when (idx) {
                                    1 -> nowSec + 2 * 3600L
                                    2 -> nowSec + 4 * 3600L
                                    else -> 0L
                                }
                                AuditLogStore.get(activity).logEvent(
                                    AuditEventType.POLICY_CHANGE,
                                    "解除整机停用锁",
                                    opts[idx]
                                )
                                KioskController.syncEnforcementPolicies(activity)
                                onUpdated()
                                Toast.makeText(activity, "已解除整机停用（${opts[idx]}）", Toast.LENGTH_LONG).show()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    } else {
                        store.deviceFrozenEnabled = true
                        store.homeworkStudyOnlyEnabled = false
                        store.clearSingleAppFocus()
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "切换守护模式：整机停用锁（含学习全锁）",
                            "仅保留紧急呼叫，不随时间到期自动解除"
                        )
                        KioskController.syncEnforcementPolicies(activity)
                        onUpdated()
                        Toast.makeText(activity, "已开启整机停用锁：含学习全锁，仅留紧急呼叫", Toast.LENGTH_LONG).show()
                    }
                }
                chosen.id.startsWith("SCENARIO:") -> {
                    val scId = chosen.id.removePrefix("SCENARIO:")
                    store.deviceFrozenEnabled = false
                    store.deviceFrozenAutoRelockEpochSec = 0L
                    store.homeworkStudyOnlyEnabled = false
                    store.clearSingleAppFocus()
                    store.activeScenarioId = scId
                    store.clearTodayRewardQuotaOverride()
                    AuditLogStore.get(activity).logEvent(
                        AuditEventType.POLICY_CHANGE,
                        "切换守护模式：${chosen.title}",
                        "scenarioId=$scId"
                    )
                    KioskController.syncEnforcementPolicies(activity)
                    onUpdated()
                    Toast.makeText(activity, "已切换为：${chosen.title}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun handleTileClick(chosen: ModeTile) {
            dialogRef?.dismiss()
            if (chosen.active && chosen.id != "FREEZE" && chosen.id != "SINGLE_FOCUS") {
                Toast.makeText(activity, "当前已是「${chosen.title}」模式", Toast.LENGTH_SHORT).show()
                return
            }
            if (requireAuth != null) {
                val actionLabel = if (chosen.id == "FREEZE" && isFrozen) "解除整机停用" else "切换为：${chosen.title}"
                requireAuth(actionLabel) { executeTileSwitch(chosen) }
            } else {
                executeTileSwitch(chosen)
            }
        }

        val rows = tiles.chunked(cols)
        rows.forEachIndexed { rIdx, rowTiles ->
            val rowView = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rIdx > 0) topMargin = dp(10)
                }
            }
            for (cIdx in 0 until cols) {
                if (cIdx < rowTiles.size) {
                    val tile = rowTiles[cIdx]
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        background = GradientDrawable().apply {
                            cornerRadius = dp(16).toFloat()
                            setColor(if (tile.active) Color.parseColor("#EEF5FF") else Color.WHITE)
                            if (tile.active) {
                                setStroke(dp(2), brandBlue)
                            }
                        }
                        setPadding(dp(8), dp(14), dp(8), dp(12))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                            if (cIdx > 0) marginStart = dp(10)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { handleTileClick(tile) }
                    }

                    val iconBadge = TextView(activity).apply {
                        text = tile.icon
                        textSize = 21f
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor(tile.iconBgHex))
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                            bottomMargin = dp(8)
                        }
                    }
                    card.addView(iconBadge)

                    card.addView(TextView(activity).apply {
                        text = if (tile.active) "${tile.title} ✓" else tile.title
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                        setTextColor(if (tile.active) brandBlue else inkPrimary)
                    })

                    card.addView(TextView(activity).apply {
                        text = tile.subtitle
                        textSize = 11f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                        setTextColor(inkMuted)
                        setPadding(0, dp(3), 0, 0)
                    })

                    rowView.addView(card)
                } else {
                    rowView.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            if (cIdx > 0) marginStart = dp(10)
                        }
                    })
                }
            }
            root.addView(rowView)
        }

        dialogRef = AlertDialog.Builder(activity)
            .setTitle("切换守护模式")
            .setView(ScrollView(activity).apply { addView(root) })
            .setNegativeButton("取消", null)
            .show()
    }

    fun showSwitchScenarioDialog(
        activity: Activity,
        requireAuth: ((purpose: String, onVerified: () -> Unit) -> Unit)? = null,
        onUpdated: () -> Unit
    ) {
        showUnifiedGuardModeDialog(activity, requireAuth = requireAuth, onUpdated = onUpdated)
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
        val presets = store.getTimePresets().filter { !it.isUnlimited }
        val specials = store.getSpecialScenarios()

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val brandBlue = ContextCompat.getColor(activity, R.color.brand_primary)
        val inkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val inkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)

        val wdInit = latestCat.ruleForScenario(SpecialScenario.KEY_WEEKDAY)
        val weInit = latestCat.ruleForScenario(SpecialScenario.KEY_WEEKEND)
        var splitWeekdayWeekend = !latestCat.unifiedRuleEnabled && (wdInit != weInit)
        var editingWeekend = false

        // 暂存工作日与周末两份编辑态规则（当 splitWeekdayWeekend == false 时，只编辑 wdDraft 并同步到全情景）
        var wdDraft = wdInit
        var weDraft = weInit

        fun currentDraft(): ScheduleRule = if (splitWeekdayWeekend && editingWeekend) weDraft else wdDraft
        fun updateCurrentDraft(next: ScheduleRule) {
            if (splitWeekdayWeekend && editingWeekend) weDraft = next else wdDraft = next
        }

        // 4 选 1 互斥模式：UNLIMITED / BLOCKED / PRESET / CUSTOM
        fun inferMode(r: ScheduleRule): String = when {
            r.blocked -> "BLOCKED"
            r.isCompletelyUnlimited -> "UNLIMITED"
            presets.any { it.singleSessionLimitSec == r.singleSessionLimitSec && it.cooldownSec == r.cooldownSec } -> "PRESET"
            else -> "CUSTOM"
        }

        var currentMode = inferMode(currentDraft())
        var advancedExpanded = false

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        // 1. 顶部：工作日与周末分开设置开关
        val cbSplit = CheckBox(activity).apply {
            text = "工作日（周一~五）与周末分开设置"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkPrimary)
            isChecked = splitWeekdayWeekend
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(cbSplit)

        // 工作日 / 周末双标签（仅打开开关时显示）
        val daySegTrack = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_segment_track))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val tabWeekday = TextView(activity).apply {
            text = "工作日（周一~五）"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabWeekend = TextView(activity).apply {
            text = "周末（周六、日）"
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        daySegTrack.addView(tabWeekday)
        daySegTrack.addView(tabWeekend)
        root.addView(daySegTrack)

        // 2. 四选一互斥模式胶囊（彻底消除预设与自定义冲突）
        root.addView(TextView(activity).apply {
            text = "选择限制方式："
            textSize = 12.5f
            setTextColor(inkSecondary)
            setPadding(0, 0, 0, dp(6))
        })
        val modeGrid = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val modeItems = listOf(
            "UNLIMITED" to "不限时",
            "BLOCKED" to "禁止使用",
            "PRESET" to "预设档位",
            "CUSTOM" to "自定义"
        )
        val modeViews = linkedMapOf<String, TextView>()
        modeItems.forEachIndexed { idx, (code, label) ->
            val tv = TextView(activity).apply {
                text = label
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(9), dp(6), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
            }
            modeViews[code] = tv
            modeGrid.addView(tv)
        }
        root.addView(modeGrid)

        // 简洁说明提示条（不限时 / 禁止使用时显示，无任何输入框）
        val tvModeHint = TextView(activity).apply {
            textSize = 13f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(tvModeHint)

        // 预设档位面板（仅在 PRESET 模式显示，零输入框）
        val presetPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        presetPane.addView(TextView(activity).apply {
            text = "单次使用 / 强制休息档位："
            textSize = 12.5f
            setTextColor(inkSecondary)
            setPadding(0, 0, 0, dp(6))
        })
        val presetChipRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        presetPane.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            addView(presetChipRow)
        })
        presetPane.addView(TextView(activity).apply {
            text = "每日累计总上限："
            textSize = 12.5f
            setTextColor(inkSecondary)
            setPadding(0, 0, 0, dp(6))
        })
        val dailyChipRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        presetPane.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(dailyChipRow)
        })
        root.addView(presetPane)

        // 自定义数字面板（仅在 CUSTOM 模式展开）
        val customPane = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun addCustomField(label: String): EditText {
            customPane.addView(TextView(activity).apply {
                text = label
                textSize = 12.5f
                setTextColor(inkSecondary)
                setPadding(0, dp(6), 0, dp(2))
            })
            return EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 15f
            }.also { customPane.addView(it) }
        }
        val etSingleMin = addCustomField("单次最长可用（分钟，0 表示单次不限）：")
        val etCooldownMin = addCustomField("单次用完强制休息（分钟）：")
        val etDailyMin = addCustomField("每日总时长上限（分钟，0 表示当日总量不限）：")
        root.addView(customPane)

        // 3. 折叠式「高级设置」（80% 低频选项默认收起）
        val tvAdvToggle = TextView(activity).apply {
            text = "▸ 高级设置（开放时段 / 共享计时 / 特殊情景）"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(brandBlue)
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(tvAdvToggle)

        val advPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
        }
        advPane.addView(TextView(activity).apply {
            text = "独立开放时段（如 18:30-21:00，留空表示全天）："
            textSize = 12f
            setTextColor(inkSecondary)
        })
        val etWindows = EditText(activity).apply {
            hint = "留空全天开放"
            textSize = 14f
        }
        advPane.addView(etWindows)

        val cbShared = CheckBox(activity).apply {
            text = "分类内应用共享计时与联动休息（防换软件继续刷）"
            isChecked = latestCat.sharedTimingEnabled
            textSize = 12.5f
            setPadding(0, dp(6), 0, dp(4))
        }
        advPane.addView(cbShared)

        var dialogRef: AlertDialog? = null
        if (specials.isNotEmpty()) {
            advPane.addView(TextView(activity).apply {
                text = "特殊情景单独规则（节假日 / 旅游等）："
                textSize = 12f
                setTextColor(inkSecondary)
                setPadding(0, dp(8), 0, dp(4))
            })
            specials.forEach { sp ->
                val spRule = latestCat.ruleForScenario(sp.id)
                advPane.addView(TextView(activity).apply {
                    text = "• ${sp.name}（${spRule.describeShort()}）  去修改 ›"
                    textSize = 12.5f
                    setTextColor(brandBlue)
                    setPadding(0, dp(5), 0, dp(5))
                    setOnClickListener {
                        dialogRef?.dismiss()
                        showCategorySingleScheduleEditor(activity, latestCat.copy(unifiedRuleEnabled = false), sp.id, "特殊情景：${sp.name}", onUpdated)
                    }
                })
            }
        }
        root.addView(advPane)

        fun flushCustomInputsToDraft() {
            val cur = currentDraft()
            val windows = TimeWindow.parseList(etWindows.text?.toString().orEmpty())
            val next = when (currentMode) {
                "UNLIMITED" -> ScheduleRule.unlimited().copy(allowedWindows = windows)
                "BLOCKED" -> ScheduleRule.blocked()
                "CUSTOM" -> cur.copy(
                    blocked = false,
                    singleSessionLimitSec = (etSingleMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    cooldownSec = (etCooldownMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    dailyQuotaSec = (etDailyMin.text.toString().toIntOrNull() ?: 0).coerceAtLeast(0) * 60,
                    allowedWindows = windows
                )
                else -> cur.copy(blocked = false, allowedWindows = windows)
            }
            updateCurrentDraft(next)
        }

        fun makePill(label: String, selected: Boolean, onClick: () -> Unit): TextView {
            return TextView(activity).apply {
                text = label
                textSize = 12.5f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) Color.WHITE else inkPrimary)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (selected) brandBlue else Color.parseColor("#EFEFF4"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener { onClick() }
            }
        }

        fun renderUi() {
            daySegTrack.visibility = if (splitWeekdayWeekend) View.VISIBLE else View.GONE
            fun styleDayTab(tv: TextView, active: Boolean) {
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.setTextColor(if (active) inkPrimary else inkSecondary)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(if (active) Color.WHITE else Color.TRANSPARENT)
                }
            }
            styleDayTab(tabWeekday, !editingWeekend)
            styleDayTab(tabWeekend, editingWeekend)

            modeViews.forEach { (code, tv) ->
                val active = code == currentMode
                val activeColor = when (code) {
                    "BLOCKED" -> ContextCompat.getColor(activity, R.color.apple_red)
                    "UNLIMITED" -> ContextCompat.getColor(activity, R.color.apple_green)
                    else -> brandBlue
                }
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.setTextColor(if (active) Color.WHITE else inkPrimary)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (active) activeColor else Color.parseColor("#EFEFF4"))
                }
            }

            val draft = currentDraft()
            etWindows.setText(draft.formatWindowsInput())

            when (currentMode) {
                "UNLIMITED" -> {
                    tvModeHint.visibility = View.VISIBLE
                    tvModeHint.text = "当前时段不限时长、不弹休息提醒（如学习类默认规则）。"
                    tvModeHint.setTextColor(ContextCompat.getColor(activity, R.color.apple_green))
                    tvModeHint.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#E8F8ED"))
                    }
                    presetPane.visibility = View.GONE
                    customPane.visibility = View.GONE
                }
                "BLOCKED" -> {
                    tvModeHint.visibility = View.VISIBLE
                    tvModeHint.text = "当前时段彻底禁止打开此分类（例如：游戏周一至周五不许玩，周末再放开）。"
                    tvModeHint.setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
                    tvModeHint.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#FDECEB"))
                    }
                    presetPane.visibility = View.GONE
                    customPane.visibility = View.GONE
                }
                "PRESET" -> {
                    tvModeHint.visibility = View.GONE
                    presetPane.visibility = View.VISIBLE
                    customPane.visibility = View.GONE

                    presetChipRow.removeAllViews()
                    val presetOptions = presets.ifEmpty {
                        listOf(
                            TimePreset("p10", "10分/休20分", 10 * 60, 20 * 60),
                            TimePreset("p15", "15分/休25分", 15 * 60, 25 * 60),
                            TimePreset("p20", "20分/休20分", 20 * 60, 20 * 60),
                            TimePreset("p2030", "20分/休30分", 20 * 60, 30 * 60)
                        )
                    }
                    presetOptions.forEach { p ->
                        val isSel = draft.singleSessionLimitSec == p.singleSessionLimitSec &&
                            draft.cooldownSec == p.cooldownSec
                        presetChipRow.addView(makePill(p.name, isSel) {
                            updateCurrentDraft(
                                currentDraft().copy(
                                    blocked = false,
                                    singleSessionLimitSec = p.singleSessionLimitSec,
                                    cooldownSec = p.cooldownSec,
                                    mergeWindowSec = p.mergeWindowSec
                                )
                            )
                            renderUi()
                        })
                    }

                    dailyChipRow.removeAllViews()
                    val dailyChoices = listOf(0 to "不限总量", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟", 90 to "90 分钟")
                    dailyChoices.forEach { (mins, lbl) ->
                        val isSel = draft.dailyQuotaSec == mins * 60
                        dailyChipRow.addView(makePill(lbl, isSel) {
                            updateCurrentDraft(currentDraft().copy(blocked = false, dailyQuotaSec = mins * 60))
                            renderUi()
                        })
                    }
                }
                else -> {
                    tvModeHint.visibility = View.GONE
                    presetPane.visibility = View.GONE
                    customPane.visibility = View.VISIBLE
                    etSingleMin.setText((draft.singleSessionLimitSec / 60).toString())
                    etCooldownMin.setText((draft.cooldownSec / 60).toString())
                    etDailyMin.setText((draft.dailyQuotaSec / 60).toString())
                }
            }
        }

        modeViews.forEach { (code, tv) ->
            tv.setOnClickListener {
                flushCustomInputsToDraft()
                currentMode = code
                val cur = currentDraft()
                if (code == "PRESET" && cur.singleSessionLimitSec <= 0) {
                    val defP = presets.firstOrNull() ?: TimePreset("p20", "20分/休20分", 20 * 60, 20 * 60)
                    updateCurrentDraft(
                        cur.copy(
                            blocked = false,
                            singleSessionLimitSec = defP.singleSessionLimitSec,
                            cooldownSec = defP.cooldownSec
                        )
                    )
                } else if (code == "BLOCKED") {
                    updateCurrentDraft(ScheduleRule.blocked())
                } else if (code == "UNLIMITED") {
                    updateCurrentDraft(ScheduleRule.unlimited())
                }
                renderUi()
            }
        }

        cbSplit.setOnCheckedChangeListener { _, isChecked ->
            flushCustomInputsToDraft()
            splitWeekdayWeekend = isChecked
            if (!isChecked) {
                editingWeekend = false
            }
            currentMode = inferMode(currentDraft())
            renderUi()
        }

        tabWeekday.setOnClickListener {
            if (editingWeekend) {
                flushCustomInputsToDraft()
                editingWeekend = false
                currentMode = inferMode(currentDraft())
                renderUi()
            }
        }
        tabWeekend.setOnClickListener {
            if (!editingWeekend) {
                flushCustomInputsToDraft()
                editingWeekend = true
                currentMode = inferMode(currentDraft())
                renderUi()
            }
        }

        tvAdvToggle.setOnClickListener {
            advancedExpanded = !advancedExpanded
            advPane.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            tvAdvToggle.text = if (advancedExpanded) {
                "▾ 高级设置（开放时段 / 共享计时 / 特殊情景）"
            } else {
                "▸ 高级设置（开放时段 / 共享计时 / 特殊情景）"
            }
        }

        renderUi()

        val dialog = AlertDialog.Builder(activity)
            .setTitle("设置「${latestCat.name}」时长")
            .setView(ScrollView(activity).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                flushCustomInputsToDraft()
                val freshCat = store.getCategoryMap()[latestCat.id] ?: latestCat
                val updated = if (!splitWeekdayWeekend) {
                    freshCat.copy(
                        unifiedRuleEnabled = true,
                        sharedTimingEnabled = cbShared.isChecked,
                        scenarioRules = store.buildUnifiedScenarioRules(wdDraft)
                    )
                } else {
                    val map = freshCat.scenarioRules.toMutableMap()
                    map[SpecialScenario.KEY_WEEKDAY] = wdDraft
                    map[SpecialScenario.KEY_WEEKEND] = weDraft
                    freshCat.copy(
                        unifiedRuleEnabled = false,
                        sharedTimingEnabled = cbShared.isChecked,
                        scenarioRules = map
                    )
                }
                store.upsertCategory(updated)
                val summary = if (!splitWeekdayWeekend) {
                    "每天：${wdDraft.describeShort()}"
                } else {
                    "工作日：${wdDraft.describeShort()} / 周末：${weDraft.describeShort()}"
                }
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新分类「${updated.name}」时长",
                    summary
                )
                KioskController.syncEnforcementPolicies(activity)
                onUpdated()
                Toast.makeText(activity, "已保存「${updated.name}」（$summary）", Toast.LENGTH_LONG).show()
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
