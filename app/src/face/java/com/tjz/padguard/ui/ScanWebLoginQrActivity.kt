package com.tjz.padguard.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.remote.LanRemoteCrypto
import com.tjz.padguard.remote.LanRemoteServer
import com.tjz.padguard.remote.MqttRemoteConfig
import com.tjz.padguard.remote.MqttRemoteWebExporter
import com.tjz.padguard.remote.ReverseQrPairingProtocol
import com.tjz.padguard.security.ParentSessionGuard
import com.tjz.padguard.service.UsageMonitorService
import com.tjz.padguard.updater.SilentApkUpdater
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 反向扫码授权页：家长在电脑浏览器打开远程控制台后，用平板/孩子手机扫描电脑屏幕上的临时配对二维码，
 * 签发可单点撤销、7 天自动过期的独立短期授权记录（PairedRemoteGrant），绝不下发主 e2eeKeyHex。
 */
class ScanWebLoginQrActivity : AppCompatActivity() {

    private lateinit var sessionGuard: ParentSessionGuard
    private lateinit var previewView: PreviewView
    private lateinit var tvStatus: TextView
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val handled = AtomicBoolean(false)
    private val qrReader = QRCodeReader()

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "需要相机权限才能扫描电脑网页二维码", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionGuard = ParentSessionGuard(this).also { it.onCreate() }
        if (isFinishing) return

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(previewView)

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(36), dp(24), dp(32))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        topBar.addView(TextView(this).apply {
            text = "扫电脑网页二维码授权登录"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(TextView(this).apply {
            text = "关闭"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor("#66000000"))
            }
            setOnClickListener { finish() }
        })
        overlay.addView(topBar)

        val frameBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.parseColor("#34C759"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(240), dp(240)).apply {
                topMargin = dp(72)
                bottomMargin = dp(24)
            }
        }
        overlay.addView(frameBox)

        tvStatus = TextView(this).apply {
            text = "请将取景框对准电脑浏览器上的「扫码登录二维码」"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#88000000"))
            }
        }
        overlay.addView(tvStatus)
        root.addView(overlay)

        setContentView(root)
        OemCompatibility.applyPageWindowPolicy(this, overlay, applyBottomInset = true)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::sessionGuard.isInitialized && sessionGuard.onResume()) return
    }

    override fun onPause() {
        if (::sessionGuard.isInitialized) sessionGuard.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::sessionGuard.isInitialized) sessionGuard.onUserInteraction()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(cameraExecutor) { image ->
                decodeQrFrame(image)
            }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }.onFailure {
                runCatching {
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun decodeQrFrame(image: ImageProxy) {
        try {
            if (handled.get()) return
            val plane = image.planes.firstOrNull() ?: return
            val buf = plane.buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            val source = PlanarYUVLuminanceSource(
                bytes,
                plane.rowStride,
                image.height,
                0,
                0,
                image.width.coerceAtMost(plane.rowStride),
                image.height,
                false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = runCatching { qrReader.decode(bitmap) }.getOrNull() ?: return
            qrReader.reset()
            val configuredHost = PolicyStore.get(this).getMqttRemoteConfig().host
            val req = ReverseQrPairingProtocol.parsePairingQr(result.text, configuredHost) ?: return
            if (handled.compareAndSet(false, true)) {
                runOnUiThread { confirmAndPushPairing(req) }
            }
        } finally {
            image.close()
        }
    }

    private fun confirmAndPushPairing(req: ReverseQrPairingProtocol.WebPairingRequest) {
        tvStatus.text = "已识别电脑配对二维码，等待确认..."
        AlertDialog.Builder(this)
            .setTitle("授权电脑网页短期免密登录？")
            .setMessage("确认后将为该浏览器签发独立的 7 天短期授权凭证（不下发主远程密钥，随时可在高级远程设置中单点撤销），并通过强校验 TLS 加密通道推送给电脑端。")
            .setCancelable(false)
            .setPositiveButton("确认授权登录") { _, _ ->
                tvStatus.text = "正在通过强校验 TLS 加密通道授权电脑登录..."
                val store = PolicyStore.get(this)
                var mqttCfg = store.getMqttRemoteConfig()
                var changed = false
                if (!mqttCfg.enabled) {
                    mqttCfg = mqttCfg.copy(enabled = true)
                    changed = true
                }
                if (!mqttCfg.hasHardenedPassphrase()) {
                    val autoPass = MqttRemoteConfig.generateStrongPassphrase(12)
                    val ck = mqttCfg.channelKey.ifBlank { MqttRemoteConfig.generateChannelKey256Hex() }
                    val salt = mqttCfg.passphraseSalt.ifBlank { LanRemoteCrypto.randomHex(16) }
                    val keyHex = LanRemoteCrypto.bytesToHex(
                        MqttRemoteConfig.deriveHardenedE2eeKey(autoPass, salt, ck, mqttCfg.kdfIterations)
                    )
                    mqttCfg = mqttCfg.copy(
                        channelKey = ck,
                        passphraseSalt = salt,
                        e2eeKeyHex = keyHex,
                        remotePassphrase = autoPass
                    )
                    changed = true
                }
                if (changed) {
                    store.saveMqttRemoteConfig(mqttCfg)
                    UsageMonitorService.syncLanRemoteServer(this)
                }
                val grant = store.issuePairedRemoteGrant(deviceLabel = "电脑扫码浏览器")
                val salt = store.getPinSaltAndHash()?.first.orEmpty()
                val (verCode, verName) = SilentApkUpdater(this).localVersionInfo()
                val primaryIp = if (store.lanRemoteEnabled) {
                    LanRemoteServer.listLocalAccessIps().firstOrNull()?.second
                } else {
                    null
                }
                val lanUrl = if (primaryIp != null) {
                    "http://$primaryIp:${store.lanRemotePort}/#k=${store.getLanRemoteSecret()}"
                } else {
                    ""
                }
                val cfgJson = MqttRemoteWebExporter.buildOnlineConfigJson(
                    cfg = mqttCfg,
                    pinSalt = salt,
                    pinMode = store.getPinInputMode().name,
                    deviceLabel = "${Build.BRAND} ${Build.MODEL}".trim(),
                    appVersion = "v$verName",
                    versionCode = verCode,
                    lanUrl = lanUrl,
                    grant = grant
                )
                val env = ReverseQrPairingProtocol.buildEncryptedPairingEnvelope(req, cfgJson)
                if (env == null) {
                    Toast.makeText(this, "加密配对参数失败", Toast.LENGTH_SHORT).show()
                    handled.set(false)
                    return@setPositiveButton
                }
                Thread {
                    val res = ReverseQrPairingProtocol.publishPairingEnvelope(req, env)
                    runOnUiThread {
                        if (res.isSuccess) {
                            AuditLogStore.get(this).logEvent(
                                AuditEventType.POLICY_CHANGE,
                                "反向扫码签发电脑短期远程授权",
                                "grantId=${grant.grantId}（7天有效，可在高级远程设置随时撤销）"
                            )
                            Toast.makeText(this, "已签发短期授权！电脑端将自动进入控制台", Toast.LENGTH_LONG).show()
                            finish()
                        } else {
                            tvStatus.text = "推送失败，请检查网络后重新扫码"
                            Toast.makeText(this, "推送失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                            handled.set(false)
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消") { _, _ ->
                tvStatus.text = "请将取景框对准电脑浏览器上的「扫码登录二维码」"
                handled.set(false)
            }
            .show()
    }

    override fun onDestroy() {
        if (::sessionGuard.isInitialized) sessionGuard.onDestroy()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
