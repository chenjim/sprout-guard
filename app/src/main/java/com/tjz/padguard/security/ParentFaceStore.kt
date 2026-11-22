package com.tjz.padguard.security

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class ParentFaceProfile(
    val id: String,
    val name: String,
    val templates: List<FloatArray>,
    val enrolledAtEpochSec: Long = System.currentTimeMillis() / 1000L
)

data class FaceMatchResult(
    val matched: Boolean,
    val score: Float,
    val matchedProfile: ParentFaceProfile?
)

/**
 * 多家长离线人脸特征存储仓库（支持爸爸、妈妈等多位家长，仅保存 272 维数值特征向量，不保存原始照片）
 */
class ParentFaceStore private constructor(appContext: Context) {

    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    init {
        synchronized(lock) {
            if (prefs.getBoolean(KEY_ENABLED, false)) {
                prefs.edit().putBoolean(KEY_ENABLED, false).apply()
            }
        }
    }

    var faceUnlockEnabled: Boolean
        get() = false
        set(_) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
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

    fun getProfiles(): List<ParentFaceProfile> = synchronized(lock) {
        val raw = prefs.getString(KEY_PROFILES_V2, null) ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    val name = obj.optString("name", "家长").ifBlank { "家长" }
                    val ts = obj.optLong("enrolledAtEpochSec", 0L)
                    val tplArr = obj.optJSONArray("templates") ?: JSONArray()
                    val vectors = buildList {
                        for (j in 0 until tplArr.length()) {
                            val inner = tplArr.optJSONArray(j) ?: continue
                            val vec = FloatArray(inner.length()) { k -> inner.optDouble(k, 0.0).toFloat() }
                            if (vec.size == FaceDescriptorEngine.TOTAL_DIM) add(vec)
                        }
                    }
                    if (vectors.isNotEmpty()) {
                        add(ParentFaceProfile(id = id, name = name, templates = vectors, enrolledAtEpochSec = ts))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun upsertProfile(
        profileId: String?,
        name: String,
        templates: List<FloatArray>
    ): ParentFaceProfile = synchronized(lock) {
        val current = getProfiles().toMutableList()
        val cleanName = name.trim().ifBlank { "家长 ${current.size + 1}" }
        val resolvedId = profileId?.takeIf { it.isNotBlank() } ?: "parent_${System.currentTimeMillis()}"
        val updated = ParentFaceProfile(
            id = resolvedId,
            name = cleanName,
            templates = templates,
            enrolledAtEpochSec = System.currentTimeMillis() / 1000L
        )
        val idx = current.indexOfFirst { it.id == resolvedId }
        if (idx >= 0) {
            current[idx] = updated
        } else {
            current.add(updated)
        }
        persistProfilesLocked(current)
        prefs.edit().putBoolean(KEY_ENABLED, current.isNotEmpty()).apply()
        updated
    }

    fun renameProfile(profileId: String, newName: String): Boolean = synchronized(lock) {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        val current = getProfiles().toMutableList()
        val idx = current.indexOfFirst { it.id == profileId }
        if (idx < 0) return false
        current[idx] = current[idx].copy(name = clean)
        persistProfilesLocked(current)
        true
    }

    fun deleteProfile(profileId: String): Boolean = synchronized(lock) {
        val current = getProfiles().toMutableList()
        val removed = current.removeAll { it.id == profileId }
        if (!removed) return false
        persistProfilesLocked(current)
        if (current.isEmpty()) {
            prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        }
        true
    }

    fun saveTemplates(templates: List<FloatArray>) {
        upsertProfile(profileId = null, name = "家长 1", templates = templates)
    }

    fun clearTemplates() = synchronized(lock) {
        prefs.edit()
            .remove(KEY_PROFILES_V2)
            .putBoolean(KEY_ENABLED, false)
            .apply()
    }

    fun enrolledProfileCount(): Int = getProfiles().size

    fun enrolledSampleCount(): Int = getProfiles().sumOf { it.templates.size }

    fun hasEnrolledFace(): Boolean = getProfiles().isNotEmpty()

    fun isTemporarilyLockedOut(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = synchronized(lock) {
        val until = prefs.getLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
        if (until <= 0L) return false
        if (nowEpochSec >= until) {
            prefs.edit()
                .putLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
                .putInt(KEY_FAILED_SESSIONS, 0)
                .apply()
            return false
        }
        true
    }

    fun recordFaceVerifySessionFailure(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = synchronized(lock) {
        val fails = prefs.getInt(KEY_FAILED_SESSIONS, 0) + 1
        if (fails >= FaceLivenessVerifier.DEFAULT_MAX_FAILED_SESSIONS) {
            prefs.edit()
                .putInt(KEY_FAILED_SESSIONS, 0)
                .putLong(KEY_LOCKOUT_UNTIL_EPOCH, nowEpochSec + FaceLivenessVerifier.DEFAULT_FACE_LOCKOUT_SEC)
                .apply()
            return true
        }
        prefs.edit().putInt(KEY_FAILED_SESSIONS, fails).apply()
        false
    }

    fun recordFaceVerifySessionSuccess() = synchronized(lock) {
        prefs.edit()
            .putInt(KEY_FAILED_SESSIONS, 0)
            .putLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
            .apply()
    }

    /**
     * 安全加固（v3.30.2）：前置 2D 摄像头灰度梯度（HOG）+ 五官比例特征在亲生父母与子女之间余弦相似度可达 85%~86%（家长本人约 88%~89%），
     * 无法满足家长高权限门禁防越权要求；所有家长设置与当面临时放行统一强制要求验证家长密码（PIN / 自定义密码）。
     */
    fun isReadyForFaceUnlock(@Suppress("UNUSED_PARAMETER") nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = false

    fun matchAgainstProfiles(probe: FloatArray): FaceMatchResult {
        val profiles = getProfiles()
        if (profiles.isEmpty()) return FaceMatchResult(false, 0f, null)

        var bestProfile: ParentFaceProfile? = null
        var bestScore = 0f

        for (profile in profiles) {
            val scores = profile.templates
                .map { FaceDescriptorEngine.cosineSimilarity(it, probe) }
                .sortedDescending()
            if (scores.isEmpty()) continue
            val effectiveScore = if (scores.size >= 2) {
                scores[0] * 0.65f + scores[1] * 0.35f
            } else {
                scores[0]
            }
            if (effectiveScore > bestScore) {
                bestScore = effectiveScore
                bestProfile = profile
            }
        }
        return FaceMatchResult(
            matched = bestScore >= matchThreshold,
            score = bestScore,
            matchedProfile = if (bestScore >= matchThreshold) bestProfile else null
        )
    }

    fun matchAgainstEnrolled(probe: FloatArray): Pair<Boolean, Float> {
        val res = matchAgainstProfiles(probe)
        return res.matched to res.score
    }

    fun describeThreshold(): String = when {
        matchThreshold >= 0.84f -> "严格"
        matchThreshold <= 0.76f -> "宽松"
        else -> "标准"
    }

    private fun persistProfilesLocked(profiles: List<ParentFaceProfile>) {
        val arr = JSONArray()
        profiles.forEach { p ->
            val obj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("enrolledAtEpochSec", p.enrolledAtEpochSec)
                val tplArr = JSONArray()
                p.templates.forEach { vec ->
                    val inner = JSONArray()
                    vec.forEach { inner.put(it.toDouble()) }
                    tplArr.put(inner)
                }
                put("templates", tplArr)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_PROFILES_V2, arr.toString()).apply()
    }

    companion object {
        private const val PREF_NAME = "pad_guard_parent_faces"
        private const val KEY_PROFILES_V2 = "parent_face_profiles_v2"
        private const val KEY_ENABLED = "face_unlock_enabled"
        private const val KEY_BLINK_LIVENESS = "require_blink_liveness"
        private const val KEY_THRESHOLD = "match_threshold"
        private const val KEY_FAILED_SESSIONS = "face_failed_sessions"
        private const val KEY_LOCKOUT_UNTIL_EPOCH = "face_lockout_until_epoch"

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
