package com.tjz.padguard.security

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.atan2

/**
 * 离线端侧卷积神经网络人脸特征提取引擎（MobileFaceNet TFLite，仅在 face 版打包）：
 * 1. 基于双眼关键点旋转对齐并裁剪出标准 112x112 RGB 人脸区域；
 * 2. 将像素归一化到 [-1, 1]（(v - 127.5f) / 128.0f）送入 MobileFaceNet 深度卷积模型；
 * 3. 输出 192 维深层骨相特征向量并执行 L2 归一化，与传统手写梯度彻底区分。
 */
object FaceDescriptorEngine {

    private const val MODEL_ASSET_PATH = "models/mobilefacenet.tflite"
    private const val INPUT_SIZE = 112
    const val TOTAL_DIM = FaceVectorMath.MOBILE_FACENET_DIM

    @Volatile
    private var interpreter: Interpreter? = null
    private val initLock = Any()

    fun ensureLoaded(context: Context): Boolean {
        if (interpreter != null) return true
        return synchronized(initLock) {
            if (interpreter != null) return@synchronized true
            runCatching {
                val modelBuffer = loadModelFile(context.applicationContext)
                val opts = Interpreter.Options().apply {
                    setNumThreads(4)
                }
                val interp = Interpreter(modelBuffer, opts)
                val outShape = interp.getOutputTensor(0).shape()
                val outDim = if (outShape.size >= 2) outShape[1] else outShape.lastOrNull() ?: 0
                if (outDim != TOTAL_DIM) {
                    interp.close()
                    return@runCatching false
                }
                interpreter = interp
                true
            }.getOrDefault(false)
        }
    }

    fun isFrontalAndClear(face: Face): Boolean {
        val box = face.boundingBox
        if (box.width() < 72 || box.height() < 72) return false
        if (abs(face.headEulerAngleY) > 16f) return false
        if (abs(face.headEulerAngleX) > 16f) return false
        if (abs(face.headEulerAngleZ) > 15f) return false
        return true
    }

    fun extractDescriptor(context: Context, uprightBitmap: Bitmap, face: Face): FloatArray? {
        if (!isFrontalAndClear(face)) return null
        if (!ensureLoaded(context)) return null
        val interp = interpreter ?: return null
        val aligned = cropAndAlignFace(uprightBitmap, face) ?: return null
        return try {
            val inputBuffer = bitmapToNormalizedInputBuffer(aligned)
            val output = Array(1) { FloatArray(TOTAL_DIM) }
            synchronized(initLock) {
                interp.run(inputBuffer, output)
            }
            val vec = output[0]
            FaceVectorMath.l2NormalizeInPlace(vec)
            vec
        } catch (_: Throwable) {
            null
        } finally {
            aligned.recycle()
        }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float = FaceVectorMath.cosineSimilarity(a, b)

    private fun loadModelFile(appContext: Context): MappedByteBuffer {
        val afd = appContext.assets.openFd(MODEL_ASSET_PATH)
        return afd.use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { fis ->
                fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    descriptor.startOffset,
                    descriptor.declaredLength
                )
            }
        }
    }

    private fun bitmapToNormalizedInputBuffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3)
            .order(ByteOrder.nativeOrder())
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        for (p in pixels) {
            val r = ((p shr 16) and 0xFF)
            val g = ((p shr 8) and 0xFF)
            val b = (p and 0xFF)
            buffer.putFloat((r - 127.5f) / 128.0f)
            buffer.putFloat((g - 127.5f) / 128.0f)
            buffer.putFloat((b - 127.5f) / 128.0f)
        }
        buffer.rewind()
        return buffer
    }

    private fun cropAndAlignFace(src: Bitmap, face: Face): Bitmap? {
        val box = face.boundingBox
        val cx = box.exactCenterX()
        val cy = box.exactCenterY()
        val halfSide = (maxOf(box.width(), box.height()) * 0.56f).toInt().coerceAtLeast(36)

        val left = (cx - halfSide).toInt().coerceAtLeast(0)
        val top = (cy - halfSide).toInt().coerceAtLeast(0)
        val right = (cx + halfSide).toInt().coerceAtMost(src.width)
        val bottom = (cy + halfSide).toInt().coerceAtMost(src.height)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW < 48 || cropH < 48) return null

        val rawCrop = Bitmap.createBitmap(src, left, top, cropW, cropH)
        val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val angleDeg = if (leftEye != null && rightEye != null) {
            val dx = rightEye.x - leftEye.x
            val dy = rightEye.y - leftEye.y
            Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        } else {
            -face.headEulerAngleZ
        }

        val aligned = if (abs(angleDeg) > 1.5f) {
            val m = Matrix().apply { postRotate(-angleDeg) }
            val rotated = Bitmap.createBitmap(rawCrop, 0, 0, rawCrop.width, rawCrop.height, m, true)
            rawCrop.recycle()
            val rx = ((rotated.width - cropW) / 2).coerceAtLeast(0)
            val ry = ((rotated.height - cropH) / 2).coerceAtLeast(0)
            val rw = cropW.coerceAtMost(rotated.width - rx)
            val rh = cropH.coerceAtMost(rotated.height - ry)
            val center = Bitmap.createBitmap(rotated, rx, ry, rw, rh)
            rotated.recycle()
            center
        } else {
            rawCrop
        }

        val scaled = Bitmap.createScaledBitmap(aligned, INPUT_SIZE, INPUT_SIZE, true)
        if (scaled != aligned) aligned.recycle()
        return scaled
    }
}
