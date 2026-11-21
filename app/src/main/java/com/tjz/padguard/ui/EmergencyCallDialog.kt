package com.tjz.padguard.ui

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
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
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.EmergencyContact
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.ParentAuthSessionManager

/**
 * 整机停用态下的「紧急呼叫」弹窗（仅允许拨打预设家长亲情号与 SOS 紧急号码）及家长配置弹窗。
 */
object EmergencyCallDialog {

    private val SOS_NUMBERS = listOf(
        "110 报警求助" to "110",
        "120 医疗急救" to "120",
        "119 火警救援" to "119"
    )

    fun showCallDialog(context: Context, store: PolicyStore) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val contacts = store.getEmergencyContacts()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }

        root.addView(TextView(context).apply {
            text = "设备当前处于「整机停用」状态，仅支持拨打预设家长亲情号或 SOS 紧急号码："
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val dialog = AlertDialog.Builder(context)
            .setTitle("紧急呼叫")
            .setView(ScrollView(context).apply { addView(root) })
            .setNegativeButton("关闭", null)
            .create()

        fun addCallBtn(label: String, phone: String, isSos: Boolean) {
            val bgColor = if (isSos) Color.parseColor("#FDECEB") else Color.parseColor("#E8F8ED")
            val textColor = if (isSos) {
                ContextCompat.getColor(context, R.color.apple_red)
            } else {
                ContextCompat.getColor(context, R.color.apple_green)
            }
            root.addView(TextView(context).apply {
                text = label
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(bgColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    dialog.dismiss()
                    launchDialer(context, phone)
                }
            })
        }

        if (contacts.isEmpty()) {
            root.addView(TextView(context).apply {
                text = "家长尚未预设亲情号码（可在家长后台「今日概览 → 紧急联系人」中添加最多 3 位家长号码）。"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(context, R.color.ink_muted))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            })
        } else {
            contacts.forEach { c ->
                addCallBtn("呼叫 ${c.name}（${c.phone}）", c.phone, isSos = false)
            }
        }

        SOS_NUMBERS.forEach { (label, num) ->
            addCallBtn("SOS · $label", num, isSos = true)
        }

        dialog.show()
    }

    private fun launchDialer(context: Context, phone: String) {
        val cleanPhone = phone.filter { it.isDigit() || it == '+' || it == '#' || it == '*' }
        if (cleanPhone.isEmpty()) return
        ParentAuthSessionManager.global.markEmergencyDialInitiated(SystemClock.elapsedRealtime())
        KioskController.syncEnforcementPolicies(context)

        val sysDialers = OemCompatibility.resolveSystemDialerAndTelecomPackages(context)
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleanPhone")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val preferredDialer = sysDialers.firstOrNull { pkg ->
                runCatching {
                    context.packageManager.resolveActivity(
                        Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleanPhone")).setPackage(pkg),
                        0
                    ) != null
                }.getOrDefault(false)
            }
            if (!preferredDialer.isNullOrBlank()) {
                setPackage(preferredDialer)
            }
        }
        runCatching {
            val store = PolicyStore.get(context)
            if (KioskController.isDeviceOwner(context) && store.isKioskLockedMode) {
                val opts = ActivityOptions.makeBasic().apply { setLockTaskEnabled(true) }
                context.startActivity(intent, opts.toBundle())
            } else {
                context.startActivity(intent)
            }
        }.onFailure {
            Toast.makeText(context, "当前设备不支持语音拨号功能", Toast.LENGTH_SHORT).show()
        }
    }

    fun showConfigContactsDialog(
        context: Context,
        store: PolicyStore,
        onSaved: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val existing = store.getEmergencyContacts()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        root.addView(TextView(context).apply {
            text = "最多可预设 3 位家长紧急联系人；在开启「整机停用锁」后，孩子仍可一键拨打这些号码与 110/120/119："
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        val rows = mutableListOf<Pair<EditText, EditText>>()
        val defaultLabels = listOf("例如：爸爸", "例如：妈妈", "例如：爷爷/外婆")
        for (i in 0 until 3) {
            val cur = existing.getOrNull(i)
            root.addView(TextView(context).apply {
                text = "紧急联系人 ${i + 1}"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, if (i > 0) dp(10) else 0, 0, dp(2))
            })
            val etName = EditText(context).apply {
                hint = defaultLabels[i]
                setText(cur?.name.orEmpty())
            }
            val etPhone = EditText(context).apply {
                hint = "手机号码（留空表示不启用）"
                inputType = InputType.TYPE_CLASS_PHONE
                setText(cur?.phone.orEmpty())
            }
            root.addView(etName)
            root.addView(etPhone)
            rows.add(etName to etPhone)
        }

        AlertDialog.Builder(context)
            .setTitle("配置紧急联系人（家长亲情号）")
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("保存") { _, _ ->
                val list = rows.mapNotNull { (etN, etP) ->
                    val p = etP.text?.toString()?.trim().orEmpty()
                    if (p.isEmpty()) return@mapNotNull null
                    val n = etN.text?.toString()?.trim().orEmpty().ifBlank { "家长" }
                    EmergencyContact(n, p)
                }
                store.saveEmergencyContacts(list)
                AuditLogStore.get(context).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "更新紧急联系人（共 ${list.size} 位）",
                    list.joinToString("、") { it.name }.ifBlank { "已清空亲情联系人" }
                )
                Toast.makeText(context, "已保存 ${list.size} 位紧急联系人（SOS 110/120/119 始终可用）", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
