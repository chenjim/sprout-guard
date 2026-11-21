package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class DeviceFreezePriorityTest {

    private val today = LocalDate.of(2026, 11, 22)
    private val nowEpochSec = 1_795_300_000L

    @Test
    fun deviceFreezeOverridesSingleAppFocusIncludingUnlimitedFocus() {
        val eval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.course",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = AppRuntimeState(packageName = "com.study.course", dateKey = today.toString()),
            appBonusGraceUntilEpochSec = nowEpochSec + 1800L,
            appBonusExcludeSharedUntilEpochSec = nowEpochSec + 1800L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = true,
            singleFocusActive = true,
            singleFocusPackage = "com.study.course",
            singleFocusLabel = "网课专注",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = true,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = 14 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )

        assertFalse(eval.isAllowedNow)
        assertEquals(BlockReason.DeviceFrozen, eval.blockReason)
        assertTrue(eval.justTriggeredFuse)
        assertEquals(0, eval.effectiveRemainingSec)
    }

    @Test
    fun deviceFreezeOverridesHomeworkModeAndActiveBonusGrace() {
        val eval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.english",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = AppRuntimeState(
                packageName = "com.study.english",
                dateKey = today.toString(),
                bonusGraceUntilEpochSec = nowEpochSec + 3600L
            ),
            appBonusGraceUntilEpochSec = nowEpochSec + 3600L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = true,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = true,
            isStudyCategory = true,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = 60
        )

        assertFalse(eval.isAllowedNow)
        assertEquals(BlockReason.DeviceFrozen, eval.blockReason)
    }

    @Test
    fun singleAppFocusStillWorksNormallyWhenDeviceIsNotFrozen() {
        val focusedEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.course",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule(singleSessionLimitSec = 600, cooldownSec = 600, dailyQuotaSec = 600),
            rawState = AppRuntimeState(packageName = "com.study.course", dateKey = today.toString(), todayUsedSec = 600),
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = true,
            singleFocusPackage = "com.study.course",
            singleFocusLabel = "网课专注",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = true,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = 14 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertTrue(focusedEval.isAllowedNow)

        val otherEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.game.fun",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = AppRuntimeState(packageName = "com.game.fun", dateKey = today.toString()),
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = true,
            singleFocusPackage = "com.study.course",
            singleFocusLabel = "网课专注",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = false,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = 14 * 60,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = 60
        )
        assertFalse(otherEval.isAllowedNow)
        assertEquals(BlockReason.SingleAppFocusOnly("网课专注"), otherEval.blockReason)
    }
}
