package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.GuardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionDependencyAndRelockTest {

    @Test
    fun legacyTempDesktopKeepGuardFallsBackSafelyToLocked() {
        assertEquals(GuardMode.LOCKED, GuardMode.fromName("TEMP_DESKTOP_KEEP_GUARD"))
        assertEquals(GuardMode.TEMP_DESKTOP_UNLOCKED, GuardMode.fromName("TEMP_DESKTOP_UNLOCKED"))
        assertEquals(GuardMode.PERMANENT_UNLOCKED, GuardMode.fromName("PERMANENT_UNLOCKED"))
    }

    @Test
    fun companionDependencyResolvesPreferredParentAndFollowsParentAllowance() {
        val gemini = AppRule(
            packageName = "com.google.android.apps.bard",
            appLabel = "Gemini",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_STUDY
        )
        val duolingo = AppRule(
            packageName = "com.duolingo",
            appLabel = "Duolingo",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_STUDY
        )
        val googleCompanion = AppRule(
            packageName = "com.google.android.googlequicksearchbox",
            appLabel = "Google",
            allowedInLauncher = false,
            hiddenFromLauncher = true,
            categoryId = CategoryConfig.ID_STUDY,
            companionParentPackages = listOf(gemini.packageName, duolingo.packageName)
        )
        val rules = mapOf(
            gemini.packageName to gemini,
            duolingo.packageName to duolingo,
            googleCompanion.packageName to googleCompanion
        )

        assertTrue(googleCompanion.isCompanionDependency)
        assertFalse(gemini.isCompanionDependency)

        val preferred = CompanionDependencyPolicy.resolveEffectiveCompanionParent(
            companionPkg = googleCompanion.packageName,
            preferredParentPkg = duolingo.packageName,
            rules = rules
        )
        assertEquals(duolingo.packageName, preferred?.packageName)

        val (allow1, suspend1) = CompanionDependencyPolicy.partitionCompanionPackages(
            rules = rules,
            allowedParentPackages = setOf(gemini.packageName)
        )
        assertTrue(googleCompanion.packageName in allow1)
        assertTrue(suspend1.isEmpty())

        val (allow2, suspend2) = CompanionDependencyPolicy.partitionCompanionPackages(
            rules = rules,
            allowedParentPackages = emptySet()
        )
        assertTrue(allow2.isEmpty())
        assertTrue(googleCompanion.packageName in suspend2)
    }

    @Test
    fun companionDependencyInactiveWhenParentRemovedFromLauncher() {
        val removedParent = AppRule(
            packageName = "com.google.android.apps.bard",
            appLabel = "Gemini",
            allowedInLauncher = false
        )
        val googleCompanion = AppRule(
            packageName = "com.google.android.googlequicksearchbox",
            appLabel = "Google",
            allowedInLauncher = false,
            hiddenFromLauncher = true,
            companionParentPackages = listOf(removedParent.packageName)
        )
        val rules = mapOf(
            removedParent.packageName to removedParent,
            googleCompanion.packageName to googleCompanion
        )
        assertNull(
            CompanionDependencyPolicy.resolveEffectiveCompanionParent(
                companionPkg = googleCompanion.packageName,
                preferredParentPkg = removedParent.packageName,
                rules = rules
            )
        )
    }

    @Test
    fun forceStopGuardNeverKillsSelfOrProtectedSystemPackages() {
        val own = "com.tjz.padguard"
        val protectedSet = setOf("com.android.systemui", "com.miui.securityinputmethod", "com.android.phone")
        assertFalse(CompanionDependencyPolicy.isSafeToForceStop(own, own, protectedSet))
        assertFalse(CompanionDependencyPolicy.isSafeToForceStop("android", own, protectedSet))
        assertFalse(CompanionDependencyPolicy.isSafeToForceStop("com.android.systemui", own, protectedSet))
        assertFalse(CompanionDependencyPolicy.isSafeToForceStop("   ", own, protectedSet))
        assertTrue(CompanionDependencyPolicy.isSafeToForceStop("tv.danmaku.bili", own, protectedSet))
    }
}
