package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CoreTimingHardeningTest {

    // ==================== P0: 计时循环节拍与单调时间步长 ====================

    @Test
    fun tickScheduler_keepsIdleHeartbeatAliveAndResumesCleanly() {
        val scheduler = TickSchedulerState()

        // 息屏态永不停止，保持 5 秒自愈心跳且不扣时
        assertEquals(TickSchedulerState.IDLE_HEARTBEAT_INTERVAL_MS, scheduler.nextScheduleDelayMs(isInteractive = false))
        assertEquals(0, scheduler.onTickStep(nowElapsedMs = 10_000L, isInteractive = false))

        // 亮屏瞬间切回 1 秒节拍并首帧记 1 秒
        assertEquals(TickSchedulerState.ACTIVE_TICK_INTERVAL_MS, scheduler.nextScheduleDelayMs(isInteractive = true))
        assertEquals(1, scheduler.onTickStep(nowElapsedMs = 15_000L, isInteractive = true))

        // 850ms 内的重复唤醒（如 SCREEN_ON + USER_PRESENT + onStartCommand 连发）绝不重复扣时
        assertEquals(0, scheduler.onTickStep(nowElapsedMs = 15_120L, isInteractive = true))
        assertEquals(0, scheduler.onTickStep(nowElapsedMs = 15_600L, isInteractive = true))

        // 正常 1 秒节拍精准记 1 秒
        assertEquals(1, scheduler.onTickStep(nowElapsedMs = 16_000L, isInteractive = true))

        // 系统轻微卡顿 3.3 秒：追赶 3 秒并结余 300ms；下一次 850ms 触发时 850+300=1150ms 计 1 秒
        assertEquals(3, scheduler.onTickStep(nowElapsedMs = 19_300L, isInteractive = true))
        assertEquals(1, scheduler.onTickStep(nowElapsedMs = 20_150L, isInteractive = true))

        // 超过 15 秒的大断层（Doze/锁屏唤醒）仅记 1 秒，不把休眠时间扣给应用
        assertEquals(1, scheduler.onTickStep(nowElapsedMs = 50_000L, isInteractive = true))
    }

    // ==================== P0: 多源前台感知与游标防漏事件 ====================

    @Test
    fun foregroundTracker_cursorDoesNotSkipDelayedUsageEventsAndRecoversAfterScreenOff() {
        val tracker = ForegroundPackageTracker()
        val ownPkg = "com.tjz.padguard"
        val xhsPkg = "com.xingin.xhs"
        val wall0 = 1_795_600_000_000L

        // 1. 首次查询无前台记录时自动回溯 60 秒
        assertEquals(wall0 - ForegroundPackageTracker.RECOVERY_LOOKBACK_MS, tracker.computeUsageQueryBeginMs(wall0))

        // 2. 第 1 秒系统尚未刷出 ACTIVITY_RESUMED（空批）：游标不得盲目推进到 wall0
        tracker.onUsageEventsBatch(emptyList(), wall0, nowElapsedMs = 1_000L, isInteractive = true, isKeyguardLocked = false)
        assertEquals(0L, tracker.lastObservedUsageEventWallMs())
        // 下一次仍未找到则自动扩至 300 秒深度回溯
        assertEquals(wall0 + 1_000L - ForegroundPackageTracker.DEEP_RECOVERY_LOOKBACK_MS, tracker.computeUsageQueryBeginMs(wall0 + 1_000L))

        // 3. 第 2 秒系统延迟刷出发生于 wall0 - 800ms 的小红书启动事件 -> 成功捕获
        tracker.onUsageEventsBatch(
            events = listOf(ObservedUsageEvent(wall0 - 800L, UsageEventKind.ACTIVITY_RESUMED, xhsPkg)),
            nowWallMs = wall0 + 2_000L,
            nowElapsedMs = 3_000L,
            isInteractive = true,
            isKeyguardLocked = false
        )
        assertEquals(wall0 - 800L, tracker.lastObservedUsageEventWallMs())
        assertEquals(
            xhsPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 3_000L, isInteractive = true, isKeyguardLocked = false)
        )

        // 4. 息屏清零后，下一次唤醒自动恢复 60 秒回溯
        tracker.onScreenOff()
        assertNull(tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 4_000L, isInteractive = false, isKeyguardLocked = true))
        assertEquals(wall0 + 10_000L - ForegroundPackageTracker.RECOVERY_LOOKBACK_MS, tracker.computeUsageQueryBeginMs(wall0 + 10_000L))
    }

    @Test
    fun foregroundTracker_fusesAccessibilityAndFiltersTransientWindows() {
        val tracker = ForegroundPackageTracker()
        val ownPkg = "com.tjz.padguard"
        val xhsPkg = "com.xingin.xhs"
        val imePkg = "com.sohu.inputmethod.sogou.xiaomi"

        // 锁屏点小红书推送：UsageEvents 尚未到达，无障碍先看到小红书窗口 -> 立即命中
        assertTrue(
            tracker.onAccessibilityWindowChanged(
                pkg = xhsPkg,
                className = "com.xingin.xhs.index.v2.IndexActivityV2",
                ownPackage = ownPkg,
                activeImePkg = imePkg,
                isImeSystemOrNoLauncher = true,
                nowElapsedMs = 5_000L
            )
        )
        assertEquals(
            xhsPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 5_100L, isInteractive = true, isKeyguardLocked = false)
        )

        // 本应用发出 60 秒到期提醒 Toast / 边缘手势悬浮条 / SystemUI / 系统输入法均被过滤，绝不覆盖小红书
        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = ownPkg,
                className = "android.widget.Toast",
                ownPackage = ownPkg,
                activeImePkg = imePkg,
                isImeSystemOrNoLauncher = true,
                nowElapsedMs = 5_200L
            )
        )
        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = ownPkg,
                className = "com.tjz.padguard.service.EdgeGestureOverlayManager\$BottomHomeStripView",
                ownPackage = ownPkg,
                activeImePkg = imePkg,
                isImeSystemOrNoLauncher = true,
                nowElapsedMs = 5_300L
            )
        )
        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = "com.android.systemui",
                className = "android.widget.FrameLayout",
                ownPackage = ownPkg,
                activeImePkg = imePkg,
                isImeSystemOrNoLauncher = true,
                nowElapsedMs = 5_400L
            )
        )
        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = imePkg,
                className = "android.inputmethodservice.SoftInputWindow",
                ownPackage = ownPkg,
                activeImePkg = imePkg,
                isImeSystemOrNoLauncher = true,
                nowElapsedMs = 5_500L
            )
        )
        assertEquals(
            xhsPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 5_600L, isInteractive = true, isKeyguardLocked = false)
        )

        // KidsLauncherActivity.onResume 显式回归 -> 立即切回本应用，避免踢回桌面后被旧事件重复触发拦截
        tracker.onOwnLauncherResumed(nowElapsedMs = 6_000L)
        assertEquals(
            ownPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 6_100L, isInteractive = true, isKeyguardLocked = false)
        )
    }

    @Test
    fun foregroundTracker_launchHintBridgesStartupGapAndExpiresAfterTtl() {
        val tracker = ForegroundPackageTracker()
        val ownPkg = "com.tjz.padguard"
        val biliPkg = "tv.danmaku.bili"

        tracker.onOwnLauncherResumed(nowElapsedMs = 1_000L)
        tracker.onLauncherAppLaunched(biliPkg, nowElapsedMs = 2_000L)

        // 4 秒窗口内可桥接启动空档
        assertEquals(
            biliPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 3_500L, isInteractive = true, isKeyguardLocked = false)
        )
        // 超过 4 秒若系统未真正拉起则自动失效回落到本应用
        assertEquals(
            ownPkg,
            tracker.resolveCurrentForeground(ownPkg, nowElapsedMs = 6_500L, isInteractive = true, isKeyguardLocked = false)
        )
    }

    // ==================== P1: 原子状态合并 ====================

    @Test
    fun runtimeStateMerger_preservesConcurrentRemoteBonusAndUntouchedKeys() {
        val today = "2026-11-22"
        val prevBili = AppRuntimeState("tv.danmaku.bili", today, todayUsedSec = 899, currentSessionUsedSec = 899, lastForegroundEpochSec = 1000L)
        val nextBiliFused = prevBili.copy(todayUsedSec = 900, currentSessionUsedSec = 0, lastForegroundEpochSec = 1001L, cooldownUntilEpochSec = 2501L)

        // 在 tick 评估期间，远控线程给 bili 发放了 +15 分钟临时加时，同时给另一个应用 xhs 也写了加时
        val concurrentBiliBonus = prevBili.copy(cooldownUntilEpochSec = 0L, currentSessionUsedSec = 0, bonusGraceUntilEpochSec = 1900L)
        val concurrentXhsBonus = AppRuntimeState("com.xingin.xhs", today, bonusGraceUntilEpochSec = 1900L)

        val res = RuntimeStateMerger.mergeTickChanges(
            latestPersisted = mapOf(
                "tv.danmaku.bili" to concurrentBiliBonus,
                "com.xingin.xhs" to concurrentXhsBonus
            ),
            baseResetGeneration = 1L,
            currentResetGeneration = 1L,
            changedEntries = mapOf("tv.danmaku.bili" to nextBiliFused),
            previousSnapshots = mapOf("tv.danmaku.bili" to prevBili)
        )

        assertTrue(res.persistedAny)
        assertFalse(res.discardedStaleReset)
        // 另一个未触及的 key（xhs）完好无损
        assertEquals(concurrentXhsBonus, res.mergedStates["com.xingin.xhs"])
        // bili 刚获得的临时加时被完整保留，绝不被旧快照的冷却覆写抹掉
        val mergedBili = res.mergedStates["tv.danmaku.bili"]!!
        assertEquals(1900L, mergedBili.bonusGraceUntilEpochSec)
        assertEquals(0L, mergedBili.cooldownUntilEpochSec)
        assertEquals(900, mergedBili.todayUsedSec)
    }

    @Test
    fun runtimeStateMerger_discardsStaleTickWhenResetOrSimulateOccurred() {
        val today = "2026-11-22"
        val prevBili = AppRuntimeState("tv.danmaku.bili", today, todayUsedSec = 500, currentSessionUsedSec = 500)
        val staleTickNext = prevBili.copy(todayUsedSec = 501, currentSessionUsedSec = 501)
        val simulatedState = AppRuntimeState("tv.danmaku.bili", today, todayUsedSec = 870, currentSessionUsedSec = 870, lastForegroundEpochSec = 2000L)

        val res = RuntimeStateMerger.mergeTickChanges(
            latestPersisted = mapOf("tv.danmaku.bili" to simulatedState),
            baseResetGeneration = 1L,
            currentResetGeneration = 2L, // 发生了模拟/清空/还原
            changedEntries = mapOf("tv.danmaku.bili" to staleTickNext),
            previousSnapshots = mapOf("tv.danmaku.bili" to prevBili)
        )

        assertFalse(res.persistedAny)
        assertTrue(res.discardedStaleReset)
        assertEquals(simulatedState, res.mergedStates["tv.danmaku.bili"])
    }

    // ==================== P2: 模拟临近超时边界修复 ====================

    @Test
    fun nearTimeoutSimulator_handlesExhaustedDailyQuotaTighterDailyCapAndEndToEndCountdown() {
        val today = LocalDate.of(2026, 11, 22)
        val now = 1_795_600_000L

        // 场景 1：单次 15 分 / 日限 30 分，但今日已用满 30 分 -> 模拟剩 30 秒时必须自动回拨 todayUsedSec，绝不能瞬间锁死
        val ruleStandard = ScheduleRule(singleSessionLimitSec = 900, cooldownSec = 1500, mergeWindowSec = 300, dailyQuotaSec = 1800)
        val exhaustedCur = AppRuntimeState("com.xingin.xhs", today.toString(), todayUsedSec = 1800, cooldownUntilEpochSec = now + 1200)
        val out1 = NearTimeoutSimulator.computeNearTimeoutState(
            appLabel = "小红书",
            stateKey = "com.xingin.xhs",
            packageName = "com.xingin.xhs",
            effectiveRule = ruleStandard,
            currentState = exhaustedCur,
            reserveSec = 30,
            nowEpochSec = now,
            today = today
        )
        assertTrue(out1 is NearTimeoutSimulator.SimulationOutcome.Ready)
        val ready1 = out1 as NearTimeoutSimulator.SimulationOutcome.Ready
        assertEquals(30, ready1.effectiveReserveSec)
        assertEquals(870, ready1.updatedState.currentSessionUsedSec)
        assertEquals(1770, ready1.updatedState.todayUsedSec)
        assertEquals(0L, ready1.updatedState.cooldownUntilEpochSec)

        // 端到端接入 SessionStateMachine 验证：立即放行且剩余正好 30 秒，步进 30 秒后准时熔断拦截
        val initialEval = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ruleStandard,
            rawState = ready1.updatedState,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now + 2,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = false,
            deltaSec = 0
        )
        assertTrue(initialEval.isAllowedNow)
        assertEquals(30, initialEval.effectiveRemainingSec)

        val after30s = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ruleStandard,
            rawState = ready1.updatedState,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = now + 30,
            today = today,
            minuteOfDay = 15 * 60,
            isForegroundTick = true,
            deltaSec = 30
        )
        assertFalse(after30s.isAllowedNow)
        assertTrue(after30s.justTriggeredFuse)

        // 场景 2：日限额 (600s) 小于单次上限 (900s) -> 必须以 600s 为准留足 30s
        val tighterDaily = ScheduleRule(singleSessionLimitSec = 900, cooldownSec = 1500, mergeWindowSec = 300, dailyQuotaSec = 600)
        val out2 = NearTimeoutSimulator.computeNearTimeoutState(
            appLabel = "视频",
            stateKey = "__cat__:REWARD",
            packageName = "tv.danmaku.bili",
            effectiveRule = tighterDaily,
            currentState = null,
            reserveSec = 30,
            nowEpochSec = now,
            today = today
        ) as NearTimeoutSimulator.SimulationOutcome.Ready
        assertEquals(570, out2.updatedState.todayUsedSec)
        assertTrue(out2.updatedState.currentSessionUsedSec <= 570)
        assertTrue(out2.clearAppOwnOverrides)

        // 场景 3：blocked 规则与不限时规则明确拒绝
        assertTrue(
            NearTimeoutSimulator.computeNearTimeoutState(
                appLabel = "游戏",
                stateKey = "com.game",
                packageName = "com.game",
                effectiveRule = ScheduleRule.blocked(),
                currentState = null,
                reserveSec = 30,
                nowEpochSec = now,
                today = today
            ) is NearTimeoutSimulator.SimulationOutcome.Rejected
        )
        assertTrue(
            NearTimeoutSimulator.computeNearTimeoutState(
                appLabel = "网课",
                stateKey = "com.study",
                packageName = "com.study",
                effectiveRule = ScheduleRule.unlimited(),
                currentState = null,
                reserveSec = 30,
                nowEpochSec = now,
                today = today
            ) is NearTimeoutSimulator.SimulationOutcome.Rejected
        )
    }

    // ==================== P1: 统一窗口与锁屏通知策略矩阵 ====================

    @Test
    fun kioskEnforcementPolicy_unifiesCreateWindowsAndLocksKeyguardNotificationsOnlyWhenLocked() {
        val locked = KioskEnforcementPolicy.resolveForMode(GuardMode.LOCKED)
        assertFalse(locked.disallowCreateWindows)
        assertTrue(locked.disableKeyguardSecureNotifications)
        assertTrue(locked.disableKeyguardUnredactedNotifications)
        // LockTask 必须开启 SYSTEM_INFO 以保留手机/平板状态栏电量与信号显示，同时严禁开启下拉通知栏与多任务概览
        assertTrue((locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_SYSTEM_INFO) != 0)
        assertTrue((locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_HOME) != 0)
        assertTrue((locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_KEYGUARD) != 0)
        assertEquals(0, locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_NOTIFICATIONS)
        assertEquals(0, locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_OVERVIEW)
        assertEquals(0, locked.lockTaskFeaturesMask and KioskEnforcementPolicy.FEATURE_GLOBAL_ACTIONS)

        for (mode in listOf(
            GuardMode.TEMP_DESKTOP_KEEP_GUARD,
            GuardMode.TEMP_DESKTOP_UNLOCKED,
            GuardMode.PERMANENT_UNLOCKED
        )) {
            val policy = KioskEnforcementPolicy.resolveForMode(mode)
            assertFalse("Mode $mode must not set DISALLOW_CREATE_WINDOWS", policy.disallowCreateWindows)
            assertFalse("Mode $mode must restore keyguard secure notifications", policy.disableKeyguardSecureNotifications)
            assertFalse("Mode $mode must restore keyguard unredacted notifications", policy.disableKeyguardUnredactedNotifications)
        }
    }
}
