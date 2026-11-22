package com.tjz.padguard.security

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class ChildFaceProfile(
    val id: String,
    val name: String,
    val templates: List<FloatArray>,
    val enrolledAtEpochSec: Long = System.currentTimeMillis() / 1000L
)

data class ChildFaceMatchResult(
    val matched: Boolean,
    val score: Float,
    val matchedProfile: ChildFaceProfile?
)

/**
 * 多孩子离线人脸特征存储仓库（与 ParentFaceStore 100% 物理隔离）：
 * - 独立 DeviceProtected SharedPreferences 文件 `pad_guard_child_faces`，绝不混入家长授权库；
 * - 仅保存 272 维数值特征向量与孩子昵称，不保存任何原始照片；
 * - 支持 1:N 自动识别当前使用设备的是哪位孩子，并维护独立的连续失败冷却，不影响家长刷脸。
 */
class ChildFaceStore private constructor(appContext: Context) {

    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    var matchThreshold: Float
        get() = synchronized(lock) { prefs.getFloat(KEY_THRESHOLD, THRESHOLD_STANDARD) }
        set(value) = synchronized(lock) {
            prefs.edit().putFloat(KEY_THRESHOLD, value.coerceIn(0.65f, 0.88f)).apply()
        }

    fun getProfiles(): List<ChildFaceProfile> = synchronized(lock) {
        val raw = prefs.getString(KEY_PROFILES_V2, null) ?: return emptyList()
        runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    val name = obj.optString("name", "小朋友").ifBlank { "小朋友" }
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
                        add(ChildFaceProfile(id = id, name = name, templates = vectors, enrolledAtEpochSec = ts))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getProfileById(childId: String?): ChildFaceProfile? {
        val clean = childId?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return getProfiles().firstOrNull { it.id == clean }
    }

    fun enrolledChildIds(): Set<String> = getProfiles().mapTo(linkedSetOf()) { it.id }

    fun enrolledProfileCount(): Int = getProfiles().size

    fun hasEnrolledChild(): Boolean = getProfiles().isNotEmpty()

    fun upsertProfile(
        profileId: String?,
        name: String,
        templates: List<FloatArray>
    ): ChildFaceProfile = synchronized(lock) {
        val current = getProfiles().toMutableList()
        val cleanName = name.trim().ifBlank { "孩子 ${current.size + 1}" }
        val resolvedId = profileId?.takeIf { it.isNotBlank() }
            ?: "child_${System.currentTimeMillis()}_${current.size + 1}"
        val updated = ChildFaceProfile(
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
        true
    }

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

    fun recordIdentifySessionFailure(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean = synchronized(lock) {
        val fails = prefs.getInt(KEY_FAILED_SESSIONS, 0) + 1
        if (fails >= MAX_FAILED_SESSIONS) {
            prefs.edit()
                .putInt(KEY_FAILED_SESSIONS, 0)
                .putLong(KEY_LOCKOUT_UNTIL_EPOCH, nowEpochSec + IDENTIFY_LOCKOUT_SEC)
                .apply()
            return true
        }
        prefs.edit().putInt(KEY_FAILED_SESSIONS, fails).apply()
        false
    }

    fun recordIdentifySessionSuccess() = synchronized(lock) {
        prefs.edit()
            .putInt(KEY_FAILED_SESSIONS, 0)
            .putLong(KEY_LOCKOUT_UNTIL_EPOCH, 0L)
            .apply()
    }

    fun matchAgainstProfiles(probe: FloatArray): ChildFaceMatchResult {
        val profiles = getProfiles()
        if (profiles.isEmpty()) return ChildFaceMatchResult(false, 0f, null)

        var bestProfile: ChildFaceProfile? = null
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
        return ChildFaceMatchResult(
            matched = bestScore >= matchThreshold,
            score = bestScore,
            matchedProfile = if (bestScore >= matchThreshold) bestProfile else null
        )
    }

    private fun persistProfilesLocked(profiles: List<ChildFaceProfile>) {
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
        private const val PREF_NAME = "pad_guard_child_faces"
        private const val KEY_PROFILES_V2 = "child_face_profiles_v2_mfn"
        private const val KEY_THRESHOLD = "child_match_threshold_v2_mfn"
        private const val KEY_FAILED_SESSIONS = "child_face_failed_sessions"
        private const val KEY_LOCKOUT_UNTIL_EPOCH = "child_face_lockout_until_epoch"

        const val THRESHOLD_STANDARD = 0.72f
        private const val MAX_FAILED_SESSIONS = 3
        private const val IDENTIFY_LOCKOUT_SEC = 120L

        @Volatile
        private var instance: ChildFaceStore? = null

        fun get(context: Context): ChildFaceStore {
            return instance ?: synchronized(this) {
                instance ?: ChildFaceStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
