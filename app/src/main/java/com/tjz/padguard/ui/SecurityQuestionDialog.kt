package com.tjz.padguard.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.SecurityQuestionManager

/**
 * 家长「安全问题」设置与忘记密码找回弹窗：
 * - 内置 6 道孩子难以猜到的家长私密问题，任选 2 道设置答案；
 * - 答案经去空格、忽略大小写后加盐哈希保存；
 * - 忘记密码时答对全部 2 题即可重置家长密码（连错 5 次锁定 60 秒）。
 */
object SecurityQuestionDialog {

    fun showSetupDialog(
        context: Context,
        store: PolicyStore,
        mandatoryReason: String? = null,
        onSaved: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val inkSecondary = ContextCompat.getColor(context, R.color.ink_secondary)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        val questions = SecurityQuestionManager.PRESET_QUESTIONS
        val labels = questions.map { it.question }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        if (!mandatoryReason.isNullOrBlank()) {
            val banner = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#FDECEB"))
                    setStroke(dp(1), errRed)
                }
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            banner.addView(TextView(context).apply {
                text = mandatoryReason
                textSize = 12.5f
                setTextColor(errRed)
            })
            root.addView(banner)
        }

        root.addView(TextView(context).apply {
            text = "请从以下 6 道仅大人知晓的私密问题中任选 2 道并填写答案（验证时自动忽略空格和英文字母大小写，答案仅做加密哈希保存）。"
            textSize = 12.5f
            setTextColor(inkSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val existing = store.getSecurityQuestions()
        val idx1 = existing.getOrNull(0)?.let { e -> questions.indexOfFirst { it.id == e.questionId } }
            ?.takeIf { it >= 0 } ?: 0
        val idx2 = existing.getOrNull(1)?.let { e -> questions.indexOfFirst { it.id == e.questionId } }
            ?.takeIf { it >= 0 && it != idx1 } ?: if (idx1 == 0) 1 else 0

        val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)

        root.addView(TextView(context).apply {
            text = "安全问题 1"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        val sp1 = Spinner(context).apply {
            this.adapter = adapter
            setSelection(idx1)
        }
        val et1 = EditText(context).apply {
            hint = "输入问题 1 的答案（至少 2 个字）"
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        root.addView(sp1)
        root.addView(et1)

        root.addView(TextView(context).apply {
            text = "安全问题 2"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
        })
        val sp2 = Spinner(context).apply {
            this.adapter = adapter
            setSelection(idx2)
        }
        val et2 = EditText(context).apply {
            hint = "输入问题 2 的答案（至少 2 个字）"
            textSize = 14.5f
        }
        root.addView(sp2)
        root.addView(et2)

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(errRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(tvError)

        val dialog = AlertDialog.Builder(context)
            .setTitle("设置忘记密码安全问题")
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("保存安全问题", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val p1 = sp1.selectedItemPosition
                val p2 = sp2.selectedItemPosition
                if (p1 == p2) {
                    tvError.text = "请选择 2 道不同的安全问题"
                    return@setOnClickListener
                }
                val a1 = SecurityQuestionManager.normalizeAnswer(et1.text?.toString().orEmpty())
                val a2 = SecurityQuestionManager.normalizeAnswer(et2.text?.toString().orEmpty())
                if (a1.length < SecurityQuestionManager.MIN_ANSWER_LENGTH ||
                    a2.length < SecurityQuestionManager.MIN_ANSWER_LENGTH
                ) {
                    tvError.text = "每道安全问题的答案至少需要 ${SecurityQuestionManager.MIN_ANSWER_LENGTH} 个字符"
                    return@setOnClickListener
                }
                val q1 = questions[p1]
                val q2 = questions[p2]
                val entries = listOf(
                    SecurityQuestionManager.createEntry(q1.id, q1.question, et1.text.toString()),
                    SecurityQuestionManager.createEntry(q2.id, q2.question, et2.text.toString())
                )
                store.saveSecurityQuestions(entries)
                AuditLogStore.get(context).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "配置家长安全问题（2 题）",
                    "已保存加密安全问题，可用于忘记密码找回"
                )
                dialog.dismiss()
                Toast.makeText(context, "安全问题已保存（仅加密存储哈希）", Toast.LENGTH_SHORT).show()
                onSaved()
            }
        }
        dialog.show()
    }

    fun showRecoveryDialog(
        context: Context,
        store: PolicyStore,
        onPinResetSuccess: () -> Unit
    ) {
        val entries = store.getSecurityQuestions()
        if (entries.size < SecurityQuestionManager.REQUIRED_QUESTION_COUNT) {
            AlertDialog.Builder(context)
                .setTitle("尚未设置安全问题")
                .setMessage("本设备尚未配置忘记密码安全问题。\n\n如果您已录入家长人脸，可优先使用刷脸进入管理台后再修改密码或补充安全问题。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val errRed = ContextCompat.getColor(context, R.color.apple_red)
        val inkPrimary = ContextCompat.getColor(context, R.color.ink_primary)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val inputs = mutableListOf<EditText>()
        entries.forEachIndexed { idx, entry ->
            root.addView(TextView(context).apply {
                text = "问题 ${idx + 1}：${entry.questionText}"
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkPrimary)
                setPadding(0, if (idx > 0) dp(12) else 0, 0, dp(4))
            })
            val et = EditText(context).apply {
                hint = "请输入答案（忽略空格与大小写）"
                textSize = 14.5f
            }
            inputs.add(et)
            root.addView(et)
        }

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(errRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        root.addView(tvError)

        val dialog = AlertDialog.Builder(context)
            .setTitle("通过安全问题找回密码")
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("验证并重置密码", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val answers = inputs.map { it.text?.toString().orEmpty() }
                if (answers.any { it.trim().isEmpty() }) {
                    tvError.text = "请填写全部安全问题答案"
                    return@setOnClickListener
                }
                when (val outcome = store.verifySecurityQuestionsWithLockout(answers)) {
                    is PinVerifyOutcome.Success -> {
                        AuditLogStore.get(context).logEvent(
                            AuditEventType.PIN_SUCCESS,
                            "安全问题验证通过",
                            "家长通过安全问题触发重置密码"
                        )
                        dialog.dismiss()
                        ParentPinSetupDialog.show(
                            context = context,
                            store = store,
                            isInitialSetup = false,
                            titleOverride = "验证通过 · 请设置新的家长密码",
                            onSaved = onPinResetSuccess
                        )
                    }
                    is PinVerifyOutcome.LockedOut -> {
                        tvError.text = "连续答错过多，请 ${outcome.remainingSec} 秒后再试"
                    }
                    is PinVerifyOutcome.Invalid -> {
                        AuditLogStore.get(context).logEvent(
                            AuditEventType.PIN_FAIL,
                            "安全问题回答错误",
                            "剩余 ${outcome.remainingAttempts} 次机会"
                        )
                        tvError.text = "安全问题答案不正确（还可重试 ${outcome.remainingAttempts} 次）"
                    }
                }
            }
        }
        dialog.show()
    }
}
