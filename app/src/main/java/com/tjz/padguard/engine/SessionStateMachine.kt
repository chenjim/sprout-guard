package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.ScheduleRule
import com.tjz.padguard.policy.SleepScheduleConfig
import java.time.LocalDate

sealed class BlockReason {
    data object NotAllowlisted : BlockReason()
    data object DeviceFrozen : BlockReason()
    data object ChildFaceRequired : BlockReason()
    data class ChildFaceRenewalRequired(val childName: String, val renewalMinutes: Int) : BlockReason()
    data class ChildAppRestricted(val childName: String) : BlockReason()
    data object ScheduleBlocked : BlockReason()
    data object HomeworkStudyOnly : BlockReason()
    data class SingleAppFocusOnly(val focusAppLabel: String) : BlockReason()
    data class SleepTime(val windowDesc: String) : BlockReason()
    data class OutsideTimeWindow(val allowedDesc: String) : BlockReason()
    data class InCooldown(val remainingCooldownSec: Int) : BlockReason()
    data class DailyQuotaExhausted(val quotaSec: Int) : BlockReason()
    data class SharedPoolExhausted(val poolName: String, val limitSec: Int) : BlockReason()
}

data class AppEvaluation(
    val updatedState: AppRuntimeState,
    val isAllowedNow: Boolean,
    val blockReason: BlockReason? = null,
    val effectiveRemainingSec: Int? = null,
    val shouldWarnHeadsUp: Boolean = false,
    val justTriggeredFuse: Boolean = false,
    val isUnlimitedAndFree: Boolean = false
)

object SessionStateMachine {

