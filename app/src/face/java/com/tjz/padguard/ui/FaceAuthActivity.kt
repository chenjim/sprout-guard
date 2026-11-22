package com.tjz.padguard.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
import com.tjz.padguard.security.ChildFaceStore
import com.tjz.padguard.security.FaceDescriptorEngine
import com.tjz.padguard.security.FaceLivenessVerifier
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentFaceStore
import com.tjz.padguard.security.ParentSessionGuard
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 卷积人脸版（face）专属离线人脸验证与录入页：
 * - 使用 MobileFaceNet 192 维深度卷积模型（TFLite 离线零拷贝加载）；
 * - 家长验证强制启用随机 2 步动作活体（随机左/右转头 + 眨眼）、12 秒超时、连续 2 次失败冻结 30 分钟；
 * - 息屏（ACTION_SCREEN_OFF）或退后台（onPause）立即销毁验证页，彻底杜绝黑屏唤醒瞬间偷刷家长脸。
 */
class FaceAuthActivity : AppCompatActivity() {

    private lateinit var faceStore: ParentFaceStore
    private lateinit var childFaceStore: ChildFaceStore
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
    private var isChildRenewal: Boolean = false
    private var awaitingPermissionDialog: Boolean = false
    private val finished = AtomicBoolean(false)
    private val processingFrame = AtomicBoolean(false)

