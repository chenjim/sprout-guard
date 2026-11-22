package com.tjz.padguard.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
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
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.SecurityQuestionManager

/**
 * 家长「安全问题」设置与忘记密码找回弹窗（VULN-12 加固版）：
 * - 支持 6 道预设成人问题 + 家长完全自定义问题题干；
 * - 答案最小长度提升至 4 个非空字符；
 * - 连错采用阶梯退避锁定（5 分钟 → 30 分钟），并在锁定及重置成功时主动发送微信安全告警。
 */
object SecurityQuestionDialog {

    fun showSetupDialog(
        context: Context,
        store: PolicyStore,
        mandatoryReason: String? = null,
        requireStepUpConsume: Boolean = false,
        onSaved: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val inkSecondary = ContextCompat.getColor(context, R.color.ink_secondary)
        val errRed = ContextCompat.getColor(context, R.color.apple_red)

        val questions = SecurityQuestionManager.PRESET_QUESTIONS
        val customOptionIdx = questions.size
        val labels = questions.map { it.question } + "自定义安全问题（自行填写题干）"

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
            text = "请设置 2 道仅大人知晓的私密问题（支持自定义题干；每题答案至少 ${SecurityQuestionManager.MIN_ANSWER_LENGTH} 个字符，仅做加盐哈希存储）。"
            textSize = 12.5f
            setTextColor(inkSecondary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val existing = store.getSecurityQuestions()
        fun initialIndexFor(slot: Int, fallback: Int): Int {
            val item = existing.getOrNull(slot) ?: return fallback
            if (item.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX)) return customOptionIdx
            val found = questions.indexOfFirst { it.id == item.questionId }
            return if (found >= 0) found else fallback
        }
        val idx1 = initialIndexFor(0, 0)
        val idx2Raw = initialIndexFor(1, 1)
        val idx2 = if (idx2Raw != customOptionIdx && idx2Raw == idx1) (if (idx1 == 0) 1 else 0) else idx2Raw

        val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)

        fun addQuestionBlock(slotNum: Int, initIdx: Int, initCustomText: String): Triple<Spinner, EditText, EditText> {
            root.addView(TextView(context).apply {
                text = "安全问题 $slotNum"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
            })
            val sp = Spinner(context).apply {
                this.adapter = adapter
                setSelection(initIdx)
            }
            val etCustomQ = EditText(context).apply {
                hint = "输入自定义问题题干（至少 ${SecurityQuestionManager.MIN_CUSTOM_QUESTION_LENGTH} 个字）"
                textSize = 14f
                setText(initCustomText)
                visibility = if (initIdx == customOptionIdx) View.VISIBLE else View.GONE
            }
            sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    etCustomQ.visibility = if (position == customOptionIdx) View.VISIBLE else View.GONE
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            val etAns = EditText(context).apply {
                hint = "输入问题 $slotNum 的答案（至少 ${SecurityQuestionManager.MIN_ANSWER_LENGTH} 个字符）"
                textSize = 14.5f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = if (slotNum == 1) dp(14) else dp(4) }
            }
            root.addView(sp)
            root.addView(etCustomQ)
            root.addView(etAns)
            return Triple(sp, etCustomQ, etAns)
        }

        val initCustom1 = existing.getOrNull(0)
            ?.takeIf { it.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX) }
            ?.questionText.orEmpty()
        val initCustom2 = existing.getOrNull(1)
            ?.takeIf { it.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX) }
            ?.questionText.orEmpty()

        val (sp1, etCustom1, et1) = addQuestionBlock(1, idx1, initCustom1)
        val (sp2, etCustom2, et2) = addQuestionBlock(2, idx2, initCustom2)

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
                val (qid1, qtext1) = if (p1 == customOptionIdx) {
                    val customErr = SecurityQuestionManager.validateCustomQuestionText(etCustom1.text?.toString().orEmpty())
                    if (customErr != null) {
                        tvError.text = "问题 1：$customErr"
                        return@setOnClickListener
                    }
                    "${SecurityQuestionManager.CUSTOM_QUESTION_PREFIX}1" to etCustom1.text.toString().trim()
                } else {
                    questions[p1].id to questions[p1].question
                }
                val (qid2, qtext2) = if (p2 == customOptionIdx) {
                    val customErr = SecurityQuestionManager.validateCustomQuestionText(etCustom2.text?.toString().orEmpty())
                    if (customErr != null) {
                        tvError.text = "问题 2：$customErr"
                        return@setOnClickListener
                    }
                    "${SecurityQuestionManager.CUSTOM_QUESTION_PREFIX}2" to etCustom2.text.toString().trim()
                } else {
                    questions[p2].id to questions[p2].question
                }

                if (qtext1.equals(qtext2, ignoreCase = true)) {
                    tvError.text = "请设置 2 道不同的安全问题"
                    return@setOnClickListener
                }
                val err1 = SecurityQuestionManager.validateAnswerCandidate(et1.text?.toString().orEmpty())
                if (err1 != null) {
                    tvError.text = err1
                    return@setOnClickListener
                }
                val err2 = SecurityQuestionManager.validateAnswerCandidate(et2.text?.toString().orEmpty())
                if (err2 != null) {
                    tvError.text = err2
                    return@setOnClickListener
                }
                if (requireStepUpConsume) {
                    val consumed = ParentAuthSessionManager.global.consumeHighRiskAction(
                        ParentAuthSessionManager.HighRiskAction.CHANGE_SECURITY_QUESTIONS,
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

                val entries = listOf(
                    SecurityQuestionManager.createEntry(qid1, qtext1, et1.text.toString()),
                    SecurityQuestionManager.createEntry(qid2, qtext2, et2.text.toString())
                )
                store.saveSecurityQuestions(entries)
                AuditLogStore.get(context).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "配置家长安全问题（2 题）",
                    "已保存高熵加密安全问题，可用于忘记密码找回"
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
                .setMessage("本设备尚未配置忘记密码安全问题。\n\n如果您已录入家长人脸，可优先使用刷脸进入管理台后再操作。")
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
                        WeChatOfficialPushClient.sendSecurityAlertAsync(
                            context,
                            alertKey = "sec_question_reset_pin",
                            title = "设备正通过安全问题重置家长密码",
                            detail = "安全问题已验证通过，正在重新设置本机家长密码"
                        )
                        dialog.dismiss()
                        ParentPinSetupDialog.show(
                            context = context,
                            store = store,
                            isInitialSetup = false,
                            titleOverride = "验证通过 · 请设置新的家长密码",
                            requireStepUpConsume = false,
                            onSaved = onPinResetSuccess
                        )
                    }
                    is PinVerifyOutcome.LockedOut -> {
                        val remainMin = (outcome.remainingSec + 59) / 60
                        AuditLogStore.get(context).logEvent(
                            AuditEventType.PIN_FAIL,
                            "安全问题连续答错已锁定",
                            "阶梯退避锁定剩余 ${outcome.remainingSec} 秒"
                        )
                        WeChatOfficialPushClient.sendSecurityAlertAsync(
                            context,
                            alertKey = "sec_question_lockout",
                            title = "安全问题连续答错触发阶梯锁定",
                            detail = "有人尝试通过安全问题找回密码但连续答错，已锁定约 ${remainMin} 分钟"
                        )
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
