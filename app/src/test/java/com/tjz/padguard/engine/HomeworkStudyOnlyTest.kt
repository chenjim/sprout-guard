package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeworkStudyOnlyTest {

    @Test
    fun homeworkModeBlocksNonStudyAppsButAllowsStudyAndExplicitBonus() {
        val baseEval = AppEvaluation(
            updatedState = AppRuntimeState("com.demo", "2026-11-21"),
            isAllowedNow = true,
            effectiveRemainingSec = 1200
        )

        // 学习分类保持放行
        val studyRes = SessionStateMachine.applyHomeworkStudyOnlyCap(
            eval = baseEval,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = true,
            hasActiveBonusGrace = false,
            isForegroundTick = true
        )
        assertTrue(studyRes.isAllowedNow)

        // 非学习分类（视频/游戏/音频/工具）立即拦截并触发熔断踢出
        val videoRes = SessionStateMachine.applyHomeworkStudyOnlyCap(
            eval = baseEval,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = false,
            hasActiveBonusGrace = false,
            isForegroundTick = true
        )
        assertFalse(videoRes.isAllowedNow)
        assertEquals(BlockReason.HomeworkStudyOnly, videoRes.blockReason)
        assertTrue(videoRes.justTriggeredFuse)

        // 家长显式临时放行时允许豁免
        val bonusRes = SessionStateMachine.applyHomeworkStudyOnlyCap(
            eval = baseEval,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = false,
            hasActiveBonusGrace = true,
            isForegroundTick = true
        )
        assertTrue(bonusRes.isAllowedNow)
    }
}
