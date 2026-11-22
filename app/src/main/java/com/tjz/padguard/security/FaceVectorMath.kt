package com.tjz.padguard.security

import kotlin.math.sqrt

/**
 * 纯 JVM 向量数学工具（供 lite / face 双风味与单元测试共用，零 Android/MLKit/TFLite 依赖）：
 * - MobileFaceNet 输出标准 192 维单位特征向量；
 * - 统一 L2 归一化与余弦相似度计算。
 */
object FaceVectorMath {
    const val MOBILE_FACENET_DIM: Int = 192

    fun l2NormalizeInPlace(v: FloatArray) {
        var sumSq = 0f
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            for (i in v.indices) v[i] /= norm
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
}
