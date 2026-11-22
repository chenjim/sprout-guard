package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.policy.SpecialScenario
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ScheduleBlockedTest {

    @Test
    fun weekdayBlockedPreventsLaunchButAllowsExplicitBonus() {
        val blockedRule = ScheduleRule.blocked()
        assertTrue(blockedRule.blocked)
        assertFalse(blockedRule.isCompletelyUnlimited)
        assertEquals("禁止使用", blockedRule.describeShort())

        val today = LocalDate.of(2026, 11, 23) // Monday
        val state = AppRuntimeState(packageName = "com.game.demo", dateKey = today.toString())

        val res = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = blockedRule,
            rawState = state,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = 1_763_900_000L,
            today = today,
            minuteOfDay = 18 * 60,
            isForegroundTick = true
        )
        assertFalse(res.isAllowedNow)
        assertEquals(BlockReason.ScheduleBlocked, res.blockReason)
        assertTrue(res.justTriggeredFuse)

        val bonusRes = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = blockedRule,
            rawState = state,
            appBonusGraceUntilEpochSec = 1_763_900_600L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = 1_763_900_000L,
            today = today,
            minuteOfDay = 18 * 60,
            isForegroundTick = false
        )
        assertTrue(bonusRes.isAllowedNow)
    }

    @Test
    fun requireParentApprovalBlocksAllDaysAndRelocksAfterBonusExpires() {
        val rule = AppRule(
            packageName = "com.larus.nova",
            appLabel = "豆包",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_STUDY,
            requireParentApproval = true
        )
        assertTrue(rule.isApprovalOnlyMode)
        val studyCat = CategoryConfig.defaults().first { it.id == CategoryConfig.ID_STUDY }

        val monday = LocalDate.of(2026, 11, 23)
        val saturday = LocalDate.of(2026, 11, 28)
        val monSchedule = rule.resolveEffectiveRule(studyCat, SpecialScenario.ACTIVE_AUTO, monday)
        val satSchedule = rule.resolveEffectiveRule(studyCat, SpecialScenario.ACTIVE_AUTO, saturday)
        assertTrue(monSchedule.blocked)
        assertTrue(satSchedule.blocked)

        val now = 1_763_900_000L
        val granted = AppRuntimeState(
            packageName = rule.packageName,
            dateKey = monday.toString(),
            bonusRemainingSec = 600,
            bonusGrantedTotalSec = 600,
            bonusGrantEpochSec = now,
            bonusGraceUntilEpochSec = now + 7200L
        )
        // 放行 10 分钟内允许使用
        val during = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = monSchedule,
            rawState = granted,
            appBonusGraceUntilEpochSec = granted.bonusGraceUntilEpochSec,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now + 60L,
            today = monday,
            minuteOfDay = 19 * 60,
            isForegroundTick = true,
            deltaSec = 60,
            todayStartEpochSec = now - 3600L
        )
        assertTrue(during.isAllowedNow)
        assertEquals(540, during.effectiveRemainingSec)

        // 耗尽剩余 540 秒瞬间立刻重新锁回 ScheduleBlocked
        val expired = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = monSchedule,
            rawState = during.updatedState,
            appBonusGraceUntilEpochSec = during.updatedState.bonusGraceUntilEpochSec,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now + 600L,
            today = monday,
            minuteOfDay = 19 * 60 + 10,
            isForegroundTick = true,
            deltaSec = 540,
            todayStartEpochSec = now - 3600L
        )
        assertFalse(expired.isAllowedNow)
        assertEquals(BlockReason.ScheduleBlocked, expired.blockReason)
        assertTrue(expired.justTriggeredFuse)
    }
}
