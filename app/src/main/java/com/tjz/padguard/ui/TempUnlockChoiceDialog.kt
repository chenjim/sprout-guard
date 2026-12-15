package com.tjz.padguard.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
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
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.service.UsageMonitorService
import java.time.LocalDate
import java.time.LocalTime

/**
 * 统一「申请临时解锁」弹窗（与「切换守护模式」九宫格完全同款视觉语言）：
 * - 圆角浅灰画布 (#F2F2F7) + 3 列图标白卡（彩色圆底徽章 + 简短标题 + 11sp 灰色小字说明）；
 * - 默认高亮选中第 1 项「微信申请」，下方直接展开 10 / 15 / 30 分钟胶囊与一键发送按钮；
 * - 发送申请后在弹窗内实时监听家长远程审批，一旦家长点「同意」立即自动关闭弹窗并回调放行！
 */
object TempUnlockChoiceDialog {

    fun show(
        activity: Activity,
        packageName: String,
        appLabel: String,
        onParentFaceOrPinUnlock: () -> Unit,
        onTotpCodeUnlock: () -> Unit,
        onConfigureWeChat: (() -> Unit)? = null,
        onRemoteApproved: (() -> Unit)? = null
    ) {
        val store = PolicyStore.get(activity)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val isPhone = OemCompatibility.isPhone(activity)

        val brandBlue = ContextCompat.getColor(activity, R.color.brand_primary)
        val appleGreen = ContextCompat.getColor(activity, R.color.apple_green)
        val inkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val inkMuted = ContextCompat.getColor(activity, R.color.ink_muted)

        var requestSentWaiting = false
        var sentRequestId: String? = null

        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(Color.parseColor("#F2F2F7"))
            }
            if (isPhone) {
                setPadding(dp(16), dp(10), dp(16), dp(24))
            } else {
                setPadding(dp(20), dp(18), dp(20), dp(20))
            }
        }

        val dialog = AlertDialog.Builder(activity)
            .setView(ScrollView(activity).apply { addView(sheet) })
            .create()

        if (isPhone) {
            sheet.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.parseColor("#D1D1D6"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                }
            })
        }

        // 顶部标题栏
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(2), dp(12))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "临时解锁「$appLabel」"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(inkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "由家长远程审批放行时长，同意后自动打开"
            textSize = 11.5f
            setTextColor(inkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        header.addView(TextView(activity).apply {
            text = "✕"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(inkMuted)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E5E5EA"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { dialog.dismiss() }
        })
        sheet.addView(header)

        // 三宫格同族图标卡片（与切换守护模式一致）
        data class UnlockTile(
            val id: String,
            val icon: String,
            val iconBgHex: String,
            val title: String,
            val subtitle: String,
            val active: Boolean
        )

        val useFingerprint = store.parentFingerprintEnabled &&
            com.tjz.padguard.security.ParentBiometricHelper.canUseStrongHardwareBiometric(activity)
        val useFace = !useFingerprint &&
            com.tjz.padguard.security.ParentFaceStore.get(activity).isReadyForFaceUnlock()
        val parentTileIcon = when {
            useFingerprint -> "👆"
            useFace -> "👤"
            else -> "🔑"
        }
        val parentTileTitle = when {
            useFingerprint -> "当面指纹"
            useFace -> "当面刷脸"
            else -> "当面密码"
        }
        val parentTileSub = when {
            useFingerprint -> "验证家长指纹"
            useFace -> "活体人脸验证"
            else -> "验证家长密码"
        }

        val tiles = buildList {
            add(
                UnlockTile(
                    id = "REMOTE",
                    icon = "📨",
                    iconBgHex = "#E8F8ED",
                    title = "远程申请",
                    subtitle = "通知家长审批",
                    active = true
                )
            )
            add(
                UnlockTile(
                    id = "PARENT",
                    icon = parentTileIcon,
                    iconBgHex = "#E8F2FF",
                    title = parentTileTitle,
                    subtitle = parentTileSub,
                    active = false
                )
            )
            if (store.offlineTotpEnabled) {
                add(
                    UnlockTile(
                        id = "TOTP",
                        icon = "🔢",
                        iconBgHex = "#FFF4E5",
                        title = "离线口令",
                        subtitle = "6 位临时码",
                        active = false
                    )
                )
            }
        }

        val tileRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        tiles.forEachIndexed { idx, tile ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (tile.active) Color.parseColor("#EEF5FF") else Color.WHITE)
                    if (tile.active) {
                        setStroke(dp(2), brandBlue)
                    }
                }
                setPadding(dp(6), dp(13), dp(6), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    when (tile.id) {
                        "REMOTE" -> Unit // 已默认展开在下方
                        "PARENT" -> {
                            dialog.dismiss()
                            onParentFaceOrPinUnlock()
                        }
                        "TOTP" -> {
                            dialog.dismiss()
                            onTotpCodeUnlock()
                        }
                    }
                }
            }
            card.addView(TextView(activity).apply {
                text = tile.icon
                textSize = 20f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(tile.iconBgHex))
                }
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                    bottomMargin = dp(7)
                }
            })
            card.addView(TextView(activity).apply {
                text = if (tile.active) "${tile.title} ✓" else tile.title
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(if (tile.active) brandBlue else inkPrimary)
            })
            card.addView(TextView(activity).apply {
                text = tile.subtitle
                textSize = 10.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(inkMuted)
                setPadding(0, dp(2), 0, 0)
            })
            tileRow.addView(card)
        }
        sheet.addView(tileRow)

        // 默认展开区：微信申请详情白卡
        val wxCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.WHITE)
            }
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }

        var btnSendRef: TextView? = null
        var tvFeedbackRef: TextView? = null

        val canRequestRemote = WeChatOfficialPushClient.canChildRequestBonus(activity)
        if (canRequestRemote) {
            wxCard.addView(TextView(activity).apply {
                text = "向家长发送远程解锁申请"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkPrimary)
            })
            wxCard.addView(TextView(activity).apply {
                text = "发送后家长可在手机远程控制台、网关客户端（如 Halo）或微信中一键同意，通过后自动打开应用"
                textSize = 11.5f
                setTextColor(inkMuted)
                setPadding(0, dp(3), 0, dp(12))
            })

            val btnSend = TextView(activity).apply {
                text = "📨 发送远程申请"
                gravity = Gravity.CENTER
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    cornerRadius = dp(13).toFloat()
                    setColor(appleGreen)
                }
            }
            val tvFeedback = TextView(activity).apply {
                visibility = View.GONE
                textSize = 12f
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            btnSendRef = btnSend
            tvFeedbackRef = tvFeedback

            btnSend.setOnClickListener {
                if (requestSentWaiting) return@setOnClickListener
                val todayUsedSec = AuditLogStore.get(activity)
                    .getDailyReport(LocalDate.now().toString())
                    .apps[packageName]?.totalSec ?: 0
                btnSend.isEnabled = false
                btnSend.alpha = 0.65f
                btnSend.text = "正在发送远程申请..."

                WeChatOfficialPushClient.requestBonusFromChildAsync(
                    context = activity,
                    appLabel = appLabel,
                    packageName = packageName,
                    todayUsedMinutes = todayUsedSec / 60
                ) { res ->
                    if (activity.isFinishing || activity.isDestroyed) return@requestBonusFromChildAsync
                    val createdReq = res.getOrNull()
                    if (createdReq != null) {
                        requestSentWaiting = true
                        sentRequestId = createdReq.requestId
                        btnSend.text = "⏳ 已发送，等待家长审批..."
                        tvFeedback.visibility = View.VISIBLE
                        tvFeedback.text = "已提交远程申请，家长在手机控制台、网关客户端或微信中点击「同意」后将自动打开应用。"
                        tvFeedback.setTextColor(Color.parseColor("#1D7A36"))
                        tvFeedback.background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(Color.parseColor("#E8F8ED"))
                        }
                    } else {
                        btnSend.isEnabled = true
                        btnSend.alpha = 1.0f
                        btnSend.text = "📨 发送远程申请"
                        tvFeedback.visibility = View.VISIBLE
                        tvFeedback.text = res.exceptionOrNull()?.message ?: "发送失败，请检查网络连接"
                        tvFeedback.setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
                        tvFeedback.background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(Color.parseColor("#FDECEB"))
                        }
                    }
                }
            }
            wxCard.addView(btnSend)
            wxCard.addView(tvFeedback)
        } else {
            wxCard.addView(TextView(activity).apply {
                text = "尚未开启远程审批"
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkPrimary)
            })
            wxCard.addView(TextView(activity).apply {
                text = "在家长设置中开启「手机远程控制」或配置「远程通知与审批」后，孩子即可一键发起远程申请，家长任意端均可审批放行。"
                textSize = 11.5f
                setTextColor(inkMuted)
                setPadding(0, dp(4), 0, dp(12))
            })
            if (onConfigureWeChat != null) {
                wxCard.addView(TextView(activity).apply {
                    text = "家长配置远程通知与审批"
                    gravity = Gravity.CENTER
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(brandBlue)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(ContextCompat.getColor(activity, R.color.brand_primary_soft))
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        onConfigureWeChat()
                    }
                })
            }
        }
        sheet.addView(wxCard)

        // 实时监听后台远程放行：一旦该应用变为可用，立即自动关闭弹窗并执行回调
        val tickReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!dialog.isShowing) return
                val rule = store.getAllRules()[packageName] ?: return
                val cat = store.getCategoryMap()[rule.categoryId]
                val nowEpoch = System.currentTimeMillis() / 1000L
                val nowTime = LocalTime.now()
                val (_, eval) = store.evaluateApp(
                    rule = rule,
                    category = cat,
                    states = store.getAllStates(),
                    nowEpochSec = nowEpoch,
                    today = LocalDate.now(),
                    minuteOfDay = nowTime.hour * 60 + nowTime.minute,
                    isForegroundTick = false,
                    deltaSec = 0
                )
                if (eval.isAllowedNow) {
                    dialog.dismiss()
                    Toast.makeText(activity, "家长已同意放行「$appLabel」", Toast.LENGTH_LONG).show()
                    onRemoteApproved?.invoke()
                } else {
                    val waitingId = sentRequestId
                    if (requestSentWaiting && !waitingId.isNullOrBlank()) {
                        val stillPending = store.getPendingBonusRequests(nowEpoch)
                            .any { it.requestId == waitingId }
                        if (!stillPending) {
                            requestSentWaiting = false
                            sentRequestId = null
                            btnSendRef?.apply {
                                isEnabled = true
                                alpha = 1.0f
                                text = "📨 重新发送远程申请"
                            }
                            tvFeedbackRef?.apply {
                                visibility = View.VISIBLE
                                text = "家长未同意本次解锁申请（或申请已超时失效）。"
                                setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
                                background = GradientDrawable().apply {
                                    cornerRadius = dp(10).toFloat()
                                    setColor(Color.parseColor("#FDECEB"))
                                }
                            }
                        }
                    }
                }
            }
        }

        val screenOffReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF && dialog.isShowing) {
                    dialog.dismiss()
                }
            }
        }

        dialog.setOnShowListener {
            val filter = IntentFilter(UsageMonitorService.ACTION_RUNTIME_STATE_TICK)
            val screenFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity.registerReceiver(tickReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    activity.registerReceiver(screenOffReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    activity.registerReceiver(tickReceiver, filter)
                    activity.registerReceiver(screenOffReceiver, screenFilter)
                }
            }
        }
        dialog.setOnDismissListener {
            runCatching { activity.unregisterReceiver(tickReceiver) }
            runCatching { activity.unregisterReceiver(screenOffReceiver) }
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.36f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val maxW = minOf(dp(460), (activity.resources.displayMetrics.widthPixels * 0.90f).toInt())
                setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
