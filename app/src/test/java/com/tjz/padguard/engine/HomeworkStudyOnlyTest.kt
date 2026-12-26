package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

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

    @Test
    fun revokingStaleBonusesOnHomeworkModeBlocksOldUnlockAndAllowsNewGrant() {
        val today = LocalDate.of(2026, 12, 26)
        val now = 1_798_272_000L
        val nextMidnight = now + 36_000L
        val wechatPkg = "com.tencent.mm"

        // 1. 切模式前：微信已获得 15 分钟临时解锁，且今日已用 300 秒
        val initial = mapOf(
            wechatPkg to AppRuntimeState(
                packageName = wechatPkg,
                dateKey = today.toString(),
                todayUsedSec = 300,
                cooldownUntilEpochSec = now + 600L
            )
        )
        val withOldBonus = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = initial,
            packageName = wechatPkg,
            stateKey = wechatPkg,
            minutes = 15,
            nowEpochSec = now,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false
        )
        assertEquals(900, withOldBonus[wechatPkg]?.bonusRemainingSec)

        // 2. 切入写作业模式：清零所有既有临时加时，同时保留今日累计用量
        val (afterRevoke, revokedCount) = TemporaryBonusPolicy.revokeAllActiveBonuses(withOldBonus)
        assertEquals(1, revokedCount)
        val revokedState = afterRevoke[wechatPkg]!!
        assertEquals(0, revokedState.bonusRemainingSec)
        assertEquals(0L, revokedState.bonusGraceUntilEpochSec)
        assertEquals(300, revokedState.todayUsedSec)

        // 3. 写作业模式下立即评估（含 deltaSec = 0 立即重检）：微信必须立刻拦截并触发踢出
        val blockedEval = SessionStateMachine.evaluateWithOverrides(
            packageName = wechatPkg,
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = revokedState,
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = false,
            nowEpochSec = now + 10L,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = true,
            deltaSec = 0,
            warningLeadSec = 60
        )
        assertFalse(blockedEval.isAllowedNow)
        assertEquals(BlockReason.HomeworkStudyOnly, blockedEval.blockReason)
        assertTrue(blockedEval.justTriggeredFuse)

        // 4. 清旧留新：进入写作业模式后，家长再次主动授予 10 分钟临时加时，微信可重新放行
        val withNewBonus = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = afterRevoke,
            packageName = wechatPkg,
            stateKey = wechatPkg,
            minutes = 10,
            nowEpochSec = now + 20L,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false
        )
        val allowedEval = SessionStateMachine.evaluateWithOverrides(
            packageName = wechatPkg,
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = withNewBonus[wechatPkg]!!,
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = false,
            nowEpochSec = now + 21L,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = 60
        )
        assertTrue(allowedEval.isAllowedNow)
        assertEquals(600, allowedEval.effectiveRemainingSec)
    }

    @Test
    fun revokeAllActiveBonusesRespectsKeepPackagesForSingleAppFocus() {
        val today = LocalDate.of(2026, 12, 26)
        val now = 1_798_272_000L
        val nextMidnight = now + 36_000L
        val targetPkg = "com.study.target"
        val xhsPkg = "com.xingin.xhs"

        var states = emptyMap<String, AppRuntimeState>()
        states = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = states,
            packageName = targetPkg,
            stateKey = targetPkg,
            minutes = 10,
            nowEpochSec = now,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false
        )
        states = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = states,
            packageName = xhsPkg,
            stateKey = xhsPkg,
            minutes = 15,
            nowEpochSec = now,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false
        )

        val (updated, revokedCount) = TemporaryBonusPolicy.revokeAllActiveBonuses(
            states = states,
            keepPackages = setOf(targetPkg)
        )
        assertEquals(1, revokedCount)
        assertEquals(600, updated[targetPkg]?.bonusRemainingSec)
        assertEquals(0, updated[xhsPkg]?.bonusRemainingSec)
        assertEquals(0L, updated[xhsPkg]?.bonusGraceUntilEpochSec)
    }
}
