package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class TemporaryBonusExpiryAndSetTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 26)
    private val nowBase: Long = 1_798_293_600L // 2026-12-26 14:00:00
    private val nextMidnight: Long = nowBase + 10 * 3600L // 2026-12-27 00:00:00

    @Test
    fun grantBonus_defaultBuffer30Min_setsExpiryToNowPlusGrantPlus30Min() {
        val updated = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 30,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false
        )
        val st = updated.getValue("com.xingin.xhs")
        assertEquals(30 * 60, st.bonusRemainingSec)
        assertEquals(nowBase + 60 * 60L, st.bonusGraceUntilEpochSec)
    }

    @Test
    fun grantBonus_unlimitedBuffer0_capsAtNextMidnightPlus30Min() {
        val updated = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 30,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false,
            expiryBufferMinutes = TemporaryBonusPolicy.BONUS_EXPIRY_BUFFER_UNLIMITED
        )
        val st = updated.getValue("com.xingin.xhs")
        assertEquals(30 * 60, st.bonusRemainingSec)
        assertEquals(nextMidnight + 30 * 60L, st.bonusGraceUntilEpochSec)
    }

    @Test
    fun leftoverBonus_expiresSilentlyWhenIdleWithoutForcingCooldown() {
        val granted = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 30,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false,
            expiryBufferMinutes = 30
        ).getValue("com.xingin.xhs").copy(
            // 孩子用了 27 分钟，还剩 3 分钟就切回桌面
            bonusRemainingSec = 3 * 60
        )

        // 到达有效期（15:00）后在桌面闲置刷新：应静默清零且不写入惩罚冷却
        val afterExpiry = nowBase + 60 * 60L
        val normalized = TemporaryBonusPolicy.normalizeBonusStateAcrossDay(
            raw = granted,
            today = today,
            nowEpochSec = afterExpiry
        )
        assertEquals(0, normalized.bonusRemainingSec)
        assertEquals(0L, normalized.bonusGraceUntilEpochSec)
        assertEquals(0L, normalized.cooldownUntilEpochSec)
        assertEquals(0, normalized.effectiveBonusRemainingSec(afterExpiry))
    }

    @Test
    fun delayedUseBeforeExpiry_clampsEffectiveRemainingAndBlocksAtDeadline() {
        val granted = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 30,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            excludeFromShared = false,
            deviceFrozen = false,
            expiryBufferMinutes = 30
        ).getValue("com.xingin.xhs")

        // 14:50 才打开，距离 15:00 有效期只剩 10 分钟 -> 有效剩余应被收紧至 600 秒
        val at1450 = nowBase + 50 * 60L
        assertEquals(10 * 60, granted.effectiveBonusRemainingSec(at1450))

        // 15:00 到期瞬间在前台 -> 自动失效并落回常规限额拦截（日限已满）
        val exhaustedRule = ScheduleRule(
            singleSessionLimitSec = 15 * 60,
            cooldownSec = 10 * 60,
            dailyQuotaSec = 30 * 60
        )
        val at1500 = nowBase + 60 * 60L
        val eval = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = exhaustedRule,
            rawState = granted.copy(todayUsedSec = 30 * 60),
            appBonusGraceUntilEpochSec = granted.bonusGraceUntilEpochSec,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = at1500,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertFalse(eval.isAllowedNow)
        assertEquals(BlockReason.DailyQuotaExhausted(30 * 60), eval.blockReason)
    }

    @Test
    fun applyExactBonusRemaining_overwritesUpDownAndRevokesCleanly() {
        val initial = mapOf(
            "com.xingin.xhs" to AppRuntimeState(
                packageName = "com.xingin.xhs",
                dateKey = today.toString(),
                todayUsedSec = 20 * 60,
                bonusRemainingSec = 3 * 60,
                bonusGrantedTotalSec = 30 * 60,
                bonusGrantEpochSec = nowBase - 1800L,
                bonusGraceUntilEpochSec = nowBase + 1800L
            )
        )

        // 从 3 分钟直接设为 7 分钟（缓冲 30 分 -> 有效期 now + 37 分）
        val set7 = TemporaryBonusPolicy.applyExactBonusRemaining(
            states = initial,
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 7,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            expiryBufferMinutes = 30
        )
        val st7 = set7.getValue("com.xingin.xhs")
        assertEquals(7 * 60, st7.bonusRemainingSec)
        assertEquals(7 * 60, st7.bonusGrantedTotalSec)
        assertEquals(nowBase + 37 * 60L, st7.bonusGraceUntilEpochSec)

        // 从 7 分钟缩短为 2 分钟
        val set2 = TemporaryBonusPolicy.applyExactBonusRemaining(
            states = set7,
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 2,
            nowEpochSec = nowBase + 60L,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            expiryBufferMinutes = 15
        )
        val st2 = set2.getValue("com.xingin.xhs")
        assertEquals(2 * 60, st2.bonusRemainingSec)
        assertEquals(nowBase + 60L + 17 * 60L, st2.bonusGraceUntilEpochSec)

        // 设为 0 立即清零收回，保留今日已用时长
        val revoked = TemporaryBonusPolicy.applyExactBonusRemaining(
            states = set2,
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 0,
            nowEpochSec = nowBase + 120L,
            today = today,
            nextMidnightEpochSec = nextMidnight
        ).getValue("com.xingin.xhs")
        assertEquals(0, revoked.bonusRemainingSec)
        assertEquals(0L, revoked.bonusGraceUntilEpochSec)
        assertEquals(20 * 60, revoked.todayUsedSec)
    }

    @Test
    fun applyExactBonusRemaining_respectsDeviceFrozenOnGrantButAllowsRevoke() {
        val initial = mapOf(
            "com.xingin.xhs" to AppRuntimeState(
                packageName = "com.xingin.xhs",
                dateKey = today.toString(),
                bonusRemainingSec = 5 * 60,
                bonusGraceUntilEpochSec = nowBase + 1800L
            )
        )
        val blockedGrant = TemporaryBonusPolicy.applyExactBonusRemaining(
            states = initial,
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 10,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            deviceFrozen = true
        )
        assertEquals(5 * 60, blockedGrant.getValue("com.xingin.xhs").bonusRemainingSec)

        val allowedRevoke = TemporaryBonusPolicy.applyExactBonusRemaining(
            states = initial,
            packageName = "com.xingin.xhs",
            stateKey = "com.xingin.xhs",
            minutes = 0,
            nowEpochSec = nowBase,
            today = today,
            nextMidnightEpochSec = nextMidnight,
            deviceFrozen = true
        )
        assertTrue(allowedRevoke.getValue("com.xingin.xhs").bonusRemainingSec == 0)
    }
}
