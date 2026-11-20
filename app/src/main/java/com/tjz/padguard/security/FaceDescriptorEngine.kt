package com.tjz.padguard.security

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceLandmark
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * 纯离线端侧家长人脸特征提取与余弦比对引擎（零额外模型文件依赖，开箱即用）：
 * 1. 基于双眼坐标对人脸进行旋转对齐并裁剪为标准 64x64 灰度面片
 * 2. 提取 8x8 网格 4 方向梯度直方图（256 维 HOG，对光线明暗变化鲁棒）
 * 3. 提取 ML Kit 关键点颅面比例特征（16 维几何特征，极易区分成人与儿童脸型比例）
 * 4. 融合并 L2 归一化为 272 维单位特征向量，本地仅存向量不存原图
 */
object FaceDescriptorEngine {

    private const val FACE_SIZE = 64
    private const val GRID = 8
    private const val BINS = 4
    private const val HOG_DIM = GRID * GRID * BINS // 256
    private const val GEO_DIM = 16
    const val TOTAL_DIM = HOG_DIM + GEO_DIM // 272

    fun isFrontalAndClear(face: Face): Boolean {
        val box = face.boundingBox
        if (box.width() < 72 || box.height() < 72) return false
        if (abs(face.headEulerAngleY) > 20f) return false
        if (abs(face.headEulerAngleX) > 20f) return false
        if (abs(face.headEulerAngleZ) > 18f) return false
        return true
    }

    fun extractDescriptor(uprightBitmap: Bitmap, face: Face): FloatArray? {
        if (!isFrontalAndClear(face)) return null
        val aligned = cropAndAlignFace(uprightBitmap, face) ?: return null
        return try {
            val hog = computeNormalizedHog(aligned)
            val geo = computeGeometricRatios(face)
            val combined = FloatArray(TOTAL_DIM)
            for (i in 0 until HOG_DIM) combined[i] = hog[i] * 0.78f
            for (i in 0 until GEO_DIM) combined[HOG_DIM + i] = geo[i] * 0.62f
            l2NormalizeInPlace(combined)
            combined
        } finally {
            aligned.recycle()
        }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
        }
        return dot.coerceIn(-1f, 1f)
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

        val scaled = Bitmap.createScaledBitmap(aligned, FACE_SIZE, FACE_SIZE, true)
        if (scaled != aligned) aligned.recycle()
        return scaled
    }

    private fun computeNormalizedHog(faceBitmap: Bitmap): FloatArray {
        val pixels = IntArray(FACE_SIZE * FACE_SIZE)
        faceBitmap.getPixels(pixels, 0, FACE_SIZE, 0, 0, FACE_SIZE, FACE_SIZE)

        // 转灰度并做全局零均值单位方差亮度归一化，抵抗白天/夜晚室内灯光差异
        val gray = FloatArray(FACE_SIZE * FACE_SIZE)
        var mean = 0f
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = 0.299f * r + 0.587f * g + 0.114f * b
            gray[i] = lum
            mean += lum
        }
        mean /= gray.size
        var variance = 0f
        for (i in gray.indices) {
            val d = gray[i] - mean
            gray[i] = d
            variance += d * d
        }
        val std = sqrt(variance / gray.size).coerceAtLeast(1e-3f)
        for (i in gray.indices) {
            gray[i] /= std
        }

        val hist = FloatArray(HOG_DIM)
        val cellSize = FACE_SIZE / GRID // 8

        for (y in 1 until FACE_SIZE - 1) {
            val cy = y / cellSize
            for (x in 1 until FACE_SIZE - 1) {
                val cx = x / cellSize
                val gx = gray[y * FACE_SIZE + (x + 1)] - gray[y * FACE_SIZE + (x - 1)]
                val gy = gray[(y + 1) * FACE_SIZE + x] - gray[(y - 1) * FACE_SIZE + x]
                val mag = hypot(gx.toDouble(), gy.toDouble()).toFloat()
                if (mag < 1e-4f) continue

                var angle = atan2(gy.toDouble(), gx.toDouble()).toFloat()
                if (angle < 0f) angle += Math.PI.toFloat()
                val bin = ((angle / Math.PI.toFloat()) * BINS).toInt().coerceIn(0, BINS - 1)
                val base = (cy * GRID + cx) * BINS
                hist[base + bin] += mag
            }
        }

        // 每个 8x8 Cell 独立做轻度归一化，防止高光局部主导特征
        for (cell in 0 until GRID * GRID) {
            val base = cell * BINS
            var norm = 0f
            for (b in 0 until BINS) norm += hist[base + b] * hist[base + b]
            val denom = sqrt(norm + 1e-4f)
            for (b in 0 until BINS) hist[base + b] /= denom
        }

        l2NormalizeInPlace(hist)
        return hist
    }

    private fun computeGeometricRatios(face: Face): FloatArray {
        val out = FloatArray(GEO_DIM)
        val box: Rect = face.boundingBox
        val bw = box.width().toFloat().coerceAtLeast(1f)
        val bh = box.height().toFloat().coerceAtLeast(1f)

        val le = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val re = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val ml = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
        val mr = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
        val mb = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position
        val lc = face.getLandmark(FaceLandmark.LEFT_CHEEK)?.position
        val rc = face.getLandmark(FaceLandmark.RIGHT_CHEEK)?.position

        if (le != null && re != null) {
            val iod = hypot((re.x - le.x).toDouble(), (re.y - le.y).toDouble()).toFloat().coerceAtLeast(1f)
            val eyeMidX = (le.x + re.x) * 0.5f
            val eyeMidY = (le.y + re.y) * 0.5f

            out[0] = iod / bw
            out[1] = bw / bh
            out[2] = (eyeMidY - box.top) / bh

            if (nose != null) {
                out[3] = (nose.y - eyeMidY) / iod
                out[4] = (nose.y - box.top) / bh
                out[5] = hypot((nose.x - le.x).toDouble(), (nose.y - le.y).toDouble()).toFloat() / iod
                out[6] = hypot((nose.x - re.x).toDouble(), (nose.y - re.y).toDouble()).toFloat() / iod
            }
            if (ml != null && mr != null) {
                val mw = hypot((mr.x - ml.x).toDouble(), (mr.y - ml.y).toDouble()).toFloat()
                val mouthMidY = (ml.y + mr.y) * 0.5f
                out[7] = mw / iod
                out[8] = (mouthMidY - eyeMidY) / iod
                if (nose != null) {
                    out[9] = (mouthMidY - nose.y) / iod
                }
            }
            if (mb != null) {
                out[10] = (mb.y - eyeMidY) / iod
                out[11] = (box.bottom - mb.y) / bh
            }
            if (lc != null && rc != null) {
                val cw = hypot((rc.x - lc.x).toDouble(), (rc.y - lc.y).toDouble()).toFloat()
                out[12] = cw / iod
                out[13] = cw / bw
                out[14] = (((lc.y + rc.y) * 0.5f) - eyeMidY) / iod
            }
            out[15] = (box.bottom - eyeMidY) / iod
        }

        l2NormalizeInPlace(out)
        return out
    }

    private fun l2NormalizeInPlace(v: FloatArray) {
        var sumSq = 0f
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            for (i in v.indices) v[i] /= norm
        }
    }
}
