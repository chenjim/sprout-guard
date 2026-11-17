package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.AppRuntimeState
import java.time.LocalDate

sealed class BlockReason {
    data object NotAllowlisted : BlockReason()
    data class OutsideTimeWindow(val allowedDesc: String) : BlockReason()
    data class InCooldown(val remainingCooldownSec: Int) : BlockReason()
    data class DailyQuotaExhausted(val quotaSec: Int) : BlockReason()
}

data class AppEvaluation(
    val updatedState: AppRuntimeState,
    val isAllowedNow: Boolean,
    val blockReason: BlockReason? = null,
    val effectiveRemainingSec: Int? = null,
    val shouldWarnHeadsUp: Boolean = false,
    val justTriggeredFuse: Boolean = false
)

object SessionStateMachine {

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
        val todayKey = today.toString()

        var state = if (rawState.dateKey != todayKey) {
            rawState.copy(
                dateKey = todayKey,
                todayUsedSec = 0,
                currentSessionUsedSec = 0,
                warnedInCurrentSession = false
            )
        } else {
            rawState
        }

        if (!rule.allowedInLauncher) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.NotAllowlisted
            )
        }

        if (!isForegroundTick && state.currentSessionUsedSec > 0 && state.lastForegroundEpochSec > 0L) {
            val idleSec = nowEpochSec - state.lastForegroundEpochSec
            if (idleSec >= rule.mergeWindowSec) {
                state = state.copy(
                    currentSessionUsedSec = 0,
                    warnedInCurrentSession = false
                )
            }
        }

        if (state.bonusGraceUntilEpochSec > nowEpochSec) {
            var graceRem = (state.bonusGraceUntilEpochSec - nowEpochSec).toInt()
            var fireWarn = false
            if (isForegroundTick && deltaSec > 0) {
                state = state.copy(
                    todayUsedSec = state.todayUsedSec + deltaSec,
                    lastForegroundEpochSec = nowEpochSec
                )
                graceRem = (state.bonusGraceUntilEpochSec - nowEpochSec).toInt().coerceAtLeast(0)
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

        val dailyQuota = rule.dailyQuotaFor(today)
        if (dailyQuota > 0 && state.todayUsedSec >= dailyQuota) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.DailyQuotaExhausted(dailyQuota)
            )
        }

        if (rule.allowedWindows.isNotEmpty() && rule.allowedWindows.none { it.contains(minuteOfDay) }) {
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = false,
                blockReason = BlockReason.OutsideTimeWindow(rule.formatWindowsInput())
            )
        }

        if (!isForegroundTick || deltaSec <= 0) {
            val rem = computeEffectiveRemaining(rule, state, dailyQuota)
            return AppEvaluation(
                updatedState = state,
                isAllowedNow = true,
                effectiveRemainingSec = rem
            )
        }

        if (state.currentSessionUsedSec > 0 && state.lastForegroundEpochSec > 0L) {
            val gap = nowEpochSec - state.lastForegroundEpochSec
            if (gap >= rule.mergeWindowSec) {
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
        val hitSession = rule.singleSessionLimitSec > 0 && newSessionUsed >= rule.singleSessionLimitSec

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
            val cdUntil = if (rule.cooldownSec > 0) {
                nowEpochSec + rule.cooldownSec
            } else {
                nowEpochSec + rule.mergeWindowSec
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

        val effectiveRem = computeEffectiveRemaining(rule, state, dailyQuota)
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
        rule: AppRule,
        state: AppRuntimeState,
        dailyQuota: Int
    ): Int? {
        val remSession = if (rule.singleSessionLimitSec > 0) {
            (rule.singleSessionLimitSec - state.currentSessionUsedSec).coerceAtLeast(0)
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
