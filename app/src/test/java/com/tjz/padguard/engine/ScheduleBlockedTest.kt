package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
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
}
