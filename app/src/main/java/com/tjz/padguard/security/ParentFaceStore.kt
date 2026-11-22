package com.tjz.padguard.security

import android.content.Context
import android.content.SharedPreferences
import com.tjz.padguard.BuildConfig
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
 * 多家长离线深度学习人脸特征存储仓库（v3 MobileFaceNet 192 维深度特征）：
 * - 仅在 face 卷积人脸版启用（lite 版 BuildConfig.FACE_EDITION_ENABLED == false 始终返回禁用）；
 * - 使用独立键 parent_face_profiles_v3_mfn 存储 192 维 MobileFaceNet 单位向量，彻底废弃旧版 v2 272 维手写 HOG 特征；
 * - 连续 2 次刷脸会话失败即自动冻结刷脸 30 分钟，期间强制使用青芽独立家长密码。
 */
class ParentFaceStore private constructor(appContext: Context) {

    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    var faceUnlockEnabled: Boolean
        get() = if (!BuildConfig.FACE_EDITION_ENABLED) {
            false
        } else {
            synchronized(lock) { prefs.getBoolean(KEY_ENABLED_V3, false) }
        }
        set(value) = synchronized(lock) {
            val effective = BuildConfig.FACE_EDITION_ENABLED && value
            prefs.edit().putBoolean(KEY_ENABLED_V3, effective).apply()
        }

    var requireBlinkLiveness: Boolean
        get() = synchronized(lock) { prefs.getBoolean(KEY_BLINK_LIVENESS, true) }
        set(value) = synchronized(lock) {
            prefs.edit().putBoolean(KEY_BLINK_LIVENESS, value).apply()
        }

    var matchThreshold: Float
        get() = synchronized(lock) { prefs.getFloat(KEY_THRESHOLD_V3, THRESHOLD_STANDARD) }
        set(value) = synchronized(lock) {
            prefs.edit().putFloat(KEY_THRESHOLD_V3, value.coerceIn(0.65f, 0.88f)).apply()
        }

    fun hasLegacyHogProfiles(): Boolean = synchronized(lock) {
        !prefs.getString(KEY_PROFILES_LEGACY_V2, null).isNullOrBlank()
    }

    fun getProfiles(): List<ParentFaceProfile> = synchronized(lock) {
        val raw = prefs.getString(KEY_PROFILES_V3, null) ?: return emptyList()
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
                            if (vec.size == FaceVectorMath.MOBILE_FACENET_DIM) add(vec)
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
        val validTemplates = templates.filter { it.size == FaceVectorMath.MOBILE_FACENET_DIM }
        val current = getProfiles().toMutableList()
        val cleanName = name.trim().ifBlank { "家长 ${current.size + 1}" }
        val resolvedId = profileId?.takeIf { it.isNotBlank() } ?: "parent_${System.currentTimeMillis()}"
        val updated = ParentFaceProfile(
            id = resolvedId,
            name = cleanName,
            templates = validTemplates,
            enrolledAtEpochSec = System.currentTimeMillis() / 1000L
        )
        val idx = current.indexOfFirst { it.id == resolvedId }
        if (idx >= 0) {
            current[idx] = updated
        } else {
            current.add(updated)
        }
        persistProfilesLocked(current)
        prefs.edit()
            .remove(KEY_PROFILES_LEGACY_V2)
            .putBoolean(KEY_ENABLED_V3, BuildConfig.FACE_EDITION_ENABLED && current.isNotEmpty())
            .apply()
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
            prefs.edit().putBoolean(KEY_ENABLED_V3, false).apply()
        }
        true
    }

    fun saveTemplates(templates: List<FloatArray>) {
        upsertProfile(profileId = null, name = "家长 1", templates = templates)
    }

    fun clearTemplates() = synchronized(lock) {
        prefs.edit()
            .remove(KEY_PROFILES_LEGACY_V2)
            .remove(KEY_PROFILES_V3)
            .putBoolean(KEY_ENABLED_V3, false)
            .putInt(KEY_FAILED_SESSIONS, 0)
            .putLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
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

    fun remainingLockoutSec(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Int = synchronized(lock) {
        if (!isTemporarilyLockedOut(nowEpochSec)) return 0
        val until = prefs.getLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
        (until - nowEpochSec).toInt().coerceAtLeast(1)
    }

    /** 家长连续 2 次刷脸会话失败即冻结 30 分钟，返回 true 表示刚刚触发冻结 */
    fun recordFaceVerifySessionFailure(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = synchronized(lock) {
        val fails = prefs.getInt(KEY_FAILED_SESSIONS, 0) + 1
        if (fails >= FaceLivenessVerifier.PARENT_MAX_FAILED_SESSIONS) {
            prefs.edit()
                .putInt(KEY_FAILED_SESSIONS, 0)
                .putLong(KEY_LOCKOUT_UNTIL_EPOCH, nowEpochSec + FaceLivenessVerifier.PARENT_FACE_LOCKOUT_SEC)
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

    fun isReadyForFaceUnlock(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (!BuildConfig.FACE_EDITION_ENABLED) return false
        return faceUnlockEnabled && hasEnrolledFace() && !isTemporarilyLockedOut(nowEpochSec)
    }

    fun matchAgainstProfiles(probe: FloatArray): FaceMatchResult {
        if (probe.size != FaceVectorMath.MOBILE_FACENET_DIM) return FaceMatchResult(false, 0f, null)
        val profiles = getProfiles()
        if (profiles.isEmpty()) return FaceMatchResult(false, 0f, null)

        var bestProfile: ParentFaceProfile? = null
        var bestScore = 0f

        for (profile in profiles) {
            val scores = profile.templates
                .map { FaceVectorMath.cosineSimilarity(it, probe) }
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
        matchThreshold >= 0.77f -> "严格"
        matchThreshold <= 0.70f -> "宽松"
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
        prefs.edit().putString(KEY_PROFILES_V3, arr.toString()).apply()
    }

    companion object {
        private const val PREF_NAME = "pad_guard_parent_faces"
        private const val KEY_PROFILES_LEGACY_V2 = "parent_face_profiles_v2"
        private const val KEY_PROFILES_V3 = "parent_face_profiles_v3_mfn"
        private const val KEY_ENABLED_V3 = "face_unlock_enabled_v3_mfn"
        private const val KEY_BLINK_LIVENESS = "require_blink_liveness"
        private const val KEY_THRESHOLD_V3 = "match_threshold_v3_mfn"
        private const val KEY_FAILED_SESSIONS = "face_failed_sessions"
        private const val KEY_LOCKOUT_UNTIL_EPOCH = "face_lockout_until_epoch"

        const val THRESHOLD_STRICT = 0.78f
        const val THRESHOLD_STANDARD = 0.74f
        const val THRESHOLD_RELAXED = 0.68f

        @Volatile
        private var instance: ParentFaceStore? = null

        fun get(context: Context): ParentFaceStore {
            return instance ?: synchronized(this) {
                instance ?: ParentFaceStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
