package com.tjz.padguard

import com.tjz.padguard.audit.CrashLogRecord
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.engine.AppEvaluation
import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.QuotaPoolConfig
import com.tjz.padguard.security.VolumeComboEscapeDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaPoolAndHardeningTest {

    @Test
    fun sharedPoolCap_blocksWhenCombinedVideoAndGameReachPoolLimit() {
        val baseState = AppRuntimeState("pkg.game", "2026-11-21", todayUsedSec = 15 * 60)
        // 游戏自身还剩 5 分钟，但视频(25分) + 游戏(15分) = 40 分钟，已触及「娱乐总池 40 分钟」上限
        val baseEval = AppEvaluation(
            updatedState = baseState,
            isAllowedNow = true,
            effectiveRemainingSec = 5 * 60
        )
        val capped = SessionStateMachine.applySharedPoolCap(
            eval = baseEval,
            poolName = "娱乐总池",
            poolDailyLimitSec = 40 * 60,
            poolUsedSec = 40 * 60,
            hasActiveBonusGrace = false,
            isForegroundTick = true
        )
        assertFalse(capped.isAllowedNow)
        assertTrue(capped.blockReason is BlockReason.SharedPoolExhausted)
        val reason = capped.blockReason as BlockReason.SharedPoolExhausted
        assertEquals("娱乐总池", reason.poolName)
        assertEquals(40 * 60, reason.limitSec)
        assertTrue(capped.justTriggeredFuse)
    }

    @Test
    fun sharedPoolCap_tightensRemainingAndTriggersHeadsUpWarning() {
        val baseState = AppRuntimeState("pkg.game", "2026-11-21", todayUsedSec = 10 * 60)
        // 游戏自身还剩 10 分钟，但总池只剩 45 秒 → 剩余时长应收紧至 45 秒并触发提前提醒
        val baseEval = AppEvaluation(
            updatedState = baseState,
            isAllowedNow = true,
            effectiveRemainingSec = 10 * 60
        )
        val capped = SessionStateMachine.applySharedPoolCap(
            eval = baseEval,
            poolName = "娱乐总池",
            poolDailyLimitSec = 40 * 60,
            poolUsedSec = 40 * 60 - 45,
            hasActiveBonusGrace = false,
            isForegroundTick = true,
            warningLeadSec = 60
        )
        assertTrue(capped.isAllowedNow)
        assertEquals(45, capped.effectiveRemainingSec)
        assertTrue(capped.shouldWarnHeadsUp)
        assertTrue(capped.updatedState.warnedInCurrentSession)
    }

    @Test
    fun sharedPoolCap_bypassedDuringBonusGrace() {
        val baseState = AppRuntimeState("pkg.game", "2026-11-21", todayUsedSec = 20 * 60)
        val baseEval = AppEvaluation(
            updatedState = baseState,
            isAllowedNow = true,
            effectiveRemainingSec = 15 * 60
        )
        val capped = SessionStateMachine.applySharedPoolCap(
            eval = baseEval,
            poolName = "娱乐总池",
            poolDailyLimitSec = 40 * 60,
            poolUsedSec = 50 * 60,
            hasActiveBonusGrace = true,
            isForegroundTick = true
        )
        assertTrue(capped.isAllowedNow)
        assertEquals(15 * 60, capped.effectiveRemainingSec)
    }

    @Test
    fun sharedPoolCap_zeroLimitOrAlreadyBlockedLeavesEvalUntouched() {
        val baseState = AppRuntimeState("pkg.video", "2026-11-21", todayUsedSec = 10 * 60)
        val unlimitedPool = AppEvaluation(
            updatedState = baseState,
            isAllowedNow = true,
            effectiveRemainingSec = 20 * 60
        )
        val untouched = SessionStateMachine.applySharedPoolCap(
            eval = unlimitedPool,
            poolName = "未设限池",
            poolDailyLimitSec = 0,
            poolUsedSec = 30 * 60,
            hasActiveBonusGrace = false,
            isForegroundTick = true
        )
        assertTrue(untouched.isAllowedNow)
        assertEquals(20 * 60, untouched.effectiveRemainingSec)

        val alreadyBlocked = AppEvaluation(
            updatedState = baseState,
            isAllowedNow = false,
            blockReason = BlockReason.InCooldown(600)
        )
        val stillCooldown = SessionStateMachine.applySharedPoolCap(
            eval = alreadyBlocked,
            poolName = "娱乐总池",
            poolDailyLimitSec = 40 * 60,
            poolUsedSec = 40 * 60,
            hasActiveBonusGrace = false,
            isForegroundTick = true
        )
        assertFalse(stillCooldown.isAllowedNow)
        assertTrue(stillCooldown.blockReason is BlockReason.InCooldown)
    }

    @Test
    fun crashLogStore_truncatesLongStacksAndLimitsRecordCount() {
        val hugeStack = "A".repeat(5000)
        val truncated = CrashLogStore.truncateStackTrace(hugeStack, maxChars = 1000)
        assertTrue(truncated.length < 1100)
        assertTrue(truncated.contains("truncated 4000 chars"))

        val many = (1..50).map { i ->
            CrashLogRecord("2026-11-21 12:00:$i", "FATAL", "v3.10.0", "Pad", "main", "Err #$i", "stack")
        }
        val trimmed = CrashLogStore.trimRecords(many, maxCount = 30)
        assertEquals(30, trimmed.size)
        val exported = CrashLogStore.formatRecordsForExport(trimmed)
        assertTrue(exported.contains("共 30 条"))
        assertTrue(exported.contains("Err #1"))
    }

    @Test
    fun volumeComboEscapeDetector_requiresBothKeysHeldForFullFiveSeconds() {
        val detector = VolumeComboEscapeDetector(holdDurationMs = 5000L)
        // 单按音量上 6 秒绝不触发
        assertFalse(detector.onKeyDown(isVolumeUp = true, isVolumeDown = false, nowMs = 1000L))
        assertFalse(detector.checkTimerElapsed(nowMs = 7000L))
        detector.onKeyUp(isVolumeUp = true, isVolumeDown = false)

        // 双键同时按下但 4.9 秒时松手：不触发
        assertFalse(detector.onKeyDown(isVolumeUp = true, isVolumeDown = false, nowMs = 10_000L))
        assertFalse(detector.onKeyDown(isVolumeUp = false, isVolumeDown = true, nowMs = 10_100L))
        assertFalse(detector.checkTimerElapsed(nowMs = 15_000L))
        detector.onKeyUp(isVolumeUp = false, isVolumeDown = true)
        assertFalse(detector.checkTimerElapsed(nowMs = 20_000L))

        // 双键同时持续按满 5 秒：精准触发一次
        assertFalse(detector.onKeyDown(isVolumeUp = true, isVolumeDown = false, nowMs = 30_000L))
        assertFalse(detector.onKeyDown(isVolumeUp = false, isVolumeDown = true, nowMs = 30_200L))
        assertTrue(detector.checkTimerElapsed(nowMs = 35_200L))
        // 同一次按住不重复触发
        assertFalse(detector.checkTimerElapsed(nowMs = 36_000L))
    }
}
