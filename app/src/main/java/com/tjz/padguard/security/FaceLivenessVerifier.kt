package com.tjz.padguard.security

/**
 * 纯 JVM 家长离线刷脸连续追踪与眨眼活体验证状态机：
 * - 强制要求单张人脸（faceCount == 1）且具备连续不变的 trackingId；
 * - 丢脸、多人同框、trackingId 变化、姿态不正、眨眼后超过 4 秒未完成匹配、特征比对失败、
 *   或连续两帧命中不同家长档案时，立即原子清零全部活体与连续匹配状态；
 * - 单次会话累计比对失败 >= 8 次或总耗时超过 15 秒立即熔断并回退密码验证；
 * - 连续 3 次刷脸会话失败自动暂停刷脸 5 分钟并触发安全告警。
 */
class FaceLivenessVerifier(
    private val requireBlinkLiveness: Boolean = true,
    private val maxFailedMatches: Int = DEFAULT_MAX_FAILED_MATCHES,
    private val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
    private val postBlinkMatchTimeoutMs: Long = DEFAULT_POST_BLINK_MATCH_TIMEOUT_MS
) {

    enum class BlinkStage {
        INIT,
        EYES_OPEN,
        BLINK_CLOSED,
        BLINK_REOPENED
    }

    enum class PromptLevel {
        INFO,
        WARN,
        PROGRESS,
        ERROR
    }

    data class MatchCandidate(
        val matched: Boolean,
        val score: Float,
        val profileId: String? = null,
        val profileName: String? = null
    )

    sealed class Outcome {
        data class Prompt(val message: String, val level: PromptLevel) : Outcome()
        data class Verified(val profileId: String, val profileName: String, val score: Float) : Outcome()
        data class FallbackToPin(val reason: String, val timedOut: Boolean) : Outcome()
    }

    class SessionFailureLockoutTracker(
        private val maxFailedSessions: Int = DEFAULT_MAX_FAILED_SESSIONS,
        private val lockoutSec: Long = DEFAULT_FACE_LOCKOUT_SEC
    ) {
        private var consecutiveFailedSessions: Int = 0
        private var lockedUntilEpochSec: Long = 0L

        @Synchronized
        fun isLockedOut(nowEpochSec: Long): Boolean {
            if (lockedUntilEpochSec <= 0L) return false
            if (nowEpochSec >= lockedUntilEpochSec) {
                lockedUntilEpochSec = 0L
                consecutiveFailedSessions = 0
                return false
            }
            return true
        }

        @Synchronized
        fun remainingLockoutSec(nowEpochSec: Long): Int {
            if (!isLockedOut(nowEpochSec)) return 0
            return (lockedUntilEpochSec - nowEpochSec).toInt().coerceAtLeast(1)
        }

        /** 返回 true 表示刚刚触发连续 3 次会话失败锁定 5 分钟 */
        @Synchronized
        fun recordSessionFailed(nowEpochSec: Long): Boolean {
            consecutiveFailedSessions += 1
            if (consecutiveFailedSessions >= maxFailedSessions) {
                consecutiveFailedSessions = 0
                lockedUntilEpochSec = nowEpochSec + lockoutSec
                return true
            }
            return false
        }

        @Synchronized
        fun recordSessionSucceeded() {
            consecutiveFailedSessions = 0
            lockedUntilEpochSec = 0L
        }
    }

    var activeTrackingId: Int? = null
        private set
    var blinkStage: BlinkStage = BlinkStage.INIT
        private set
    var blinkCompletedAtMs: Long = 0L
        private set
    var consecutiveMatchedFrames: Int = 0
        private set
    var matchedProfileId: String? = null
        private set
    var totalFailedMatches: Int = 0
        private set

    private var sessionStartedAtMs: Long? = null

    fun startSession(nowMs: Long) {
        sessionStartedAtMs = nowMs
        resetLivenessAndMatch()
        totalFailedMatches = 0
    }

    fun onFrame(
        nowMs: Long,
        faceCount: Int,
        trackingId: Int?,
        isFrontalAndClear: Boolean,
        leftEyeOpenProb: Float?,
        rightEyeOpenProb: Float?,
        evaluateMatch: () -> MatchCandidate?
    ): Outcome {
        val startMs = sessionStartedAtMs ?: nowMs.also { sessionStartedAtMs = it }
        if ((nowMs - startMs) >= sessionTimeoutMs) {
            resetLivenessAndMatch()
            return Outcome.FallbackToPin("刷脸验证已超时，请使用家长密码", timedOut = true)
        }

        // 1. 多人同框立即清零（防旁人代眨眼）
        if (faceCount > 1) {
            resetLivenessAndMatch()
            return Outcome.Prompt("检测到多张人脸，请确保仅家长一人在镜头前并重新眨眼", PromptLevel.ERROR)
        }

        // 2. 丢脸立即清零
        if (faceCount <= 0) {
            resetLivenessAndMatch()
            return Outcome.Prompt("未检测到人脸，请正对前置镜头", PromptLevel.INFO)
        }

        // 3. 缺少或切换了 trackingId 立即清零（阻断跨人/换照片继承已完成的眨眼状态）
        if (trackingId == null) {
            resetLivenessAndMatch()
            return Outcome.Prompt("正在锁定人脸追踪，请保持正对镜头", PromptLevel.WARN)
        }
        val prevTrackingId = activeTrackingId
        if (prevTrackingId != null && prevTrackingId != trackingId) {
            resetLivenessAndMatch()
            activeTrackingId = trackingId
            if (requireBlinkLiveness) {
                advanceBlinkStage(leftEyeOpenProb, rightEyeOpenProb, nowMs)
                return Outcome.Prompt("检测到画面切换，请重新轻眨一下眼完成活体验证", PromptLevel.WARN)
            }
        }

        // 4. 姿态超界立即清零
        if (!isFrontalAndClear) {
            resetLivenessAndMatch()
            return Outcome.Prompt("请保持正脸居中、距离适中", PromptLevel.WARN)
        }

        if (activeTrackingId == null) {
            activeTrackingId = trackingId
        }

        // 5. 眨眼活体状态机（绑定同一 trackingId）
        if (requireBlinkLiveness) {
            if (blinkStage != BlinkStage.BLINK_REOPENED) {
                advanceBlinkStage(leftEyeOpenProb, rightEyeOpenProb, nowMs)
                if (blinkStage != BlinkStage.BLINK_REOPENED) {
                    return Outcome.Prompt("已检测到人脸，请轻眨一下眼完成活体验证", PromptLevel.WARN)
                }
            } else if ((nowMs - blinkCompletedAtMs) > postBlinkMatchTimeoutMs) {
                resetLivenessAndMatch()
                activeTrackingId = trackingId
                return Outcome.Prompt("眨眼验证已超时，请重新轻眨一下眼", PromptLevel.WARN)
            }
        }

        // 6. 提取特征并与已录入家长档案比对
        val candidate = evaluateMatch()
            ?: return Outcome.Prompt("请保持面部清晰对准框内...", PromptLevel.INFO)

        val candidateProfileId = candidate.profileId?.trim().orEmpty()
        if (!candidate.matched || candidateProfileId.isEmpty()) {
            resetLivenessAndMatch()
            totalFailedMatches += 1
            if (totalFailedMatches >= maxFailedMatches) {
                return Outcome.FallbackToPin("多次未匹配家长人脸，已切换密码验证", timedOut = false)
            }
            return Outcome.Prompt("未匹配到家长人脸，请重新正对镜头眨眼（或改用密码）", PromptLevel.ERROR)
        }

        // 连续两帧命中了不同家长档案 -> 立即清空活体并计入失败
        val prevMatchedId = matchedProfileId
        if (prevMatchedId != null && prevMatchedId != candidateProfileId) {
            resetLivenessAndMatch()
            totalFailedMatches += 1
            if (totalFailedMatches >= maxFailedMatches) {
                return Outcome.FallbackToPin("人脸校验异常，已切换密码验证", timedOut = false)
            }
            return Outcome.Prompt("识别不稳定，请重新正对镜头眨眼验证", PromptLevel.ERROR)
        }

        matchedProfileId = candidateProfileId
        consecutiveMatchedFrames += 1
        if (consecutiveMatchedFrames >= REQUIRED_CONSECUTIVE_MATCHES) {
            return Outcome.Verified(
                profileId = candidateProfileId,
                profileName = candidate.profileName?.takeIf { it.isNotBlank() } ?: "家长",
                score = candidate.score
            )
        }
        return Outcome.Prompt("正在确认家长身份...", PromptLevel.PROGRESS)
    }

    private fun advanceBlinkStage(leftOpen: Float?, rightOpen: Float?, nowMs: Long) {
        if (leftOpen == null || rightOpen == null) return
        val avgOpen = (leftOpen + rightOpen) * 0.5f
        when (blinkStage) {
            BlinkStage.INIT -> {
                if (avgOpen > 0.70f) blinkStage = BlinkStage.EYES_OPEN
            }
            BlinkStage.EYES_OPEN -> {
                if (avgOpen < 0.35f) blinkStage = BlinkStage.BLINK_CLOSED
            }
            BlinkStage.BLINK_CLOSED -> {
                if (avgOpen > 0.60f) {
                    blinkStage = BlinkStage.BLINK_REOPENED
                    blinkCompletedAtMs = nowMs
                }
            }
            BlinkStage.BLINK_REOPENED -> Unit
        }
    }

    fun resetLivenessAndMatch() {
        activeTrackingId = null
        blinkStage = BlinkStage.INIT
        blinkCompletedAtMs = 0L
        consecutiveMatchedFrames = 0
        matchedProfileId = null
    }

    companion object {
        const val REQUIRED_CONSECUTIVE_MATCHES: Int = 2
        const val DEFAULT_MAX_FAILED_MATCHES: Int = 8
        const val DEFAULT_SESSION_TIMEOUT_MS: Long = 15_000L
        const val DEFAULT_POST_BLINK_MATCH_TIMEOUT_MS: Long = 4_000L
        const val DEFAULT_MAX_FAILED_SESSIONS: Int = 3
        const val DEFAULT_FACE_LOCKOUT_SEC: Long = 5 * 60L
    }
}
