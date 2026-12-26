package com.tjz.padguard.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import java.time.LocalDate

/**
 * 家长当面刷脸/密码验证后的「临时放行设置」弹窗（手机端底部 Sheet，平板端居中弹窗）：
 * - 默认时长自动读取该应用当前生效规则的本来单次时长（无单次限制时默认 15 分钟）
 * - 支持滑动条（5 ~ 120 分钟，步进 5 分钟）与快捷胶囊快速微调
 * - 提供「不计入共享时间」开关：开启后本次临时放行不消耗分类共享额度与跨分类总时长池
 */
object ParentTempUnlockDialog {

    fun show(
        activity: Activity,
        packageName: String,
        appLabel: String,
        onUnlocked: (minutes: Int, excludeShared: Boolean) -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val today = LocalDate.now()
        val rule = store.getAllRules()[packageName]
        val cat = rule?.let { store.getCategoryMap()[it.categoryId] }
        val activeScenario = store.resolveEffectiveScenarioId(today)
        val rewardOv = store.getTodayRewardQuotaOverrideSec(today)
        val effSchedule = rule?.resolveEffectiveRule(cat, activeScenario, today, rewardOv)

        val defaultRawMin = (effSchedule?.singleSessionLimitSec ?: 0) / 60
        val initialMin = if (defaultRawMin in 5..120) {
            ((defaultRawMin + 2) / 5) * 5
        } else {
            15
        }.coerceIn(5, 120)

        var selectedMinutes = initialMin
        var excludeShared = false

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val root = LinearLayout(activity).apply {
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
                setPadding(dp(20), dp(10), dp(20), dp(26))
            } else {
                setPadding(dp(22), dp(20), dp(22), dp(20))
            }
        }

        val dialog = AlertDialog.Builder(activity)
            .setView(root)
            .create()

