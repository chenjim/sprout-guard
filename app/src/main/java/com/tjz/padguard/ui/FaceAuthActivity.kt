package com.tjz.padguard.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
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
import com.tjz.padguard.security.FaceDescriptorEngine
import com.tjz.padguard.security.ParentFaceStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 家长专属离线刷脸认证与录入页（支持眨眼活体防照片 + 一键切换密码兜底）
 */
class FaceAuthActivity : AppCompatActivity() {

    private lateinit var faceStore: ParentFaceStore
    private lateinit var previewView: PreviewView
    private lateinit var flCameraRing: FrameLayout
    private lateinit var tvFaceTitle: TextView
    private lateinit var tvFaceSubtitle: TextView
    private lateinit var tvFaceStatus: TextView
    private lateinit var btnFallbackPin: Button

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var faceDetector: FaceDetector
    private var cameraProvider: ProcessCameraProvider? = null

    private var mode: String = MODE_VERIFY
    private var purpose: String = "家长身份验证"
    private var targetProfileId: String? = null
    private var targetProfileName: String = "家长"
    private val finished = AtomicBoolean(false)
    private val processingFrame = AtomicBoolean(false)

    // 录入模式采样缓存（采集 4 组间隔 700ms 的正脸特征）
    private val collectedSamples = mutableListOf<FloatArray>()
    private var lastEnrollCaptureMs = 0L

    // 验证模式：眨眼活体 + 连续 2 帧相似度达标
    private var seenEyesOpen = false
    private var seenBlinkClosed = false
    private var livenessPassed = false
    private var consecutiveMatchFrames = 0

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

        previewView = findViewById(R.id.previewView)
        flCameraRing = findViewById(R.id.flCameraRing)
        tvFaceTitle = findViewById(R.id.tvFaceTitle)
        tvFaceSubtitle = findViewById(R.id.tvFaceSubtitle)
        tvFaceStatus = findViewById(R.id.tvFaceStatus)
        btnFallbackPin = findViewById(R.id.btnFallbackPin)

        setRingColor(ContextCompat.getColor(this, R.color.brand_primary))

        if (mode == MODE_ENROLL) {
            tvFaceTitle.text = "录入「$targetProfileName」人脸"
            tvFaceSubtitle.text = "仅在本地保存特征向量，请正对前置镜头（自动采集 4 帧）"
            btnFallbackPin.visibility = View.GONE
        } else {
            tvFaceTitle.text = "家长刷脸验证"
            tvFaceSubtitle.text = if (faceStore.requireBlinkLiveness) {
                "操作：$purpose · 请正对镜头并轻眨一下眼"
            } else {
                "操作：$purpose · 请正对前置镜头"
            }
            btnFallbackPin.visibility = View.VISIBLE
            btnFallbackPin.setOnClickListener {
                finished.set(true)
                setResult(RESULT_FALLBACK_PIN)
                finish()
            }
        }

        findViewById<Button>(R.id.btnFaceCancel).setOnClickListener {
            finished.set(true)
            setResult(RESULT_CANCELED)
            finish()
        }

        cameraExecutor = Executors.newSingleThreadExecutor()
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.20f)
            .build()
        faceDetector = FaceDetection.getClient(options)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        runCatching { cameraProvider?.unbindAll() }
        runCatching { faceDetector.close() }
        runCatching { cameraExecutor.shutdown() }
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
                    val primary = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                    if (primary == null) {
                        consecutiveMatchFrames = 0
                        updateStatus("未检测到人脸，请正对前置镜头", R.color.ink_secondary)
                    } else if (!FaceDescriptorEngine.isFrontalAndClear(primary)) {
                        consecutiveMatchFrames = 0
                        updateStatus("请保持正脸居中、距离适中", R.color.apple_orange)
                    } else if (mode == MODE_ENROLL) {
                        handleEnrollFrame(uprightBitmap, primary)
                    } else {
                        handleVerifyFrame(uprightBitmap, primary)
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

    private fun handleVerifyFrame(bitmap: Bitmap, face: Face) {
        // 1. 若开启眨眼活体防照片，先检测一次自然眨眼（睁眼 -> 闭眼 -> 睁眼）
        if (faceStore.requireBlinkLiveness && !livenessPassed) {
            val leftOpen = face.leftEyeOpenProbability
            val rightOpen = face.rightEyeOpenProbability
            if (leftOpen != null && rightOpen != null) {
                val avgOpen = (leftOpen + rightOpen) * 0.5f
                when {
                    !seenEyesOpen && avgOpen > 0.70f -> seenEyesOpen = true
                    seenEyesOpen && !seenBlinkClosed && avgOpen < 0.35f -> seenBlinkClosed = true
                    seenEyesOpen && seenBlinkClosed && avgOpen > 0.60f -> livenessPassed = true
                }
            }
            if (!livenessPassed) {
                updateStatus("已检测到人脸，请轻眨一下眼完成活体验证", R.color.apple_orange)
                return
            }
        }

        // 2. 提取特征并与已录入的所有家长人脸比对（需连续 2 帧达标）
        val probe = FaceDescriptorEngine.extractDescriptor(bitmap, face) ?: return
        val match = faceStore.matchAgainstProfiles(probe)

        if (match.matched) {
            consecutiveMatchFrames++
            if (consecutiveMatchFrames >= 2 && finished.compareAndSet(false, true)) {
                val pct = (match.score * 100f).toInt().coerceIn(0, 100)
                val who = match.matchedProfile?.name ?: "家长"
                AuditLogStore.get(this).logEvent(
                    AuditEventType.PIN_SUCCESS,
                    "家长刷脸验证通过（$who）",
                    "用途：$purpose（离线匹配度 $pct%）"
                )
                runOnUiThread {
                    setRingColor(ContextCompat.getColor(this, R.color.apple_green))
                    tvFaceStatus.text = "欢迎$who，验证通过"
                    setResult(
                        RESULT_OK,
                        Intent()
                            .putExtra(EXTRA_MATCH_SCORE, match.score)
                            .putExtra(EXTRA_MATCHED_NAME, who)
                    )
                    finish()
                }
            } else {
                updateStatus("正在确认家长身份...", R.color.apple_green)
            }
        } else {
            consecutiveMatchFrames = 0
            updateStatus("未匹配到家长人脸（可调整光线或点下方改用密码）", R.color.apple_red)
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
    }
}
