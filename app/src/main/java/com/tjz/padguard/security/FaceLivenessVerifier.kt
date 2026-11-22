package com.tjz.padguard.security

import java.security.SecureRandom
import kotlin.math.abs

/**
 * 纯 JVM 家长/孩子离线刷脸连续追踪与随机动作活体验证状态机：
 * - 强制要求单张人脸（faceCount == 1）且具备连续不变的 trackingId；
 * - 家长高权限验证默认启用「随机 2 步动作活体」（随机左/右转头 + 眨眼），防止照片攻击与息屏递给家长偷脸；
 * - 丢脸、多人同框、trackingId 变化、活体后超过 4 秒未完成匹配、特征比对失败、
 *   或连续两帧命中不同档案时，立即原子清零全部活体与连续匹配状态；
 * - 单次会话累计比对失败 >= 8 次或总耗时超过超时上限（家长默认 12 秒）立即熔断并回退青芽家长密码；
 * - 家长连续 2 次刷脸会话失败自动冻结刷脸 30 分钟并触发安全告警。
 */
class FaceLivenessVerifier(
    private val requireBlinkLiveness: Boolean = true,
    private val requireActionChallenge: Boolean = false,
    private val maxFailedMatches: Int = DEFAULT_MAX_FAILED_MATCHES,
    private val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
    private val postBlinkMatchTimeoutMs: Long = DEFAULT_POST_BLINK_MATCH_TIMEOUT_MS,
    private val fixedChallengeSequence: List<LivenessChallenge>? = null
) {

    enum class LivenessChallenge(val promptText: String) {
        TURN_LEFT("请稍微向左转头，然后回正"),
        TURN_RIGHT("请稍微向右转头，然后回正"),
        BLINK("请正对镜头轻眨一下眼")
    }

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

        /** 返回 true 表示刚刚触发连续失败锁定 */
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
    var challengeSequence: List<LivenessChallenge> = emptyList()
        private set
    var currentChallengeIndex: Int = 0
        private set

    private var turnReachedPeak: Boolean = false
    private var livenessCompletedAtMs: Long = 0L
    private var sessionStartedAtMs: Long? = null

    fun startSession(nowMs: Long) {
        sessionStartedAtMs = nowMs
        challengeSequence = buildSessionChallenges()
        resetLivenessAndMatch()
        totalFailedMatches = 0
    }

    fun currentChallenge(): LivenessChallenge? = challengeSequence.getOrNull(currentChallengeIndex)

    fun isLivenessCompleted(): Boolean {
        return if (requireActionChallenge) {
            challengeSequence.isEmpty() || currentChallengeIndex >= challengeSequence.size
        } else if (requireBlinkLiveness) {
            blinkStage == BlinkStage.BLINK_REOPENED
        } else {
            true
        }
    }

    fun onFrame(
        nowMs: Long,
        faceCount: Int,
        trackingId: Int?,
        isFrontalAndClear: Boolean,
        leftEyeOpenProb: Float?,
        rightEyeOpenProb: Float?,
        evaluateMatch: () -> MatchCandidate?
    ): Outcome = onFrame(
        nowMs = nowMs,
        faceCount = faceCount,
        trackingId = trackingId,
        isFrontalAndClear = isFrontalAndClear,
        headEulerAngleY = 0f,
        leftEyeOpenProb = leftEyeOpenProb,
        rightEyeOpenProb = rightEyeOpenProb,
        evaluateMatch = evaluateMatch
    )

    fun onFrame(
        nowMs: Long,
        faceCount: Int,
        trackingId: Int?,
        isFrontalAndClear: Boolean,
        headEulerAngleY: Float,
        leftEyeOpenProb: Float?,
        rightEyeOpenProb: Float?,
        evaluateMatch: () -> MatchCandidate?
    ): Outcome {
        val startMs = sessionStartedAtMs ?: nowMs.also {
            sessionStartedAtMs = it
            if (challengeSequence.isEmpty()) challengeSequence = buildSessionChallenges()
        }
        if ((nowMs - startMs) >= sessionTimeoutMs) {
            resetLivenessAndMatch()
            return Outcome.FallbackToPin("刷脸验证已超时，请使用青芽家长密码", timedOut = true)
        }

        // 1. 多人同框立即清零（防旁人代做动作）
        if (faceCount > 1) {
            resetLivenessAndMatch()
            return Outcome.Prompt("检测到多张人脸，请确保仅本人独自在镜头前", PromptLevel.ERROR)
        }

        // 2. 丢脸立即清零
        if (faceCount <= 0) {
            resetLivenessAndMatch()
            return Outcome.Prompt("未检测到人脸，请正对前置镜头", PromptLevel.INFO)
        }

        // 3. 缺少或切换了 trackingId 立即清零（阻断跨人/换照片继承已完成的活体状态）
        if (trackingId == null) {
            resetLivenessAndMatch()
            return Outcome.Prompt("正在锁定人脸追踪，请保持正对镜头", PromptLevel.WARN)
        }
        val prevTrackingId = activeTrackingId
        if (prevTrackingId != null && prevTrackingId != trackingId) {
            resetLivenessAndMatch()
            activeTrackingId = trackingId
            if (requireActionChallenge || requireBlinkLiveness) {
                return Outcome.Prompt("检测到画面切换，请重新完成活体动作", PromptLevel.WARN)
            }
        }

        if (activeTrackingId == null) {
            activeTrackingId = trackingId
        }

        // 4. 活体动作阶段：随机动作（转头 + 眨眼）或纯眨眼
        if (requireActionChallenge) {
            if (!isLivenessCompleted()) {
                val activeStep = currentChallenge()
                if (activeStep != null) {
                    val stepDone = advanceActionChallenge(
                        step = activeStep,
                        isFrontalAndClear = isFrontalAndClear,
                        headEulerAngleY = headEulerAngleY,
                        leftEyeOpenProb = leftEyeOpenProb,
                        rightEyeOpenProb = rightEyeOpenProb,
                        nowMs = nowMs
                    )
                    if (!stepDone) {
                        val stepNum = currentChallengeIndex + 1
                        val totalSteps = challengeSequence.size
                        val hint = if (turnReachedPeak && (activeStep == LivenessChallenge.TURN_LEFT || activeStep == LivenessChallenge.TURN_RIGHT)) {
                            "动作已识别（$stepNum/$totalSteps），请回正头部"
                        } else {
                            "活体校验（$stepNum/$totalSteps）：${activeStep.promptText}"
                        }
                        return Outcome.Prompt(
                            hint,
                            if (turnReachedPeak) PromptLevel.PROGRESS else PromptLevel.WARN
                        )
                    }
                    // 当前步完成，推进到下一步
                    currentChallengeIndex += 1
                    turnReachedPeak = false
                    if (!isLivenessCompleted()) {
                        val nextStep = currentChallenge()!!
                        return Outcome.Prompt(
                            "第 $currentChallengeIndex 步通过！请继续：${nextStep.promptText}",
                            PromptLevel.PROGRESS
                        )
                    }
                    livenessCompletedAtMs = nowMs
                    blinkCompletedAtMs = nowMs
                }
            } else if ((nowMs - livenessCompletedAtMs) > postBlinkMatchTimeoutMs) {
                resetLivenessAndMatch()
                activeTrackingId = trackingId
                return Outcome.Prompt("活体动作已超时，请重新按提示完成动作", PromptLevel.WARN)
            }

            // 活体动作完成后，特征提取必须严格在正脸清晰帧执行
            if (!isFrontalAndClear) {
                return Outcome.Prompt("活体已通过，请正对镜头保持清晰", PromptLevel.PROGRESS)
            }
        } else {
            // 经典纯眨眼模式（或免活体模式）
            if (!isFrontalAndClear) {
                resetLivenessAndMatch()
                return Outcome.Prompt("请保持正脸居中、距离适中", PromptLevel.WARN)
            }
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
        }

        // 5. 提取深度特征并与已录入档案比对
        val candidate = evaluateMatch()
            ?: return Outcome.Prompt("请保持面部清晰对准框内...", PromptLevel.INFO)

        val candidateProfileId = candidate.profileId?.trim().orEmpty()
        if (!candidate.matched || candidateProfileId.isEmpty()) {
            resetLivenessAndMatch()
            totalFailedMatches += 1
            if (totalFailedMatches >= maxFailedMatches) {
                return Outcome.FallbackToPin("多次未匹配家长人脸，已切换青芽家长密码", timedOut = false)
            }
            return Outcome.Prompt("未匹配到家长人脸，请重新按提示验证（或改用密码）", PromptLevel.ERROR)
        }

        // 连续两帧命中不同档案 -> 立即清空活体并计入失败
        val prevMatchedId = matchedProfileId
        if (prevMatchedId != null && prevMatchedId != candidateProfileId) {
            resetLivenessAndMatch()
            totalFailedMatches += 1
            if (totalFailedMatches >= maxFailedMatches) {
                return Outcome.FallbackToPin("人脸校验异常，已切换青芽家长密码", timedOut = false)
            }
            return Outcome.Prompt("识别不稳定，请重新验证", PromptLevel.ERROR)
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
        return Outcome.Prompt("正在确认身份...", PromptLevel.PROGRESS)
    }

    private fun advanceActionChallenge(
        step: LivenessChallenge,
        isFrontalAndClear: Boolean,
        headEulerAngleY: Float,
        leftEyeOpenProb: Float?,
        rightEyeOpenProb: Float?,
        nowMs: Long
    ): Boolean {
        return when (step) {
            LivenessChallenge.TURN_LEFT -> {
                if (!turnReachedPeak) {
                    if (headEulerAngleY <= -TURN_YAW_THRESHOLD_DEG) {
                        turnReachedPeak = true
                    }
                    false
                } else {
                    abs(headEulerAngleY) <= FRONTAL_RETURN_YAW_DEG
                }
            }
            LivenessChallenge.TURN_RIGHT -> {
                if (!turnReachedPeak) {
                    if (headEulerAngleY >= TURN_YAW_THRESHOLD_DEG) {
                        turnReachedPeak = true
                    }
                    false
                } else {
                    abs(headEulerAngleY) <= FRONTAL_RETURN_YAW_DEG
                }
            }
            LivenessChallenge.BLINK -> {
                if (!isFrontalAndClear) return false
                advanceBlinkStage(leftEyeOpenProb, rightEyeOpenProb, nowMs)
                blinkStage == BlinkStage.BLINK_REOPENED
            }
        }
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

    private fun buildSessionChallenges(): List<LivenessChallenge> {
        if (!requireActionChallenge) return emptyList()
        if (!fixedChallengeSequence.isNullOrEmpty()) return fixedChallengeSequence
        val randomTurn = if (secureRandom.nextBoolean()) {
            LivenessChallenge.TURN_LEFT
        } else {
            LivenessChallenge.TURN_RIGHT
        }
        return listOf(randomTurn, LivenessChallenge.BLINK)
    }

    fun resetLivenessAndMatch() {
        activeTrackingId = null
        blinkStage = BlinkStage.INIT
        blinkCompletedAtMs = 0L
        livenessCompletedAtMs = 0L
        currentChallengeIndex = 0
        turnReachedPeak = false
        consecutiveMatchedFrames = 0
        matchedProfileId = null
    }

    companion object {
        private val secureRandom = SecureRandom()

        const val REQUIRED_CONSECUTIVE_MATCHES: Int = 2
        const val DEFAULT_MAX_FAILED_MATCHES: Int = 8
        const val DEFAULT_SESSION_TIMEOUT_MS: Long = 15_000L
        const val PARENT_SESSION_TIMEOUT_MS: Long = 12_000L
        const val DEFAULT_POST_BLINK_MATCH_TIMEOUT_MS: Long = 4_000L
        const val DEFAULT_MAX_FAILED_SESSIONS: Int = 3
        const val DEFAULT_FACE_LOCKOUT_SEC: Long = 5 * 60L
        const val PARENT_MAX_FAILED_SESSIONS: Int = 2
        const val PARENT_FACE_LOCKOUT_SEC: Long = 30 * 60L

        const val TURN_YAW_THRESHOLD_DEG: Float = 14f
        const val FRONTAL_RETURN_YAW_DEG: Float = 12f
    }
}
