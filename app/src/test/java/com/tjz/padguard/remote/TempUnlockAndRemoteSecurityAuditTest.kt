package com.tjz.padguard.remote

import com.tjz.padguard.engine.BlockReason
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.engine.TemporaryBonusPolicy
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class TempUnlockAndRemoteSecurityAuditTest {

    @Test
    fun remoteGuardModePolicyBlocksPermanentUnlockEscalation() {
        assertTrue(RemoteAccessPolicy.isAllowedRemoteGuardMode(GuardMode.LOCKED))
        assertTrue(RemoteAccessPolicy.isAllowedRemoteGuardMode(GuardMode.TEMP_DESKTOP_UNLOCKED))
        assertTrue(RemoteAccessPolicy.isAllowedRemoteGuardMode(GuardMode.TEMP_DESKTOP_KEEP_GUARD))
        assertFalse(RemoteAccessPolicy.isAllowedRemoteGuardMode(GuardMode.PERMANENT_UNLOCKED))
    }

    @Test
    fun remoteTargetValidationBlocksSystemSettingsSelfNonAllowlistedAndFrozenDevice() {
        val selfPkg = "com.tjz.padguard"
        val rules = mapOf(
            "tv.danmaku.bili" to AppRule(
                packageName = "tv.danmaku.bili",
                appLabel = "哔哩哔哩",
                allowedInLauncher = true,
                categoryId = CategoryConfig.ID_REWARD
            ),
            "com.tencent.tmgp.sgame" to AppRule(
                packageName = "com.tencent.tmgp.sgame",
                appLabel = "王者荣耀",
                allowedInLauncher = false,
                categoryId = CategoryConfig.ID_REWARD
            ),
            "com.android.settings" to AppRule(
                packageName = "com.android.settings",
                appLabel = "设置",
                allowedInLauncher = true,
                categoryId = CategoryConfig.ID_TOOLS
            )
        )

        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(selfPkg, "tv.danmaku.bili", rules)
                is RemoteAccessPolicy.TargetValidation.Allowed
        )
        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(selfPkg, selfPkg, rules)
                is RemoteAccessPolicy.TargetValidation.Rejected
        )
        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(selfPkg, "com.android.settings", rules)
                is RemoteAccessPolicy.TargetValidation.Rejected
        )
        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(selfPkg, "com.tencent.tmgp.sgame", rules)
                is RemoteAccessPolicy.TargetValidation.Rejected
        )
        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(selfPkg, "com.unknown.unmanaged", rules)
                is RemoteAccessPolicy.TargetValidation.Rejected
        )
        assertTrue(
            RemoteAccessPolicy.validateRemoteTargetApp(
                selfPackageName = selfPkg,
                targetPackageName = "tv.danmaku.bili",
                rulesByPackage = rules,
                deviceFrozen = true,
                requireNotFrozen = true
            ) is RemoteAccessPolicy.TargetValidation.Rejected
        )
    }

    @Test
    fun pendingBonusLedgerEnforcesOneTimeConsumeExpiryAndSameAppDedup() {
        val now = 1_763_800_000L
        val (list1, req1) = PendingBonusRequestLedger.upsertRequest(
            existing = emptyList(),
            packageName = "tv.danmaku.bili",
            appLabel = "哔哩哔哩",
            requestedMinutes = 15,
            todayUsedMinutes = 20,
            nowEpochSec = now
        )
        assertEquals(1, list1.size)

        // 同一应用再次申请：覆盖旧单而不堆积
        val (list2, req2) = PendingBonusRequestLedger.upsertRequest(
            existing = list1,
            packageName = "tv.danmaku.bili",
            appLabel = "哔哩哔哩",
            requestedMinutes = 30,
            todayUsedMinutes = 22,
            nowEpochSec = now + 30
        )
        assertEquals(1, list2.size)
        assertFalse(req1.requestId == req2.requestId)
        assertEquals(30, req2.requestedMinutes)

        // JSON 持久化往返
        val rawJson = PendingBonusRequestLedger.toJsonArrayString(list2)
        val restored = PendingBonusRequestLedger.fromJsonArrayString(rawJson, now + 60)
        assertEquals(1, restored.size)
        assertEquals(req2.requestId, restored.first().requestId)

        // 首次按单号消费成功，二次重放消费必须失败
        val (afterConsume, matched) = PendingBonusRequestLedger.consume(restored, req2.requestId, now + 120)
        assertNotNull(matched)
        assertTrue(afterConsume.isEmpty())
        val (_, replayMatch) = PendingBonusRequestLedger.consume(afterConsume, req2.requestId, now + 121)
        assertNull(replayMatch)

        // 超过 15 分钟自动过期不可消费
        val (_, expiredMatch) = PendingBonusRequestLedger.consume(restored, req2.requestId, now + 30 + 901)
        assertNull(expiredMatch)
    }

    @Test
    fun ilinkNaturalCommandParsesQuickApproveAndReject() {
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("同意") is WeChatIlinkBotClient.ParsedCommand.ApprovePending)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("允许") is WeChatIlinkBotClient.ParsedCommand.ApprovePending)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("OK") is WeChatIlinkBotClient.ParsedCommand.ApprovePending)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("拒绝") is WeChatIlinkBotClient.ParsedCommand.RejectPending)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("不同意") is WeChatIlinkBotClient.ParsedCommand.RejectPending)
    }

    @Test
    fun temporaryBonusCapsInfiniteStackingBlocksCrossMidnightSleepAbuseAndClearsSharedCategorySession() {
        val day1 = LocalDate.of(2026, 11, 22)
        val day2 = day1.plusDays(1)
        val midnightEpoch = 1_763_827_200L // 00:00 of day2
        val tDaytime = midnightEpoch - 8 * 3600L // 16:00 of day1
        val catKey = AppRuntimeState.categoryStateKey(CategoryConfig.ID_REWARD)

        val initialStates = mapOf(
            catKey to AppRuntimeState(
                packageName = catKey,
                dateKey = day1.toString(),
                todayUsedSec = 1195,
                currentSessionUsedSec = 1195,
                cooldownUntilEpochSec = tDaytime + 1200L,
                warnedInCurrentSession = true
            )
        )

        // 1. 连续叠加 5 次 120 分钟加时：总豁免时长严格封顶在 now + 180 分钟，绝不无限累加
        var states = initialStates
        repeat(5) {
            states = TemporaryBonusPolicy.applyBoundedBonusGrant(
                states = states,
                packageName = "tv.danmaku.bili",
                stateKey = catKey,
                minutes = 120,
                nowEpochSec = tDaytime,
                today = day1,
                nextMidnightEpochSec = midnightEpoch,
                excludeFromShared = true,
                deviceFrozen = false
            )
        }
        val appState = states["tv.danmaku.bili"]!!
        assertEquals(tDaytime + TemporaryBonusPolicy.MAX_STACKED_BONUS_SEC, appState.bonusGraceUntilEpochSec)

        // 2. 共享分类键 __cat__video 的冷却与残留 currentSessionUsedSec 已同步清零（保留 todayUsedSec）
        val updatedCat = states[catKey]!!
        assertEquals(1195, updatedCat.todayUsedSec)
        assertEquals(0, updatedCat.currentSessionUsedSec)
        assertEquals(0L, updatedCat.cooldownUntilEpochSec)
        assertFalse(updatedCat.warnedInCurrentSession)

        // 3. 深夜 23:00 授予 180 分钟加时：自动封顶在次日 00:30，次日 01:30 睡眠保护正常生效拦截！
        val t2300 = midnightEpoch - 3600L
        val lateStates = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = "tv.danmaku.bili",
            stateKey = catKey,
            minutes = 180,
            nowEpochSec = t2300,
            today = day1,
            nextMidnightEpochSec = midnightEpoch,
            excludeFromShared = true,
            deviceFrozen = false
        )
        val lateBonusUntil = lateStates["tv.danmaku.bili"]!!.bonusGraceUntilEpochSec
        assertEquals(midnightEpoch + TemporaryBonusPolicy.MAX_CROSS_MIDNIGHT_CARRY_SEC, lateBonusUntil)

        val t0130 = midnightEpoch + 90 * 60L
        val sleepCfg = SleepScheduleConfig(enabled = true, startMinuteOfDay = 22 * 60 + 30, endMinuteOfDay = 7 * 60)
        val evalAt0130 = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule(1200, 1200, 300, 3600),
            rawState = AppRuntimeState(catKey, day1.toString(), todayUsedSec = 600),
            appBonusGraceUntilEpochSec = TemporaryBonusPolicy.normalizeBonusAcrossDay(
                stateDateKey = day1.toString(),
                today = day2,
                bonusUntilEpochSec = lateBonusUntil,
                nowEpochSec = t0130,
                todayStartEpochSec = midnightEpoch
            ),
            sleepSchedule = sleepCfg,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = t0130,
            today = day2,
            minuteOfDay = 90,
            isForegroundTick = true,
            deltaSec = 1
        )
        assertFalse(evalAt0130.isAllowedNow)
        assertTrue(evalAt0130.blockReason is BlockReason.SleepTime)
    }
}
