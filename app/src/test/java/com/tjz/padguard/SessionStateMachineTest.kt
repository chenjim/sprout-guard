package com.tjz.padguard

import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.policy.SpecialScenario
import com.tjz.padguard.security.TotpAction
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
        policyMode = AppPolicyInheritance.CUSTOM_STANDALONE,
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
    fun sleepWindowBlocksCrossMidnightAndSingleBonusTokenOverridesAll() {
        val today = LocalDate.of(2026, 11, 20)
        val sleep = SleepScheduleConfig(
            enabled = true,
            startMinuteOfDay = 23 * 60,
            endMinuteOfDay = 9 * 60,
            applyToUnlimitedApps = true
        )
        val now = 1_763_650_800L
        val exhaustedState = AppRuntimeState(
            packageName = "tv.danmaku.bili",
            dateKey = today.toString(),
            todayUsedSec = 3600,
            cooldownUntilEpochSec = now + 1200
        )
        val schedule = ScheduleRule(900, 1500, 300, 1800)

        // 23:30 处于睡眠时段：直接拦截为 SleepTime
        val blockedSleep = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = schedule,
            rawState = exhaustedState,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = sleep,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now,
            today = today,
            minuteOfDay = 23 * 60 + 30,
            isForegroundTick = false,
            deltaSec = 0
        )
        assertFalse(blockedSleep.isAllowedNow)
        assertTrue(blockedSleep.blockReason is BlockReason.SleepTime)

        // 只需 1 个单次加时令牌（appBonusGraceUntilEpochSec > now），同时绕过睡眠 + 冷却 + 当日额度耗尽！
        val unlockedWithOneToken = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = schedule,
            rawState = exhaustedState,
            appBonusGraceUntilEpochSec = now + 900,
            sleepSchedule = sleep,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now,
            today = today,
            minuteOfDay = 23 * 60 + 30,
            isForegroundTick = true,
            deltaSec = 1
        )
        assertTrue(unlockedWithOneToken.isAllowedNow)
        assertEquals(900, unlockedWithOneToken.effectiveRemainingSec)
    }

    @Test
    fun categoryMultiScenariosAndGameSessionOverrideWorkCleanly() {
        val rewardCat = CategoryConfig.defaults().first { it.id == CategoryConfig.ID_REWARD }
        val gameRule = AppRule(
            packageName = "com.example.game",
            appLabel = "益智游戏",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_REWARD,
            policyMode = AppPolicyInheritance.OVERRIDE_SESSION_ONLY,
            singleSessionLimitSec = 20 * 60,
            cooldownSec = 30 * 60
        )
        val friday = LocalDate.of(2026, 11, 20)

        // 节假日居家：继承分类 120 分钟总限，同时保留本游戏的 20分/休30分 单次覆盖
        val holidayEff = gameRule.resolveEffectiveRule(rewardCat, SpecialScenario.ID_HOLIDAY, friday, null)
        assertEquals(20 * 60, holidayEff.singleSessionLimitSec)
        assertEquals(30 * 60, holidayEff.cooldownSec)
        assertEquals(120 * 60, holidayEff.dailyQuotaSec)

        // 出行旅游：单次 20分/休30分 依然生效，但总时长不限 (0)
        val travelEff = gameRule.resolveEffectiveRule(rewardCat, SpecialScenario.ID_TRAVEL, friday, null)
        assertEquals(20 * 60, travelEff.singleSessionLimitSec)
        assertEquals(0, travelEff.dailyQuotaSec)

        // 远程令牌临时把今日娱乐总限设为 90 分钟
        val remoteOvEff = gameRule.resolveEffectiveRule(rewardCat, SpecialScenario.ACTIVE_AUTO, friday, 90 * 60)
        assertEquals(90 * 60, remoteOvEff.dailyQuotaSec)
    }

    @Test
    fun unlimitedOnlineClassHasZeroWarningsAndZeroCooldown() {
        val today = LocalDate.of(2026, 11, 20)
        val now = 1_763_620_000L
        val state = AppRuntimeState("com.class.app", today.toString())
        val eval = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule.unlimited(),
            rawState = state,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = true, startMinuteOfDay = 23 * 60, endMinuteOfDay = 9 * 60),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = true,
            deltaSec = 3600
        )
        assertTrue(eval.isAllowedNow)
        assertTrue(eval.isUnlimitedAndFree)
        assertNull(eval.effectiveRemainingSec)
        assertFalse(eval.shouldWarnHeadsUp)
        assertFalse(eval.justTriggeredFuse)
    }

    @Test
    fun totpVerifierSupportsBonusAndRemotePolicyActionsWithReplayProtection() {
        val secret = "JBSWY3DPEHPK3PXP"
        val now = 1_763_342_400L
        val consumed = mutableSetOf<String>()

        // 1. 兼容旧版 20 分钟加时口令
        val code20 = TotpExtensionVerifier.generateCode(secret, 20, now)
        val result = TotpExtensionVerifier.verifyCode(secret, code20, now + 60, consumed)
        assertNotNull(result)
        assertEquals(20, result!!.first)

        consumed.add(result.second)
        assertNull(TotpExtensionVerifier.verifyCode(secret, code20, now + 65, consumed))

        // 2. 新增离线远程指令口令：临时关闭睡眠、节假日情景、今日娱乐总限 2 小时
        val sleepCode = TotpExtensionVerifier.generateCodeForAction(secret, TotpAction.BypassSleepOnce, now)
        val sleepRes = TotpExtensionVerifier.verifyActionCode(secret, sleepCode, now + 30, consumed)
        assertEquals(TotpAction.BypassSleepOnce, sleepRes?.first)
        consumed.add(sleepRes!!.second)
        assertNull(TotpExtensionVerifier.verifyActionCode(secret, sleepCode, now + 35, consumed))

        val quota120Code = TotpExtensionVerifier.generateCodeForAction(secret, TotpAction.RewardDailyQuota(120), now)
        val quotaRes = TotpExtensionVerifier.verifyActionCode(secret, quota120Code, now + 40, consumed)
        assertEquals(TotpAction.RewardDailyQuota(120), quotaRes?.first)

        val exitFocusCode = TotpExtensionVerifier.generateCodeForAction(secret, TotpAction.ExitSingleAppFocus, now)
        val exitFocusRes = TotpExtensionVerifier.verifyActionCode(secret, exitFocusCode, now + 45, consumed)
        assertEquals(TotpAction.ExitSingleAppFocus, exitFocusRes?.first)
    }
}
