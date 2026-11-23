package com.tjz.padguard.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.PinInputMode

/**
 * Apple iOS / iPadOS 风格密码与 6 位 TOTP 输入弹窗：
 * - 手机端（< sw600dp）：iPhone 底部弹出 Sheet + 顶部拖拽条 + 自适应不裁切密码指示（圆点 / 弹性方格）+ 圆形大数字键 + 输错轻晃动效
 * - 平板端（>= sw600dp）：保留原 iPadOS 居中弹窗排版，零改动
 */
object ApplePinDialog {

    /**
     * 家长密码统一验证入口：
     * - 6 位数字 PIN 模式：自动匹配已记录位数，输满即自动解锁（无需再点确认）
     * - 自定义字符密码模式：自动弹出支持字母/数字/符号的全键盘输入框
     * - 可选在底部提供「忘记密码？通过安全问题找回」入口
     */
    fun showParentPinVerify(
        context: Context,
        store: PolicyStore,
        title: String,
        subtitle: String,
        allowForgotPassword: Boolean = true,
        onForgotPin: (() -> Unit)? = null,
        onSubmit: (code: String, dismiss: () -> Unit, showError: (String) -> Unit) -> Unit
    ) {
        val mode = store.getPinInputMode()
        val storedLen = store.getStoredPinLength()
        val forgotCallback = if (allowForgotPassword) onForgotPin else null

        if (mode == PinInputMode.CUSTOM) {
            showCustomPasswordDialog(
                context = context,
                title = title,
                subtitle = subtitle,
                onForgotPin = forgotCallback,
                onSubmit = onSubmit
            )
            return
        }

        val knownExactLen = storedLen in 4..8
        show(
            context = context,
            title = title,
            subtitle = subtitle,
            fixedLength = if (knownExactLen) storedLen else 6,
            maskDigits = true,
            minLength = if (knownExactLen) storedLen else 4,
            maxLength = if (knownExactLen) storedLen else 8,
            onForgotPin = forgotCallback,
            onSubmit = onSubmit
        )
    }

