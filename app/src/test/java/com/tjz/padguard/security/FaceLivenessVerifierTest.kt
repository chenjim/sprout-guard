package com.tjz.padguard.security

import com.tjz.padguard.security.FaceLivenessVerifier.BlinkStage
import com.tjz.padguard.security.FaceLivenessVerifier.MatchCandidate
import com.tjz.padguard.security.FaceLivenessVerifier.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceLivenessVerifierTest {

    private fun performBlinkWithoutMatch(
        verifier: FaceLivenessVerifier,
        baseMs: Long,
        trackingId: Int
    ) {
        // 睁眼 -> 闭眼 -> 重新睁眼（前两帧未触发比对，第三帧睁眼瞬间返回 null 表示等待下一帧采样或直接比对）
        verifier.onFrame(baseMs, 1, trackingId, true, 0.90f, 0.90f) { null }
        verifier.onFrame(baseMs + 120L, 1, trackingId, true, 0.15f, 0.15f) { null }
        verifier.onFrame(baseMs + 260L, 1, trackingId, true, 0.88f, 0.88f) { null }
        assertEquals(BlinkStage.BLINK_REOPENED, verifier.blinkStage)
    }

    @Test
    fun blocksCrossPersonBlinkInheritanceAfterFailedMatchOrTrackingIdSwitch() {
        val verifier = FaceLivenessVerifier(requireBlinkLiveness = true)
        verifier.startSession(1_000L)

        // 场景 A：trackingId = 1（孩子）完成眨眼，随后比对失败 -> 必须清零活体状态
        performBlinkWithoutMatch(verifier, 1_100L, trackingId = 1)
        val failOut = verifier.onFrame(1_500L, 1, 1, true, 0.90f, 0.90f) {
            MatchCandidate(matched = false, score = 0.42f)
        }
        assertTrue(failOut is Outcome.Prompt)
        assertEquals(BlinkStage.INIT, verifier.blinkStage)
        assertEquals(1, verifier.totalFailedMatches)

        // 紧接着送入高分匹配帧（无论同一 ID 还是换静态照片产生新 ID=2），未重新眨眼一律拒绝通过！
        val sameIdAttempt1 = verifier.onFrame(1_700L, 1, 1, true, 0.90f, 0.90f) {
            MatchCandidate(matched = true, score = 0.96f, profileId = "dad", profileName = "爸爸")
        }
        val sameIdAttempt2 = verifier.onFrame(1_850L, 1, 1, true, 0.90f, 0.90f) {
            MatchCandidate(matched = true, score = 0.96f, profileId = "dad", profileName = "爸爸")
        }
        assertFalse(sameIdAttempt1 is Outcome.Verified)
        assertFalse(sameIdAttempt2 is Outcome.Verified)

        // 场景 B：trackingId = 1 完成眨眼（尚未比对失败），立刻切换镜头到 trackingId = 2（静态家长照片）
        performBlinkWithoutMatch(verifier, 2_200L, trackingId = 1)
        val switched1 = verifier.onFrame(2_600L, 1, 2, true, 0.92f, 0.92f) {
            MatchCandidate(matched = true, score = 0.98f, profileId = "dad", profileName = "爸爸")
        }
        val switched2 = verifier.onFrame(2_750L, 1, 2, true, 0.92f, 0.92f) {
            MatchCandidate(matched = true, score = 0.98f, profileId = "dad", profileName = "爸爸")
        }
        assertFalse(switched1 is Outcome.Verified)
        assertFalse(switched2 is Outcome.Verified)
    }

    @Test
    fun resetsLivenessImmediatelyWhenFaceIsLostForSingleFrame() {
        val verifier = FaceLivenessVerifier(requireBlinkLiveness = true)
        verifier.startSession(5_000L)

        performBlinkWithoutMatch(verifier, 5_100L, trackingId = 7)

        // 插入 1 帧无人脸（丢脸间隙）
        val lostOut = verifier.onFrame(5_500L, 0, null, false, null, null) { null }
        assertTrue(lostOut is Outcome.Prompt)
        assertNull(verifier.activeTrackingId)
        assertEquals(BlinkStage.INIT, verifier.blinkStage)

        // 随后送入连续高分匹配帧但未重新眨眼 -> 必须因丢脸重置而拒绝！
        val afterLoss1 = verifier.onFrame(5_700L, 1, 7, true, 0.90f, 0.90f) {
            MatchCandidate(matched = true, score = 0.95f, profileId = "mom", profileName = "妈妈")
        }
        val afterLoss2 = verifier.onFrame(5_850L, 1, 7, true, 0.90f, 0.90f) {
            MatchCandidate(matched = true, score = 0.95f, profileId = "mom", profileName = "妈妈")
        }
        assertFalse(afterLoss1 is Outcome.Verified)
        assertFalse(afterLoss2 is Outcome.Verified)
    }

    @Test
    fun rejectsMultiFaceFramesAndClearsState() {
        val verifier = FaceLivenessVerifier(requireBlinkLiveness = true)
        verifier.startSession(10_000L)

        performBlinkWithoutMatch(verifier, 10_100L, trackingId = 3)

        // 画面出现第 2 张脸（防旁人代眨眼）
        val multiOut = verifier.onFrame(10_500L, 2, 3, true, 0.90f, 0.90f) {
            MatchCandidate(matched = true, score = 0.99f, profileId = "dad", profileName = "爸爸")
        }
        assertTrue(multiOut is Outcome.Prompt)
        assertNull(verifier.activeTrackingId)
        assertEquals(BlinkStage.INIT, verifier.blinkStage)
        assertEquals(0, verifier.consecutiveMatchedFrames)
    }

    @Test
    fun tripsFallbackToPinOnEightFailedMatchesAndLocksOutAfterThreeFailedSessions() {
        val verifier = FaceLivenessVerifier(requireBlinkLiveness = false, maxFailedMatches = 8)
        verifier.startSession(20_000L)

        var lastOutcome: Outcome? = null
        for (i in 1..8) {
            lastOutcome = verifier.onFrame(20_000L + i * 200L, 1, 9, true, 0.90f, 0.90f) {
                MatchCandidate(matched = false, score = 0.35f)
            }
            if (i < 8) {
                assertTrue(lastOutcome is Outcome.Prompt)
            }
        }
        assertTrue(lastOutcome is Outcome.FallbackToPin)
        assertFalse((lastOutcome as Outcome.FallbackToPin).timedOut)

        // 验证连续 3 次会话失败暂停刷脸 5 分钟
        val tracker = FaceLivenessVerifier.SessionFailureLockoutTracker(maxFailedSessions = 3, lockoutSec = 300L)
        assertFalse(tracker.recordSessionFailed(1_000L))
        assertFalse(tracker.recordSessionFailed(1_020L))
        assertTrue(tracker.recordSessionFailed(1_040L))
        assertTrue(tracker.isLockedOut(1_100L))
        assertFalse(tracker.isLockedOut(1_341L))
    }

    @Test
    fun startSessionResetsBlinkAndMatchStateOnBackgroundPause() {
        val verifier = FaceLivenessVerifier(requireBlinkLiveness = true)
        verifier.startSession(1_000L)

        performBlinkWithoutMatch(verifier, 1_100L, trackingId = 11)
        assertEquals(BlinkStage.BLINK_REOPENED, verifier.blinkStage)
        assertEquals(11, verifier.activeTrackingId)

        // 模拟 Activity.onPause() 重置活体会话
        verifier.startSession(2_000L)
        assertEquals(BlinkStage.INIT, verifier.blinkStage)
        assertNull(verifier.activeTrackingId)
        assertEquals(0, verifier.consecutiveMatchedFrames)

        // 恢复前台后若未重新眨眼，即使高分匹配也绝不能直接放行
        val attempt = verifier.onFrame(2_150L, 1, 11, true, 0.92f, 0.92f) {
            MatchCandidate(matched = true, score = 0.97f, profileId = "dad", profileName = "爸爸")
        }
        assertFalse(attempt is Outcome.Verified)
    }
}
