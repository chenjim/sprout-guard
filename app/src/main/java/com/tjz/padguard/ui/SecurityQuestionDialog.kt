package com.tjz.padguard.ui

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.SecurityQuestionManager

/**
 * Apple iOS / iPadOS 风格家长「密保问题」设置与找回密码弹窗：
 * - 手机端底部 Bottom Sheet（带顶部拖拽条），平板端居中圆角卡片，全量适配深色模式；
 * - 用圆角分组卡片 + 题目选择行替代原生 Spinner，底部采用全宽品牌蓝主按钮与抖动报错反馈。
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
        val isPhone = OemCompatibility.isPhone(context)

        val colorCard = ContextCompat.getColor(context, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(context, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(context, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(context, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(context, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(context, R.color.brand_primary)
        val colorTrack = ContextCompat.getColor(context, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(context, R.color.divider_line)
        val colorRed = ContextCompat.getColor(context, R.color.apple_red)

        val questions = SecurityQuestionManager.PRESET_QUESTIONS
        val customOptionIdx = questions.size
        val optionLabels = (questions.map { it.question } + "自定义问题（自行填写）").toTypedArray()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(colorCard)
            }
            if (isPhone) {
                setPadding(0, dp(10), 0, dp(22))
            } else {
                setPadding(0, dp(16), 0, dp(18))
            }
        }

        if (isPhone) {
            root.addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(colorTrack)
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
        }

        val dialog = AlertDialog.Builder(context).setView(root).create()

        // 顶部标题栏
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(16), dp(12))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "设置密保问题"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(context).apply {
            text = "用于忘记家长密码时重置，仅加密保存在本机"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(context).apply {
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

        root.addView(View(context).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(6))
        }

        if (!mandatoryReason.isNullOrBlank()) {
            val banner = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.argb(26, Color.red(colorRed), Color.green(colorRed), Color.blue(colorRed)))
                    setStroke(dp(1), colorRed)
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
                setTextColor(colorRed)
            })
            body.addView(banner)
        }

        val existing = store.getSecurityQuestions()
        fun initialIndexFor(slot: Int, fallback: Int): Int {
            val item = existing.getOrNull(slot) ?: return fallback
            if (item.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX)) return customOptionIdx
            val found = questions.indexOfFirst { it.id == item.questionId }
            return if (found >= 0) found else fallback
        }
        val selectedIndices = intArrayOf(
            initialIndexFor(0, 0),
            run {
                val i1 = initialIndexFor(0, 0)
                val i2Raw = initialIndexFor(1, 1)
                if (i2Raw != customOptionIdx && i2Raw == i1) (if (i1 == 0) 1 else 0) else i2Raw
            }
        )

        fun buildStyledInput(hintText: String, initialValue: String = ""): EditText {
            return EditText(context).apply {
                hint = hintText
                setText(initialValue)
                textSize = 14.5f
                setTextColor(colorInkPrimary)
                setHintTextColor(colorInkMuted)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(colorCard)
                    setStroke(dp(1), colorDivider)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }

        fun addQuestionCard(slotIdx: Int, initCustomText: String): Pair<EditText, EditText> {
            val slotNum = slotIdx + 1
            val groupCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(colorCanvas)
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            groupCard.addView(TextView(context).apply {
                text = "密保问题 $slotNum"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorInkMuted)
                setPadding(dp(2), 0, 0, dp(6))
            })

            val tvSelectedQ = TextView(context).apply {
                text = optionLabels[selectedIndices[slotIdx]]
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorInkPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val etCustomQ = buildStyledInput(
                "输入自定义问题（至少 ${SecurityQuestionManager.MIN_CUSTOM_QUESTION_LENGTH} 个字）",
                initCustomText
            ).apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
                visibility = if (selectedIndices[slotIdx] == customOptionIdx) View.VISIBLE else View.GONE
            }

            val pickerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(colorCard)
                    setStroke(dp(1), colorDivider)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    AlertDialog.Builder(context)
                        .setTitle("选择密保问题 $slotNum")
                        .setSingleChoiceItems(optionLabels, selectedIndices[slotIdx]) { dlg, which ->
                            selectedIndices[slotIdx] = which
                            tvSelectedQ.text = optionLabels[which]
                            etCustomQ.visibility = if (which == customOptionIdx) View.VISIBLE else View.GONE
                            if (which == customOptionIdx) etCustomQ.requestFocus()
                            dlg.dismiss()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
            pickerRow.addView(tvSelectedQ)
            pickerRow.addView(TextView(context).apply {
                text = "更换 ▾"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorBrand)
                setPadding(dp(8), 0, 0, 0)
            })
            groupCard.addView(pickerRow)
            groupCard.addView(etCustomQ)

            val etAns = buildStyledInput("输入答案（至少 ${SecurityQuestionManager.MIN_ANSWER_LENGTH} 个字符，不区分大小写）").apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
            }
            groupCard.addView(etAns)
            body.addView(groupCard)
            return etCustomQ to etAns
        }

        val initCustom1 = existing.getOrNull(0)
            ?.takeIf { it.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX) }
            ?.questionText.orEmpty()
        val initCustom2 = existing.getOrNull(1)
            ?.takeIf { it.questionId.startsWith(SecurityQuestionManager.CUSTOM_QUESTION_PREFIX) }
            ?.questionText.orEmpty()

        val (etCustom1, et1) = addQuestionCard(0, initCustom1)
        val (etCustom2, et2) = addQuestionCard(1, initCustom2)

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(colorRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            visibility = View.GONE
        }
        body.addView(tvError)

        fun showInlineError(msg: String) {
            tvError.text = msg
            tvError.visibility = View.VISIBLE
            ObjectAnimator.ofFloat(
                tvError,
                "translationX",
                0f, -dp(8).toFloat(), dp(8).toFloat(), -dp(4).toFloat(), dp(4).toFloat(), 0f
            ).apply { duration = 260L; start() }
        }

        val btnSave = TextView(context).apply {
            text = "保存密保问题"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorBrand)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val p1 = selectedIndices[0]
                val p2 = selectedIndices[1]
                val (qid1, qtext1) = if (p1 == customOptionIdx) {
                    val customErr = SecurityQuestionManager.validateCustomQuestionText(etCustom1.text?.toString().orEmpty())
                    if (customErr != null) {
                        showInlineError("问题 1：$customErr")
                        return@setOnClickListener
                    }
                    "${SecurityQuestionManager.CUSTOM_QUESTION_PREFIX}1" to etCustom1.text.toString().trim()
                } else {
                    questions[p1].id to questions[p1].question
                }
                val (qid2, qtext2) = if (p2 == customOptionIdx) {
                    val customErr = SecurityQuestionManager.validateCustomQuestionText(etCustom2.text?.toString().orEmpty())
                    if (customErr != null) {
                        showInlineError("问题 2：$customErr")
                        return@setOnClickListener
                    }
                    "${SecurityQuestionManager.CUSTOM_QUESTION_PREFIX}2" to etCustom2.text.toString().trim()
                } else {
                    questions[p2].id to questions[p2].question
                }

                if (qtext1.equals(qtext2, ignoreCase = true)) {
                    showInlineError("请设置 2 道不同的密保问题")
                    return@setOnClickListener
                }
                val err1 = SecurityQuestionManager.validateAnswerCandidate(et1.text?.toString().orEmpty())
                if (err1 != null) {
                    showInlineError("问题 1：$err1")
                    return@setOnClickListener
                }
                val err2 = SecurityQuestionManager.validateAnswerCandidate(et2.text?.toString().orEmpty())
                if (err2 != null) {
                    showInlineError("问题 2：$err2")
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
                    "配置家长密保问题（2 题）",
                    "已保存加密密保问题，可用于忘记密码找回"
                )
                dialog.dismiss()
                Toast.makeText(context, "密保问题已保存", Toast.LENGTH_SHORT).show()
                onSaved()
            }
        }
        body.addView(btnSave)

        root.addView(ScrollView(context).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(420), (context.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    fun showRecoveryDialog(
        context: Context,
        store: PolicyStore,
        onPinResetSuccess: () -> Unit
    ) {
        val entries = store.getSecurityQuestions()
        if (entries.size < SecurityQuestionManager.REQUIRED_QUESTION_COUNT) {
            AlertDialog.Builder(context)
                .setTitle("尚未设置密保问题")
                .setMessage("本设备尚未配置密保问题。\n\n如果您已开启指纹或人脸解锁，可先验证进入家长管理台后再重新设置。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(context)

        val colorCard = ContextCompat.getColor(context, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(context, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(context, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(context, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(context, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(context, R.color.brand_primary)
        val colorTrack = ContextCompat.getColor(context, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(context, R.color.divider_line)
        val colorRed = ContextCompat.getColor(context, R.color.apple_red)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(colorCard)
            }
            if (isPhone) {
                setPadding(0, dp(10), 0, dp(22))
            } else {
                setPadding(0, dp(16), 0, dp(18))
            }
        }

        if (isPhone) {
            root.addView(View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(colorTrack)
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
        }

        val dialog = AlertDialog.Builder(context).setView(root).create()

        // 顶部标题栏
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(16), dp(12))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "密保找回密码"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(context).apply {
            text = "回答以下 2 道密保问题以重置家长密码"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(context).apply {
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

        root.addView(View(context).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(6))
        }

        val inputs = mutableListOf<EditText>()
        entries.forEachIndexed { idx, entry ->
            val qCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(colorCanvas)
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            qCard.addView(TextView(context).apply {
                text = "问题 ${idx + 1}"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorInkMuted)
            })
            qCard.addView(TextView(context).apply {
                text = entry.questionText
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colorInkPrimary)
                setPadding(0, dp(3), 0, dp(8))
            })
            val et = EditText(context).apply {
                hint = "输入答案（忽略空格与大小写）"
                textSize = 14.5f
                setTextColor(colorInkPrimary)
                setHintTextColor(colorInkMuted)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(colorCard)
                    setStroke(dp(1), colorDivider)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            inputs.add(et)
            qCard.addView(et)
            body.addView(qCard)
        }

        val tvError = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(colorRed)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            visibility = View.GONE
        }
        body.addView(tvError)

        fun showInlineError(msg: String) {
            tvError.text = msg
            tvError.visibility = View.VISIBLE
            ObjectAnimator.ofFloat(
                tvError,
                "translationX",
                0f, -dp(8).toFloat(), dp(8).toFloat(), -dp(4).toFloat(), dp(4).toFloat(), 0f
            ).apply { duration = 260L; start() }
        }

        val btnVerify = TextView(context).apply {
            text = "验证并重置密码"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorBrand)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val answers = inputs.map { it.text?.toString().orEmpty() }
                if (answers.any { it.trim().isEmpty() }) {
                    showInlineError("请填写全部密保问题答案")
                    return@setOnClickListener
                }
                when (val outcome = store.verifySecurityQuestionsWithLockout(answers)) {
                    is PinVerifyOutcome.Success -> {
                        AuditLogStore.get(context).logEvent(
                            AuditEventType.PIN_SUCCESS,
                            "密保问题验证通过",
                            "家长通过密保问题触发重置密码"
                        )
                        WeChatOfficialPushClient.sendSecurityAlertAsync(
                            context,
                            alertKey = "sec_question_reset_pin",
                            title = "设备正通过密保问题重置家长密码",
                            detail = "密保问题已验证通过，正在重新设置本机家长密码"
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
                            "密保问题连续答错已锁定",
                            "阶梯退避锁定剩余 ${outcome.remainingSec} 秒"
                        )
                        WeChatOfficialPushClient.sendSecurityAlertAsync(
                            context,
                            alertKey = "sec_question_lockout",
                            title = "密保问题连续答错触发锁定",
                            detail = "有人尝试通过密保找回密码但连续答错，已锁定约 ${remainMin} 分钟"
                        )
                        showInlineError("连续答错过多，请 ${outcome.remainingSec} 秒后再试")
                    }
                    is PinVerifyOutcome.Invalid -> {
                        AuditLogStore.get(context).logEvent(
                            AuditEventType.PIN_FAIL,
                            "密保问题回答错误",
                            "剩余 ${outcome.remainingAttempts} 次机会"
                        )
                        showInlineError("密保答案不正确（还可重试 ${outcome.remainingAttempts} 次）")
                    }
                }
            }
        }
        body.addView(btnVerify)

        root.addView(ScrollView(context).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(420), (context.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