    /**
     * 统一顶层评估管线（纯 JVM，供 PolicyStore.evaluateApp 与单元测试共享同一套优先级顺序）：
     * 1. 最高优先级：整机停用锁（DeviceFrozen）一票否决——高于单应用专注（含不限时专注）、写作业模式与任何临时加时；
     * 1.5 多孩子未认领身份（ChildFaceRequired）/ 连续使用满时待眨眼复核（ChildFaceRenewalRequired）/ 按孩子专属禁用应用（ChildAppRestricted）；
     * 2. 次高优先级：单应用专注锁定（SingleAppFocus）；
     * 3. 常规分类/独立日程与睡眠评估；
     * 4. 写作业模式（仅留学习）与跨分类共享总时长池收口。
     */
    fun evaluateWithOverrides(
        packageName: String,
        allowedInLauncher: Boolean,
        effectiveSchedule: ScheduleRule,
        rawState: AppRuntimeState,
        appBonusGraceUntilEpochSec: Long,
        appBonusExcludeSharedUntilEpochSec: Long,
        sleepSchedule: SleepScheduleConfig,
        sleepBypassUntilEpochSec: Long,
        deviceFrozen: Boolean,
        childIdentityMissing: Boolean = false,
        childRenewalRequired: Boolean = false,
        activeChildName: String = "",
        childRenewalMinutes: Int = 20,
        blockedForActiveChild: Boolean = false,
        singleFocusActive: Boolean,
        singleFocusPackage: String,
        singleFocusLabel: String,
        singleFocusUnlimited: Boolean,
        homeworkStudyOnlyEnabled: Boolean,
        isStudyCategory: Boolean,
        nowEpochSec: Long,
        today: LocalDate,
        minuteOfDay: Int,
        isForegroundTick: Boolean,
        deltaSec: Int,
        warningLeadSec: Int
    ): AppEvaluation {
        val normalizedState = if (rawState.dateKey != today.toString()) {
            rawState.copy(
                dateKey = today.toString(),
                todayUsedSec = 0,
                currentSessionUsedSec = 0,
                bonusGraceUntilEpochSec = TemporaryBonusPolicy.normalizeBonusAcrossDay(
                    stateDateKey = rawState.dateKey,
                    today = today,
                    bonusUntilEpochSec = rawState.bonusGraceUntilEpochSec,
                    nowEpochSec = nowEpochSec
                ),
                bonusExcludeSharedUntilEpochSec = TemporaryBonusPolicy.normalizeBonusAcrossDay(
                    stateDateKey = rawState.dateKey,
                    today = today,
                    bonusUntilEpochSec = rawState.bonusExcludeSharedUntilEpochSec,
                    nowEpochSec = nowEpochSec
                ),
                warnedInCurrentSession = false
            )
        } else {
            rawState
        }

        // 1. 绝对最高优先级：整机停用锁（必须在 singleFocus 分支之前执行！）
        if (deviceFrozen) {
            val base = AppEvaluation(
                updatedState = normalizedState,
                isAllowedNow = false,
                blockReason = BlockReason.DeviceFrozen
            )
            return applyDeviceFreezeCap(
                eval = base,
                deviceFrozen = true,
                isForegroundTick = isForegroundTick
            )
        }

        // 1.5 多孩子模式未识别使用人：高于单应用专注、不限时与任何临时加时，防止无主免计时
        if (childIdentityMissing) {
            return AppEvaluation(
                updatedState = normalizedState,
                isAllowedNow = false,
                blockReason = BlockReason.ChildFaceRequired,
                effectiveRemainingSec = 0,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = isForegroundTick,
                isUnlimitedAndFree = false
            )
        }

        // 1.6 多孩子连续使用到期复核：高于单应用专注、不限时与临时加时，防止中途不锁屏递给其他孩子代玩
        if (childRenewalRequired) {
            return AppEvaluation(
                updatedState = normalizedState,
                isAllowedNow = false,
                blockReason = BlockReason.ChildFaceRenewalRequired(
                    childName = activeChildName.ifBlank { "当前小朋友" },
                    renewalMinutes = childRenewalMinutes.coerceAtLeast(1)
                ),
                effectiveRemainingSec = 0,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = isForegroundTick,
                isUnlimitedAndFree = false
            )
        }

        // 1.7 当前活跃孩子的专属隐藏/禁用应用：高于单应用专注与低阶加时，杜绝低龄孩子借口令越权使用高年级应用
        if (blockedForActiveChild) {
            return AppEvaluation(
                updatedState = normalizedState,
                isAllowedNow = false,
                blockReason = BlockReason.ChildAppRestricted(
                    childName = activeChildName.ifBlank { "当前小朋友" }
                ),
                effectiveRemainingSec = 0,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = isForegroundTick,
                isUnlimitedAndFree = false
            )
        }

        // 2. 单应用专注锁定
        if (singleFocusActive && singleFocusPackage.isNotBlank()) {
            if (packageName != singleFocusPackage) {
                return AppEvaluation(
                    updatedState = normalizedState,
                    isAllowedNow = false,
                    blockReason = BlockReason.SingleAppFocusOnly(singleFocusLabel)
                )
            }
            val focusSchedule = if (singleFocusUnlimited) {
                ScheduleRule.unlimited()
            } else {
                effectiveSchedule
            }
            return evaluateSchedule(
                allowedInLauncher = true,
                schedule = focusSchedule,
                rawState = normalizedState,
                appBonusGraceUntilEpochSec = appBonusGraceUntilEpochSec,
                appBonusExcludeSharedUntilEpochSec = appBonusExcludeSharedUntilEpochSec,
                sleepSchedule = sleepSchedule,
                sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
                nowEpochSec = nowEpochSec,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = isForegroundTick,
                deltaSec = deltaSec,
                warningLeadSec = warningLeadSec
            )
        }

        // 3. 常规日程与睡眠状态机
        var eval = evaluateSchedule(
            allowedInLauncher = allowedInLauncher,
            schedule = effectiveSchedule,
            rawState = normalizedState,
            appBonusGraceUntilEpochSec = appBonusGraceUntilEpochSec,
            appBonusExcludeSharedUntilEpochSec = appBonusExcludeSharedUntilEpochSec,
            sleepSchedule = sleepSchedule,
            sleepBypassUntilEpochSec = sleepBypassUntilEpochSec,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = minuteOfDay,
            isForegroundTick = isForegroundTick,
            deltaSec = deltaSec,
            warningLeadSec = warningLeadSec
        )

        // 4. 叠加写作业专注模式（家长临时加时期间豁免）
        val hasActiveBonus = maxOf(eval.updatedState.bonusGraceUntilEpochSec, appBonusGraceUntilEpochSec) > nowEpochSec
        if (eval.isAllowedNow && homeworkStudyOnlyEnabled) {
            eval = applyHomeworkStudyOnlyCap(
                eval = eval,
                homeworkStudyOnlyEnabled = true,
                isStudyCategory = isStudyCategory,
                hasActiveBonusGrace = hasActiveBonus,
                isForegroundTick = isForegroundTick
            )
        }
        return eval
    }

