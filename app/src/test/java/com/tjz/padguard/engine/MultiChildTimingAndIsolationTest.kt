package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import com.tjz.padguard.remote.PendingBonusRequestLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MultiChildTimingAndIsolationTest {

    @Test
    fun singleUserDefaultUsesLegacyStorageKeyAndRequiresNoFaceCheckIn() {
        val enrolled = setOf("child_1", "child_2")
        assertFalse(
            MultiChildSessionPolicy.isChildFaceCheckInRequired(
                multiChildEnabled = false,
                enrolledChildIds = enrolled,
                rawActiveChildId = null
            )
        )
        assertEquals(
            MultiChildSessionPolicy.LEGACY_SINGLE_STATE_KEY,
            MultiChildSessionPolicy.resolveStateStorageKey(
                multiChildEnabled = false,
                enrolledChildIds = enrolled,
                rawActiveChildId = null
            )
        )
        // 即使开启开关但尚未录入任何孩子人脸，也平滑退回默认单人账本防锁死
        assertFalse(
            MultiChildSessionPolicy.isChildFaceCheckInRequired(
                multiChildEnabled = true,
                enrolledChildIds = emptySet(),
                rawActiveChildId = null
            )
        )
        assertEquals(
            MultiChildSessionPolicy.LEGACY_SINGLE_STATE_KEY,
            MultiChildSessionPolicy.resolveStateStorageKey(
                multiChildEnabled = true,
                enrolledChildIds = emptySet(),
                rawActiveChildId = null
            )
        )
    }

    @Test
    fun multiChildSessionLeaseExpiresAfter15sScreenOffAndPrunesDeletedChild() {
        val tracker = MultiChildSessionPolicy.ChildSessionLeaseTracker(screenOffExpireMs = 15_000L)
        val enrolled = linkedSetOf("child_brother", "child_sister")

        assertTrue(tracker.setActiveChild("child_brother", nowElapsedMs = 1_000L))
        assertEquals("child_brother", tracker.currentRawActiveChildId())
        assertEquals(
            "app_states_json__child_child_brother",
            MultiChildSessionPolicy.resolveStateStorageKey(true, enrolled, tracker.currentRawActiveChildId())
        )

        // 短按电源键息屏 5 秒后亮屏：保留活跃孩子身份，不打断正常使用
        tracker.onScreenOff(10_000L)
        assertFalse(tracker.onScreenOn(15_000L))
        assertEquals("child_brother", tracker.currentRawActiveChildId())

        // 息屏满 15 秒（含息屏低频心跳检测）：自动吊销活跃孩子身份，强制下次重刷人脸
        tracker.onScreenOff(20_000L)
        assertFalse(tracker.checkTick(30_000L, isInteractive = false, multiChildEffective = true, enrolledChildIds = enrolled))
        assertEquals("child_brother", tracker.currentRawActiveChildId())
        assertTrue(tracker.checkTick(35_000L, isInteractive = false, multiChildEffective = true, enrolledChildIds = enrolled))
        assertNull(tracker.currentRawActiveChildId())
        assertNull(MultiChildSessionPolicy.resolveStateStorageKey(true, enrolled, tracker.currentRawActiveChildId()))

        // 切换为妹妹后，若家长在后台删除了妹妹档案，下一拍立即失效清空
        tracker.setActiveChild("child_sister", nowElapsedMs = 36_000L)
        enrolled.remove("child_sister")
        assertTrue(tracker.checkTick(40_000L, isInteractive = true, multiChildEffective = true, enrolledChildIds = enrolled))
        assertNull(tracker.currentRawActiveChildId())
    }

    @Test
    fun continuousUsage20MinTriggersRenewalAndShortScreenOffCannotResetTimer() {
        val tracker = MultiChildSessionPolicy.ChildSessionLeaseTracker(screenOffExpireMs = 15_000L)
        val enrolled = linkedSetOf("child_brother", "child_sister")
        val renewalIntervalMs = 20 * 60 * 1_000L // 20 分钟

        // t = 1_000ms 哥哥刷脸认领
        assertTrue(tracker.setActiveChild("child_brother", nowElapsedMs = 1_000L))
        assertFalse(tracker.isRenewalRequired())
        assertEquals(1200, tracker.remainingRenewalSec(1_000L, renewalIntervalMs))

        // t = 19m 05s (1_146_000ms)：剩余 55 秒，触发且仅触发一次提前 60 秒温和提醒
        val warnSec = tracker.consumePreRenewalWarningSec(
            nowElapsedMs = 1_146_000L,
            isInteractive = true,
            continuousRenewalMs = renewalIntervalMs
        )
        assertEquals(55, warnSec)
        assertNull(
            tracker.consumePreRenewalWarningSec(
                nowElapsedMs = 1_150_000L,
                isInteractive = true,
                continuousRenewalMs = renewalIntervalMs
            )
        )

        // 防绕过测试：孩子在 19m 50s 短按电源键息屏 5 秒再亮屏（试图白嫖重置 20 分钟计时器）
        tracker.onScreenOff(1_191_000L)
        assertFalse(tracker.onScreenOn(1_196_000L, continuousRenewalMs = renewalIntervalMs))
        assertEquals("child_brother", tracker.currentRawActiveChildId())
        assertFalse(tracker.isRenewalRequired())

        // 到 t = 20m 00s (1_201_000ms)：单调时钟照常满 20 分钟，立即触发 renewalRequired 并冻结存储桶
        assertTrue(
            tracker.checkTick(
                nowElapsedMs = 1_201_000L,
                isInteractive = true,
                multiChildEffective = true,
                enrolledChildIds = enrolled,
                continuousRenewalMs = renewalIntervalMs
            )
        )
        assertTrue(tracker.isRenewalRequired())
        assertEquals(0, tracker.remainingRenewalSec(1_201_000L, renewalIntervalMs))
        assertNull(
            MultiChildSessionPolicy.resolveStateStorageKey(
                multiChildEnabled = true,
                enrolledChildIds = enrolled,
                rawActiveChildId = tracker.currentRawActiveChildId(),
                renewalRequired = tracker.isRenewalRequired()
            )
        )

        // 哥哥眨眼复核通过：清除 renewalRequired，恢复存储桶并开启新一轮 20 分钟租约
        assertTrue(tracker.setActiveChild("child_brother", nowElapsedMs = 1_205_000L))
        assertFalse(tracker.isRenewalRequired())
        assertEquals(
            "app_states_json__child_child_brother",
            MultiChildSessionPolicy.resolveStateStorageKey(
                multiChildEnabled = true,
                enrolledChildIds = enrolled,
                rawActiveChildId = tracker.currentRawActiveChildId(),
                renewalRequired = tracker.isRenewalRequired()
            )
        )
        assertEquals(1200, tracker.remainingRenewalSec(1_205_000L, renewalIntervalMs))
    }

    @Test
    fun childIdentityAndRenewalAndChildRestrictionPriorityOrderInStateMachine() {
        val today = LocalDate.of(2026, 11, 22)
        val nowEpoch = 1_763_800_000L
        val rawState = AppRuntimeState("com.study.app", today.toString())

        // 1. 未刷脸认人时拦截（ChildFaceRequired）
        val missingEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.app",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = rawState,
            appBonusGraceUntilEpochSec = nowEpoch + 1800L,
            appBonusExcludeSharedUntilEpochSec = nowEpoch + 1800L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            childIdentityMissing = true,
            singleFocusActive = true,
            singleFocusPackage = "com.study.app",
            singleFocusLabel = "网课",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = true,
            nowEpochSec = nowEpoch,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertFalse(missingEval.isAllowedNow)
        assertEquals(BlockReason.ChildFaceRequired, missingEval.blockReason)
        assertTrue(missingEval.justTriggeredFuse)

        // 2. 连续使用满 20 分钟待眨眼复核：高于单应用专注、不限时与临时加时
        val renewalEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.app",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = rawState,
            appBonusGraceUntilEpochSec = nowEpoch + 1800L,
            appBonusExcludeSharedUntilEpochSec = nowEpoch + 1800L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            childIdentityMissing = false,
            childRenewalRequired = true,
            activeChildName = "大宝",
            childRenewalMinutes = 20,
            singleFocusActive = true,
            singleFocusPackage = "com.study.app",
            singleFocusLabel = "网课",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = true,
            nowEpochSec = nowEpoch,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertFalse(renewalEval.isAllowedNow)
        assertEquals(BlockReason.ChildFaceRenewalRequired("大宝", 20), renewalEval.blockReason)

        // 3. 对当前孩子单独隐藏禁用的应用：高于单应用专注与临时加时，防止低龄孩子越权打开
        val restrictedEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "tv.danmaku.bili",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = rawState,
            appBonusGraceUntilEpochSec = nowEpoch + 1800L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            childIdentityMissing = false,
            childRenewalRequired = false,
            activeChildName = "二宝",
            blockedForActiveChild = true,
            singleFocusActive = true,
            singleFocusPackage = "tv.danmaku.bili",
            singleFocusLabel = "哔哩哔哩",
            singleFocusUnlimited = true,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = false,
            nowEpochSec = nowEpoch,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertFalse(restrictedEval.isAllowedNow)
        assertEquals(BlockReason.ChildAppRestricted("二宝"), restrictedEval.blockReason)

        // 4. 整机停用锁（DeviceFrozen）仍为绝对最高优先级
        val frozenEval = SessionStateMachine.evaluateWithOverrides(
            packageName = "com.study.app",
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule.unlimited(),
            rawState = rawState,
            appBonusGraceUntilEpochSec = nowEpoch + 1800L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = true,
            childIdentityMissing = true,
            childRenewalRequired = true,
            blockedForActiveChild = true,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = true,
            nowEpochSec = nowEpoch,
            today = today,
            minuteOfDay = 12 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60
        )
        assertFalse(frozenEval.isAllowedNow)
        assertEquals(BlockReason.DeviceFrozen, frozenEval.blockReason)
    }

    @Test
    fun perChildPolicyOverrideSynthesizesQuotasSleepBlockedAppsAndJsonRoundTrip() {
        val youngerOverride = MultiChildSessionPolicy.ChildPolicyOverride(
            childId = "child_younger",
            dailyEntertainmentQuotaMin = 25,
            sleepOverride = SleepScheduleConfig(
                enabled = true,
                startMinuteOfDay = 20 * 60 + 30,
                endMinuteOfDay = 7 * 60,
                applyToUnlimitedApps = true
            ),
            categoryDailyQuotaMinOverrides = linkedMapOf(
                CategoryConfig.ID_GAMES to MultiChildSessionPolicy.CHILD_CATEGORY_BLOCKED,
                CategoryConfig.ID_REWARD to 15
            ),
            blockedPackages = linkedSetOf("tv.danmaku.bili", "com.codemao.nemo")
        )

        val encoded = MultiChildSessionPolicy.encodeOverridesMap(mapOf("child_younger" to youngerOverride))
        val decodedMap = MultiChildSessionPolicy.decodeOverridesMap(encoded)
        val restored = decodedMap["child_younger"]
        assertNotNull(restored)
        assertEquals(25, restored!!.dailyEntertainmentQuotaMin)
        assertEquals("20:30-07:00", restored.sleepOverride?.formatDisplay())
        assertEquals(MultiChildSessionPolicy.CHILD_CATEGORY_BLOCKED, restored.categoryDailyQuotaMinOverrides[CategoryConfig.ID_GAMES])
        assertEquals(15, restored.categoryDailyQuotaMinOverrides[CategoryConfig.ID_REWARD])
        assertTrue(MultiChildSessionPolicy.isPackageBlockedForChild(restored, "tv.danmaku.bili"))
        assertFalse(MultiChildSessionPolicy.isPackageBlockedForChild(restored, "com.babybus.story"))

        // 1. 分类设为禁玩 (-1) 时合成 blocked = true
        val globalGameSchedule = ScheduleRule(20 * 60, 20 * 60, 300, 40 * 60)
        val youngerGameSchedule = MultiChildSessionPolicy.resolveEffectiveScheduleForChild(
            baseSchedule = globalGameSchedule,
            categoryId = CategoryConfig.ID_GAMES,
            packageName = "com.some.game",
            override = restored
        )
        assertTrue(youngerGameSchedule.blocked)

        // 2. 视频分类对二宝单独缩减至每日 15 分钟（单次与冷却继承全局）
        val globalVideoSchedule = ScheduleRule(20 * 60, 20 * 60, 300, 60 * 60)
        val youngerVideoSchedule = MultiChildSessionPolicy.resolveEffectiveScheduleForChild(
            baseSchedule = globalVideoSchedule,
            categoryId = CategoryConfig.ID_REWARD,
            packageName = "com.some.video",
            override = restored
        )
        assertEquals(15 * 60, youngerVideoSchedule.dailyQuotaSec)
        assertEquals(20 * 60, youngerVideoSchedule.singleSessionLimitSec)

        // 3. 专属睡眠时段覆盖全局睡眠时段
        val globalSleep = SleepScheduleConfig(enabled = true, startMinuteOfDay = 22 * 60 + 30, endMinuteOfDay = 7 * 60)
        val effSleep = MultiChildSessionPolicy.resolveEffectiveSleepForChild(globalSleep, restored)
        assertEquals("20:30-07:00", effSleep.formatDisplay())
        assertTrue(effSleep.isInSleepWindow(21 * 60))
        assertFalse(globalSleep.isInSleepWindow(21 * 60))

        // 4. 专属娱乐总上限池仅纳入非学习、非音频分类
        val entPool = MultiChildSessionPolicy.buildChildEntertainmentPool(
            childId = "child_younger",
            childName = "二宝",
            override = restored,
            allCategoryIds = listOf(
                CategoryConfig.ID_STUDY,
                CategoryConfig.ID_AUDIO,
                CategoryConfig.ID_REWARD,
                CategoryConfig.ID_GAMES,
                CategoryConfig.ID_TOOLS
            )
        )
        assertNotNull(entPool)
        assertEquals(25 * 60, entPool!!.dailyLimitSec)
        assertEquals(listOf(CategoryConfig.ID_REWARD, CategoryConfig.ID_GAMES, CategoryConfig.ID_TOOLS), entPool.categoryIds)
    }

    @Test
    fun pendingBonusLedgerSeparatesSiblingRequestsAndPreservesChildAttribution() {
        val now = 1_763_800_000L
        val (list1, reqBrother) = PendingBonusRequestLedger.upsertRequest(
            existing = emptyList(),
            packageName = "tv.danmaku.bili",
            appLabel = "哔哩哔哩",
            todayUsedMinutes = 20,
            nowEpochSec = now,
            childId = "child_brother",
            childName = "哥哥"
        )
        val (list2, reqSister) = PendingBonusRequestLedger.upsertRequest(
            existing = list1,
            packageName = "tv.danmaku.bili",
            appLabel = "哔哩哔哩",
            todayUsedMinutes = 5,
            nowEpochSec = now + 10,
            childId = "child_sister",
            childName = "妹妹"
        )
        assertEquals(2, list2.size)
        val json = PendingBonusRequestLedger.toJsonArrayString(list2)
        val restored = PendingBonusRequestLedger.fromJsonArrayString(json, now + 20)
        assertEquals(2, restored.size)

        val (_, consumedBrother) = PendingBonusRequestLedger.consume(restored, reqBrother.requestId, now + 30)
        assertNotNull(consumedBrother)
        assertEquals("child_brother", consumedBrother!!.childId)
        assertEquals("哥哥", consumedBrother.childName)

        val (_, consumedSister) = PendingBonusRequestLedger.consume(restored, reqSister.requestId, now + 30)
        assertNotNull(consumedSister)
        assertEquals("child_sister", consumedSister!!.childId)
        assertEquals("妹妹", consumedSister.childName)
    }

    @Test
    fun dailyUsageReportSeparatesPerChildSessionsFiltersAndFormatsWeChatSummary() {
        val enrolled = listOf("child_brother" to "大宝", "child_sister" to "二宝", "child_third" to "三宝")
        var report = com.tjz.padguard.audit.DailyUsageReport(dateKey = "2026-11-22")

        // 大宝使用编程猫 20 分钟 + B 站 15 分钟并触发 1 次拦截
        report = report
            .recordLaunch("com.codemao.nemo", "编程猫", CategoryConfig.ID_STUDY, "学习", "child_brother", "大宝")
            .recordSessionEnd("com.codemao.nemo", "编程猫", CategoryConfig.ID_STUDY, "学习", 1_000L, 2_200L, 1200, "child_brother", "大宝")
            .recordLaunch("tv.danmaku.bili", "哔哩哔哩", CategoryConfig.ID_REWARD, "视频", "child_brother", "大宝")
            .recordSessionEnd("tv.danmaku.bili", "哔哩哔哩", CategoryConfig.ID_REWARD, "视频", 2_300L, 3_200L, 900, "child_brother", "大宝")
            .recordBlocked("tv.danmaku.bili", "哔哩哔哩", CategoryConfig.ID_REWARD, "视频", "child_brother", "大宝")

        // 二宝使用宝宝巴士 18 分钟
        report = report
            .recordLaunch("com.sinyee.babybus", "宝宝巴士", CategoryConfig.ID_REWARD, "视频", "child_sister", "二宝")
            .recordSessionEnd("com.sinyee.babybus", "宝宝巴士", CategoryConfig.ID_REWARD, "视频", 4_000L, 5_080L, 1080, "child_sister", "二宝")

        // MiniJson 序列化与反序列化完整保留总账与分孩账本
        val rawJson = report.toJsonString()
        val restored = com.tjz.padguard.audit.DailyUsageReport.fromJsonString(rawJson)
        assertNotNull(restored)
        assertEquals(3180, restored!!.totalUsageSec)
        assertEquals(3, restored.totalLaunches)
        assertEquals(1, restored.totalBlocks)
        assertTrue(restored.hasMultiChildData())

        // 按大宝筛选：仅含大宝的 35 分钟、2 段会话与 1 次拦截
        val brotherView = restored.filterByChild("child_brother")
        assertEquals(2100, brotherView.totalUsageSec)
        assertEquals(2, brotherView.totalLaunches)
        assertEquals(1, brotherView.totalBlocks)
        assertEquals(2, brotherView.sessions.size)

        // 按二宝筛选：仅含二宝的 18 分钟、1 段会话与 0 次拦截
        val sisterView = restored.filterByChild("child_sister")
        assertEquals(1080, sisterView.totalUsageSec)
        assertEquals(1, sisterView.totalLaunches)
        assertEquals(0, sisterView.totalBlocks)
        assertEquals(1, sisterView.sessions.size)

        // 晚间微信分孩日报包含大宝、二宝明细与三宝「今日未用」
        val wxText = restored.formatWeChatReportDetail(multiChildEffective = true, enrolledProfiles = enrolled)
        assertTrue(wxText.contains("合计 53分0秒"))
        assertTrue(wxText.contains("大宝 35分0秒"))
        assertTrue(wxText.contains("二宝 18分0秒"))
        assertTrue(wxText.contains("三宝 今日未用"))
    }
}
