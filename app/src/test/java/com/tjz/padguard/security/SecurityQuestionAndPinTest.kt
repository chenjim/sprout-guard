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
    fun securityQuestionsEnforceMinLengthFourAndEscalatingLockout() {
        assertTrue(SecurityQuestionManager.PRESET_QUESTIONS.size >= 6)
        assertEquals(4, SecurityQuestionManager.MIN_ANSWER_LENGTH)
        assertTrue(SecurityQuestionManager.normalizeAnswer("王 建").length < SecurityQuestionManager.MIN_ANSWER_LENGTH)

        val q1 = SecurityQuestionManager.PRESET_QUESTIONS[0]
        val stored = listOf(
            SecurityQuestionManager.createEntry(q1.id, q1.question, "王 建国老师"),
            SecurityQuestionManager.createEntry(
                SecurityQuestionManager.CUSTOM_QUESTION_PREFIX + "1",
                "外婆老家门牌号与街道名是什么？",
                "Nokia 3310"
            )
        )

        assertFalse(stored[0].answerHash.contains("王"))
        assertFalse(stored[1].answerHash.contains("nokia", ignoreCase = true))

        assertTrue(SecurityQuestionManager.verifyAnswers(stored, listOf("王建国老师", "nokia3310")))
        assertFalse(SecurityQuestionManager.verifyAnswers(stored, listOf("李建国老师", "nokia3310")))
        assertFalse(SecurityQuestionManager.verifyAnswers(stored, listOf("王建国老师")))

        // 阶梯退避冷却：第 1 轮连错锁 5 分钟，第 2 轮起锁 30 分钟
        assertEquals(300L, SecurityQuestionManager.computeEscalatingLockoutSeconds(1))
        assertEquals(1800L, SecurityQuestionManager.computeEscalatingLockoutSeconds(2))
        assertEquals(1800L, SecurityQuestionManager.computeEscalatingLockoutSeconds(5))
    }

    @Test
    fun pinModeFallbackDefaultsToPin6() {
        assertEquals(PinInputMode.PIN6, PinInputMode.fromName(null))
        assertEquals(PinInputMode.CUSTOM, PinInputMode.fromName("CUSTOM"))
    }
}
