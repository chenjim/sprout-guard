package com.tjz.padguard.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.AppThemeMode
import com.tjz.padguard.policy.PolicyStore

/**
 * 独立于家长菜单之外的 Apple iPadOS 风格「设备控制中心」（孩子可免密码直接使用）：
 * - 屏幕亮度滑块（含自动亮度开关，Device Owner 原生写入）
 * - 媒体音量滑块
 * - 深色模式切换（跟随系统 / 浅色 / 深色）
 * - Wi-Fi 开关、附近热点扫描与输入密码直连（免进系统设置，零越狱漏洞）
 * - 蓝牙开关、已配对耳机一键连接/断开、弹窗内搜索并配对附近新耳机
 */
object DeviceControlCenterDialog {

    @SuppressLint("MissingPermission")
    fun show(activity: Activity) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val store = PolicyStore.get(activity)
        val uiHandler = Handler(Looper.getMainLooper())
        val btManager = activity.getSystemService(BluetoothManager::class.java)
        val btAdapter: BluetoothAdapter? = btManager?.adapter
        val wifiManager = activity.applicationContext.getSystemService(WifiManager::class.java)
        var a2dpProxy: BluetoothA2dp? = null
        var isBtScanning = false
        var isWifiScanning = false
        var isWifiListExpanded = false
        val discoveredBtDevices = linkedMapOf<String, BluetoothDevice>()

        val colorSurfaceCard = ContextCompat.getColor(activity, R.color.bg_card)
        val colorCanvas = ContextCompat.getColor(activity, R.color.bg_canvas)
        val colorInkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val colorInkSecondary = ContextCompat.getColor(activity, R.color.ink_secondary)
        val colorInkMuted = ContextCompat.getColor(activity, R.color.ink_muted)
        val colorBrand = ContextCompat.getColor(activity, R.color.brand_primary)
        val colorBrandSoft = ContextCompat.getColor(activity, R.color.brand_primary_soft)
        val colorTrack = ContextCompat.getColor(activity, R.color.bg_segment_track)
        val colorDivider = ContextCompat.getColor(activity, R.color.divider_line)

