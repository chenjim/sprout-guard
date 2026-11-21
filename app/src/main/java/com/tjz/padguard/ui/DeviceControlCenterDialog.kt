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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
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

/**
 * 独立于家长菜单之外的 Apple iPadOS 风格「设备控制中心」（孩子可免密码直接使用）：
 * - 屏幕亮度滑块（含自动亮度开关，Device Owner 原生写入）
 * - 媒体音量滑块
 * - 蓝牙开关、已配对耳机一键连接/断开、弹窗内搜索并配对附近新耳机（不打开系统设置，零越狱漏洞）
 */
object DeviceControlCenterDialog {

    @SuppressLint("MissingPermission")
    fun show(activity: Activity) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val uiHandler = Handler(Looper.getMainLooper())
        val btManager = activity.getSystemService(BluetoothManager::class.java)
        val btAdapter: BluetoothAdapter? = btManager?.adapter
        var a2dpProxy: BluetoothA2dp? = null
        var isScanning = false
        val discoveredDevices = linkedMapOf<String, BluetoothDevice>()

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
                setColor(Color.WHITE)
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
                    setColor(Color.parseColor("#D1D1D6"))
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
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        titleCol.addView(TextView(activity).apply {
            text = "亮度 · 音量 · 蓝牙耳机"
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
            setPadding(0, dp(1), 0, 0)
        })
        header.addView(titleCol)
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
        card.addView(header)

        card.addView(View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.divider_line))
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
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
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
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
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
            btnAutoBright.setTextColor(
                if (autoOn) Color.WHITE else ContextCompat.getColor(activity, R.color.ink_secondary)
            )
            btnAutoBright.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(
                    ContextCompat.getColor(
                        activity,
                        if (autoOn) R.color.brand_primary else R.color.bg_segment_track
                    )
                )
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
            setBackgroundColor(ContextCompat.getColor(activity, R.color.divider_line))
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
                setColor(ContextCompat.getColor(activity, R.color.brand_primary))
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
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
            minWidth = dp(38)
            gravity = Gravity.END
        }
        val sbVolume = SeekBar(activity).apply {
            max = maxVol
            progress = curVol
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(activity, R.color.brand_primary)
            )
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

        // ==================== 模块 2：蓝牙耳机连接 ====================
        val btCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(ContextCompat.getColor(activity, R.color.bg_canvas))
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
            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
        })
        val tvBtStatus = TextView(activity).apply {
            text = "正在读取状态..."
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(activity, R.color.ink_secondary))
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
            setTextColor(ContextCompat.getColor(activity, R.color.brand_primary))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        btCard.addView(btnScanNew)
        scrollBody.addView(btCard)

        card.addView(ScrollView(activity).apply {
            addView(scrollBody)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })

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
                btnBtToggle.setTextColor(
                    if (enabled) Color.WHITE else ContextCompat.getColor(activity, R.color.ink_secondary)
                )
                btnBtToggle.background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(
                        ContextCompat.getColor(
                            activity,
                            if (enabled) R.color.brand_primary else R.color.bg_segment_track
                        )
                    )
                }

                if (!enabled) {
                    tvBtStatus.text = "点击右侧开启蓝牙以连接耳机"
                    btnScanNew.visibility = View.GONE
                } else {
                    btnScanNew.visibility = View.VISIBLE
                    btnScanNew.text = if (isScanning) "正在搜索附近蓝牙耳机..." else "搜索附近新耳机"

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
                                setColor(if (highlight) Color.parseColor("#E8F2FF") else Color.WHITE)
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
                            setTextColor(ContextCompat.getColor(activity, R.color.ink_primary))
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
                    val freshFound = discoveredDevices.values
                        .filter { it.address !in bondedAddresses }
                        .take(5)
                    if (freshFound.isNotEmpty()) {
                        llBtDeviceList.addView(TextView(activity).apply {
                            text = "附近可配对设备"
                            textSize = 11.5f
                            setTextColor(ContextCompat.getColor(activity, R.color.ink_muted))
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
            discoveredDevices.clear()
            runCatching {
                if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
                isScanning = btAdapter.startDiscovery()
            }
            refreshBluetoothUi()
        }

        val btReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED,
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> refreshBluetoothUi()
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        isScanning = false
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
                                discoveredDevices[dev.address] = dev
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
                                discoveredDevices.remove(dev.address)
                                connectOrDisconnectDevice(dev, currentlyConnected = false) { refreshBluetoothUi() }
                            }
                        }
                        refreshBluetoothUi()
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(btReceiver, filter)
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
            runCatching { activity.unregisterReceiver(btReceiver) }
            runCatching {
                val p = a2dpProxy
                if (btAdapter != null && p != null) {
                    btAdapter.closeProfileProxy(BluetoothProfile.A2DP, p)
                }
            }
        }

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
