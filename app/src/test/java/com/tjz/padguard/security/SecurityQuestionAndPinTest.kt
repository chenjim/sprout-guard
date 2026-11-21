package com.tjz.padguard.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityQuestionAndPinTest {

    @Test
    fun pin6ValidationEnforcesExactSixDigitsAndConfirmation() {
        assertNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.PIN6, "258096", "258096"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.PIN6, "258096", "258097"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.PIN6, "1234", "1234"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.PIN6, "12ab56", "12ab56"))
    }

    @Test
    fun customPasswordValidationSupportsAlphanumericAndRequiresConfirmation() {
        assertNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.CUSTOM, "Mom#2026", "Mom#2026"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.CUSTOM, "Mom#2026", "Mom#2025"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.CUSTOM, "abc", "abc"))
        assertNotNull(SecurityQuestionManager.validatePinCandidate(PinInputMode.CUSTOM, "abc def", "abc def"))
    }

    @Test
    fun securityQuestionsHashAndVerifyIgnoringSpacesAndCase() {
        assertTrue(SecurityQuestionManager.PRESET_QUESTIONS.size >= 6)
        val q1 = SecurityQuestionManager.PRESET_QUESTIONS[0]
        val q2 = SecurityQuestionManager.PRESET_QUESTIONS[2]

        val stored = listOf(
            SecurityQuestionManager.createEntry(q1.id, q1.question, "王 建国"),
            SecurityQuestionManager.createEntry(q2.id, q2.question, "Nokia 3310")
        )

        assertFalse(stored[0].answerHash.contains("王"))
        assertFalse(stored[1].answerHash.contains("nokia", ignoreCase = true))

        assertTrue(SecurityQuestionManager.verifyAnswers(stored, listOf("王建国", "nokia3310")))
        assertFalse(SecurityQuestionManager.verifyAnswers(stored, listOf("李建国", "nokia3310")))
        assertFalse(SecurityQuestionManager.verifyAnswers(stored, listOf("王建国")))
    }

    @Test
    fun pinModeFallbackDefaultsToPin6() {
        assertEquals(PinInputMode.PIN6, PinInputMode.fromName(null))
        assertEquals(PinInputMode.CUSTOM, PinInputMode.fromName("CUSTOM"))
    }
}
