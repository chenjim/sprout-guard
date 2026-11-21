package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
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
 * 远程配对二维码弹窗：支持家长手机系统相机一扫直连（公网在线控制台或局域网控制台）。
 */
object QrCodeDialog {

    fun show(
        context: Context,
        title: String,
        subtitle: String,
        url: String,
        extraInfo: String = ""
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
        }

        if (subtitle.isNotBlank()) {
            root.addView(TextView(context).apply {
                text = subtitle
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            })
        }

        val qrBmp = QrCodeBitmapGenerator.generate(url, sizePx = dp(240).coerceAtLeast(480))
        if (qrBmp != null) {
            root.addView(ImageView(context).apply {
                setImageBitmap(qrBmp)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(240), dp(240)).apply {
                    bottomMargin = dp(12)
                }
            })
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
                cm?.setPrimaryClip(ClipData.newPlainText("SproutRemoteUrl", url))
                Toast.makeText(context, "已复制链接到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("系统分享") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                runCatching { context.startActivity(Intent.createChooser(share, "分享远程链接")) }
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
