package com.tjz.padguard.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.remote.OneTimeQrPairingHost
import com.tjz.padguard.remote.PairedRemoteGrant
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

    /**
     * 一次性免口令扫码绑定弹窗：
     * - 展示 5 分钟有效的单次加密配对二维码（扫一次即作废）；
     * - 手机扫码自动领取独立可撤销授权（PairedRemoteGrant），完成后自动关闭弹窗。
     */
    fun showOneTimePairQr(
        activity: Activity,
        pairingHost: OneTimeQrPairingHost,
        boundCountNow: Int,
        onPairedOnUi: (PairedRemoteGrant) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val colorCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)

        val root = LinearLayout(activity).apply {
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
            root.addView(View(activity).apply {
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

        val dialog = AlertDialog.Builder(activity).setView(root).create()

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(16), dp(12))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "扫码绑定家长手机"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "一扫即控，无需输入口令 · 当前已授权 $boundCountNow 台"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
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

        root.addView(View(activity).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(6))
        }

        val pairUrl = pairingHost.buildPairQrUrl()
        val qrBmp = QrCodeBitmapGenerator.generate(pairUrl, sizePx = dp(240).coerceAtLeast(480))
        if (qrBmp != null) {
            body.addView(ImageView(activity).apply {
                setImageBitmap(qrBmp)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(240), dp(240)).apply {
                    bottomMargin = dp(12)
                }
            })
        }

        val tvStatus = TextView(activity).apply {
            text = "正在准备一次性加密配对通道..."
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorCanvas)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        body.addView(tvStatus)

        body.addView(TextView(activity).apply {
            text = "安全提示：此二维码仅 5 分钟内单次有效，手机扫完即刻作废；之后随时可在「已授权遥控设备」中查看台数并单独吊销任意设备。"
            textSize = 12f
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(colorInkMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        body.addView(TextView(activity).apply {
            text = "复制一次性配对链接"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(11).toFloat()
                setColor(colorCanvas)
                setStroke(dp(1), colorDivider)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                val cm = activity.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("SproutOneTimePairUrl", pairUrl))
                Toast.makeText(activity, "已复制一次性配对链接（5 分钟内单次有效）", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(ScrollView(activity).apply {
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        dialog.setOnDismissListener { pairingHost.stop() }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.35f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val widthPx = minOf(dp(400), (activity.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }

        // 由外部调用方在 onStatus / onPaired 回调中更新状态与关闭弹窗
        activeOneTimePairStatusUpdater = { msg ->
            activity.runOnUiThread {
                if (dialog.isShowing) tvStatus.text = msg
            }
        }
        activeOneTimePairSuccessHandler = { grant ->
            activity.runOnUiThread {
                if (dialog.isShowing) dialog.dismiss()
                onPairedOnUi(grant)
            }
        }
        pairingHost.start()
    }

    @Volatile
    internal var activeOneTimePairStatusUpdater: ((String) -> Unit)? = null
    @Volatile
    internal var activeOneTimePairSuccessHandler: ((PairedRemoteGrant) -> Unit)? = null
}
