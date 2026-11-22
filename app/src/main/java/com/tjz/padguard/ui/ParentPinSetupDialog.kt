package com.tjz.padguard.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.PinInputMode
import com.tjz.padguard.security.SecurityQuestionManager

/**
 * 家长密码设置 / 修改 / 重置统一弹窗：
 * - 强提示密码重要性（唯一解锁与管理凭证）
 * - 支持两种模式切换：6 位纯数字 PIN（输满自动解锁，推荐）与自定义字符密码（6-20 位，支持字母+数字）
 * - 强制两次输入确认，防止手误锁死设备
 * - 首次设置完成后自动引导配置「安全问题」
 */
object ParentPinSetupDialog {

    fun show(
        context: Context,
        store: PolicyStore,
        isInitialSetup: Boolean,
        titleOverride: String? = null,
        requireStepUpConsume: Boolean = !isInitialSetup,
        onSaved: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val brandBlue = ContextCompat.getColor(context, R.color.brand_primary)
        val inkSecondary = ContextCompat.getColor(context, R.color.ink_secondary)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        var selectedMode = if (isInitialSetup) PinInputMode.PIN6 else store.getPinInputMode()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }

        // 强提示警告横幅
        val warnCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#FFF4E5"))
                setStroke(dp(1), Color.parseColor("#FFCC80"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        warnCard.addView(TextView(context).apply {
            text = "请务必牢记家长密码（非常重要）"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#B25E00"))
        })
        warnCard.addView(TextView(context).apply {
            text = "该密码是解锁平板、进入家长后台和紧急逃生的核心凭证，请仔细核对并确认。强烈建议设置后立即配置「安全问题」以防遗忘。"
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(Color.parseColor("#8A4B00"))
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(warnCard)

        // 模式切换：6 位数字 PIN vs 自定义字符密码
        val segContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(ContextCompat.getColor(context, R.color.bg_segment_track))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val tabPin6 = TextView(context).apply {
            text = "6 位数字 PIN（自动解锁）"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabCustom = TextView(context).apply {
            text = "自定义字符密码"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        segContainer.addView(tabPin6)
        segContainer.addView(tabCustom)
        root.addView(segContainer)

        val tvModeDesc = TextView(context).apply {
            textSize = 12f
            setTextColor(inkSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(tvModeDesc)

        val etFirst = EditText(context).apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val etConfirm = EditText(context).apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        root.addView(etFirst)
        root.addView(etConfirm)

        val cbShowPlain = CheckBox(context).apply {
            text = "显示输入内容以便核对"
            textSize = 12.5f
            setTextColor(inkSecondary)
        }
        root.addView(cbShowPlain)

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(errRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        root.addView(tvError)

        fun applyInputMode(clearFields: Boolean) {
            val showPlain = cbShowPlain.isChecked
            val activeBg = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.WHITE)
            }
            if (selectedMode == PinInputMode.PIN6) {
                tabPin6.background = activeBg
                tabPin6.typeface = Typeface.DEFAULT_BOLD
                tabPin6.setTextColor(brandBlue)
                tabCustom.background = null
                tabCustom.typeface = Typeface.DEFAULT
                tabCustom.setTextColor(inkSecondary)
                tvModeDesc.text = "推荐：设置恰好 6 位纯数字，后续验证时弹出数字键盘，输满 6 位自动解锁无需再点确认。"
                etFirst.hint = "请输入 6 位纯数字 PIN"
                etConfirm.hint = "请再次输入 6 位 PIN 以确认"
                val t = if (showPlain) {
                    InputType.TYPE_CLASS_NUMBER
                } else {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                }
                etFirst.inputType = t
                etConfirm.inputType = t
                val max6 = arrayOf<InputFilter>(InputFilter.LengthFilter(SecurityQuestionManager.PIN6_LENGTH))
                etFirst.filters = max6
                etConfirm.filters = max6
            } else {
                tabCustom.background = activeBg
                tabCustom.typeface = Typeface.DEFAULT_BOLD
                tabCustom.setTextColor(brandBlue)
                tabPin6.background = null
                tabPin6.typeface = Typeface.DEFAULT
                tabPin6.setTextColor(inkSecondary)
                tvModeDesc.text = "支持 6-20 位字母、数字或符号组合（不含空格），后续验证时自动弹出全键盘密码框。"
                etFirst.hint = "请输入 6-20 位自定义密码"
                etConfirm.hint = "请再次输入自定义密码以确认"
                val t = if (showPlain) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                etFirst.inputType = t
                etConfirm.inputType = t
                val max20 = arrayOf<InputFilter>(InputFilter.LengthFilter(SecurityQuestionManager.CUSTOM_MAX_LENGTH))
                etFirst.filters = max20
                etConfirm.filters = max20
            }
            if (clearFields) {
                etFirst.setText("")
                etConfirm.setText("")
                tvError.text = ""
            } else {
                etFirst.setSelection(etFirst.text?.length ?: 0)
                etConfirm.setSelection(etConfirm.text?.length ?: 0)
            }
        }

        tabPin6.setOnClickListener {
            if (selectedMode != PinInputMode.PIN6) {
                selectedMode = PinInputMode.PIN6
                applyInputMode(clearFields = true)
            }
        }
        tabCustom.setOnClickListener {
            if (selectedMode != PinInputMode.CUSTOM) {
                selectedMode = PinInputMode.CUSTOM
                applyInputMode(clearFields = true)
            }
        }
        cbShowPlain.setOnCheckedChangeListener { _, _ ->
            applyInputMode(clearFields = false)
        }
        applyInputMode(clearFields = false)

        val dialogTitle = titleOverride ?: if (isInitialSetup) "欢迎使用 · 设置家长密码" else "修改家长管理密码"
        val builder = AlertDialog.Builder(context)
            .setTitle(dialogTitle)
            .setView(ScrollView(context).apply { addView(root) })
            .setCancelable(!isInitialSetup)
            .setPositiveButton(if (isInitialSetup) "确认保存密码" else "确认修改", null)
        if (!isInitialSetup) {
            builder.setNegativeButton("取消", null)
        }
        val dialog = builder.create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val p1 = etFirst.text?.toString().orEmpty()
                val p2 = etConfirm.text?.toString().orEmpty()
                val err = SecurityQuestionManager.validatePinCandidate(selectedMode, p1, p2)
                if (err != null) {
                    tvError.text = err
                    if (err.contains("不一致")) {
                        etConfirm.setText("")
                        etConfirm.requestFocus()
                    }
                    return@setOnClickListener
                }
                if (!isInitialSetup && requireStepUpConsume) {
                    val consumed = ParentAuthSessionManager.global.consumeHighRiskAction(
                        ParentAuthSessionManager.HighRiskAction.CHANGE_PIN,
                        SystemClock.elapsedRealtime()
                    )
                    if (!consumed) {
                        dialog.dismiss()
                        Toast.makeText(
                            context,
                            "安全验证已过期，请重新验证当前家长密码",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                }
                store.setupOrUpdatePin(p1.trim(), selectedMode)
                AuditLogStore.get(context).logEvent(
                    if (isInitialSetup) AuditEventType.PIN_SUCCESS else AuditEventType.POLICY_CHANGE,
                    if (isInitialSetup) "首次设置家长密码" else "更新家长管理密码",
                    if (selectedMode == PinInputMode.PIN6) "模式：6位数字PIN（输满自动解锁）" else "模式：自定义字符密码"
                )
                dialog.dismiss()
                Toast.makeText(
                    context,
                    if (selectedMode == PinInputMode.PIN6) "家长 6 位 PIN 密码已保存（后续输满自动解锁）" else "家长自定义密码已保存",
                    Toast.LENGTH_SHORT
                ).show()

                if (isInitialSetup && !store.isSecurityQuestionsConfigured()) {
                    AlertDialog.Builder(context)
                        .setTitle("建议立即设置「安全问题」")
                        .setMessage("万一以后忘记家长密码，可以通过只有大人知道的安全问题找回。\n\n若您计划开启「极致防破解（无后门模式）」，安全问题为必填项。")
                        .setCancelable(false)
                        .setPositiveButton("立即设置安全问题（推荐）") { _, _ ->
                            SecurityQuestionDialog.showSetupDialog(
                                context = context,
                                store = store,
                                mandatoryReason = null,
                                onSaved = onSaved
                            )
                        }
                        .setNegativeButton("稍后再说") { _, _ -> onSaved() }
                        .show()
                } else {
                    onSaved()
                }
            }
        }
        dialog.show()
    }
}
