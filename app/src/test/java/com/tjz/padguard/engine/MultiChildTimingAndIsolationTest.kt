package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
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

        assertTrue(tracker.setActiveChild("child_brother"))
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
        tracker.setActiveChild("child_sister")
        enrolled.remove("child_sister")
        assertTrue(tracker.checkTick(40_000L, isInteractive = true, multiChildEffective = true, enrolledChildIds = enrolled))
        assertNull(tracker.currentRawActiveChildId())
    }

    @Test
    fun childIdentityMissingBlocksUnlimitedAndBonusAppsWhileDeviceFrozenStaysHighestPriority() {
        val today = LocalDate.of(2026, 11, 22)
        val nowEpoch = 1_763_800_000L
        val rawState = AppRuntimeState("com.study.app", today.toString())

        // 1. 未刷脸认人时，即使是不限时网课或带有临时加时豁免，也必须拦截要求刷脸（ChildFaceRequired）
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

        // 2. 整机停用锁（DeviceFrozen）仍为绝对最高优先级，高于 ChildFaceRequired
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
        // 不同孩子对同一应用的待批单互不覆盖，JSON 持久化完整保留 childId / childName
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
}
