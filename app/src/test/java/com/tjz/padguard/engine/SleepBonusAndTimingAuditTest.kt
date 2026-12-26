package com.tjz.padguard.engine

import com.tjz.padguard.audit.DailyUsageReport
import com.tjz.padguard.kiosk.EssentialPackagePolicy
import com.tjz.padguard.policy.AppPolicyInheritance
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.CategoryConfig
import com.tjz.padguard.policy.QuotaPoolConfig
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SleepBonusAndTimingAuditTest {

    private val dec26 = LocalDate.of(2026, 12, 26)
    private val dec26Start = 1_798_214_400L // 2026-12-26 00:00:00 UTC+8
    private val dec27Start = dec26Start + 86_400L

    // ==================== 1. P0: 睡眠时段「入睡清旧留新」与历史有效期回溯收紧 ====================

    @Test
    fun preSleepLeftoverBonus_clearsImmediatelyAtSleepStartAndKicksForegroundApp() {
        val sleep22To09 = SleepScheduleConfig(
            enabled = true,
            startMinuteOfDay = 22 * 60,
            endMinuteOfDay = 9 * 60,
            applyToUnlimitedApps = true
        )
        val catKey = AppRuntimeState.categoryStateKey(CategoryConfig.ID_REWARD)
        val xhsPkg = "com.xingin.xhs"
        val wxPkg = "com.tencent.mm"
        val blockedWeekdaySchedule = ScheduleRule.blocked()

        // 复现 2026-12-26 现场 1：11:11:37 微信获批 +10 分，全天仅用 299 秒，剩 301 秒（哪怕旧版有效期写到了次日 00:30）
        val t111137 = dec26Start + 11 * 3600L + 11 * 60L + 37L
        val staleWechatState = AppRuntimeState(
            packageName = wxPkg,
            dateKey = dec26.toString(),
            todayUsedSec = 299,
            bonusRemainingSec = 301,
            bonusGrantedTotalSec = 600,
            bonusGrantEpochSec = t111137,
            bonusGraceUntilEpochSec = dec27Start + 1800L
        )

        // 复现现场 2：21:50:00 小红书获批 +15 分（+30 分缓冲 -> 原本有效期到 22:35），到 21:59:59 还剩 10 分钟
        val t2150 = dec26Start + 21 * 3600L + 50 * 60L
        var states = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = mapOf(catKey to AppRuntimeState(catKey, dec26.toString(), todayUsedSec = 1200)),
            packageName = xhsPkg,
            stateKey = catKey,
            minutes = 15,
            nowEpochSec = t2150,
            today = dec26,
            nextMidnightEpochSec = dec27Start,
            excludeFromShared = false,
            deviceFrozen = false,
            expiryBufferMinutes = 30
        ).toMutableMap()
        states[xhsPkg] = states.getValue(xhsPkg).copy(bonusRemainingSec = 600)

        // 21:59:59 入睡前一秒：小红书仍正常可用，剩余 600 秒
        val t215959 = dec26Start + 21 * 3600L + 59 * 60L + 59L
        val beforeSleepEval = SessionStateMachine.evaluateWithOverrides(
            packageName = xhsPkg,
            allowedInLauncher = true,
            effectiveSchedule = blockedWeekdaySchedule,
            rawState = states.getValue(catKey),
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = false,
            nowEpochSec = t215959,
            today = dec26,
            minuteOfDay = 21 * 60 + 59,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = 60,
            rawAppBonusState = states[xhsPkg],
            todayStartEpochSec = dec26Start,
            expiryBufferMinutes = 30
        )
        assertTrue(beforeSleepEval.isAllowedNow)
        assertEquals(600, beforeSleepEval.effectiveRemainingSec)

        // 22:00:00 入睡到点瞬间：小红书正在前台 -> 立即判定 SleepTime 触发熔断踢出，且残留加时原地清零！
        val t220000 = dec26Start + 22 * 3600L
        val atSleepFgEval = SessionStateMachine.evaluateWithOverrides(
            packageName = xhsPkg,
            allowedInLauncher = true,
            effectiveSchedule = blockedWeekdaySchedule,
            rawState = states.getValue(catKey),
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = false,
            nowEpochSec = t220000,
            today = dec26,
            minuteOfDay = 22 * 60,
            isForegroundTick = true,
            deltaSec = 1,
            warningLeadSec = 60,
            rawAppBonusState = states[xhsPkg],
            todayStartEpochSec = dec26Start,
            expiryBufferMinutes = 30
        )
        assertFalse(atSleepFgEval.isAllowedNow)
        assertTrue(atSleepFgEval.justTriggeredFuse)
        assertTrue(atSleepFgEval.blockReason is BlockReason.SleepTime)
        assertEquals(0, atSleepFgEval.updatedAppBonusState!!.bonusRemainingSec)
        assertEquals(0L, atSleepFgEval.updatedAppBonusState!!.bonusGraceUntilEpochSec)

        // 验证通过 RuntimeStateMerger 原子提交后绝不会复活旧加时
        val mergeRes = RuntimeStateMerger.mergeTickChanges(
            latestPersisted = mapOf(xhsPkg to states.getValue(xhsPkg).copy(todayUsedSec = 1)),
            baseResetGeneration = 1L,
            currentResetGeneration = 1L,
            changedEntries = mapOf(xhsPkg to atSleepFgEval.updatedAppBonusState!!),
            previousSnapshots = mapOf(xhsPkg to states[xhsPkg])
        )
        assertEquals(0, mergeRes.mergedStates.getValue(xhsPkg).bonusRemainingSec)
        assertEquals(0L, mergeRes.mergedStates.getValue(xhsPkg).bonusGraceUntilEpochSec)

        // 微信在桌面/后台非前台巡检：22:00:00 同步清零并变灰锁死
        val wxAtSleepEval = SessionStateMachine.evaluateWithOverrides(
            packageName = wxPkg,
            allowedInLauncher = true,
            effectiveSchedule = ScheduleRule(singleSessionLimitSec = 600, cooldownSec = 1800, dailyQuotaSec = 3600),
            rawState = staleWechatState,
            appBonusGraceUntilEpochSec = 0L,
            appBonusExcludeSharedUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            deviceFrozen = false,
            singleFocusActive = false,
            singleFocusPackage = "",
            singleFocusLabel = "",
            singleFocusUnlimited = false,
            homeworkStudyOnlyEnabled = false,
            isStudyCategory = false,
            nowEpochSec = t220000,
            today = dec26,
            minuteOfDay = 22 * 60,
            isForegroundTick = false,
            deltaSec = 0,
            warningLeadSec = 60,
            todayStartEpochSec = dec26Start,
            expiryBufferMinutes = 30
        )
        assertFalse(wxAtSleepEval.isAllowedNow)
        assertTrue(wxAtSleepEval.blockReason is BlockReason.SleepTime)
        assertEquals(0, wxAtSleepEval.updatedState.bonusRemainingSec)
        assertEquals(0L, wxAtSleepEval.updatedState.bonusGraceUntilEpochSec)
    }

    @Test
    fun inSleepEmergencyBonus_overridesCurrentSleepWhilePreSleepRemainsBlockedAfterMidnight() {
        val sleep22To09 = SleepScheduleConfig(
            enabled = true,
            startMinuteOfDay = 22 * 60,
            endMinuteOfDay = 9 * 60,
            applyToUnlimitedApps = true
        )
        val xhsPkg = "com.xingin.xhs"
        val t2238 = dec26Start + 22 * 3600L + 38 * 60L + 4L

        // 22:38:04（入睡后）家长特批小红书 +10 分 -> 正常豁免当晚睡眠！
        val inSleepGranted = TemporaryBonusPolicy.applyBoundedBonusGrant(
            states = emptyMap(),
            packageName = xhsPkg,
            stateKey = xhsPkg,
            minutes = 10,
            nowEpochSec = t2238,
            today = dec26,
            nextMidnightEpochSec = dec27Start,
            excludeFromShared = false,
            deviceFrozen = false,
            expiryBufferMinutes = 30
        ).getValue(xhsPkg)

        val evalAt2239 = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule.blocked(),
            rawState = inSleepGranted,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = t2238 + 60L,
            today = dec26,
            minuteOfDay = 22 * 60 + 39,
            isForegroundTick = true,
            deltaSec = 1,
            todayStartEpochSec = dec26Start,
            expiryBufferMinutes = 30
        )
        assertTrue(evalAt2239.isAllowedNow)
        assertEquals(599, evalAt2239.effectiveRemainingSec)

        // 跨午夜至次日 00:10：昨晚 23:55 入睡后特批的加时（>= 昨晚 22:00）仍有效；而昨晚 21:50 入睡前旧加时（< 昨晚 22:00）必须拦截清零
        val dec27 = dec26.plusDays(1)
        val t0010 = dec27Start + 10 * 60L
        val lateNightGrant = AppRuntimeState(
            packageName = xhsPkg,
            dateKey = dec26.toString(),
            bonusRemainingSec = 600,
            bonusGrantedTotalSec = 900,
            bonusGrantEpochSec = dec26Start + 23 * 3600L + 55 * 60L,
            bonusGraceUntilEpochSec = dec27Start + 25 * 60L
        )
        val evalLateNightCarry = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule.blocked(),
            rawState = lateNightGrant,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = t0010,
            today = dec27,
            minuteOfDay = 10,
            isForegroundTick = false,
            deltaSec = 0,
            todayStartEpochSec = dec27Start
        )
        assertTrue(evalLateNightCarry.isAllowedNow)

        val preSleepCarryAttempt = lateNightGrant.copy(
            bonusGrantEpochSec = dec26Start + 21 * 3600L + 50 * 60L
        )
        val evalPreSleepCarry = SessionStateMachine.evaluateSchedule(
            allowedInLauncher = true,
            schedule = ScheduleRule.blocked(),
            rawState = preSleepCarryAttempt,
            appBonusGraceUntilEpochSec = 0L,
            sleepSchedule = sleep22To09,
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = t0010,
            today = dec27,
            minuteOfDay = 10,
            isForegroundTick = false,
            deltaSec = 0,
            todayStartEpochSec = dec27Start
        )
        assertFalse(evalPreSleepCarry.isAllowedNow)
        assertTrue(evalPreSleepCarry.blockReason is BlockReason.SleepTime)
        assertEquals(0, evalPreSleepCarry.updatedState.bonusRemainingSec)
    }

    @Test
    fun retroactiveExpiryBufferClamp_clearsLegacyMidnight30BonusImmediately() {
        val t1111 = dec26Start + 11 * 3600L + 11 * 60L
        val legacyPersisted = AppRuntimeState(
            packageName = "com.tencent.mm",
            dateKey = dec26.toString(),
            todayUsedSec = 299,
            bonusRemainingSec = 301,
            bonusGrantedTotalSec = 600,
            bonusGrantEpochSec = t1111,
            bonusGraceUntilEpochSec = dec27Start + 1800L // 旧版写死到次日 00:30
        )
        // 下午 15:00 在默认 +30 分缓冲下评估：有效截止应回溯收紧至 11:51，立即归零！
        val t1500 = dec26Start + 15 * 3600L
        val normalized = TemporaryBonusPolicy.normalizeBonusStateAcrossDay(
            raw = legacyPersisted,
            today = dec26,
            nowEpochSec = t1500,
            todayStartEpochSec = dec26Start,
            expiryBufferMinutes = 30
        )
        assertEquals(0, normalized.bonusRemainingSec)
        assertEquals(0L, normalized.bonusGraceUntilEpochSec)
        assertEquals(299, normalized.todayUsedSec)
    }

    // ==================== 2. P0: 输入法软键盘（豆包输入法）与系统瞬态浮层透明穿透 ====================

    @Test
    fun thirdPartyImeWithLauncherIcon_softKeyboardDoesNotHijackForegroundWhileMainActivityIsTracked() {
        val tracker = ForegroundPackageTracker()
        val ownPkg = "com.tjz.padguard"
        val xhsPkg = "com.xingin.xhs"
        val doubaoImePkg = "com.bytedance.android.doubaoime"
        val miuiSecImePkg = "com.miui.securityinputmethod"
        val enabledImes = EssentialPackagePolicy.extractEnabledImePackages(
            enabledImeComponentsOrPackages = listOf(
                "$doubaoImePkg/.ImeService",
                "$miuiSecImePkg/.InputMethod"
            ),
            defaultImeComponentRaw = "$doubaoImePkg/.ImeService",
            ownPackage = ownPkg
        )
        val doubaoLauncherClasses = setOf("$doubaoImePkg.MainActivity")

        // 1. 孩子正在看小红书
        tracker.onUsageEventsBatch(
            events = listOf(ObservedUsageEvent(10_000L, UsageEventKind.ACTIVITY_RESUMED, xhsPkg)),
            nowWallMs = 10_500L,
            nowElapsedMs = 10_500L,
            isInteractive = true,
            isKeyguardLocked = false
        )
        assertEquals(xhsPkg, tracker.resolveCurrentForeground(ownPkg, 10_500L, isInteractive = true, isKeyguardLocked = false))

        // 2. 点搜索框弹出「豆包输入法」软键盘（带桌面图标的非系统第三方输入法，isImeSystemOrNoLauncher = false）
        val isKeyboardOverlayTyped = EssentialPackagePolicy.isImeOverlayWindow(
            pkg = doubaoImePkg,
            className = "android.inputmethodservice.SoftInputWindow",
            windowType = EssentialPackagePolicy.A11Y_WINDOW_TYPE_INPUT_METHOD,
            enabledImePackages = enabledImes,
            imeLauncherActivityClasses = doubaoLauncherClasses
        )
        assertTrue(isKeyboardOverlayTyped)

        // 即使极端机型 windowType == null，只要不是桌面入口 Launcher Activity，仍按软键盘浮层跳过
        val isKeyboardOverlayFallback = EssentialPackagePolicy.isImeOverlayWindow(
            pkg = doubaoImePkg,
            className = "android.widget.FrameLayout",
            windowType = null,
            enabledImePackages = enabledImes,
            imeLauncherActivityClasses = doubaoLauncherClasses
        )
        assertTrue(isKeyboardOverlayFallback)

        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = doubaoImePkg,
                className = "android.inputmethodservice.SoftInputWindow",
                ownPackage = ownPkg,
                activeImePkg = doubaoImePkg,
                isImeSystemOrNoLauncher = false,
                nowElapsedMs = 12_000L,
                isImeOverlayWindow = isKeyboardOverlayTyped
            )
        )
        // 收起键盘后 11 分钟无新事件，前台必须纹丝不动保持为小红书，绝不卡在豆包输入法！
        assertEquals(
            xhsPkg,
            tracker.resolveCurrentForeground(ownPkg, 12_000L + 11 * 60_000L, isInteractive = true, isKeyguardLocked = false)
        )

        // 3. 弹出 MIUI 音量插件 / 截屏 / 小米安全键盘，无论从无障碍还是 UsageEvents 进入均不抢占小红书
        val transientOverlays = setOf("android", "com.android.systemui", "miui.systemui.plugin", miuiSecImePkg, "com.miui.screenshot")
        assertFalse(
            tracker.onAccessibilityWindowChanged(
                pkg = "miui.systemui.plugin",
                className = "miui.systemui.volume.VolumeDialogImpl",
                ownPackage = ownPkg,
                activeImePkg = doubaoImePkg,
                isImeSystemOrNoLauncher = false,
                nowElapsedMs = 700_000L,
                isVerifiedTransientSystemOverlay = true
            )
        )
        tracker.onUsageEventsBatch(
            events = listOf(ObservedUsageEvent(710_000L, UsageEventKind.ACTIVITY_RESUMED, miuiSecImePkg)),
            nowWallMs = 710_100L,
            nowElapsedMs = 710_100L,
            isInteractive = true,
            isKeyguardLocked = false,
            transientOverlayPackages = transientOverlays
        )
        assertEquals(xhsPkg, tracker.resolveCurrentForeground(ownPkg, 710_200L, isInteractive = true, isKeyguardLocked = false))

        // 4. 若孩子主动打开「豆包输入法」的 TYPE_APPLICATION 独立主界面 Activity，则不被视为软键盘层，必须正常上报以便管控拦截！
        val isMainActivityOverlay = EssentialPackagePolicy.isImeOverlayWindow(
            pkg = doubaoImePkg,
            className = "$doubaoImePkg.MainActivity",
            windowType = EssentialPackagePolicy.A11Y_WINDOW_TYPE_APPLICATION,
            enabledImePackages = enabledImes,
            imeLauncherActivityClasses = doubaoLauncherClasses
        )
        assertFalse(isMainActivityOverlay)
        assertTrue(
            tracker.onAccessibilityWindowChanged(
                pkg = doubaoImePkg,
                className = "$doubaoImePkg.MainActivity",
                ownPackage = ownPkg,
                activeImePkg = doubaoImePkg,
                isImeSystemOrNoLauncher = false,
                nowElapsedMs = 720_000L,
                isImeOverlayWindow = isMainActivityOverlay
            )
        )
        assertEquals(doubaoImePkg, tracker.resolveCurrentForeground(ownPkg, 720_100L, isInteractive = true, isKeyguardLocked = false))
    }

    // ==================== 3. P1: 亮屏停在锁屏壁纸未解锁期间严格停表 ====================

    @Test
    fun keyguardLocked_returnsNullForegroundToPreventLockscreenBillingLeak() {
        val tracker = ForegroundPackageTracker()
        val ownPkg = "com.tjz.padguard"
        val wxPkg = "com.tencent.mm"

        tracker.onUsageEventsBatch(
            events = listOf(ObservedUsageEvent(20_000L, UsageEventKind.ACTIVITY_RESUMED, wxPkg)),
            nowWallMs = 20_500L,
            nowElapsedMs = 20_500L,
            isInteractive = true,
            isKeyguardLocked = false
        )
        assertEquals(wxPkg, tracker.resolveCurrentForeground(ownPkg, 20_500L, isInteractive = true, isKeyguardLocked = false))

        // 按亮屏幕停留在锁屏界面（isInteractive = true, isKeyguardLocked = true）-> 必须返回 null 停表！
        assertNull(tracker.resolveCurrentForeground(ownPkg, 25_000L, isInteractive = true, isKeyguardLocked = true))

        // 滑动解锁后（isKeyguardLocked = false）正常恢复前台识别
        assertEquals(wxPkg, tracker.resolveCurrentForeground(ownPkg, 26_000L, isInteractive = true, isKeyguardLocked = false))
    }

    // ==================== 4. P1: 共享分类下 CUSTOM_STANDALONE 独立规则应用纳入跨分类总池 ====================

    @Test
    fun sharedTimingCategory_countsBothSharedBucketAndCustomStandaloneAppsInQuotaPool() {
        val todayKey = "2026-12-26"
        val gamesCat = CategoryConfig(
            id = CategoryConfig.ID_GAMES,
            name = "游戏",
            sharedTimingEnabled = true
        )
        val videoCat = CategoryConfig(
            id = CategoryConfig.ID_REWARD,
            name = "视频",
            sharedTimingEnabled = true
        )
        val catMap = mapOf(gamesCat.id to gamesCat, videoCat.id to videoCat)
        val pvzFollow = AppRule(
            packageName = "com.ea.game.pvzfree_row",
            appLabel = "植物大战僵尸",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_GAMES,
            policyMode = AppPolicyInheritance.FOLLOW_CATEGORY
        )
        val eggyStandalone = AppRule(
            packageName = "com.netease.party",
            appLabel = "蛋仔派对",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_GAMES,
            policyMode = AppPolicyInheritance.CUSTOM_STANDALONE
        )
        val xhsFollow = AppRule(
            packageName = "com.xingin.xhs",
            appLabel = "小红书",
            allowedInLauncher = true,
            categoryId = CategoryConfig.ID_REWARD,
            policyMode = AppPolicyInheritance.FOLLOW_CATEGORY
        )
        val pool = QuotaPoolConfig(
            id = "pool_ent",
            name = "娱乐总池",
            categoryIds = listOf(CategoryConfig.ID_REWARD, CategoryConfig.ID_GAMES),
            dailyLimitSec = 40 * 60,
            enabled = true
        )
        val states = mapOf(
            AppRuntimeState.categoryStateKey(CategoryConfig.ID_REWARD) to AppRuntimeState(
                AppRuntimeState.categoryStateKey(CategoryConfig.ID_REWARD),
                todayKey,
                todayUsedSec = 10 * 60
            ),
            AppRuntimeState.categoryStateKey(CategoryConfig.ID_GAMES) to AppRuntimeState(
                AppRuntimeState.categoryStateKey(CategoryConfig.ID_GAMES),
                todayKey,
                todayUsedSec = 15 * 60
            ),
            "com.netease.party" to AppRuntimeState(
                "com.netease.party",
                todayKey,
                todayUsedSec = 14 * 60
            )
        )

        // 总计应为：视频共享桶 10m + 游戏共享桶 15m + 蛋仔派对独立桶 14m = 39m (2340s)
        val used = SessionStateMachine.computeQuotaPoolUsedSec(
            pool = pool,
            catMap = catMap,
            allRules = listOf(pvzFollow, eggyStandalone, xhsFollow),
            states = states,
            todayKey = todayKey
        )
        assertEquals(39 * 60, used)

        // 当蛋仔派对正在前台再走 60 秒（overrideKey = "com.netease.party" -> 15m）时，总池精确达 40m 触发上限
        val usedWithOverride = SessionStateMachine.computeQuotaPoolUsedSec(
            pool = pool,
            catMap = catMap,
            allRules = listOf(pvzFollow, eggyStandalone, xhsFollow),
            states = states,
            todayKey = todayKey,
            overrideKey = "com.netease.party",
            overrideState = AppRuntimeState("com.netease.party", todayKey, todayUsedSec = 15 * 60)
        )
        assertEquals(40 * 60, usedWithOverride)
    }

    // ==================== 5. P2: 长会话每 60 秒增量落盘幂等合并（防断电丢账且不拆碎时间轴） ====================

    @Test
    fun dailyUsageReport_upsertSessionProgress_checkpointsIdempotentlyWithoutSplittingTimeline() {
        val pkg = "com.xes.cloudlearning.hd"
        var report = DailyUsageReport(dateKey = "2026-12-26")
            .recordLaunch(
                packageName = pkg,
                appLabel = "学而思HD",
                categoryId = CategoryConfig.ID_STUDY,
                categoryName = "学习",
                childId = "child_1",
                childName = "宝贝"
            )

        // 第 60 秒首次增量检查点
        report = report.upsertSessionProgress(
            packageName = pkg,
            appLabel = "学而思HD",
            categoryId = CategoryConfig.ID_STUDY,
            categoryName = "学习",
            startEpochSec = 1_000L,
            endEpochSec = 1_060L,
            durationSec = 60,
            previouslyPersistedSec = 0,
            childId = "child_1",
            childName = "宝贝"
        )
        assertEquals(60, report.totalUsageSec)
        assertEquals(1, report.totalLaunches)
        assertEquals(1, report.sessions.size)
        assertEquals(60, report.sessions.single().durationSec)

        // 第 120 秒第二次增量检查点：原地更新同一条 session，绝不新增第二条碎片记录
        report = report.upsertSessionProgress(
            packageName = pkg,
            appLabel = "学而思HD",
            categoryId = CategoryConfig.ID_STUDY,
            categoryName = "学习",
            startEpochSec = 1_000L,
            endEpochSec = 1_120L,
            durationSec = 120,
            previouslyPersistedSec = 60,
            childId = "child_1",
            childName = "宝贝"
        )
        assertEquals(120, report.totalUsageSec)
        assertEquals(1, report.sessions.size)
        assertEquals(120, report.sessions.single().durationSec)

        // 第 145 秒退出应用最终封口：仅补齐最后 25 秒差额，总计精确 145 秒、启动 1 次、时间轴仅 1 段
        report = report.upsertSessionProgress(
            packageName = pkg,
            appLabel = "学而思HD",
            categoryId = CategoryConfig.ID_STUDY,
            categoryName = "学习",
            startEpochSec = 1_000L,
            endEpochSec = 1_145L,
            durationSec = 145,
            previouslyPersistedSec = 120,
            childId = "child_1",
            childName = "宝贝"
        )
        assertEquals(145, report.totalUsageSec)
        assertEquals(1, report.totalLaunches)
        assertEquals(1, report.sessions.size)
        assertEquals(1_000L, report.sessions.single().startEpochSec)
        assertEquals(1_145L, report.sessions.single().endEpochSec)
        assertEquals(145, report.sessions.single().durationSec)
        assertEquals(145, report.filterByChild("child_1").totalUsageSec)
    }
}
