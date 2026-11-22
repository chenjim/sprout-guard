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
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.ApprovePending(15),
            WeChatIlinkBotClient.parseNaturalCommand("同意")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.ApprovePending(30),
            WeChatIlinkBotClient.parseNaturalCommand("同意 30")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.ApprovePending(10),
            WeChatIlinkBotClient.parseNaturalCommand("允许10分钟")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.ApprovePending(45),
            WeChatIlinkBotClient.parseNaturalCommand("OK 45")
        )
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("拒绝") is WeChatIlinkBotClient.ParsedCommand.RejectPending)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("不同意") is WeChatIlinkBotClient.ParsedCommand.RejectPending)
    }

    @Test
    fun consoleUrlNormalizesSiteRootToRemoteAndWxQuickTicketZeroLeaksMasterSecrets() {
        // 自定义域名或官网根目录必须自动归一到 /remote/，避免微信卡片点开进入官网介绍页
        assertEquals(
            "https://sprout.cqw.dpdns.org/remote/",
            MqttRemoteConfig.normalizeConsoleBaseUrl("https://sprout.cqw.dpdns.org")
        )
        assertEquals(
            "https://sprout.cqw.dpdns.org/remote/",
            WeChatOfficialPushClient.sanitizeConsoleUrl("https://sprout.cqw.dpdns.org/")
        )
        assertEquals(
            "https://altjz.gitlab.io/sprout-guard/remote/",
            WeChatOfficialPushClient.sanitizeConsoleUrl("https://altjz.gitlab.io/sprout-guard/")
        )
        assertEquals(
            "https://altjz.gitlab.io/sprout-guard/remote/",
            WeChatOfficialPushClient.sanitizeConsoleUrl("https://altjz.gitlab.io/pad-time-guard/")
        )

        val cfg = MqttRemoteConfig.createDefault().copy(
            consoleBaseUrl = "https://sprout.cqw.dpdns.org",
            remotePassphrase = "MySuperSecretPass99",
            e2eeKeyHex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )
        val (_, req) = PendingBonusRequestLedger.upsertRequest(
            existing = emptyList(),
            packageName = "tv.danmaku.bili",
            appLabel = "哔哩哔哩",
            todayUsedMinutes = 25,
            nowEpochSec = 1_763_800_000L
        )
        assertEquals(64, req.approvalKeyHex.length)

        val token = WxQuickApprovalTicket.encodeToken(cfg, req)
        val jumpUrl = WeChatOfficialPushClient.buildBonusApprovalJumpUrl(cfg.effectiveConsoleBaseUrl(), token)
        assertTrue(jumpUrl.startsWith("https://sprout.cqw.dpdns.org/remote/?wxreq="))
        // 严禁泄露长期密钥、channelKey、应用包名或应用名
        assertFalse(jumpUrl.contains("MySuperSecretPass99"))
        assertFalse(jumpUrl.contains(cfg.e2eeKeyHex))
        assertFalse(jumpUrl.contains(cfg.channelKey))
        assertFalse(jumpUrl.contains("tv.danmaku.bili"))
        assertFalse(jumpUrl.contains("哔哩哔哩"))

        val decodedRaw = String(java.util.Base64.getUrlDecoder().decode(token), Charsets.UTF_8)
        assertFalse(decodedRaw.contains(cfg.channelKey))
        assertFalse(decodedRaw.contains("tv.danmaku.bili"))
        assertFalse(decodedRaw.contains("哔哩哔哩"))

        val parsed = WxQuickApprovalTicket.decodeToken(jumpUrl)
        assertNotNull(parsed)
        assertEquals(MqttRemoteConfig.PRESET_EMQX_WSS, parsed!!.wssUrl)
        assertEquals(cfg.cmdTopic(), parsed.cmdTopic)
        assertEquals(cfg.respTopic(), parsed.respTopic)
        assertEquals(req.requestId, parsed.requestId)
        assertEquals(req.approvalKeyHex, parsed.approvalKeyHex)

        // 微信单次票据严禁越权调用其他远控指令
        assertTrue(RemoteAccessPolicy.isAllowedWxTicketAction("get_wx_bonus_request"))
        assertTrue(RemoteAccessPolicy.isAllowedWxTicketAction("approve_bonus_request"))
        assertTrue(RemoteAccessPolicy.isAllowedWxTicketAction("reject_bonus_request"))
        assertFalse(RemoteAccessPolicy.isAllowedWxTicketAction("get_status"))
        assertFalse(RemoteAccessPolicy.isAllowedWxTicketAction("set_guard_mode"))
        assertFalse(RemoteAccessPolicy.isAllowedWxTicketAction("set_device_freeze"))
        assertFalse(RemoteAccessPolicy.isAllowedWxTicketAction("grant_bonus"))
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

        // 1. 连续叠加 5 次 120 分钟加时：前台可用总秒数严格封顶在 180 分钟（10800 秒），绝不无限累加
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
        assertEquals(TemporaryBonusPolicy.MAX_STACKED_BONUS_SEC.toInt(), appState.bonusRemainingSec)
        assertEquals(TemporaryBonusPolicy.MAX_STACKED_BONUS_SEC.toInt(), appState.bonusExcludeSharedRemainingSec)
        assertEquals(midnightEpoch + TemporaryBonusPolicy.MAX_CROSS_MIDNIGHT_CARRY_SEC, appState.bonusGraceUntilEpochSec)

        // 2. 共享分类键 __cat__:REWARD 的残留 currentSessionUsedSec 已清零，但保留分类冷却以防同分类未获批应用（如抖音）搭便车免休息
        val updatedCat = states[catKey]!!
        assertEquals(1195, updatedCat.todayUsedSec)
        assertEquals(0, updatedCat.currentSessionUsedSec)
        assertEquals(tDaytime + 1200L, updatedCat.cooldownUntilEpochSec)
        assertFalse(updatedCat.warnedInCurrentSession)

        // 3. 深夜 23:00 授予 180 分钟加时：有效期封顶在次日 00:30，次日 01:30 睡眠保护正常生效拦截！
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
        val lateBonusState = lateStates["tv.danmaku.bili"]!!
        assertEquals(midnightEpoch + TemporaryBonusPolicy.MAX_CROSS_MIDNIGHT_CARRY_SEC, lateBonusState.bonusGraceUntilEpochSec)

        val t0130 = midnightEpoch + 90 * 60L
        val sleepCfg = SleepScheduleConfig(enabled = true, startMinuteOfDay = 22 * 60 + 30, endMinuteOfDay = 7 * 60)
        val evalAt0130 = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule(1200, 1200, 300, 3600),
            rawState = AppRuntimeState(catKey, day1.toString(), todayUsedSec = 600),
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = sleepCfg,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = t0130,
            today = day2,
            minuteOfDay = 90,
            isForegroundTick = true,
            deltaSec = 1,
            rawAppBonusState = lateBonusState,
            todayStartEpochSec = midnightEpoch
        )
        assertFalse(evalAt0130.isAllowedNow)
        assertTrue(evalAt0130.blockReason is BlockReason.SleepTime)
    }
}
