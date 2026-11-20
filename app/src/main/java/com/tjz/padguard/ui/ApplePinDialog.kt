package com.tjz.padguard.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R

/**
 * Apple iOS / iPadOS 风格 6 位 PIN 方格与内置圆角数字键盘弹窗：
 * - 用于 6 位离线 TOTP 口令输入（明文显示 6 格，满 6 位自动提交）
 * - 用于家长 4-8 位数字密码输入（圆点掩码显示，自带数字键盘，避免系统软键盘遮挡界面）
 */
object ApplePinDialog {

    fun show(
        context: Context,
        title: String,
        subtitle: String,
        fixedLength: Int = 6,
        maskDigits: Boolean = false,
        maxLength: Int = fixedLength,
        minLength: Int = fixedLength,
        onSubmit: (code: String, dismiss: () -> Unit, showError: (String) -> Unit) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val buffer = StringBuilder()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(22), dp(20), dp(22), dp(18))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val dialog = AlertDialog.Builder(context)
            .setView(root)
            .create()

        // 顶部标题与右上角关闭钮
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = title
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
        })
        if (subtitle.isNotBlank()) {
            titleCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
                setPadding(0, dp(3), 0, 0)
            })
        }
        header.addView(titleCol)
        header.addView(TextView(context).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(context, R.color.bg_segment_track))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // 6 格圆角 PIN 展示区
        val slotCount = fixedLength.coerceIn(4, 6)
        val slotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18)
                bottomMargin = dp(8)
            }
        }
        val slotViews = mutableListOf<TextView>()
        for (i in 0 until slotCount) {
            val tv = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = if (maskDigits) 20f else 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(50)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
            }
            slotViews.add(tv)
            slotRow.addView(tv)
        }
        root.addView(slotRow)

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.apple_red))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(20)
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(tvError)

        val brandBlue = ContextCompat.getColor(context, R.color.brand_primary)
        val idleBorder = ContextCompat.getColor(context, R.color.divider_line)
        val filledBg = ContextCompat.getColor(context, R.color.bg_canvas)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        fun renderSlots(errorHighlight: Boolean = false) {
            val len = buffer.length
            for (i in 0 until slotCount) {
                val tv = slotViews[i]
                val hasChar = i < len
                tv.text = when {
                    !hasChar -> ""
                    maskDigits -> "●"
                    else -> buffer[i].toString()
                }
                val isCurrent = !errorHighlight && i == len.coerceAtMost(slotCount - 1) && len < maxLength
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (hasChar) filledBg else Color.WHITE)
                    val strokeColor = when {
                        errorHighlight -> errRed
                        isCurrent -> brandBlue
                        else -> idleBorder
                    }
                    setStroke(if (isCurrent || errorHighlight) dp(2) else dp(1), strokeColor)
                }
            }
        }
        renderSlots()

        fun triggerSubmit() {
            val code = buffer.toString()
            if (code.length < minLength) {
                tvError.text = "请输入至少 $minLength 位数字"
                renderSlots(errorHighlight = true)
                return
            }
            onSubmit(
                code,
                { if (dialog.isShowing) dialog.dismiss() },
                { errMsg ->
                    buffer.clear()
                    tvError.text = errMsg
                    renderSlots(errorHighlight = true)
                }
            )
        }

        // Apple 风格 3x4 圆角数字键盘
        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf(if (minLength == maxLength) "清空" else "确认", "0", "⌫")
        )
        val keypad = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        rows.forEach { rowKeys ->
            val r = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            rowKeys.forEachIndexed { idx, key ->
                val isAction = key == "确认" || key == "清空" || key == "⌫"
                val btn = TextView(context).apply {
                    text = key
                    gravity = Gravity.CENTER
                    textSize = if (isAction) 15f else 21f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(
                        when (key) {
                            "确认" -> Color.WHITE
                            "清空", "⌫" -> ContextCompat.getColor(context, R.color.ink_secondary)
                            else -> ContextCompat.getColor(context, R.color.ink_primary)
                        }
                    )
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(
                            when (key) {
                                "确认" -> brandBlue
                                "清空", "⌫" -> Color.TRANSPARENT
                                else -> filledBg
                            }
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (idx > 0) marginStart = dp(8)
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        tvError.text = ""
                        when (key) {
                            "⌫" -> {
                                if (buffer.isNotEmpty()) {
                                    buffer.deleteCharAt(buffer.length - 1)
                                    renderSlots()
                                }
                            }
                            "清空" -> {
                                buffer.clear()
                                renderSlots()
                            }
                            "确认" -> triggerSubmit()
                            else -> {
                                if (buffer.length < maxLength) {
                                    buffer.append(key)
                                    renderSlots()
                                    if (minLength == maxLength && buffer.length == maxLength) {
                                        v.postDelayed({ triggerSubmit() }, 80L)
                                    }
                                }
                            }
                        }
                    }
                }
                r.addView(btn)
            }
            keypad.addView(r)
        }
        root.addView(keypad)

        dialog.show()
        val widthPx = minOf(dp(352), (context.resources.displayMetrics.widthPixels * 0.90f).toInt())
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.32f)
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
}
