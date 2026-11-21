package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentSessionGuardTest {

    @Test
    fun idleTimeoutTriggersAtExactFiveMinutes() {
        val start = 10_000L
        val fiveMin = ParentSessionGuard.DEFAULT_IDLE_TIMEOUT_MS
        assertEquals(300_000L, fiveMin)

        assertFalse(ParentSessionGuard.isIdleTimedOut(start, start + fiveMin - 1L))
        assertTrue(ParentSessionGuard.isIdleTimedOut(start, start + fiveMin))
        assertTrue(ParentSessionGuard.isIdleTimedOut(start, start + fiveMin + 60_000L))
    }

    @Test
    fun remainingIdleMsDecreasesAndClampsAtZero() {
        val start = 50_000L
        assertEquals(240_000L, ParentSessionGuard.remainingIdleMs(start, start + 60_000L))
        assertEquals(0L, ParentSessionGuard.remainingIdleMs(start, start + 400_000L))
    }
}