        val isPhone = OemCompatibility.isPhone(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                if (isPhone) {
                    val r = dp(26).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                } else {
                    cornerRadius = dp(22).toFloat()
                }
                setColor(colorSurfaceCard)
            }
            if (isPhone) {
                setPadding(0, dp(10), 0, dp(24))
            } else {
                setPadding(0, dp(16), 0, dp(14))
            }
        }

        if (isPhone) {
            card.addView(View(activity).apply {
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

        val dialog = AlertDialog.Builder(activity)
            .setView(card)
            .create()

        // 顶部标题栏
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
            text = "控制中心"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        titleCol.addView(TextView(activity).apply {
            text = "亮度 · 音量 · 外观 · 蓝牙 · Wi-Fi"
            textSize = 12f
            setTextColor(colorInkMuted)
            setPadding(0, dp(1), 0, 0)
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
        card.addView(header)

        card.addView(View(activity).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        val scrollBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }

        // ==================== 模块 1：亮度与音量 ====================
        val sliderCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        // 亮度行
        var isAutoBrightness = KioskController.isAutoBrightnessEnabled(activity)
        val curBrightness = KioskController.getScreenBrightness(activity)
        val brightRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val brightIconBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.apple_orange))
            }
        }
        brightIconBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_control_brightness)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
        })
        brightRow.addView(brightIconBox)

        val tvBrightPct = TextView(activity).apply {
            text = "${(curBrightness * 100 / 255).coerceIn(4, 100)}%"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkSecondary)
            minWidth = dp(38)
            gravity = Gravity.END
        }
        val btnAutoBright = TextView(activity).apply {
            text = "自动"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        fun styleAutoPill(autoOn: Boolean) {
            btnAutoBright.setTextColor(if (autoOn) Color.WHITE else colorInkSecondary)
            btnAutoBright.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(if (autoOn) colorBrand else colorTrack)
            }
        }
        styleAutoPill(isAutoBrightness)

        val sbBrightness = SeekBar(activity).apply {
            max = 245
            progress = (curBrightness - 10).coerceIn(0, 245)
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.apple_orange)
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.apple_orange)
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = (progress + 10).coerceIn(10, 255)
                    tvBrightPct.text = "${(value * 100 / 255).coerceIn(4, 100)}%"
                    if (isAutoBrightness) {
                        isAutoBrightness = false
                        styleAutoPill(false)
                    }
                    KioskController.setScreenBrightness(activity, value)
                    val lp = activity.window.attributes
                    if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        activity.window.attributes = lp
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        btnAutoBright.setOnClickListener {
            isAutoBrightness = !isAutoBrightness
            styleAutoPill(isAutoBrightness)
            KioskController.setAutoBrightnessEnabled(activity, isAutoBrightness)
        }
        brightRow.addView(sbBrightness)
        brightRow.addView(tvBrightPct)
        brightRow.addView(btnAutoBright)
        sliderCard.addView(brightRow)

        sliderCard.addView(View(activity).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
                marginStart = dp(38)
            }
        })

        // 音量行
        val am = activity.getSystemService(AudioManager::class.java)
        val maxVol = (am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
        val curVol = (am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).coerceIn(0, maxVol)
        val volRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val volIconBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(colorBrand)
            }
        }
        volIconBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_control_volume)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
        })
        volRow.addView(volIconBox)

        val tvVolPct = TextView(activity).apply {
            text = "${curVol * 100 / maxVol}%"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkSecondary)
            minWidth = dp(38)
            gravity = Gravity.END
        }
        val sbVolume = SeekBar(activity).apply {
            max = maxVol
            progress = curVol
            progressTintList = android.content.res.ColorStateList.valueOf(colorBrand)
            thumbTintList = android.content.res.ColorStateList.valueOf(colorBrand)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    tvVolPct.text = "${progress * 100 / maxVol}%"
                    runCatching { am?.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0) }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        volRow.addView(sbVolume)
        volRow.addView(tvVolPct)
        sliderCard.addView(volRow)
        scrollBody.addView(sliderCard)

        // ==================== 模块 2：深色模式（跟随系统 / 浅色 / 深色） ====================
        val themeCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(10), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val themeHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        themeHeader.addView(TextView(activity).apply {
            text = "🌗 外观模式"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        themeHeader.addView(TextView(activity).apply {
            text = if (OemCompatibility.isDarkThemeActive(activity)) "当前深色" else "当前浅色"
            textSize = 11.5f
            setTextColor(colorInkMuted)
        })
        themeCard.addView(themeHeader)

        val segRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(colorTrack)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val curThemeMode = store.themeMode
        listOf(AppThemeMode.SYSTEM, AppThemeMode.LIGHT, AppThemeMode.DARK).forEach { mode ->
            val selected = mode == curThemeMode
            segRow.addView(TextView(activity).apply {
                text = mode.label
                textSize = 12.5f
                gravity = Gravity.CENTER
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) Color.WHITE else colorInkSecondary)
                setPadding(dp(6), dp(7), dp(6), dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(if (selected) colorBrand else Color.TRANSPARENT)
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (store.themeMode == mode) return@setOnClickListener
                    store.themeMode = mode
                    dialog.dismiss()
                    mode.applyToApp()
                    activity.recreate()
                }
            })
        }
        themeCard.addView(segRow)
        scrollBody.addView(themeCard)

        // ==================== 模块 3：蓝牙耳机连接 ====================
        val btCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val btHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btIconBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.apple_indigo))
            }
        }
        btIconBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_control_bluetooth)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
        })
        btHeader.addView(btIconBox)

        val btTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btTitleCol.addView(TextView(activity).apply {
            text = "蓝牙耳机"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        val tvBtStatus = TextView(activity).apply {
            text = "正在读取状态..."
            textSize = 11.5f
            setTextColor(colorInkSecondary)
        }
        btTitleCol.addView(tvBtStatus)
        btHeader.addView(btTitleCol)

        val btnBtToggle = TextView(activity).apply {
            text = "开启"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        btHeader.addView(btnBtToggle)
        btCard.addView(btHeader)

        val llBtDeviceList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        btCard.addView(llBtDeviceList)

        val btnScanNew = TextView(activity).apply {
            text = "搜索附近新耳机"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorSurfaceCard)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        btCard.addView(btnScanNew)
        scrollBody.addView(btCard)

        // ==================== 模块 4：Wi-Fi 网络连接（置于最底部，平时仅展示已连接） ====================
        val wifiCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val wifiHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val wifiIconBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.apple_green))
            }
        }
        wifiIconBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_status_wifi)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
        })
        wifiHeader.addView(wifiIconBox)

        val wifiTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        wifiTitleCol.addView(TextView(activity).apply {
            text = "Wi-Fi 网络"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        val tvWifiStatus = TextView(activity).apply {
            text = "正在读取网络状态..."
            textSize = 11.5f
            setTextColor(colorInkSecondary)
        }
        wifiTitleCol.addView(tvWifiStatus)
        wifiHeader.addView(wifiTitleCol)

        val btnWifiToggle = TextView(activity).apply {
            text = "开启"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        wifiHeader.addView(btnWifiToggle)
        wifiCard.addView(wifiHeader)

        val llWifiList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        wifiCard.addView(llWifiList)

        val wifiActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val btnScanWifi = TextView(activity).apply {
            text = "切换 / 展开附近 Wi-Fi ▾"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorBrand)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorSurfaceCard)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnCollapseWifi = TextView(activity).apply {
            text = "收起 ▴"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(colorInkSecondary)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(colorSurfaceCard)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            visibility = View.GONE
        }
        wifiActionRow.addView(btnScanWifi)
        wifiActionRow.addView(btnCollapseWifi)
        wifiCard.addView(wifiActionRow)
        scrollBody.addView(wifiCard)

        // ==================== 模块 4：结束卡死应用（任务清理） ====================
        val killCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(colorCanvas)
            }
            setPadding(dp(14), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                DesktopEditDialogs.showForceStopAppsDialog(activity, store)
            }
        }
        val killTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        killTextCol.addView(TextView(activity).apply {
            text = "结束卡死应用"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(colorInkPrimary)
        })
        killTextCol.addView(TextView(activity).apply {
            text = "应用无响应时一键强制关闭，不影响青芽守护"
            textSize = 11.5f
            setTextColor(colorInkMuted)
            setPadding(0, dp(2), 0, 0)
        })
        killCard.addView(killTextCol)
        killCard.addView(TextView(activity).apply {
            text = "管理"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.apple_red))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor("#FDECEB"))
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
        })
        scrollBody.addView(killCard)

        card.addView(ScrollView(activity).apply {
            addView(scrollBody)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

        // -------------------- Wi-Fi 逻辑 --------------------
        fun hasWifiScanPerm(): Boolean {
            val fine = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val nearby = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(activity, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
            return fine || nearby
        }

        fun cleanSsid(raw: String?): String {
            val s = raw.orEmpty().trim().removeSurrounding("\"")
            return if (s == "<unknown ssid>") "" else s
        }

        fun isSecuredWifi(capabilities: String?): Boolean {
            val c = capabilities.orEmpty().uppercase()
            return c.contains("WPA") || c.contains("WEP") || c.contains("SAE") || c.contains("EAP")
        }

        @Suppress("DEPRECATION")
        fun connectToWifi(ssid: String, password: String?, onDone: () -> Unit) {
            val wm = wifiManager ?: return
            val cleanPass = password?.trim().orEmpty()
            var connectedViaLegacy = false
            runCatching {
                val cfg = WifiConfiguration().apply {
                    SSID = "\"$ssid\""
                    if (cleanPass.isEmpty()) {
                        allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                    } else {
                        preSharedKey = "\"$cleanPass\""
                    }
                }
                val netId = wm.addNetwork(cfg)
                if (netId != -1) {
                    wm.disconnect()
                    connectedViaLegacy = wm.enableNetwork(netId, true)
                    wm.reconnect()
                }
            }
            if (connectedViaLegacy) {
                Toast.makeText(activity, "正在连接「$ssid」...", Toast.LENGTH_SHORT).show()
                uiHandler.postDelayed({ onDone() }, 2200L)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val status = runCatching {
                    val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
                    if (cleanPass.isNotEmpty()) {
                        builder.setWpa2Passphrase(cleanPass)
                    }
                    wm.addNetworkSuggestions(listOf(builder.build()))
                }.getOrDefault(-1)
                if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                    Toast.makeText(activity, "已提交「$ssid」连接请求，请稍候自动连入", Toast.LENGTH_LONG).show()
                    uiHandler.postDelayed({ onDone() }, 2500L)
                    return
                }
            }
            Toast.makeText(activity, "无法直连「$ssid」，请确认密码正确或已激活 Device Owner", Toast.LENGTH_LONG).show()
        }

        fun showWifiPasswordDialog(ssid: String, onDone: () -> Unit) {
            val input = EditText(activity).apply {
                hint = "输入 Wi-Fi 密码（至少 8 位）"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(12), dp(22), dp(4))
                addView(input)
            }
            AlertDialog.Builder(activity)
                .setTitle("连接 Wi-Fi「$ssid」")
                .setView(box)
                .setPositiveButton("连接") { _, _ ->
                    val pass = input.text?.toString().orEmpty()
                    if (pass.length < 8) {
                        Toast.makeText(activity, "Wi-Fi 密码至少 8 位", Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    connectToWifi(ssid, pass, onDone)
                }
                .setNegativeButton("取消", null)
                .show()
        }

        lateinit var refreshWifiUi: () -> Unit
        refreshWifiUi = {
            llWifiList.removeAllViews()
            if (wifiManager == null) {
                tvWifiStatus.text = "本设备不支持 Wi-Fi"
                btnWifiToggle.visibility = View.GONE
                llWifiList.visibility = View.GONE
                wifiActionRow.visibility = View.GONE
            } else {
                val enabled = wifiManager.isWifiEnabled
                btnWifiToggle.visibility = View.VISIBLE
                btnWifiToggle.text = if (enabled) "已开启" else "已关闭"
                btnWifiToggle.setTextColor(if (enabled) Color.WHITE else colorInkSecondary)
                btnWifiToggle.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (enabled) ContextCompat.getColor(activity, R.color.apple_green) else colorTrack)
                }

                if (!enabled) {
                    isWifiListExpanded = false
                    tvWifiStatus.text = "点击右侧开启 Wi-Fi 连接网络"
                    llWifiList.visibility = View.GONE
                    wifiActionRow.visibility = View.GONE
                } else {
                    wifiActionRow.visibility = View.VISIBLE
                    @Suppress("DEPRECATION")
                    val activeSsid = cleanSsid(runCatching { wifiManager.connectionInfo?.ssid }.getOrNull())
                    tvWifiStatus.text = if (activeSsid.isNotBlank()) {
                        "已连接：$activeSsid"
                    } else if (!hasWifiScanPerm()) {
                        "已开启 · 正在自动补授扫描权限（Device Owner）"
                    } else {
                        "已开启 · 未连接 Wi-Fi"
                    }

                    fun addWifiRow(ssid: String, isConnected: Boolean, secured: Boolean) {
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(9), dp(12), dp(9))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(12).toFloat()
                                setColor(if (isConnected) colorBrandSoft else colorSurfaceCard)
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(6) }
                            isClickable = true
                            isFocusable = true
                            setOnClickListener {
                                if (isConnected) {
                                    Toast.makeText(activity, "当前已连接「$ssid」", Toast.LENGTH_SHORT).show()
                                } else if (secured) {
                                    showWifiPasswordDialog(ssid) { refreshWifiUi() }
                                } else {
                                    connectToWifi(ssid, null) { refreshWifiUi() }
                                }
                            }
                        }
                        row.addView(TextView(activity).apply {
                            text = if (secured) "🔒 $ssid" else ssid
                            textSize = 13.5f
                            typeface = if (isConnected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                            setTextColor(colorInkPrimary)
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(TextView(activity).apply {
                            text = if (isConnected) "已连接 ✓" else "连接"
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(
                                ContextCompat.getColor(
                                    activity,
                                    if (isConnected) R.color.apple_green else R.color.brand_primary
                                )
                            )
                        })
                        llWifiList.addView(row)
                    }

                    if (!isWifiListExpanded) {
                        btnScanWifi.text = "切换 / 展开附近 Wi-Fi ▾"
                        btnCollapseWifi.visibility = View.GONE
                        if (activeSsid.isNotBlank()) {
                            llWifiList.visibility = View.VISIBLE
                            addWifiRow(ssid = activeSsid, isConnected = true, secured = false)
                        } else {
                            llWifiList.visibility = View.GONE
                        }
                    } else {
                        btnScanWifi.text = if (isWifiScanning) "正在扫描附近 Wi-Fi..." else "刷新附近 Wi-Fi"
                        btnCollapseWifi.visibility = View.VISIBLE
                        if (!hasWifiScanPerm()) {
                            llWifiList.visibility = View.GONE
                            KioskController.syncEnforcementPolicies(activity)
                        } else {
                            val rawResults: List<ScanResult> = runCatching { wifiManager.scanResults.orEmpty() }.getOrDefault(emptyList())
                            val bestBySsid = linkedMapOf<String, ScanResult>()
                            for (sr in rawResults) {
                                @Suppress("DEPRECATION")
                                val ssid = cleanSsid(sr.SSID)
                                if (ssid.isBlank()) continue
                                val prev = bestBySsid[ssid]
                                if (prev == null || sr.level > prev.level) {
                                    bestBySsid[ssid] = sr
                                }
                            }
                            val sorted = bestBySsid.entries.sortedWith(
                                compareByDescending<Map.Entry<String, ScanResult>> { it.key == activeSsid }
                                    .thenByDescending { it.value.level }
                            ).take(6)

                            llWifiList.visibility = if (sorted.isEmpty() && activeSsid.isBlank()) View.GONE else View.VISIBLE
                            if (activeSsid.isNotBlank() && sorted.none { it.key == activeSsid }) {
                                addWifiRow(ssid = activeSsid, isConnected = true, secured = false)
                            }
                            sorted.forEach { (ssid, sr) ->
                                val isConnected = ssid == activeSsid && activeSsid.isNotBlank()
                                addWifiRow(ssid = ssid, isConnected = isConnected, secured = isSecuredWifi(sr.capabilities))
                            }
                        }
                    }
                }
            }
        }

        btnWifiToggle.setOnClickListener {
            val wm = wifiManager ?: return@setOnClickListener
            val targetEnable = !wm.isWifiEnabled
            @Suppress("DEPRECATION")
            val ok = runCatching { wm.setWifiEnabled(targetEnable) }.getOrDefault(false)
            if (!ok) {
                Toast.makeText(activity, "系统限制直接开关 Wi-Fi（请确认已激活 Device Owner）", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(activity, if (targetEnable) "正在开启 Wi-Fi..." else "正在关闭 Wi-Fi...", Toast.LENGTH_SHORT).show()
                uiHandler.postDelayed({ refreshWifiUi() }, 1200L)
            }
        }

        btnScanWifi.setOnClickListener {
            val wm = wifiManager ?: return@setOnClickListener
            if (!wm.isWifiEnabled) {
                Toast.makeText(activity, "请先开启 Wi-Fi", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!hasWifiScanPerm()) {
                KioskController.syncEnforcementPolicies(activity)
            }
            isWifiListExpanded = true
            @Suppress("DEPRECATION")
            isWifiScanning = runCatching { wm.startScan() }.getOrDefault(false)
            refreshWifiUi()
            uiHandler.postDelayed({
                isWifiScanning = false
                refreshWifiUi()
            }, 3500L)
        }

        btnCollapseWifi.setOnClickListener {
            isWifiListExpanded = false
            refreshWifiUi()
        }

        // -------------------- 蓝牙逻辑 --------------------
        fun hasBtConnectPerm(): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun hasBtScanPerm(): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun isAudioDevice(device: BluetoothDevice): Boolean {
            val major = runCatching { device.bluetoothClass?.majorDeviceClass }.getOrNull()
            return major == BluetoothClass.Device.Major.AUDIO_VIDEO ||
                major == BluetoothClass.Device.Major.WEARABLE
        }

        fun isDeviceConnected(device: BluetoothDevice): Boolean {
            val proxy = a2dpProxy
            if (proxy != null) {
                val state = runCatching { proxy.getConnectionState(device) }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)
                if (state == BluetoothProfile.STATE_CONNECTED) return true
            }
            return runCatching {
                val method = BluetoothDevice::class.java.getMethod("isConnected")
                (method.invoke(device) as? Boolean) == true
            }.getOrDefault(false)
        }

        fun connectOrDisconnectDevice(device: BluetoothDevice, currentlyConnected: Boolean, onDone: () -> Unit) {
            val proxy = a2dpProxy
            val label = runCatching { device.name }.getOrNull().orEmpty().ifBlank { device.address }
            if (proxy != null) {
                val methodName = if (currentlyConnected) "disconnect" else "connect"
                val ok = runCatching {
                    val m = BluetoothA2dp::class.java.getMethod(methodName, BluetoothDevice::class.java)
                    (m.invoke(proxy, device) as? Boolean) ?: true
                }.getOrDefault(false)
                if (ok) {
                    Toast.makeText(
                        activity,
                        if (currentlyConnected) "正在断开「$label」..." else "正在连接「$label」...",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        activity,
                        "请确认「$label」已开机且在附近",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                Toast.makeText(activity, "蓝牙音频服务初始化中，请稍候再点一次", Toast.LENGTH_SHORT).show()
            }
            uiHandler.postDelayed({ onDone() }, 1500L)
        }

        lateinit var refreshBluetoothUi: () -> Unit
        refreshBluetoothUi = {
            llBtDeviceList.removeAllViews()
            if (btAdapter == null) {
                tvBtStatus.text = "本设备不支持蓝牙"
                btnBtToggle.visibility = View.GONE
                btnScanNew.visibility = View.GONE
            } else if (!hasBtConnectPerm()) {
                tvBtStatus.text = "尚未获得蓝牙连接权限（Device Owner 将自动补授）"
                btnBtToggle.visibility = View.GONE
                btnScanNew.visibility = View.GONE
                KioskController.syncEnforcementPolicies(activity)
            } else {
                val enabled = btAdapter.isEnabled
                btnBtToggle.visibility = View.VISIBLE
                btnBtToggle.text = if (enabled) "已开启" else "已关闭"
                btnBtToggle.setTextColor(if (enabled) Color.WHITE else colorInkSecondary)
                btnBtToggle.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (enabled) colorBrand else colorTrack)
                }

                if (!enabled) {
                    tvBtStatus.text = "点击右侧开启蓝牙以连接耳机"
                    btnScanNew.visibility = View.GONE
                } else {
                    btnScanNew.visibility = View.VISIBLE
                    btnScanNew.text = if (isBtScanning) "正在搜索附近蓝牙耳机..." else "搜索附近新耳机"

                    val bonded = runCatching { btAdapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
                        .sortedWith(
                            compareByDescending<BluetoothDevice> { isDeviceConnected(it) }
                                .thenByDescending { isAudioDevice(it) }
                                .thenBy { runCatching { it.name }.getOrNull().orEmpty() }
                        )

                    val connectedNames = bonded.filter { isDeviceConnected(it) }
                        .mapNotNull { runCatching { it.name }.getOrNull()?.takeIf { n -> n.isNotBlank() } }
                    tvBtStatus.text = when {
                        connectedNames.isNotEmpty() -> "已连接：${connectedNames.joinToString("、")}"
                        bonded.isNotEmpty() -> "已开启 · 点击下方耳机直接连接"
                        else -> "已开启 · 暂无已配对耳机"
                    }

                    fun addDeviceRow(
                        name: String,
                        badge: String,
                        badgeColorRes: Int,
                        highlight: Boolean,
                        onTap: () -> Unit
                    ) {
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(12).toFloat()
                                setColor(if (highlight) colorBrandSoft else colorSurfaceCard)
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(6) }
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { onTap() }
                        }
                        row.addView(TextView(activity).apply {
                            text = name
                            textSize = 13.5f
                            typeface = if (highlight) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                            setTextColor(colorInkPrimary)
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(TextView(activity).apply {
                            text = badge
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(ContextCompat.getColor(activity, badgeColorRes))
                        })
                        llBtDeviceList.addView(row)
                    }

                    bonded.take(6).forEach { dev ->
                        val name = runCatching { dev.name }.getOrNull().orEmpty().ifBlank { dev.address }
                        val connected = isDeviceConnected(dev)
                        addDeviceRow(
                            name = name,
                            badge = if (connected) "已连接 · 断开" else "连接",
                            badgeColorRes = if (connected) R.color.apple_green else R.color.brand_primary,
                            highlight = connected
                        ) {
                            connectOrDisconnectDevice(dev, connected) { refreshBluetoothUi() }
                        }
                    }

                    val bondedAddresses = bonded.map { it.address }.toSet()
                    val freshFound = discoveredBtDevices.values
                        .filter { it.address !in bondedAddresses }
                        .take(5)
                    if (freshFound.isNotEmpty()) {
                        llBtDeviceList.addView(TextView(activity).apply {
                            text = "附近可配对设备"
                            textSize = 11.5f
                            setTextColor(colorInkMuted)
                            setPadding(dp(4), dp(4), dp(4), dp(4))
                        })
                        freshFound.forEach { dev ->
                            val name = runCatching { dev.name }.getOrNull().orEmpty().ifBlank { dev.address }
                            addDeviceRow(
                                name = name,
                                badge = "配对",
                                badgeColorRes = R.color.apple_orange,
                                highlight = false
                            ) {
                                runCatching {
                                    if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
                                    dev.createBond()
                                }
                                Toast.makeText(activity, "正在配对「$name」...", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }

        btnBtToggle.setOnClickListener {
            if (btAdapter == null || !hasBtConnectPerm()) return@setOnClickListener
            val targetEnable = !btAdapter.isEnabled
            val changed = runCatching {
                @Suppress("DEPRECATION")
                if (targetEnable) btAdapter.enable() else btAdapter.disable()
            }.getOrDefault(false)
            if (!changed) {
                Toast.makeText(
                    activity,
                    if (targetEnable) "系统限制自动开启蓝牙，请用家长菜单回原桌面开启一次" else "系统限制自动关闭蓝牙",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(activity, if (targetEnable) "正在开启蓝牙..." else "正在关闭蓝牙...", Toast.LENGTH_SHORT).show()
                uiHandler.postDelayed({ refreshBluetoothUi() }, 1000L)
            }
        }

        btnScanNew.setOnClickListener {
            if (btAdapter == null || !btAdapter.isEnabled || !hasBtScanPerm()) {
                Toast.makeText(activity, "请先开启蓝牙", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            discoveredBtDevices.clear()
            runCatching {
                if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
                isBtScanning = btAdapter.startDiscovery()
            }
            refreshBluetoothUi()
        }

        val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiManager.WIFI_STATE_CHANGED_ACTION,
                    WifiManager.NETWORK_STATE_CHANGED_ACTION -> refreshWifiUi()
                    WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                        isWifiScanning = false
                        refreshWifiUi()
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED,
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> refreshBluetoothUi()
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        isBtScanning = false
                        refreshBluetoothUi()
                    }
                    BluetoothDevice.ACTION_FOUND -> {
                        val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        if (dev != null && hasBtConnectPerm()) {
                            val devName = runCatching { dev.name }.getOrNull().orEmpty()
                            if (devName.isNotBlank()) {
                                discoveredBtDevices[dev.address] = dev
                                refreshBluetoothUi()
                            }
                        }
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                        if (state == BluetoothDevice.BOND_BONDED) {
                            val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            } else {
                                @Suppress("DEPRECATION")
                                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                            }
                            if (dev != null) {
                                discoveredBtDevices.remove(dev.address)
                                connectOrDisconnectDevice(dev, currentlyConnected = false) { refreshBluetoothUi() }
                            }
                        }
                        refreshBluetoothUi()
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(stateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(stateReceiver, filter)
        }

        val proxyListener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.A2DP) {
                    a2dpProxy = proxy as? BluetoothA2dp
                    refreshBluetoothUi()
                }
            }
            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.A2DP) {
                    a2dpProxy = null
                }
            }
        }
        runCatching {
            btAdapter?.getProfileProxy(activity.applicationContext, proxyListener, BluetoothProfile.A2DP)
        }

        dialog.setOnDismissListener {
            uiHandler.removeCallbacksAndMessages(null)
            runCatching {
                if (btAdapter != null && hasBtScanPerm() && btAdapter.isDiscovering) {
                    btAdapter.cancelDiscovery()
                }
            }
            runCatching { activity.unregisterReceiver(stateReceiver) }
            runCatching {
                val p = a2dpProxy
                if (btAdapter != null && p != null) {
                    btAdapter.closeProfileProxy(BluetoothProfile.A2DP, p)
                }
            }
        }

        refreshWifiUi()
        refreshBluetoothUi()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.32f)
            if (isPhone) {
                setGravity(Gravity.BOTTOM)
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                val maxMenuWidth = minOf(dp(400), (activity.resources.displayMetrics.widthPixels * 0.92f).toInt())
                setLayout(maxMenuWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }
}
