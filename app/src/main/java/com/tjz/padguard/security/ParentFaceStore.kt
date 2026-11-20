package com.tjz.padguard.security

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/**
 * 家长离线人脸特征存储仓库（仅保存 272 维数值特征向量，不保存任何原始照片）
 */
class ParentFaceStore private constructor(appContext: Context) {

    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    var faceUnlockEnabled: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_ENABLED, false) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    var requireBlinkLiveness: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_BLINK_LIVENESS, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_BLINK_LIVENESS, value).apply()
        }

    var matchThreshold: Float
        get() = synchronized(lock) { prefs.getFloat(KEY_THRESHOLD, THRESHOLD_STANDARD) }
        set(value) = synchronized(lock) {
            prefs.edit().putFloat(KEY_THRESHOLD, value.coerceIn(0.70f, 0.92f)).apply()
        }

    fun getTemplates(): List<FloatArray> = synchronized(lock) {
        val raw = prefs.getString(KEY_TEMPLATES, null) ?: return emptyList()
        runCatching {
            val outer = JSONArray(raw)
            buildList {
                for (i in 0 until outer.length()) {
                    val inner = outer.optJSONArray(i) ?: continue
                    val vec = FloatArray(inner.length()) { j -> inner.optDouble(j, 0.0).toFloat() }
                    if (vec.size == FaceDescriptorEngine.TOTAL_DIM) add(vec)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveTemplates(templates: List<FloatArray>) = synchronized(lock) {
        val outer = JSONArray()
        templates.forEach { vec ->
            val inner = JSONArray()
            vec.forEach { inner.put(it.toDouble()) }
            outer.put(inner)
        }
        prefs.edit()
            .putString(KEY_TEMPLATES, outer.toString())
            .putBoolean(KEY_ENABLED, templates.isNotEmpty())
            .apply()
    }

    fun clearTemplates() = synchronized(lock) {
        prefs.edit()
            .remove(KEY_TEMPLATES)
            .putBoolean(KEY_ENABLED, false)
            .apply()
    }

    fun enrolledSampleCount(): Int = getTemplates().size

    fun hasEnrolledFace(): Boolean = enrolledSampleCount() > 0

    fun isReadyForFaceUnlock(): Boolean = faceUnlockEnabled && hasEnrolledFace()

    fun matchAgainstEnrolled(probe: FloatArray): Pair<Boolean, Float> {
        val templates = getTemplates()
        if (templates.isEmpty()) return false to 0f
        val scores = templates
            .map { FaceDescriptorEngine.cosineSimilarity(it, probe) }
            .sortedDescending()
        val effectiveScore = if (scores.size >= 2) {
            (scores[0] * 0.65f + scores[1] * 0.35f)
        } else {
            scores[0]
        }
        return (effectiveScore >= matchThreshold) to effectiveScore
    }

    fun describeThreshold(): String = when {
        matchThreshold >= 0.84f -> "严格"
        matchThreshold <= 0.76f -> "宽松"
        else -> "标准"
    }

    companion object {
        private const val PREF_NAME = "pad_guard_parent_faces"
        private const val KEY_TEMPLATES = "parent_face_templates_v1"
        private const val KEY_ENABLED = "face_unlock_enabled"
        private const val KEY_BLINK_LIVENESS = "require_blink_liveness"
        private const val KEY_THRESHOLD = "match_threshold"

        const val THRESHOLD_STRICT = 0.85f
        const val THRESHOLD_STANDARD = 0.80f
        const val THRESHOLD_RELAXED = 0.75f

        @Volatile
        private var instance: ParentFaceStore? = null

        fun get(context: Context): ParentFaceStore {
            return instance ?: synchronized(this) {
                instance ?: ParentFaceStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
