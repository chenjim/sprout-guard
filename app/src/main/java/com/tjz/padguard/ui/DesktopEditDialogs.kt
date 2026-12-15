package com.tjz.padguard.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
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
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.PolicyStore

/**
 * 桌面编辑模式专用精简弹窗与「结束卡死应用」任务管理器：
 * - 一键向指定分类添加已安装应用（带搜索、实时刷新闲置计时）
 * - 点击应用卡片直接修改分类、时长规则与查看/移除伴生依赖
 * - 类似安卓任务中心一键强杀卡死应用（免密安全操作，绝不误杀青芽守护自身）
 */
object DesktopEditDialogs {

    private data class LaunchableAppEntry(
        val packageName: String,
        val label: String,
        val existingRule: AppRule?
    )

    fun showQuickAddAppsToCategoryDialog(
        activity: Activity,
        store: PolicyStore,
        targetCategory: CategoryConfig,
        onInteraction: () -> Unit,
        onChanged: () -> Unit
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val colorSurface = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)

        val allRules = store.getAllRules()
        val categoryMap = store.getCategoryMap()
        val pm = activity.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        val seenPkgs = linkedSetOf<String>()
        val candidates = mutableListOf<LaunchableAppEntry>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == activity.packageName || !seenPkgs.add(pkg)) continue
            val existing = allRules[pkg]
            // 已在当前分类桌面的不再重复列出
            if (existing != null && existing.allowedInLauncher && existing.categoryId == targetCategory.id) {
                continue
            }
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim().orEmpty() }
                .getOrDefault("")
                .ifBlank { pkg }
            candidates.add(LaunchableAppEntry(pkg, label, existing))
        }
        candidates.sortWith(compareBy<LaunchableAppEntry>({ it.existingRule?.allowedInLauncher == true }, { it.label.lowercase() }))

        val selectedPkgs = linkedSetOf<String>()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(24).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(20).toFloat()
                }
                setColor(colorSurface)
            }
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        // 标题栏
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "添加到「${targetCategory.name}」"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "勾选要开放到桌面的应用（支持搜索）"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkSecondary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorTrack)
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener {
                onInteraction()
                dialog.dismiss()
            }
        })
        root.addView(header)

        // 搜索框
        val etSearch = EditText(activity).apply {
            hint = "搜索应用名或包名"
            textSize = 14f
            setTextColor(colorInkPrimary)
            setHintTextColor(colorInkMuted)
            setSingleLine(true)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorCanvas)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(etSearch)

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val scroll = ScrollView(activity).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(320)
            ).apply { topMargin = dp(8) }
        }
        root.addView(scroll)

        val btnConfirm = TextView(activity).apply {
            text = "添加到「${targetCategory.name}」"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(colorBrand)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        root.addView(btnConfirm)

        fun updateConfirmText() {
            btnConfirm.text = if (selectedPkgs.isEmpty()) {
                "请先勾选应用"
            } else {
                "添加已选 ${selectedPkgs.size} 个应用到「${targetCategory.name}」"
            }
            btnConfirm.alpha = if (selectedPkgs.isEmpty()) 0.55f else 1f
        }

        fun renderList(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) {
                candidates
            } else {
                candidates.filter {
                    it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = if (candidates.isEmpty()) "本机没有可添加的其它应用" else "未找到匹配的应用"
                    textSize = 13.5f
                    gravity = Gravity.CENTER
                    setTextColor(colorInkMuted)
                    setPadding(0, dp(36), 0, dp(36))
                })
                return
            }
            filtered.forEachIndexed { idx, entry ->
                if (idx > 0) {
                    listContainer.addView(View(activity).apply {
                        setBackgroundColor(colorDivider)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                    })
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(9), dp(4), dp(9))
                    isClickable = true
                    isFocusable = true
                }
                val iconView = ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) }
                    val drawable = runCatching { pm.getApplicationIcon(entry.packageName) }.getOrNull()
                    if (drawable != null) setImageDrawable(drawable) else setImageResource(R.drawable.ic_shield_logo)
                }
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(activity).apply {
                    text = entry.label
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(colorInkPrimary)
                })
                val subHint = when {
                    entry.existingRule?.allowedInLauncher == true -> {
                        val curCatName = categoryMap[entry.existingRule.categoryId]?.name ?: "其他分类"
                        "当前在「$curCatName」· 勾选后移入本分类"
                    }
                    entry.existingRule?.isCompanionDependency == true -> "当前为隐形伴生依赖 · 勾选后显示到桌面"
                    else -> entry.packageName
                }
                textCol.addView(TextView(activity).apply {
                    text = subHint
                    textSize = 11.5f
                    setTextColor(colorInkMuted)
                })
                val cb = CheckBox(activity).apply {
                    isChecked = entry.packageName in selectedPkgs
                    isClickable = false
                    isFocusable = false
                }
                row.addView(iconView)
                row.addView(textCol)
                row.addView(cb)
                row.setOnClickListener {
                    onInteraction()
                    if (entry.packageName in selectedPkgs) {
                        selectedPkgs.remove(entry.packageName)
                        cb.isChecked = false
                    } else {
                        selectedPkgs.add(entry.packageName)
                        cb.isChecked = true
                    }
                    updateConfirmText()
                }
                listContainer.addView(row)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                onInteraction()
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnConfirm.setOnClickListener {
            onInteraction()
            if (selectedPkgs.isEmpty()) return@setOnClickListener
            val existingRules = store.getAllRules()
            val addedLabels = mutableListOf<String>()
            for (pkg in selectedPkgs) {
                val entry = candidates.firstOrNull { it.packageName == pkg } ?: continue
                val existing = existingRules[pkg]
                val nextRule = if (existing != null) {
                    existing.copy(
                        appLabel = existing.appLabel.ifBlank { entry.label },
                        allowedInLauncher = true,
                        hiddenFromLauncher = false,
                        categoryId = targetCategory.id
                    )
                } else {
                    AppRule(
                        packageName = pkg,
                        appLabel = entry.label,
                        allowedInLauncher = true,
                        hiddenFromLauncher = false,
                        categoryId = targetCategory.id,
                        policyMode = AppPolicyInheritance.FOLLOW_CATEGORY
                    )
                }
                store.saveRule(nextRule)
                addedLabels.add(entry.label)
            }
            AuditLogStore.get(activity).logEvent(
                AuditEventType.POLICY_CHANGE,
                "编辑桌面添加 ${addedLabels.size} 个应用",
                "已加入「${targetCategory.name}」：${addedLabels.joinToString("、")}"
            )
            KioskController.syncEnforcementPolicies(activity)
            dialog.dismiss()
            onChanged()
            Toast.makeText(activity, "已添加 ${addedLabels.size} 个应用到「${targetCategory.name}」", Toast.LENGTH_SHORT).show()
        }

        updateConfirmText()
        renderList("")
        dialog.show()
        applySheetWindow(activity, dialog, isPhone, dp(420))
        return dialog
    }

    fun showQuickEditAppDialog(
        activity: Activity,
        store: PolicyStore,
        rule: AppRule,
        onInteraction: () -> Unit,
        onChanged: () -> Unit
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val colorSurface = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorBrandSoft = ContextCompat.getColor(activity, R.color.brand_primary_soft)
        val colorRed = ContextCompat.getColor(activity, R.color.apple_red)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)

        val categories = store.getCategories().filter { !it.hiddenFromLauncher }
        var selectedCatId = rule.categoryId
        // 0 = 跟随分类, 1 = 单独不限时, 2 = 独立自定义时长
        var modeIndex = when {
            rule.policyMode == AppPolicyInheritance.FOLLOW_CATEGORY -> 0
            rule.policyMode == AppPolicyInheritance.CUSTOM_STANDALONE &&
                rule.singleSessionLimitSec <= 0 &&
                rule.weekdayDailyQuotaSec <= 0 &&
                rule.weekendDailyQuotaSec <= 0 &&
                !rule.weekdayBlocked && !rule.weekendBlocked && !rule.requireParentApproval -> 1
            else -> 2
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(24).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(20).toFloat()
                }
                setColor(colorSurface)
            }
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }
        val dialog = AlertDialog.Builder(activity).setView(root).create()

        // 标题栏
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "编辑「${rule.appLabel}」"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "修改所属分类、时长规则或移出桌面"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkSecondary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorTrack)
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener {
                onInteraction()
                dialog.dismiss()
            }
        })
        root.addView(header)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(4))
        }
        val scroll = ScrollView(activity).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(scroll)

        // 1. 所属分类选择
        body.addView(TextView(activity).apply {
            text = "所属分类"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkSecondary)
        })
        val catRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val catButtons = mutableListOf<Pair<String, TextView>>()
        fun refreshCatChips() {
            catButtons.forEach { (catId, tv) ->
                val active = catId == selectedCatId
                tv.setTextColor(if (active) Color.WHITE else colorInkPrimary)
                tv.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (active) colorBrand else colorCanvas)
                }
            }
        }
        categories.forEachIndexed { idx, cat ->
            val pill = TextView(activity).apply {
                text = cat.name
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onInteraction()
                    selectedCatId = cat.id
                    refreshCatChips()
                }
            }
            catButtons.add(cat.id to pill)
            catRow.addView(pill)
        }
        refreshCatChips()
        body.addView(catRow)

        // 2. 时长规则模式
        body.addView(TextView(activity).apply {
            text = "时长规则"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkSecondary)
            setPadding(0, dp(14), 0, 0)
        })
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val customBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        fun makeNumberRow(label: String, defaultMin: Int): EditText {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(activity).apply {
                text = label
                textSize = 13f
                setTextColor(colorInkPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val et = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(defaultMin.toString())
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(colorInkPrimary)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(colorSurface)
                }
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            row.addView(et)
            row.addView(TextView(activity).apply {
                text = "分"
                textSize = 12.5f
                setTextColor(colorInkMuted)
                setPadding(dp(6), 0, 0, 0)
            })
            customBox.addView(row)
            return et
        }

        val etSingleMin = makeNumberRow("单次上限（0 为不限）", rule.singleSessionLimitSec / 60)
        val etCooldownMin = makeNumberRow("到期强制休息", rule.cooldownSec / 60)
        val etWeekdayDaily = makeNumberRow("工作日每日上限（0 为不限）", rule.weekdayDailyQuotaSec / 60)
        val etWeekendDaily = makeNumberRow("周末每日上限（0 为不限）", rule.weekendDailyQuotaSec / 60)

        val modeLabels = listOf("跟随分类", "不限时", "独立时长")
        val modeButtons = mutableListOf<TextView>()
        fun refreshModeUi() {
            modeButtons.forEachIndexed { idx, tv ->
                val active = idx == modeIndex
                tv.setTextColor(if (active) colorBrand else colorInkSecondary)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (active) colorBrandSoft else colorCanvas)
                }
            }
            customBox.visibility = if (modeIndex == 2) View.VISIBLE else View.GONE
        }
        modeLabels.forEachIndexed { idx, label ->
            val btn = TextView(activity).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onInteraction()
                    modeIndex = idx
                    refreshModeUi()
                }
            }
            modeButtons.add(btn)
            modeRow.addView(btn)
        }
        body.addView(modeRow)
        body.addView(customBox)
        refreshModeUi()

        // 3. 已绑定的伴生依赖管理（仅当存在时展示）
        val companionContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        fun renderCompanions() {
            companionContainer.removeAllViews()
            val companions = store.getCompanionsForParent(rule.packageName)
            if (companions.isEmpty()) {
                companionContainer.visibility = View.GONE
                return
            }
            companionContainer.visibility = View.VISIBLE
            companionContainer.addView(TextView(activity).apply {
                text = "已绑定的隐形伴生依赖"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorInkSecondary)
                setPadding(0, 0, 0, dp(6))
            })
            companions.forEach { comp ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(colorCanvas)
                    }
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                }
                row.addView(TextView(activity).apply {
                    text = comp.appLabel.ifBlank { comp.packageName }
                    textSize = 13f
                    setTextColor(colorInkPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(activity).apply {
                    text = "移除"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(colorRed)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        onInteraction()
                        store.removeCompanionDependency(comp.packageName, rule.packageName)
                        KioskController.syncEnforcementPolicies(activity)
                        renderCompanions()
                        Toast.makeText(activity, "已解除伴生依赖「${comp.appLabel}」", Toast.LENGTH_SHORT).show()
                    }
                })
                companionContainer.addView(row)
            }
        }
        renderCompanions()
        body.addView(companionContainer)

        // 底部按钮：移出桌面 + 保存
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val btnRemove = TextView(activity).apply {
            text = "移出桌面"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorRed)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(Color.parseColor("#FDECEB"))
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                onInteraction()
                store.saveRule(rule.copy(allowedInLauncher = false))
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "编辑桌面移出「${rule.appLabel}」",
                    "已从受控桌面移除",
                    rule.packageName
                )
                KioskController.syncEnforcementPolicies(activity)
                dialog.dismiss()
                onChanged()
                Toast.makeText(activity, "已移出「${rule.appLabel}」", Toast.LENGTH_SHORT).show()
            }
        }
        val btnSave = TextView(activity).apply {
            text = "保存"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(colorBrand)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
            setOnClickListener {
                onInteraction()
                val updated = when (modeIndex) {
                    0 -> rule.copy(
                        categoryId = selectedCatId,
                        policyMode = AppPolicyInheritance.FOLLOW_CATEGORY,
                        requireParentApproval = false
                    )
                    1 -> rule.copy(
                        categoryId = selectedCatId,
                        policyMode = AppPolicyInheritance.CUSTOM_STANDALONE,
                        singleSessionLimitSec = 0,
                        cooldownSec = 0,
                        weekdayDailyQuotaSec = 0,
                        weekendDailyQuotaSec = 0,
                        weekdayBlocked = false,
                        weekendBlocked = false,
                        requireParentApproval = false
                    )
                    else -> {
                        val sMin = (etSingleMin.text?.toString()?.trim()?.toIntOrNull() ?: 15).coerceIn(0, 480)
                        val cMin = (etCooldownMin.text?.toString()?.trim()?.toIntOrNull() ?: 25).coerceIn(0, 480)
                        val wdMin = (etWeekdayDaily.text?.toString()?.trim()?.toIntOrNull() ?: 30).coerceIn(0, 1440)
                        val weMin = (etWeekendDaily.text?.toString()?.trim()?.toIntOrNull() ?: 60).coerceIn(0, 1440)
                        rule.copy(
                            categoryId = selectedCatId,
                            policyMode = AppPolicyInheritance.CUSTOM_STANDALONE,
                            singleSessionLimitSec = sMin * 60,
                            cooldownSec = cMin * 60,
                            weekdayDailyQuotaSec = wdMin * 60,
                            weekendDailyQuotaSec = weMin * 60,
                            weekdayBlocked = false,
                            weekendBlocked = false,
                            requireParentApproval = false
                        )
                    }
                }
                store.saveRule(updated)
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "编辑桌面修改「${rule.appLabel}」",
                    "已更新分类与时长规则",
                    rule.packageName
                )
                KioskController.syncEnforcementPolicies(activity)
                dialog.dismiss()
                onChanged()
                Toast.makeText(activity, "已保存「${rule.appLabel}」设置", Toast.LENGTH_SHORT).show()
            }
        }
        actionRow.addView(btnRemove)
        actionRow.addView(btnSave)
        root.addView(actionRow)

        dialog.show()
        applySheetWindow(activity, dialog, isPhone, dp(400))
        return dialog
    }

    /**
     * 类似安卓任务中心的「结束卡死应用」弹窗（免密安全操作，绝不误杀青芽自身或系统核心组件）。
     */
    fun showForceStopAppsDialog(
        activity: Activity,
        store: PolicyStore
    ): AlertDialog {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val colorSurface = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorRed = ContextCompat.getColor(activity, R.color.apple_red)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)

        val pm = activity.packageManager
        val managedApps = store.getAllRules().values
            .filter {
                (it.allowedInLauncher || it.isCompanionDependency) &&
                    it.packageName != activity.packageName
            }
            .sortedBy { it.appLabel.lowercase() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(24).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(20).toFloat()
                }
                setColor(colorSurface)
            }
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }
        val dialog = AlertDialog.Builder(activity).setView(root).create()

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "结束卡死应用"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "应用卡死或白屏时点此强行关闭，不丢失数据，也不会关闭青芽守护"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkSecondary)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorTrack)
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        if (managedApps.isEmpty()) {
            listBox.addView(TextView(activity).apply {
                text = "当前桌面还没有开放应用"
                textSize = 13.5f
                gravity = Gravity.CENTER
                setTextColor(colorInkMuted)
                setPadding(0, dp(28), 0, dp(28))
            })
        } else {
            managedApps.forEach { app ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(colorCanvas)
                    }
                    setPadding(dp(12), dp(9), dp(10), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(7) }
                }
                row.addView(ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) }
                    val d = runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                    if (d != null) setImageDrawable(d) else setImageResource(R.drawable.ic_shield_logo)
                })
                val nameCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                nameCol.addView(TextView(activity).apply {
                    text = app.appLabel.ifBlank { app.packageName }
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(colorInkPrimary)
                })
                if (app.isCompanionDependency) {
                    nameCol.addView(TextView(activity).apply {
                        text = "后台伴生依赖"
                        textSize = 11f
                        setTextColor(colorInkMuted)
                    })
                }
                row.addView(nameCol)
                row.addView(TextView(activity).apply {
                    text = "结束"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(colorRed)
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(Color.parseColor("#FDECEB"))
                    }
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val ok = KioskController.forceStopApp(activity, app.packageName)
                        Toast.makeText(
                            activity,
                            if (ok) "已结束「${app.appLabel}」，可重新打开" else "无法结束该受保护组件",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                })
                listBox.addView(row)
            }
        }
        root.addView(ScrollView(activity).apply {
            addView(listBox)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (managedApps.size > 5) dp(290) else ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        if (managedApps.isNotEmpty()) {
            root.addView(TextView(activity).apply {
                text = "一键结束全部桌面应用"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(colorRed)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    cornerRadius = dp(13).toFloat()
                    setColor(Color.parseColor("#FDECEB"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    var count = 0
                    for (app in managedApps) {
                        if (KioskController.forceStopApp(activity, app.packageName)) {
                            count++
                        }
                    }
                    dialog.dismiss()
                    Toast.makeText(activity, "已结束 $count 个应用进程", Toast.LENGTH_SHORT).show()
                }
            })
        }

        dialog.show()
        applySheetWindow(activity, dialog, isPhone, dp(400))
        return dialog
    }

    private fun applySheetWindow(activity: Activity, dialog: AlertDialog, isPhone: Boolean, tabletWidthPx: Int) {
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.32f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val maxW = minOf(tabletWidthPx, (activity.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
