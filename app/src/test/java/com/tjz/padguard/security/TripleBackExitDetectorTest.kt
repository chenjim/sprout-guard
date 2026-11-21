package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Test

class TripleBackExitDetectorTest {

    @Test
    fun tripleBackTriggersHintOnSecondAndExitOnThirdWithinWindow() {
        val d = TripleBackExitDetector(windowMs = 2500L)
        assertEquals(TripleBackExitDetector.Outcome.NONE, d.onBackPressed(1000L))
        assertEquals(TripleBackExitDetector.Outcome.SHOW_HINT, d.onBackPressed(1800L))
        assertEquals(TripleBackExitDetector.Outcome.TRIGGER_EXIT, d.onBackPressed(2600L))
        assertEquals(TripleBackExitDetector.Outcome.NONE, d.onBackPressed(3000L))
    }

    @Test
    fun gapExceedingWindowResetsCounter() {
        val d = TripleBackExitDetector(windowMs = 2500L)
        assertEquals(TripleBackExitDetector.Outcome.NONE, d.onBackPressed(1000L))
        assertEquals(TripleBackExitDetector.Outcome.SHOW_HINT, d.onBackPressed(2000L))
        assertEquals(TripleBackExitDetector.Outcome.NONE, d.onBackPressed(5000L))
        assertEquals(TripleBackExitDetector.Outcome.SHOW_HINT, d.onBackPressed(5500L))
    }
}
