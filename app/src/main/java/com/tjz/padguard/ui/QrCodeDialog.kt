package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.util.QrCodeBitmapGenerator

/**
 * 远程配对二维码弹窗：支持家长手机系统相机一扫直连（通用双通道码 / 纯局域网直连码自由切换）。
 */
object QrCodeDialog {

    fun show(
        context: Context,
        title: String,
        subtitle: String,
        url: String,
        extraInfo: String = ""
    ) {
        showDualModeQr(
            context = context,
            title = title,
            primaryTabLabel = "",
            primaryUrl = url,
            primaryHint = subtitle,
            secondaryTabLabel = "",
            secondaryUrl = null,
            secondaryHint = "",
            generatedPassphrase = null,
            extraInfo = extraInfo
        )
    }

    fun showDualModeQr(
        context: Context,
        title: String,
        primaryTabLabel: String = "通用码（家里/出门）",
        primaryUrl: String,
        primaryHint: String,
        secondaryTabLabel: String = "纯局域网直连",
        secondaryUrl: String? = null,
        secondaryHint: String = "",
        generatedPassphrase: String? = null,
        extraInfo: String = ""
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        var showingPrimary = true
        fun currentUrl(): String = if (showingPrimary || secondaryUrl.isNullOrBlank()) primaryUrl else secondaryUrl

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(12))
        }

        val tvSubtitle = TextView(context).apply {
            text = primaryHint
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val qrImage = ImageView(context).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(236), dp(236)).apply {
                bottomMargin = dp(12)
            }
        }

        fun refreshQrVisual() {
            val targetUrl = currentUrl()
            val bmp = QrCodeBitmapGenerator.generate(targetUrl, sizePx = dp(236).coerceAtLeast(480))
            if (bmp != null) {
                qrImage.setImageBitmap(bmp)
            }
            tvSubtitle.text = if (showingPrimary || secondaryUrl.isNullOrBlank()) primaryHint else secondaryHint
        }

        if (!secondaryUrl.isNullOrBlank() && primaryTabLabel.isNotBlank() && secondaryTabLabel.isNotBlank()) {
            val segBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#EFEFF4"))
                }
                setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }

            val tabPrimary = TextView(context).apply {
                text = primaryTabLabel
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tabSecondary = TextView(context).apply {
                text = secondaryTabLabel
                textSize = 12.5f
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            fun styleTabs() {
                val activeBg = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(Color.WHITE)
                }
                val activeColor = ContextCompat.getColor(context, R.color.brand_primary)
                val idleColor = ContextCompat.getColor(context, R.color.ink_secondary)
                if (showingPrimary) {
                    tabPrimary.background = activeBg
                    tabPrimary.setTextColor(activeColor)
                    tabPrimary.typeface = Typeface.DEFAULT_BOLD
                    tabSecondary.background = null
                    tabSecondary.setTextColor(idleColor)
                    tabSecondary.typeface = Typeface.DEFAULT
                } else {
                    tabSecondary.background = activeBg
                    tabSecondary.setTextColor(activeColor)
                    tabSecondary.typeface = Typeface.DEFAULT_BOLD
                    tabPrimary.background = null
                    tabPrimary.setTextColor(idleColor)
                    tabPrimary.typeface = Typeface.DEFAULT
                }
            }

            tabPrimary.setOnClickListener {
                if (!showingPrimary) {
                    showingPrimary = true
                    styleTabs()
                    refreshQrVisual()
                }
            }
            tabSecondary.setOnClickListener {
                if (showingPrimary) {
                    showingPrimary = false
                    styleTabs()
                    refreshQrVisual()
                }
            }
            styleTabs()
            segBar.addView(tabPrimary)
            segBar.addView(tabSecondary)
            root.addView(segBar)
        }

        if (primaryHint.isNotBlank() || secondaryHint.isNotBlank()) {
            root.addView(tvSubtitle)
        }
        root.addView(qrImage)
        refreshQrVisual()

        if (!generatedPassphrase.isNullOrBlank()) {
            val passBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#E8F2FF"))
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            passBox.addView(TextView(context).apply {
                text = "已自动生成 12 位专属远程口令（扫码后输入此口令即可连接，可存手机密码管理器）"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(context, R.color.brand_primary))
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(TextView(context).apply {
                text = generatedPassphrase
                textSize = 17f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(context).apply {
                text = "复制口令"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(ContextCompat.getColor(context, R.color.brand_primary))
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("SproutRemotePassphrase", generatedPassphrase))
                    Toast.makeText(context, "已复制 12 位远程口令", Toast.LENGTH_SHORT).show()
                }
            })
            passBox.addView(row)
            root.addView(passBox)
        }

        if (extraInfo.isNotBlank()) {
            root.addView(TextView(context).apply {
                text = extraInfo
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.ink_muted))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
        }

        AlertDialog.Builder(context)
            .setTitle(title)
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("复制链接") { _, _ ->
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("SproutRemoteUrl", currentUrl()))
                Toast.makeText(context, "已复制当前二维码链接", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("系统分享") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, currentUrl())
                }
                runCatching { context.startActivity(Intent.createChooser(share, "分享远程链接")) }
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
