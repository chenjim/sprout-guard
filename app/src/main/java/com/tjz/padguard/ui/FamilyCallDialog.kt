package com.tjz.padguard.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore

object FamilyCallDialog {

    fun show(activity: Activity) {
        val store = PolicyStore.get(activity)
        val cfg = store.getFamilyCallConfig()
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
            if (isPhone) setPadding(dp(20), dp(10), dp(20), dp(24))
            else setPadding(dp(22), dp(20), dp(22), dp(20))
        }

        val dialog = AlertDialog.Builder(activity).setView(root).create()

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
        header.addView(TextView(activity).apply {
            text = "亲情电话"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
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

        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }

        fun dialNumber(number: String, label: String) {
            val hasCallPerm = ContextCompat.checkSelfPermission(activity, Manifest.permission.CALL_PHONE) ==
                PackageManager.PERMISSION_GRANTED
            val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
            val intent = Intent(action, Uri.parse("tel:$number")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                activity.startActivity(intent)
                dialog.dismiss()
            }.onFailure {
                Toast.makeText(activity, "无法发起拨号「$label」", Toast.LENGTH_SHORT).show()
            }
        }

        if (cfg.contacts.isEmpty()) {
            listBox.addView(TextView(activity).apply {
                text = "尚未添加亲情联系人\n请家长前往「安全与家长 → 亲情白名单通话」添加爸爸/妈妈号码"
                textSize = 13.5f
                gravity = Gravity.CENTER
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
                setPadding(dp(12), dp(24), dp(12), dp(24))
            })
        } else {
            cfg.contacts.forEach { c ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat()
                        setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
                    }
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { dialNumber(c.phoneNumber, c.name) }
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = c.name
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
                })
                col.addView(TextView(activity).apply {
                    text = c.phoneNumber
                    textSize = 12.5f
                    setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
                })
                val callPill = TextView(activity).apply {
                    text = "呼叫"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    setPadding(dp(16), dp(7), dp(16), dp(7))
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(ContextCompat.getColor(activity, R.color.apple_green))
                    }
                }
                row.addView(col)
                row.addView(callPill)
                listBox.addView(row)
            }
        }

        root.addView(ScrollView(activity).apply { addView(listBox) })

        val emRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        listOf("紧急报警 110" to "110", "急救 120" to "120").forEachIndexed { idx, (label, num) ->
            emRow.addView(TextView(activity).apply {
                text = label
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#FDECEB"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    if (idx > 0) marginStart = dp(10)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { dialNumber(num, label) }
            })
        }
        root.addView(emRow)

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(380), (activity.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
