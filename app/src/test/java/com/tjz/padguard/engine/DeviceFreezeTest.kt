package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceFreezeTest {

    @Test
    fun deviceFreezeBlocksAllAppsIncludingStudyAndBonus() {
        val allowedEval = AppEvaluation(
            updatedState = AppRuntimeState(
                packageName = "com.study.app",
                dateKey = "2026-11-21",
                bonusGraceUntilEpochSec = 9_999_999_999L
            ),
            isAllowedNow = true,
            blockReason = null,
            effectiveRemainingSec = null,
            shouldWarnHeadsUp = false,
            justTriggeredFuse = false,
            isUnlimitedAndFree = true
        )

        val frozenFg = SessionStateMachine.applyDeviceFreezeCap(
            eval = allowedEval,
            deviceFrozen = true,
            isForegroundTick = true
        )
        assertFalse(frozenFg.isAllowedNow)
        assertEquals(BlockReason.DeviceFrozen, frozenFg.blockReason)
        assertEquals(0, frozenFg.effectiveRemainingSec)
        assertTrue(frozenFg.justTriggeredFuse)
        assertFalse(frozenFg.isUnlimitedAndFree)

        val unfrozen = SessionStateMachine.applyDeviceFreezeCap(
            eval = allowedEval,
            deviceFrozen = false,
            isForegroundTick = true
        )
        assertTrue(unfrozen.isAllowedNow)
        assertNull(unfrozen.blockReason)
    }
}