    /**
     * 最高优先级「整机停用锁（含学习全部锁定，仅留紧急呼叫）」约束：
     * - 优先级高于单应用专注、写作业模式、睡眠时段与一切临时加时；
     * - 开启后不随到点或跨日自动解除，只能由家长显式解锁。
     */
    fun applyDeviceFreezeCap(
        eval: AppEvaluation,
        deviceFrozen: Boolean,
        isForegroundTick: Boolean
    ): AppEvaluation {
        if (!deviceFrozen) return eval
        return eval.copy(
            isAllowedNow = false,
            blockReason = BlockReason.DeviceFrozen,
            effectiveRemainingSec = 0,
            shouldWarnHeadsUp = false,
            justTriggeredFuse = isForegroundTick,
            isUnlimitedAndFree = false
        )
    }

    /**
     * 叠加「写作业专注模式（一键仅留学习）」约束（纯函数，便于 JVM 单测验证）：
     * - 开启后仅放行「学习」分类（CategoryConfig.ID_STUDY），其余音频/视频/游戏/工具一律锁死；
     * - 家长当面或远程临时放行（hasActiveBonusGrace = true）仍优先豁免。
     */
    fun applyHomeworkStudyOnlyCap(
        eval: AppEvaluation,
        homeworkStudyOnlyEnabled: Boolean,
        isStudyCategory: Boolean,
        hasActiveBonusGrace: Boolean,
        isForegroundTick: Boolean
    ): AppEvaluation {
        if (!homeworkStudyOnlyEnabled || isStudyCategory || hasActiveBonusGrace || !eval.isAllowedNow) {
            return eval
        }
        return eval.copy(
            isAllowedNow = false,
            blockReason = BlockReason.HomeworkStudyOnly,
            effectiveRemainingSec = 0,
            shouldWarnHeadsUp = false,
            justTriggeredFuse = isForegroundTick,
            isUnlimitedAndFree = false
        )
    }

    /**
     * 叠加可选「跨分类总时长上限池」约束（纯函数，便于单元测试验证）：
     * - 仅在应用当前放行、未处于口令临时加时豁免、且总池已启用且有上限时生效；
     * - 若池内所有分类今日合计已用时长达到总池上限，立即拦截并给出 SharedPoolExhausted；
     * - 否则将有效剩余时长收紧至 min(自身剩余, 池剩余)，并在临近池上限时触发保存提醒。
     */
    fun applySharedPoolCap(
        eval: AppEvaluation,
        poolName: String,
        poolDailyLimitSec: Int,
        poolUsedSec: Int,
        hasActiveBonusGrace: Boolean,
        isForegroundTick: Boolean,
        warningLeadSec: Int = 60
    ): AppEvaluation {
        if (!eval.isAllowedNow || hasActiveBonusGrace || poolDailyLimitSec <= 0) return eval
        val poolRemainSec = (poolDailyLimitSec - poolUsedSec).coerceAtLeast(0)
        if (poolRemainSec <= 0) {
            return eval.copy(
                isAllowedNow = false,
                blockReason = BlockReason.SharedPoolExhausted(poolName, poolDailyLimitSec),
                effectiveRemainingSec = 0,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = isForegroundTick,
                isUnlimitedAndFree = false
            )
        }
        val tightenedRemain = minOf(eval.effectiveRemainingSec ?: poolRemainSec, poolRemainSec)
        val shouldWarnPool = isForegroundTick &&
            poolRemainSec in 1..warningLeadSec &&
            !eval.updatedState.warnedInCurrentSession
        val nextState = if (shouldWarnPool) {
            eval.updatedState.copy(warnedInCurrentSession = true)
        } else {
            eval.updatedState
        }
        return eval.copy(
            updatedState = nextState,
            effectiveRemainingSec = tightenedRemain,
            shouldWarnHeadsUp = eval.shouldWarnHeadsUp || shouldWarnPool,
            isUnlimitedAndFree = false
        )
    }

