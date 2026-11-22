package com.tjz.padguard.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.remote.WeChatOfficialPushClient
import com.tjz.padguard.security.FaceDescriptorEngine
import com.tjz.padguard.security.FaceLivenessVerifier
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.ParentSessionGuard
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 家长专属离线刷脸认证与录入页（VULN-06 加固版）：
 * - 强制开启 ML Kit enableTracking()，通过纯 JVM FaceLivenessVerifier 原子绑定单一连续 trackingId；
 * - 丢脸、多人同框、姿态超界、换人或比对失败立即清零活体状态；
 * - 单次会话累计 8 次比对失败或总耗时满 15 秒自动熔断回退密码验证；
 * - 连续 3 次会话失败自动暂停刷脸 5 分钟并发送安全告警。
 */
class FaceAuthActivity : AppCompatActivity() {

    private lateinit var faceStore: ParentFaceStore
    private lateinit var previewView: PreviewView
    private lateinit var flCameraRing: FrameLayout
    private lateinit var tvFaceTitle: TextView
    private lateinit var tvFaceSubtitle: TextView
    private lateinit var tvFaceStatus: TextView
    private lateinit var btnFallbackPin: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var faceDetector: FaceDetector
    private lateinit var livenessVerifier: FaceLivenessVerifier
    private var sessionGuard: ParentSessionGuard? = null
    private var cameraProvider: ProcessCameraProvider? = null

    private var mode: String = MODE_VERIFY
    private var purpose: String = "家长身份验证"
    private var targetProfileId: String? = null
    private var targetProfileName: String = "家长"
    private val finished = AtomicBoolean(false)
    private val processingFrame = AtomicBoolean(false)

    private val collectedSamples = mutableListOf<FloatArray>()
    private var lastEnrollCaptureMs = 0L

    private val sessionTimeoutRunnable = Runnable {
        if (mode == MODE_VERIFY) {
            triggerFallbackToPin("刷脸验证超过 15 秒未完成，已切换密码验证")
        } else if (mode == MODE_ENROLL && finished.compareAndSet(false, true)) {
            Toast.makeText(this, "人脸录入超时，请重试", Toast.LENGTH_SHORT).show()
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "未获得相机权限，已切换密码验证", Toast.LENGTH_SHORT).show()
            if (mode == MODE_VERIFY) {
                setResult(RESULT_FALLBACK_PIN)
            } else {
                setResult(RESULT_CANCELED)
            }
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_face_auth)

        findViewById<View?>(R.id.llFaceAuthRoot)?.let { root ->
            OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        }

        faceStore = ParentFaceStore.get(this)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_VERIFY
        purpose = intent.getStringExtra(EXTRA_PURPOSE) ?: "家长身份验证"
        targetProfileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        targetProfileName = intent.getStringExtra(EXTRA_PROFILE_NAME)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "家长 ${faceStore.enrolledProfileCount() + 1}"

        if (mode == MODE_ENROLL) {
            sessionGuard = ParentSessionGuard(this).also { it.onCreate() }
            if (isFinishing) return
        }

        if (mode == MODE_VERIFY && faceStore.isTemporarilyLockedOut()) {
            finished.set(true)
            Toast.makeText(this, "刷脸失败过多已临时暂停，请输入家长密码", Toast.LENGTH_SHORT).show()
            setResult(RESULT_FALLBACK_PIN)
            finish()
            return
        }

        livenessVerifier = FaceLivenessVerifier(
            requireBlinkLiveness = faceStore.requireBlinkLiveness
        ).also {
            it.startSession(SystemClock.elapsedRealtime())
        }

        previewView = findViewById(R.id.previewView)
        flCameraRing = findViewById(R.id.flCameraRing)
        tvFaceTitle = findViewById(R.id.tvFaceTitle)
        tvFaceSubtitle = findViewById(R.id.tvFaceSubtitle)
        tvFaceStatus = findViewById(R.id.tvFaceStatus)
        btnFallbackPin = findViewById(R.id.btnFallbackPin)

        setRingColor(ContextCompat.getColor(this, R.color.brand_primary))

