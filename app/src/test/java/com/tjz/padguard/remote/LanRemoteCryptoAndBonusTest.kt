package com.tjz.padguard.remote

import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.security.TotpExtensionVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class LanRemoteCryptoAndBonusTest {

    @Test
    fun challengeResponseAndE2eeRoundTripSucceedsAndRejectsTampering() {
        val salt = TotpExtensionVerifier.generateSaltHex()
        val pinHash = TotpExtensionVerifier.hashPin("246810", salt)
        val nonce = LanRemoteCrypto.randomHex(16)
        val secret = "ABCD2345EFGH6789"

        val proof = LanRemoteCrypto.computeLoginProof(pinHash, nonce, secret)
        val expected = LanRemoteCrypto.computeLoginProof(pinHash, nonce, secret)
        assertTrue(LanRemoteCrypto.constantTimeEquals(proof, expected))

        val sessionKey = LanRemoteCrypto.deriveSessionKey(pinHash, nonce, secret)
        val plain = """{"action":"grant_bonus","packageName":"com.xingin.xhs","minutes":20,"excludeShared":true}"""
        val env = LanRemoteCrypto.encrypt(sessionKey, plain, seq = 1L)

        val decrypted = LanRemoteCrypto.decrypt(sessionKey, env)
        assertEquals(plain, decrypted)

        // 篡改密文或序号必须校验失败
        assertNull(LanRemoteCrypto.decrypt(sessionKey, env.copy(seq = 2L)))
        assertNull(LanRemoteCrypto.decrypt(sessionKey, env.copy(ctHex = env.ctHex.reversed())))
    }

    @Test
    fun temporaryBonusWithExcludeSharedDoesNotConsumeSharedDailyQuota() {
        val today = LocalDate.of(2026, 11, 21)
        val now = 1_763_700_000L
        val schedule = ScheduleRule(
            singleSessionLimitSec = 15 * 60,
            cooldownSec = 25 * 60,
            mergeWindowSec = 300,
            dailyQuotaSec = 30 * 60
        )
        // 共享分类今日已用满 30 分钟
        val sharedState = AppRuntimeState(
            packageName = AppRuntimeState.categoryStateKey("REWARD"),
            dateKey = today.toString(),
            todayUsedSec = 30 * 60
        )
        val bonusUntil = now + 20 * 60L

        // 开启「不计入共享时间」：放行且 60 秒后共享分类 todayUsedSec 仍保持 1800 秒不涨
        val evalExcluded = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = schedule,
            rawState = sharedState,
            appBonusGraceUntilEpochSec = bonusUntil,
            appBonusExcludeSharedUntilEpochSec = bonusUntil,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = true,
            deltaSec = 60
        )
        assertTrue(evalExcluded.isAllowedNow)
        assertEquals(30 * 60, evalExcluded.updatedState.todayUsedSec)
        assertNotNull(evalExcluded.effectiveRemainingSec)

        // 不勾选「不计入共享时间」：放行且正常累加 todayUsedSec
        val evalCounted = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = schedule,
            rawState = sharedState,
            appBonusGraceUntilEpochSec = bonusUntil,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = true,
            deltaSec = 60
        )
        assertTrue(evalCounted.isAllowedNow)
        assertEquals(30 * 60 + 60, evalCounted.updatedState.todayUsedSec)
    }
}