    /** 兼容旧版直接传入 AppRule 的调用（单元测试兼容） */
    fun evaluateAndStep(
        rule: AppRule,
        rawState: AppRuntimeState,
        nowEpochSec: Long,
        today: LocalDate,
        minuteOfDay: Int,
        isForegroundTick: Boolean,
        deltaSec: Int = 1,
        warningLeadSec: Int = 60
    ): AppEvaluation {
        val schedule = ScheduleRule(
            singleSessionLimitSec = rule.singleSessionLimitSec,
            cooldownSec = rule.cooldownSec,
            mergeWindowSec = rule.mergeWindowSec,
            dailyQuotaSec = rule.dailyQuotaFor(today),
            allowedWindows = rule.allowedWindows
        )
        return evaluateSchedule(
            allowedInLauncher = rule.allowedInLauncher,
            schedule = schedule,
            rawState = rawState,
            appBonusGraceUntilEpochSec = rawState.bonusGraceUntilEpochSec,
            appBonusExcludeSharedUntilEpochSec = rawState.bonusExcludeSharedUntilEpochSec,
            sleepSchedule = SleepScheduleConfig(enabled = false),
            sleepBypassUntilEpochSec = 0L,
            nowEpochSec = nowEpochSec,
            today = today,
            minuteOfDay = minuteOfDay,
            isForegroundTick = isForegroundTick,
            deltaSec = deltaSec,
            warningLeadSec = warningLeadSec
        )
    }