    private fun showCustomPasswordDialog(
        context: Context,
        title: String,
        subtitle: String,
        onForgotPin: (() -> Unit)?,
        onSubmit: (code: String, dismiss: () -> Unit, showError: (String) -> Unit) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(context)
        val brandBlue = ContextCompat.getColor(context, R.color.brand_primary)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        val surfaceCard = ContextCompat.getColor(context, R.color.bg_card)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(28).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(24).toFloat()
                }
                setColor(surfaceCard)
            }
            setPadding(dp(22), dp(18), dp(22), dp(24))
        }

        val dialog = AlertDialog.Builder(context).setView(root).create()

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
            textSize = 18.5f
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
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        var showPlain = false
        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(ContextCompat.getColor(context, R.color.bg_canvas))
                setStroke(dp(1), ContextCompat.getColor(context, R.color.divider_line))
            }
            setPadding(dp(12), dp(4), dp(12), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val etPassword = EditText(context).apply {
            hint = "输入家长自定义密码（支持字母/数字）"
            background = null
            textSize = 15.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvToggle = TextView(context).apply {
            text = "显示"
            textSize = 13f
            setTextColor(brandBlue)
            setPadding(dp(8), dp(8), dp(4), dp(8))
            setOnClickListener {
                showPlain = !showPlain
                val sel = etPassword.selectionEnd.coerceAtLeast(0)
                etPassword.inputType = if (showPlain) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                etPassword.setSelection(sel.coerceAtMost(etPassword.text?.length ?: 0))
                text = if (showPlain) "隐藏" else "显示"
            }
        }
        inputRow.addView(etPassword)
        inputRow.addView(tvToggle)
        root.addView(inputRow)

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(errRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(12) }
        }
        root.addView(tvError)

        fun triggerSubmit() {
            val code = etPassword.text?.toString()?.trim().orEmpty()
            if (code.isEmpty()) {
                tvError.text = "请输入家长密码"
                return
            }
            onSubmit(
                code,
                { if (dialog.isShowing) dialog.dismiss() },
                { errMsg ->
                    etPassword.setText("")
                    tvError.text = errMsg
                    ObjectAnimator.ofFloat(
                        inputRow,
                        "translationX",
                        0f, -dp(10).toFloat(), dp(10).toFloat(), -dp(6).toFloat(), dp(6).toFloat(), 0f
                    ).apply { duration = 280L; start() }
                }
            )
        }

        etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                triggerSubmit()
                true
            } else {
                false
            }
        }

        val btnVerify = TextView(context).apply {
            text = "验证并解锁"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(brandBlue)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { triggerSubmit() }
        }
        root.addView(btnVerify)

        if (onForgotPin != null) {
            root.addView(TextView(context).apply {
                text = "忘记密码？通过安全问题找回"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(brandBlue)
                setPadding(dp(8), dp(14), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    dialog.dismiss()
                    onForgotPin()
                }
            })
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(380), (context.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    fun show(
        context: Context,
        title: String,
        subtitle: String,
        fixedLength: Int = 6,
        maskDigits: Boolean = false,
        maxLength: Int = fixedLength,
        minLength: Int = fixedLength,
        onForgotPin: (() -> Unit)? = null,
        onSubmit: (code: String, dismiss: () -> Unit, showError: (String) -> Unit) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(context)

        val buffer = StringBuilder()
        val surfaceCard = ContextCompat.getColor(context, R.color.bg_card)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(28).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(24).toFloat()
                }
                setColor(surfaceCard)
            }
            if (isPhone) {
                setPadding(dp(20), dp(10), dp(20), dp(26))
            } else {
                setPadding(dp(22), dp(20), dp(22), dp(18))
            }
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val dialog = AlertDialog.Builder(context)
            .setView(root)
            .create()

        // 手机端顶部 iOS Bottom Sheet 拖拽条（Grabber）
        if (isPhone) {
            root.addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
            })
        }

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
            textSize = if (isPhone) 19f else 18f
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
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // PIN 展示区：手机掩码用 iPhone 圆点指示器；手机明文用弹性等宽方格（永不裁切）；平板保持原方格
        val slotCount = fixedLength.coerceIn(4, 6)
        val usePhoneDotStyle = isPhone && maskDigits
        val slotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = if (usePhoneDotStyle) dp(22) else dp(18)
                bottomMargin = if (usePhoneDotStyle) dp(12) else dp(8)
            }
        }
        val slotViews = mutableListOf<TextView>()
        for (i in 0 until slotCount) {
            val tv = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = if (maskDigits) 20f else 22f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                layoutParams = when {
                    usePhoneDotStyle -> LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                        marginStart = dp(8)
                        marginEnd = dp(8)
                    }
                    isPhone -> LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                    }
                    else -> LinearLayout.LayoutParams(dp(44), dp(50)).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                    }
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
            ).apply { bottomMargin = if (isPhone) dp(10) else dp(8) }
        }
        root.addView(tvError)

        val brandBlue = ContextCompat.getColor(context, R.color.brand_primary)
        val inkPrimary = ContextCompat.getColor(context, R.color.ink_primary)
        val idleBorder = ContextCompat.getColor(context, R.color.divider_line)
        val filledBg = ContextCompat.getColor(context, R.color.bg_canvas)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        fun renderSlots(errorHighlight: Boolean = false) {
            val len = buffer.length
            for (i in 0 until slotCount) {
                val tv = slotViews[i]
                val hasChar = i < len
                if (usePhoneDotStyle) {
                    tv.text = ""
                    tv.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        when {
                            errorHighlight -> {
                                setColor(Color.TRANSPARENT)
                                setStroke(dp(2), errRed)
                            }
                            hasChar -> setColor(inkPrimary)
                            else -> {
                                setColor(Color.TRANSPARENT)
                                setStroke(dp(2), Color.parseColor("#C7C7CC"))
                            }
                        }
                    }
                } else {
                    tv.text = when {
                        !hasChar -> ""
                        maskDigits -> "●"
                        else -> buffer[i].toString()
                    }
                    val isCurrent = !errorHighlight && i == len.coerceAtMost(slotCount - 1) && len < maxLength
                    tv.background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(if (hasChar) filledBg else surfaceCard)
                        val strokeColor = when {
                            errorHighlight -> errRed
                            isCurrent -> brandBlue
                            else -> idleBorder
                        }
                        setStroke(if (isCurrent || errorHighlight) dp(2) else dp(1), strokeColor)
                    }
                }
            }
            if (errorHighlight) {
                ObjectAnimator.ofFloat(
                    slotRow,
                    "translationX",
                    0f, -dp(10).toFloat(), dp(10).toFloat(), -dp(6).toFloat(), dp(6).toFloat(), 0f
                ).apply {
                    duration = 280L
                    start()
                }
            }
        }
        renderSlots()

        var autoSubmitRunnable: Runnable? = null
        fun cancelPendingAutoSubmit() {
            autoSubmitRunnable?.let { root.removeCallbacks(it) }
            autoSubmitRunnable = null
        }

        fun triggerSubmit() {
            cancelPendingAutoSubmit()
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

        fun appendDigit(digit: Char) {
            tvError.text = ""
            if (buffer.length < maxLength) {
                buffer.append(digit)
                renderSlots()
                if (minLength == maxLength && buffer.length == maxLength) {
                    cancelPendingAutoSubmit()
                    val task = Runnable {
                        autoSubmitRunnable = null
                        if (dialog.isShowing && buffer.length == maxLength) {
                            triggerSubmit()
                        }
                    }
                    autoSubmitRunnable = task
                    root.postDelayed(task, 80L)
                }
            }
        }

        fun backspace() {
            cancelPendingAutoSubmit()
            tvError.text = ""
            if (buffer.isNotEmpty()) {
                buffer.deleteCharAt(buffer.length - 1)
                renderSlots()
            }
        }

        fun clearAll() {
            cancelPendingAutoSubmit()
            tvError.text = ""
            if (buffer.isNotEmpty()) {
                buffer.clear()
                renderSlots()
            }
        }

        // 数字键盘：手机端用 iPhone 圆形按键；平板保持原 3x4 圆角矩形按键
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
                ).apply { bottomMargin = if (isPhone) dp(12) else dp(8) }
            }
            rowKeys.forEachIndexed { idx, key ->
                val isAction = key == "确认" || key == "清空" || key == "⌫"
                val keyClick: (View) -> Unit = { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    when (key) {
                        "⌫" -> backspace()
                        "清空" -> clearAll()
                        "确认" -> triggerSubmit()
                        else -> key.firstOrNull()?.let { appendDigit(it) }
                    }
                }

                if (isPhone) {
                    val cell = FrameLayout(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val btn = TextView(context).apply {
                        text = key
                        gravity = Gravity.CENTER
                        textSize = if (isAction) 16f else 24f
                        typeface = if (isAction) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        setTextColor(
                            when (key) {
                                "确认" -> Color.WHITE
                                "清空", "⌫" -> ContextCompat.getColor(context, R.color.ink_secondary)
                                else -> inkPrimary
                            }
                        )
                        background = GradientDrawable().apply {
                            when (key) {
                                "确认" -> {
                                    cornerRadius = 999f
                                    setColor(brandBlue)
                                }
                                "清空", "⌫" -> setColor(Color.TRANSPARENT)
                                else -> {
                                    shape = GradientDrawable.OVAL
                                    setColor(filledBg)
                                }
                            }
                        }
                        layoutParams = if (key == "确认") {
                            FrameLayout.LayoutParams(dp(74), dp(46), Gravity.CENTER)
                        } else {
                            FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener(keyClick)
                    }
                    cell.addView(btn)
                    r.addView(cell)
                } else {
                    val btn = TextView(context).apply {
                        text = key
                        gravity = Gravity.CENTER
                        textSize = if (isAction) 15f else 21f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(
                            when (key) {
                                "确认" -> Color.WHITE
                                "清空", "⌫" -> ContextCompat.getColor(context, R.color.ink_secondary)
                                else -> inkPrimary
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
                        setOnClickListener(keyClick)
                    }
                    r.addView(btn)
                }
            }
            keypad.addView(r)
        }
        root.addView(keypad)

        if (onForgotPin != null) {
            root.addView(TextView(context).apply {
                text = "忘记密码？通过安全问题找回"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(brandBlue)
                setPadding(dp(8), dp(8), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    dialog.dismiss()
                    onForgotPin()
                }
            })
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when {
                keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                    appendDigit(('0'.code + (keyCode - KeyEvent.KEYCODE_0)).toChar())
                    true
                }
                keyCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                    appendDigit(('0'.code + (keyCode - KeyEvent.KEYCODE_NUMPAD_0)).toChar())
                    true
                }
                keyCode == KeyEvent.KEYCODE_DEL -> {
                    backspace()
                    true
                }
                keyCode == KeyEvent.KEYCODE_CLEAR -> {
                    clearAll()
                    true
                }
                keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    triggerSubmit()
                    true
                }
                keyCode == KeyEvent.KEYCODE_ESCAPE -> {
                    dialog.dismiss()
                    true
                }
                else -> {
                    val ch = event.unicodeChar.toChar()
                    if (ch in '0'..'9') {
                        appendDigit(ch)
                        true
                    } else {
                        false
                    }
                }
            }
        }
        dialog.setOnDismissListener { cancelPendingAutoSubmit() }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(352), (context.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        root.requestFocus()
    }
}