        if (mode == MODE_ENROLL) {
            tvFaceTitle.text = "录入「$targetProfileName」人脸"
            tvFaceSubtitle.text = "仅在本地保存特征向量，请独自正对前置镜头（自动采集 4 帧）"
            btnFallbackPin.visibility = View.GONE
            mainHandler.postDelayed(sessionTimeoutRunnable, ENROLL_SESSION_TIMEOUT_MS)
        } else {
            tvFaceTitle.text = "家长刷脸验证"
            tvFaceSubtitle.text = if (faceStore.requireBlinkLiveness) {
                "操作：$purpose · 请独自正对镜头并轻眨一下眼"
            } else {
                "操作：$purpose · 请独自正对前置镜头"
            }
            btnFallbackPin.visibility = View.VISIBLE
            btnFallbackPin.setOnClickListener {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(sessionTimeoutRunnable)
                    setResult(RESULT_FALLBACK_PIN)
                    finish()
                }
            }
            mainHandler.postDelayed(sessionTimeoutRunnable, FaceLivenessVerifier.DEFAULT_SESSION_TIMEOUT_MS)
        }

        findViewById<Button>(R.id.btnFaceCancel).setOnClickListener {
            if (finished.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(sessionTimeoutRunnable)
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.20f)
            .enableTracking()
            .build()
        faceDetector = FaceDetection.getClient(options)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (sessionGuard?.onResume() == true) return
    }

    override fun onPause() {
        sessionGuard?.onPause()
        if (mode == MODE_ENROLL) {
            collectedSamples.clear()
            lastEnrollCaptureMs = 0L
        } else if (mode == MODE_VERIFY && !finished.get() && ::livenessVerifier.isInitialized) {
            livenessVerifier.startSession(SystemClock.elapsedRealtime())
        }
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        sessionGuard?.onUserInteraction()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        sessionGuard?.onDestroy()
        runCatching { cameraProvider?.unbindAll() }
        runCatching { faceDetector.close() }
        runCatching { if (::cameraExecutor.isInitialized) cameraExecutor.shutdown() }
        super.onDestroy()
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor) { imageProxy ->
                        analyzeFrame(imageProxy)
                    }
                }

            val selector = if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, preview, analysis)
                updateStatus("请将正脸对准框内...", R.color.brand_primary)
            }.onFailure {
                Toast.makeText(this, "摄像头启动失败，请改用密码验证", Toast.LENGTH_SHORT).show()
                if (mode == MODE_VERIFY) setResult(RESULT_FALLBACK_PIN)
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (finished.get() || !processingFrame.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }

        val uprightBitmap = runCatching {
            val raw = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                raw.recycle()
                rotated
            } else {
                raw
            }
        }.getOrNull()

        imageProxy.close()

        if (uprightBitmap == null) {
            processingFrame.set(false)
            return
        }

        val inputImage = InputImage.fromBitmap(uprightBitmap, 0)
        faceDetector.process(inputImage)
            .addOnSuccessListener { faces ->
                try {
                    if (mode == MODE_ENROLL) {
                        if (faces.size > 1) {
                            updateStatus("检测到多张人脸，请确保仅录入家长一人在镜头前", R.color.apple_red)
                        } else {
                            val primary = faces.firstOrNull()
                            if (primary == null) {
                                updateStatus("未检测到人脸，请正对前置镜头", R.color.ink_secondary)
                            } else if (!FaceDescriptorEngine.isFrontalAndClear(primary)) {
                                updateStatus("请保持正脸居中、距离适中", R.color.apple_orange)
                            } else {
                                handleEnrollFrame(uprightBitmap, primary)
                            }
                        }
                    } else {
                        handleVerifyFaces(uprightBitmap, faces)
                    }
                } finally {
                    uprightBitmap.recycle()
                    processingFrame.set(false)
                }
            }
            .addOnFailureListener {
                uprightBitmap.recycle()
                processingFrame.set(false)
            }
    }

    private fun handleEnrollFrame(bitmap: Bitmap, face: Face) {
        val now = System.currentTimeMillis()
        if (now - lastEnrollCaptureMs < 700L) return

        val descriptor = FaceDescriptorEngine.extractDescriptor(bitmap, face) ?: return
        lastEnrollCaptureMs = now
        collectedSamples.add(descriptor)
        val count = collectedSamples.size

        if (count < REQUIRED_ENROLL_SAMPLES) {
            updateStatus("已采集 $count/$REQUIRED_ENROLL_SAMPLES 帧，请稍微换个角度", R.color.brand_primary)
        } else if (finished.compareAndSet(false, true)) {
            mainHandler.removeCallbacks(sessionTimeoutRunnable)
            val consumed = ParentAuthSessionManager.global.consumeHighRiskAction(
                ParentAuthSessionManager.HighRiskAction.MANAGE_PARENT_FACE,
                SystemClock.elapsedRealtime()
            )
            if (!consumed) {
                collectedSamples.clear()
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "家长授权已超时，请重新验证密码后再录入人脸",
                        Toast.LENGTH_LONG
                    ).show()
                    setResult(RESULT_CANCELED)
                    finish()
                }
                return
            }
            val saved = faceStore.upsertProfile(targetProfileId, targetProfileName, collectedSamples)
            AuditLogStore.get(this).logEvent(
                AuditEventType.POLICY_CHANGE,
                "录入家长人脸（${saved.name}）",
                "已在本地采集 $count 组离线人脸特征向量，当前共 ${faceStore.enrolledProfileCount()} 位家长"
            )
            runOnUiThread {
                setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                tvFaceStatus.text = "「${saved.name}」人脸录入成功！"
                Toast.makeText(this, "「${saved.name}」录入完成，可直接刷脸进入家长模式", Toast.LENGTH_LONG).show()
                setResult(RESULT_OK)
                finish()
            }
        }
    }

    private fun handleVerifyFaces(bitmap: Bitmap, faces: List<Face>) {
        val primary = if (faces.size == 1) faces.first() else null
        val isFrontal = primary != null && FaceDescriptorEngine.isFrontalAndClear(primary)
        val outcome = livenessVerifier.onFrame(
            nowMs = SystemClock.elapsedRealtime(),
            faceCount = faces.size,
            trackingId = primary?.trackingId,
            isFrontalAndClear = isFrontal,
            leftEyeOpenProb = primary?.leftEyeOpenProbability,
            rightEyeOpenProb = primary?.rightEyeOpenProbability
        ) {
            val f = primary ?: return@onFrame null
            val probe = FaceDescriptorEngine.extractDescriptor(bitmap, f) ?: return@onFrame null
            val match = faceStore.matchAgainstProfiles(probe)
            FaceLivenessVerifier.MatchCandidate(
                matched = match.matched,
                score = match.score,
                profileId = match.matchedProfile?.id,
                profileName = match.matchedProfile?.name
            )
        }

        when (outcome) {
            is FaceLivenessVerifier.Outcome.Prompt -> {
                val colorRes = when (outcome.level) {
                    FaceLivenessVerifier.PromptLevel.INFO -> R.color.ink_secondary
                    FaceLivenessVerifier.PromptLevel.WARN -> R.color.apple_orange
                    FaceLivenessVerifier.PromptLevel.PROGRESS -> R.color.apple_green
                    FaceLivenessVerifier.PromptLevel.ERROR -> R.color.apple_red
                }
                updateStatus(outcome.message, colorRes)
            }
            is FaceLivenessVerifier.Outcome.Verified -> {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(sessionTimeoutRunnable)
                    faceStore.recordFaceVerifySessionSuccess()
                    val pct = (outcome.score * 100f).toInt().coerceIn(0, 100)
                    AuditLogStore.get(this).logEvent(
                        AuditEventType.PIN_SUCCESS,
                        "家长刷脸验证通过（${outcome.profileName}）",
                        "用途：$purpose（离线匹配度 $pct%）"
                    )
                    runOnUiThread {
                        setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                        tvFaceStatus.text = "欢迎${outcome.profileName}，验证通过"
                        setResult(
                            RESULT_OK,
                            Intent()
                                .putExtra(EXTRA_MATCH_SCORE, outcome.score)
                                .putExtra(EXTRA_MATCHED_NAME, outcome.profileName)
                        )
                        finish()
                    }
                }
            }
            is FaceLivenessVerifier.Outcome.FallbackToPin -> {
                triggerFallbackToPin(outcome.reason)
            }
        }
    }

    private fun triggerFallbackToPin(reason: String) {
        if (!finished.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        AuditLogStore.get(this).logEvent(
            AuditEventType.PIN_FAIL,
            "家长刷脸验证未通过已回退密码",
            "用途：$purpose · 原因：$reason"
        )
        val trippedLockout = faceStore.recordFaceVerifySessionFailure()
        if (trippedLockout) {
            WeChatOfficialPushClient.sendSecurityAlertAsync(
                this,
                alertKey = "face_auth_lockout",
                title = "设备刷脸验证连续失败已暂停 5 分钟",
                detail = "用途：$purpose，连续 3 次刷脸会话未通过，已临时禁用刷脸并强制要求家长密码"
            )
        }
        runOnUiThread {
            Toast.makeText(
                this,
                if (trippedLockout) "刷脸连续失败已暂停 5 分钟，请输入家长密码" else reason,
                Toast.LENGTH_SHORT
            ).show()
            setResult(RESULT_FALLBACK_PIN)
            finish()
        }
    }

    private fun updateStatus(msg: String, colorRes: Int) {
        runOnUiThread {
            tvFaceStatus.text = msg
            val c = ContextCompat.getColor(this, colorRes)
            tvFaceStatus.setTextColor(c)
            setRingColor(c)
        }
    }

    private fun setRingColor(colorInt: Int) {
        flCameraRing.background = GradientDrawable().apply {
            cornerRadius = (24 * resources.displayMetrics.density)
            setStroke((4 * resources.displayMetrics.density).toInt(), colorInt)
            setColor(ContextCompat.getColor(this@FaceAuthActivity, R.color.bg_canvas))
        }
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_PURPOSE = "extra_purpose"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
        const val EXTRA_PROFILE_NAME = "extra_profile_name"
        const val EXTRA_MATCH_SCORE = "extra_match_score"
        const val EXTRA_MATCHED_NAME = "extra_matched_name"

        const val MODE_ENROLL = "enroll"
        const val MODE_VERIFY = "verify"
        const val RESULT_FALLBACK_PIN = RESULT_FIRST_USER + 1

        private const val REQUIRED_ENROLL_SAMPLES = 4
        private const val ENROLL_SESSION_TIMEOUT_MS = 60_000L
    }
}