    /**
     * 核心控时状态机（统一支持：分类共享状态、单应用特例、睡眠时段、单令牌一键同时绕过所有限制、网课零遮拦）
     */
    fun evaluateSchedule(
        allowedInLauncher: Boolean,
        schedule: ScheduleRule,
        rawState: AppRuntimeState,
        appBonusGraceUntilEpochSec: Long,
        sleepSchedule: SleepScheduleConfig,
        sleepBypassUntilEpochSec: Long,
        nowEpochSec: Long,
        today: LocalDate,
        minuteOfDay: Int,
        isForegroundTick: Boolean,
        deltaSec: Int = 1,
        warningLeadSec: Int = 60,
        appBonusExcludeSharedUntilEpochSec: Long = rawState.bonusExcludeSharedUntilEpochSec
    ): AppEvaluation {
        val todayKey = today.toString()

        var state = if (rawState.dateKey != todayKey) {
            rawState.copy(
                dateKey = todayKey,
                todayUsedSec = 0,
                currentSessionUsedSec = 0,
                bonusGraceUntilEpochSec = TemporaryBonusPolicy.normalizeBonusAcrossDay(
                    stateDateKey = rawState.dateKey,
                    today = today,
                    bonusUntilEpochSec = rawState.bonusGraceUntilEpochSec,
                    nowEpochSec = nowEpochSec
                ),
                bonusExcludeSharedUntilEpochSec = TemporaryBonusPolicy.normalizeBonusAcrossDay(
                    stateDateKey = rawState.dateKey,
                    today = today,
                    bonusUntilEpochSec = rawState.bonusExcludeSharedUntilEpochSec,
                    nowEpochSec = nowEpochSec
                ),
                warnedInCurrentSession = false
            )
        } else {
            rawState
        }

        if (!allowedInLauncher) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.NotAllowlisted
            )
        }

        // 防切桌面刷零合并窗口：非前台空闲满 mergeWindowSec 才清零本次会话计时
        if (!isForegroundTick && state.currentSessionUsedSec > 0 && state.lastForegroundEpochSec > 0L) {
            val idleSec = nowEpochSec - state.lastForegroundEpochSec
            if (idleSec >= schedule.mergeWindowSec) {
                state = state.copy(
                    currentSessionUsedSec = 0,
                    warnedInCurrentSession = false
                )
            }
        }

        // 1. 最高优先级：临时加时/单次访问令牌（1 个口令或家长当面临时解锁即可同时绕过睡眠+冷却+日限额+开放时段）
        val effectiveBonusUntil = maxOf(state.bonusGraceUntilEpochSec, appBonusGraceUntilEpochSec)
        if (effectiveBonusUntil > nowEpochSec) {
            val excludeSharedNow = maxOf(
                state.bonusExcludeSharedUntilEpochSec,
                appBonusExcludeSharedUntilEpochSec
            ) > nowEpochSec
            var graceRem = (effectiveBonusUntil - nowEpochSec).toInt()
            var fireWarn = false
            if (isForegroundTick && deltaSec > 0) {
                state = state.copy(
                    todayUsedSec = if (excludeSharedNow) state.todayUsedSec else state.todayUsedSec + deltaSec,
                    lastForegroundEpochSec = nowEpochSec
                )
                graceRem = (effectiveBonusUntil - nowEpochSec).toInt().coerceAtLeast(0)
                if (graceRem in 1..warningLeadSec && !state.warnedInCurrentSession) {
                    fireWarn = true
                    state = state.copy(warnedInCurrentSession = true)
                }
            }
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = graceRem > 0,
                effectiveRemainingSec = graceRem,
                shouldWarnHeadsUp = fireWarn,
                justTriggeredFuse = isForegroundTick && graceRem == 0
            )
        }

        // 1.5 时段禁止规则（例如游戏周一至周五不许玩，临时加时仍可破例）
        if (schedule.blocked) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.ScheduleBlocked,
                effectiveRemainingSec = 0,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = isForegroundTick,
                isUnlimitedAndFree = false
            )
        }

        // 2. 全平板睡眠时段检查（可由家长临时关闭本次睡眠或单次口令绕过）
        val sleepActiveNow = sleepSchedule.isInSleepWindow(minuteOfDay) &&
            sleepBypassUntilEpochSec <= nowEpochSec &&
            (!schedule.isCompletelyUnlimited || sleepSchedule.applyToUnlimitedApps)
        if (sleepActiveNow) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.SleepTime(sleepSchedule.formatDisplay())
            )
        }

        // 3. 网课 / 不限时应用绝对零遮拦快速通道：不触发冷却、不触发提醒、不挂起
        if (schedule.isCompletelyUnlimited) {
            if (isForegroundTick && deltaSec > 0) {
                state = state.copy(
                    todayUsedSec = state.todayUsedSec + deltaSec,
                    lastForegroundEpochSec = nowEpochSec,
                    cooldownUntilEpochSec = 0L,
                    currentSessionUsedSec = 0,
                    warnedInCurrentSession = false
                )
            }
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = true,
                effectiveRemainingSec = null,
                shouldWarnHeadsUp = false,
                justTriggeredFuse = false,
                isUnlimitedAndFree = true
            )
        }

        // 4. 强制休息冷却检查
        if (state.cooldownUntilEpochSec > nowEpochSec) {
            val cdRem = (state.cooldownUntilEpochSec - nowEpochSec).toInt()
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.InCooldown(cdRem)
            )
        } else if (state.cooldownUntilEpochSec != 0L) {
            state = state.copy(
                cooldownUntilEpochSec = 0L,
                currentSessionUsedSec = 0,
                warnedInCurrentSession = false
            )
        }

        // 5. 当日总时长上限检查
        val dailyQuota = schedule.dailyQuotaSec
        if (dailyQuota > 0 && state.todayUsedSec >= dailyQuota) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.DailyQuotaExhausted(dailyQuota)
            )
        }

        // 6. 开放时间窗检查
        if (schedule.allowedWindows.isNotEmpty() && schedule.allowedWindows.none { it.contains(minuteOfDay) }) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.OutsideTimeWindow(schedule.formatWindowsInput())
            )
        }

        // 非前台查询（用于桌面卡片显示/策略同步）
        if (!isForegroundTick || deltaSec <= 0) {
            val rem = computeEffectiveRemaining(schedule, state, dailyQuota)
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = true,
                effectiveRemainingSec = rem
            )
        }

        // 前台计时步进
        if (state.currentSessionUsedSec > 0 && state.lastForegroundEpochSec > 0L) {
            val gap = nowEpochSec - state.lastForegroundEpochSec
            if (gap >= schedule.mergeWindowSec) {
                state = state.copy(
                    currentSessionUsedSec = 0,
                    warnedInCurrentSession = false
                )
            }
        }

        val newTodayUsed = state.todayUsedSec + deltaSec
        val newSessionUsed = state.currentSessionUsedSec + deltaSec
        state = state.copy(
            todayUsedSec = newTodayUsed,
            currentSessionUsedSec = newSessionUsed,
            lastForegroundEpochSec = nowEpochSec
        )

        val hitDaily = dailyQuota > 0 && newTodayUsed >= dailyQuota
        val hitSession = schedule.singleSessionLimitSec > 0 && newSessionUsed >= schedule.singleSessionLimitSec

        if (hitDaily) {
            return AppEvaluation(
                updatedState = state.copy(
                    currentSessionUsedSec = 0,
                    warnedInCurrentSession = false
                ),
                isAllowedNow = false,
                blockReason = BlockReason.DailyQuotaExhausted(dailyQuota),
                effectiveRemainingSec = 0,
                justTriggeredFuse = true
            )
        }

        if (hitSession) {
            val cdUntil = if (schedule.cooldownSec > 0) {
                nowEpochSec + schedule.cooldownSec
            } else {
                nowEpochSec + schedule.mergeWindowSec
            }
            return AppEvaluation(
                updatedState = state.copy(
                    currentSessionUsedSec = 0,
                    cooldownUntilEpochSec = cdUntil,
                    warnedInCurrentSession = false
                ),
                isAllowedNow = false,
                blockReason = BlockReason.InCooldown((cdUntil - nowEpochSec).toInt()),
                effectiveRemainingSec = 0,
                justTriggeredFuse = true
            )
        }

        val effectiveRem = computeEffectiveRemaining(schedule, state, dailyQuota)
        var fireWarn = false
        if (effectiveRem != null && effectiveRem in 1..warningLeadSec && !state.warnedInCurrentSession) {
            fireWarn = true
            state = state.copy(warnedInCurrentSession = true)
        }

        return AppEvaluation(
            updatedState = state,
            isAllowedNow = true,
            effectiveRemainingSec = effectiveRem,
            shouldWarnHeadsUp = fireWarn,
            justTriggeredFuse = false
        )
    }

    private fun computeEffectiveRemaining(
        schedule: ScheduleRule,
        state: AppRuntimeState,
        dailyQuota: Int
    ): Int? {
        val remSession = if (schedule.singleSessionLimitSec > 0) {
            (schedule.singleSessionLimitSec - state.currentSessionUsedSec).coerceAtLeast(0)
        } else null

        val remDaily = if (dailyQuota > 0) {
            (dailyQuota - state.todayUsedSec).coerceAtLeast(0)
        } else null

        return when {
            remSession != null && remDaily != null -> minOf(remSession, remDaily)
            remSession != null -> remSession
            remDaily != null -> remDaily
            else -> null
        }
    }
}