        if (isPhone) {
            root.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(12)
                }
            })
        }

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
            text = "临时放行「$appLabel」"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        titleCol.addView(TextView(activity).apply {
            text = if (defaultRawMin > 0) {
                "默认采用本应用原单次时长（${defaultRawMin} 分钟），可自由滑动调整"
            } else {
                "拖动滑块选择本次临时放行时长"
            }
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(activity, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // 大号实时时长展示 + 滑块卡片
        val sliderCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }

        val tvMinutesDisplay = TextView(activity).apply {
            text = "$selectedMinutes 分钟"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
        }
        sliderCard.addView(tvMinutesDisplay)

        val sb = SeekBar(activity).apply {
            max = (120 - 5) / 5 // 0..23 -> 5..120 min
            progress = ((selectedMinutes - 5) / 5).coerceIn(0, 23)
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    selectedMinutes = 5 + progress * 5
                    tvMinutesDisplay.text = "$selectedMinutes 分钟"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        sliderCard.addView(sb)

        // 快捷时长胶囊
        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        listOf(10, 15, 30, 60).forEachIndexed { idx, min ->
            val pill = TextView(activity).apply {
                text = "${min}分"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedMinutes = min
                    sb.progress = ((min - 5) / 5).coerceIn(0, 23)
                    tvMinutesDisplay.text = "$selectedMinutes 分钟"
                }
            }
            quickRow.addView(pill)
        }
        sliderCard.addView(quickRow)
        root.addView(sliderCard)

        // 「不计入共享时间」开关卡片
        val optRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
            setPadding(dp(16), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val optTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        optTextCol.addView(TextView(activity).apply {
            text = "不计入共享时间"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        optTextCol.addView(TextView(activity).apply {
            text = "开启后本次放行不扣减同分类共享时长与跨分类总上限池"
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(2), dp(8), 0)
        })
        val swExclude = Switch(activity).apply {
            isChecked = false
            setOnCheckedChangeListener { _, isChecked -> excludeShared = isChecked }
        }
        optRow.addView(optTextCol)
        optRow.addView(swExclude)
        root.addView(optRow)

        // 确认放行主按钮
        root.addView(TextView(activity).apply {
            text = "立即临时放行"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.brand_primary))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(16) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val now = System.currentTimeMillis() / 1000L
                store.grantTemporaryBonus(
                    packageName = packageName,
                    minutes = selectedMinutes,
                    nowEpochSec = now,
                    today = LocalDate.now(),
                    excludeFromShared = excludeShared
                )
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "家长当面临时放行「$appLabel」+${selectedMinutes}分",
                    if (excludeShared) "不计入共享时间" else "正常计入今日统计",
                    packageName
                )
                KioskController.syncEnforcementPolicies(activity)
                Toast.makeText(
                    activity,
                    "已临时放行「$appLabel」$selectedMinutes 分钟" +
                        if (excludeShared) "（不计入共享时间）" else "",
                    Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
                onUnlocked(selectedMinutes, excludeShared)
            }
        })

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(400), (activity.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    /**
     * 一键调整剩余时长弹窗（精确覆写为 X 分钟，支持 1 分钟步进微调、快捷胶囊与一键清零收回）：
     * - 用于桌面长按应用卡片（家长验证后）及家长管理台应用列表「调时长」入口。
     */
    fun showAdjustRemaining(
        activity: Activity,
        packageName: String,
        appLabel: String,
        onAdjusted: (minutes: Int, excludeShared: Boolean) -> Unit
    ) {
        val store = PolicyStore.get(activity)
        val now = System.currentTimeMillis() / 1000L
        val currentBonusSec = store.getAllStates()[packageName]?.effectiveBonusRemainingSec(now) ?: 0
        val currentBonusMin = if (currentBonusSec > 0) ((currentBonusSec + 59) / 60).coerceIn(1, 180) else 0
        var selectedMinutes = if (currentBonusMin in 1..120) currentBonusMin else 10
        var excludeShared = false

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val root = LinearLayout(activity).apply {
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
                setPadding(dp(20), dp(10), dp(20), dp(26))
            } else {
                setPadding(dp(22), dp(20), dp(22), dp(20))
            }
        }

        val dialog = AlertDialog.Builder(activity)
            .setView(root)
            .create()

        if (isPhone) {
            root.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(12)
                }
            })
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "调整「$appLabel」剩余时长"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        val bufMin = store.bonusExpiryBufferMinutes
        val bufHint = if (bufMin > 0) "有效期将同步刷新为「剩余 + ${bufMin}分」" else "有效期为当日有效（至次日 00:30）"
        titleCol.addView(TextView(activity).apply {
            text = if (currentBonusMin > 0) {
                "当前临时剩余约 ${currentBonusMin} 分钟 · $bufHint"
            } else {
                "当前无临时加时 · 直接设为目标分钟数，$bufHint"
            }
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(activity, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        val sliderCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }

        val stepperRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val tvMinutesDisplay = TextView(activity).apply {
            text = "$selectedMinutes 分钟"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            layoutParams = LinearLayout.LayoutParams(dp(130), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        lateinit var sb: SeekBar
        lateinit var btnConfirm: TextView
        fun syncUi(min: Int) {
            selectedMinutes = min.coerceIn(1, 120)
            tvMinutesDisplay.text = "$selectedMinutes 分钟"
            if (sb.progress != selectedMinutes - 1) {
                sb.progress = selectedMinutes - 1
            }
            btnConfirm.text = "设为 $selectedMinutes 分钟"
        }

        val btnMinus = TextView(activity).apply {
            text = "−1"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(36))
            isClickable = true
            isFocusable = true
            setOnClickListener { syncUi(selectedMinutes - 1) }
        }
        val btnPlus = TextView(activity).apply {
            text = "+1"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(36))
            isClickable = true
            isFocusable = true
            setOnClickListener { syncUi(selectedMinutes + 1) }
        }
        stepperRow.addView(btnMinus)
        stepperRow.addView(tvMinutesDisplay)
        stepperRow.addView(btnPlus)
        sliderCard.addView(stepperRow)

        sb = SeekBar(activity).apply {
            max = 119 // 0..119 -> 1..120 min (1-min precision)
            progress = (selectedMinutes - 1).coerceIn(0, 119)
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        syncUi(progress + 1)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        sliderCard.addView(sb)

        val quickRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        listOf(5, 7, 10, 15, 30).forEachIndexed { idx, min ->
            val pill = TextView(activity).apply {
                text = "${min}分"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                }
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { syncUi(min) }
            }
            quickRow.addView(pill)
        }
        sliderCard.addView(quickRow)
        root.addView(sliderCard)

        val optRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
            }
            setPadding(dp(16), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val optTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        optTextCol.addView(TextView(activity).apply {
            text = "不计入共享时间"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        optTextCol.addView(TextView(activity).apply {
            text = "开启后本次时长不扣减同分类共享额度与跨分类总上限池"
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            setPadding(0, dp(2), dp(8), 0)
        })
        val swExclude = Switch(activity).apply {
            isChecked = false
            setOnCheckedChangeListener { _, isChecked -> excludeShared = isChecked }
        }
        optRow.addView(optTextCol)
        optRow.addView(swExclude)
        root.addView(optRow)

        btnConfirm = TextView(activity).apply {
            text = "设为 $selectedMinutes 分钟"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.brand_primary))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(14) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val applyNow = System.currentTimeMillis() / 1000L
                store.setExactTemporaryBonusMinutes(
                    packageName = packageName,
                    minutes = selectedMinutes,
                    nowEpochSec = applyNow,
                    today = LocalDate.now(),
                    excludeFromShared = excludeShared
                )
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "家长调整「$appLabel」剩余时长为 ${selectedMinutes}分",
                    if (excludeShared) "精确覆写剩余时长（不计入共享时间）" else "精确覆写剩余时长",
                    packageName
                )
                KioskController.syncEnforcementPolicies(activity)
                Toast.makeText(
                    activity,
                    "已将「$appLabel」剩余时长设为 $selectedMinutes 分钟",
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
                onAdjusted(selectedMinutes, excludeShared)
            }
        }
        root.addView(btnConfirm)

        root.addView(TextView(activity).apply {
            text = "清零收回（立即失效）"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#D93025"))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#FCE8E6"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { topMargin = dp(8) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val applyNow = System.currentTimeMillis() / 1000L
                store.setExactTemporaryBonusMinutes(
                    packageName = packageName,
                    minutes = 0,
                    nowEpochSec = applyNow,
                    today = LocalDate.now()
                )
                AuditLogStore.get(activity).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "家长清零「$appLabel」临时加时",
                    "已立即收回该应用的临时剩余时长",
                    packageName
                )
                KioskController.syncEnforcementPolicies(activity)
                com.tjz.padguard.service.UsageMonitorService.triggerImmediateEnforcement(activity)
                Toast.makeText(activity, "已清零收回「$appLabel」的临时时长", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onAdjusted(0, false)
            }
        })

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(400), (activity.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
