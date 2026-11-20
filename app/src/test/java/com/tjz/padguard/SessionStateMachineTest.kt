package com.tjz.padguard

import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.security.TotpExtensionVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SessionStateMachineTest {

    private val sampleRule = AppRule(
        packageName = "tv.danmaku.bili",
        appLabel = "哔哩哔哩",
        allowedInLauncher = true,
        categoryId = CategoryConfig.ID_REWARD,
        singleSessionLimitSec = 900,
        cooldownSec = 2700,
        mergeWindowSec = 300,
        weekdayDailyQuotaSec = 1800,
        weekendDailyQuotaSec = 3600
    )

    @Test
    fun antiResetMergeWindowPreventsQuickHomeBypass() {
        val wednesday = LocalDate.of(2026, 11, 18)
        var state = AppRuntimeState("tv.danmaku.bili", wednesday.toString())

        val t0 = 1_700_000_000L
        val eval1 = SessionStateMachine.evaluateAndStep(
            rule = sampleRule,
            rawState = state,
            nowEpochSec = t0 + 600,
            today = wednesday,
            minuteOfDay = 19 * 60,
            isForegroundTick = true,
            deltaSec = 600
        )
        state = eval1.updatedState
        assertTrue(eval1.isAllowedNow)
        assertEquals(300, eval1.effectiveRemainingSec)

        val evalAfterShortBreak = SessionStateMachine.evaluateAndStep(
            rule = sampleRule,
            rawState = state,
            nowEpochSec = t0 + 720,
            today = wednesday,
            minuteOfDay = 19 * 60 + 2,
            isForegroundTick = true,
            deltaSec = 1
        )
        assertEquals(601, evalAfterShortBreak.updatedState.currentSessionUsedSec)
        assertEquals(299, evalAfterShortBreak.effectiveRemainingSec)

        val evalFuse = SessionStateMachine.evaluateAndStep(
            rule = sampleRule,
            rawState = evalAfterShortBreak.updatedState,
            nowEpochSec = t0 + 1019,
            today = wednesday,
            minuteOfDay = 19 * 60 + 7,
            isForegroundTick = true,
            deltaSec = 299
        )
        assertFalse(evalFuse.isAllowedNow)
        assertTrue(evalFuse.justTriggeredFuse)
        assertTrue(evalFuse.blockReason is BlockReason.InCooldown)
    }

    @Test
    fun totpVerifierSupportsThreeTiersAndPreventsReplay() {
        val secret = "JBSWY3DPEHPK3PXP"
        val now = 1_763_342_400L
        val consumed = mutableSetOf<String>()

        val code20 = TotpExtensionVerifier.generateCode(secret, 20, now)
        val result = TotpExtensionVerifier.verifyCode(secret, code20, now + 60, consumed)
        assertNotNull(result)
        assertEquals(20, result!!.first)

        consumed.add(result.second)
        val replay = TotpExtensionVerifier.verifyCode(secret, code20, now + 65, consumed)
        assertNull(replay)
    }
}