    private val collectedSamples = mutableListOf<FloatArray>()
    private var lastEnrollCaptureMs = 0L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                abortOnBackgroundOrScreenOff()
            }
        }
    }

    private val sessionTimeoutRunnable = Runnable {
        when (mode) {
            MODE_VERIFY -> triggerFallbackToPin("刷脸验证超过 12 秒未完成，已切换青芽家长密码")
            MODE_CHILD_IDENTIFY -> triggerChildIdentifyFallback("未能在 15 秒内识别使用人，可重试或请家长协助指定")
            MODE_ENROLL, MODE_CHILD_ENROLL -> {
                if (finished.compareAndSet(false, true)) {
                    Toast.makeText(this, "人脸录入超时，请重试", Toast.LENGTH_SHORT).show()
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        awaitingPermissionDialog = false
        if (granted) {
            startCamera()
        } else {
            Toast.makeText(this, "未获得相机权限", Toast.LENGTH_SHORT).show()
            when (mode) {
                MODE_VERIFY -> setResult(RESULT_FALLBACK_PIN)
                MODE_CHILD_IDENTIFY -> setResult(RESULT_FALLBACK_PARENT_ASSIST)
                else -> setResult(RESULT_CANCELED)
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
        childFaceStore = ChildFaceStore.get(this)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_VERIFY
        purpose = intent.getStringExtra(EXTRA_PURPOSE) ?: "家长身份验证"
        targetProfileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        isChildRenewal = intent.getBooleanExtra(EXTRA_IS_RENEWAL, false)
        val expectedChildName = intent.getStringExtra(EXTRA_EXPECTED_CHILD_NAME)?.trim().orEmpty()
        targetProfileName = intent.getStringExtra(EXTRA_PROFILE_NAME)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: if (mode == MODE_CHILD_ENROLL) {
                "孩子 ${childFaceStore.enrolledProfileCount() + 1}"
            } else {
                "家长 ${faceStore.enrolledProfileCount() + 1}"
            }

        if (mode == MODE_ENROLL || mode == MODE_CHILD_ENROLL) {
            sessionGuard = ParentSessionGuard(this).also { it.onCreate() }
            if (isFinishing) return
        }

        if (!FaceDescriptorEngine.ensureLoaded(this)) {
            finished.set(true)
            Toast.makeText(this, "离线卷积人脸模型加载失败，已切换密码验证", Toast.LENGTH_SHORT).show()
            setResult(if (mode == MODE_VERIFY) RESULT_FALLBACK_PIN else RESULT_CANCELED)
            finish()
            return
        }

        if (mode == MODE_VERIFY && faceStore.isTemporarilyLockedOut()) {
            finished.set(true)
            val remMin = ((faceStore.remainingLockoutSec() + 59) / 60).coerceAtLeast(1)
            Toast.makeText(this, "刷脸连续失败已冻结（剩约 $remMin 分钟），请输入青芽家长密码", Toast.LENGTH_SHORT).show()
            setResult(RESULT_FALLBACK_PIN)
            finish()
            return
        }
        if (mode == MODE_CHILD_IDENTIFY && childFaceStore.isTemporarilyLockedOut()) {
            finished.set(true)
            Toast.makeText(this, "连续识别失败已暂停 2 分钟，请让家长协助指定当前使用人", Toast.LENGTH_SHORT).show()
            setResult(RESULT_FALLBACK_PARENT_ASSIST)
            finish()
            return
        }

        val useActionChallenge = (mode == MODE_VERIFY)
        val sessionTimeoutMs = if (mode == MODE_VERIFY) {
            FaceLivenessVerifier.PARENT_SESSION_TIMEOUT_MS
        } else {
            FaceLivenessVerifier.DEFAULT_SESSION_TIMEOUT_MS
        }
        livenessVerifier = FaceLivenessVerifier(
            requireBlinkLiveness = true,
            requireActionChallenge = useActionChallenge,
            sessionTimeoutMs = sessionTimeoutMs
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

        when (mode) {
            MODE_ENROLL -> {
                tvFaceTitle.text = "录入「$targetProfileName」卷积人脸"
                tvFaceSubtitle.text = "MobileFaceNet 192 维离线特征 · 请独自正对前置镜头（自动采集 4 帧）"
                btnFallbackPin.visibility = View.GONE
                mainHandler.postDelayed(sessionTimeoutRunnable, ENROLL_SESSION_TIMEOUT_MS)
            }
            MODE_CHILD_ENROLL -> {
                tvFaceTitle.text = "录入孩子「$targetProfileName」人脸"
                tvFaceSubtitle.text = "与家长权限库物理隔离 · 仅用于区分哪位小朋友使用设备（自动采集 4 帧）"
                btnFallbackPin.visibility = View.GONE
                mainHandler.postDelayed(sessionTimeoutRunnable, ENROLL_SESSION_TIMEOUT_MS)
            }
            MODE_CHILD_IDENTIFY -> {
                if (isChildRenewal) {
                    tvFaceTitle.text = if (expectedChildName.isNotBlank()) {
                        "眨眼复核（$expectedChildName）"
                    } else {
                        "连续使用身份复核"
                    }
                    tvFaceSubtitle.text = "已达连续使用复核时间，请正对前置镜头轻眨一下眼继续使用"
                } else {
                    tvFaceTitle.text = "识别当前使用的小朋友"
                    tvFaceSubtitle.text = "请独自正对前置镜头并轻眨一下眼，自动为您开启专属独立计时"
                }
                btnFallbackPin.visibility = View.VISIBLE
                btnFallbackPin.text = if (isChildRenewal) "光线暗？请家长协助续期" else "光线暗？请家长协助指定"
                btnFallbackPin.setOnClickListener {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(sessionTimeoutRunnable)
                        setResult(RESULT_FALLBACK_PARENT_ASSIST)
                        finish()
                    }
                }
                mainHandler.postDelayed(sessionTimeoutRunnable, FaceLivenessVerifier.DEFAULT_SESSION_TIMEOUT_MS)
            }
            else -> {
                val firstStepHint = livenessVerifier.currentChallenge()?.promptText ?: "请按提示完成活体动作"
                tvFaceTitle.text = "家长刷脸验证"
                tvFaceSubtitle.text = "操作：$purpose · 随机动作活体（$firstStepHint）"
                btnFallbackPin.visibility = View.VISIBLE
                btnFallbackPin.text = "改用青芽家长密码"
                btnFallbackPin.setOnClickListener {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(sessionTimeoutRunnable)
                        setResult(RESULT_FALLBACK_PIN)
                        finish()
                    }
                }
                mainHandler.postDelayed(sessionTimeoutRunnable, FaceLivenessVerifier.PARENT_SESSION_TIMEOUT_MS)
            }
        }

        findViewById<Button>(R.id.btnFaceCancel).setOnClickListener {
            if (finished.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(sessionTimeoutRunnable)
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        val screenFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, screenFilter)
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
            awaitingPermissionDialog = true
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (sessionGuard?.onResume() == true) return
    }

    override fun onPause() {
        sessionGuard?.onPause()
        if (mode == MODE_ENROLL || mode == MODE_CHILD_ENROLL) {
            collectedSamples.clear()
            lastEnrollCaptureMs = 0L
        } else if (!awaitingPermissionDialog) {
            // 息屏或退后台立即销毁验证页，杜绝“黑屏递给家长唤醒瞬间偷刷人脸”
            abortOnBackgroundOrScreenOff()
        }
        super.onPause()
    }

    private fun abortOnBackgroundOrScreenOff() {
        if (finished.compareAndSet(false, true)) {
            mainHandler.removeCallbacks(sessionTimeoutRunnable)
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        sessionGuard?.onUserInteraction()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        runCatching { unregisterReceiver(screenOffReceiver) }
        sessionGuard?.onDestroy()
        runCatching { cameraProvider?.unbindAll() }
        runCatching { if (::faceDetector.isInitialized) faceDetector.close() }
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
                Toast.makeText(this, "摄像头启动失败", Toast.LENGTH_SHORT).show()
                if (mode == MODE_VERIFY) setResult(RESULT_FALLBACK_PIN)
                else if (mode == MODE_CHILD_IDENTIFY) setResult(RESULT_FALLBACK_PARENT_ASSIST)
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
                    if (mode == MODE_ENROLL || mode == MODE_CHILD_ENROLL) {
                        if (faces.size > 1) {
                            updateStatus("检测到多张人脸，请确保仅被录入人独自在镜头前", R.color.apple_red)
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

        val descriptor = FaceDescriptorEngine.extractDescriptor(this, bitmap, face) ?: return
        lastEnrollCaptureMs = now
        collectedSamples.add(descriptor)
        val count = collectedSamples.size

        if (count < REQUIRED_ENROLL_SAMPLES) {
            updateStatus("已采集 $count/$REQUIRED_ENROLL_SAMPLES 帧卷积特征，请微调角度", R.color.brand_primary)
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
            if (mode == MODE_CHILD_ENROLL) {
                val saved = childFaceStore.upsertProfile(targetProfileId, targetProfileName, collectedSamples)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "录入孩子人脸档案（${saved.name}）",
                    "已在独立孩子库采集 $count 组 MobileFaceNet 192 维特征，当前共 ${childFaceStore.enrolledProfileCount()} 位孩子"
                )
                runOnUiThread {
                    setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                    tvFaceStatus.text = "「${saved.name}」人脸录入成功！"
                    Toast.makeText(this, "「${saved.name}」录入完成，刷脸即可开启独立计时", Toast.LENGTH_LONG).show()
                    setResult(RESULT_OK)
                    finish()
                }
            } else {
                val saved = faceStore.upsertProfile(targetProfileId, targetProfileName, collectedSamples)
                AuditLogStore.get(this).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "录入家长卷积人脸（${saved.name}）",
                    "已在本地采集 $count 组 MobileFaceNet 192 维特征向量，当前共 ${faceStore.enrolledProfileCount()} 位家长"
                )
                runOnUiThread {
                    setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                    tvFaceStatus.text = "「${saved.name}」卷积人脸录入成功！"
                    Toast.makeText(this, "「${saved.name}」录入完成，验证时将自动启用随机动作活体", Toast.LENGTH_LONG).show()
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }
    }

    private fun handleVerifyFaces(bitmap: Bitmap, faces: List<Face>) {
        val primary = if (faces.size == 1) faces.first() else null
        val isFrontal = primary != null && FaceDescriptorEngine.isFrontalAndClear(primary)
        val yaw = primary?.headEulerAngleY ?: 0f
        val outcome = livenessVerifier.onFrame(
            nowMs = SystemClock.elapsedRealtime(),
            faceCount = faces.size,
            trackingId = primary?.trackingId,
            isFrontalAndClear = isFrontal,
            headEulerAngleY = yaw,
            leftEyeOpenProb = primary?.leftEyeOpenProbability,
            rightEyeOpenProb = primary?.rightEyeOpenProbability
        ) {
            val f = primary ?: return@onFrame null
            val probe = FaceDescriptorEngine.extractDescriptor(this, bitmap, f) ?: return@onFrame null
            if (mode == MODE_CHILD_IDENTIFY) {
                val childMatch = childFaceStore.matchAgainstProfiles(probe)
                FaceLivenessVerifier.MatchCandidate(
                    matched = childMatch.matched,
                    score = childMatch.score,
                    profileId = childMatch.matchedProfile?.id,
                    profileName = childMatch.matchedProfile?.name
                )
            } else {
                val match = faceStore.matchAgainstProfiles(probe)
                FaceLivenessVerifier.MatchCandidate(
                    matched = match.matched,
                    score = match.score,
                    profileId = match.matchedProfile?.id,
                    profileName = match.matchedProfile?.name
                )
            }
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
                    val pct = (outcome.score * 100f).toInt().coerceIn(0, 100)
                    if (mode == MODE_CHILD_IDENTIFY) {
                        childFaceStore.recordIdentifySessionSuccess()
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            if (isChildRenewal) "孩子连续使用复核通过（${outcome.profileName}）" else "孩子刷脸识别通过（${outcome.profileName}）",
                            "已确认「${outcome.profileName}」独立计时账本（MobileFaceNet 匹配度 $pct%）"
                        )
                        runOnUiThread {
                            setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                            tvFaceStatus.text = "你好，${outcome.profileName}！"
                            setResult(
                                RESULT_OK,
                                Intent()
                                    .putExtra(EXTRA_MATCHED_CHILD_ID, outcome.profileId)
                                    .putExtra(EXTRA_MATCHED_NAME, outcome.profileName)
                                    .putExtra(EXTRA_MATCH_SCORE, outcome.score)
                            )
                            finish()
                        }
                    } else {
                        faceStore.recordFaceVerifySessionSuccess()
                        AuditLogStore.get(this).logEvent(
                            AuditEventType.PIN_SUCCESS,
                            "家长活体卷积刷脸验证通过（${outcome.profileName}）",
                            "用途：$purpose（MobileFaceNet 匹配度 $pct%）"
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
            }
            is FaceLivenessVerifier.Outcome.FallbackToPin -> {
                if (mode == MODE_CHILD_IDENTIFY) {
                    triggerChildIdentifyFallback(outcome.reason)
                } else {
                    triggerFallbackToPin(outcome.reason)
                }
            }
        }
    }

    private fun triggerChildIdentifyFallback(reason: String) {
        if (!finished.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        val tripped = childFaceStore.recordIdentifySessionFailure()
        runOnUiThread {
            Toast.makeText(
                this,
                if (tripped) "连续识别未通过已暂停 2 分钟，请家长协助指定使用人" else reason,
                Toast.LENGTH_SHORT
            ).show()
            setResult(RESULT_FALLBACK_PARENT_ASSIST)
            finish()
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
                title = "设备刷脸验证连续 2 次失败已冻结 30 分钟",
                detail = "用途：$purpose，已临时停用刷脸并强制要求青芽家长密码"
            )
        }
        runOnUiThread {
            Toast.makeText(
                this,
                if (trippedLockout) "刷脸连续 2 次未通过已冻结 30 分钟，请输入青芽家长密码" else reason,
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
        const val EXTRA_IS_RENEWAL = "extra_is_renewal"
        const val EXTRA_EXPECTED_CHILD_NAME = "extra_expected_child_name"
        const val EXTRA_MATCH_SCORE = "extra_match_score"
        const val EXTRA_MATCHED_NAME = "extra_matched_name"
        const val EXTRA_MATCHED_CHILD_ID = "extra_matched_child_id"

        const val MODE_ENROLL = "enroll"
        const val MODE_VERIFY = "verify"
        const val MODE_CHILD_ENROLL = "child_enroll"
        const val MODE_CHILD_IDENTIFY = "child_identify"
        const val RESULT_FALLBACK_PIN = RESULT_FIRST_USER + 1
        const val RESULT_FALLBACK_PARENT_ASSIST = RESULT_FIRST_USER + 2

        private const val REQUIRED_ENROLL_SAMPLES = 4
        private const val ENROLL_SESSION_TIMEOUT_MS = 60_000L
    }
}
