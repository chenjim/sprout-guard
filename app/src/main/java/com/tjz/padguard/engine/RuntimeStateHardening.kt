package com.tjz.padguard.engine

import com.tjz.padguard.policy.AppRuntimeState
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.ScheduleRule
import java.time.LocalDate

/**
 * 纯 JVM 运行时状态原子合并器（P1 消除 UsageMonitorService 与远控/UI 并发写回竞态）：
 * - 若在 tick 评估期间发生全量重置/恢复快照/调试模拟（resetGeneration 递增），立即丢弃过期 tick 写入，绝不复活旧数据；
 * - 仅局部合并本轮真实发生变更的 key，绝不覆盖其他并发写入的未触及 key；
 * - 若同一 key 在本轮 tick 评估期间刚被远程/口令/家长当面授予临时加时（bonusGraceUntilEpochSec 增大），
 *   保留最新加时授权与已清零的冷却/本次会话计时，不被旧快照回写抹掉。
 */
object RuntimeStateMerger {

    data class TickStateCommitResult(
        val mergedStates: Map<String, AppRuntimeState>,
        val persistedAny: Boolean,
        val discardedStaleReset: Boolean
    )

    fun mergeTickChanges(
        latestPersisted: Map<String, AppRuntimeState>,
        baseResetGeneration: Long,
        currentResetGeneration: Long,
        changedEntries: Map<String, AppRuntimeState>,
        previousSnapshots: Map<String, AppRuntimeState?>
    ): TickStateCommitResult {
        if (changedEntries.isEmpty()) {
            return TickStateCommitResult(
                mergedStates = latestPersisted,
                persistedAny = false,
                discardedStaleReset = false
            )
        }
        if (currentResetGeneration != baseResetGeneration) {
            return TickStateCommitResult(
                mergedStates = latestPersisted,
                persistedAny = false,
                discardedStaleReset = true
            )
        }

        val merged = LinkedHashMap<String, AppRuntimeState>(latestPersisted)
        var mutated = false

        for ((key, nextState) in changedEntries) {
            val latest = latestPersisted[key]
            val prev = previousSnapshots[key]
            val resolved = mergeSingleKey(latest = latest, prev = prev, next = nextState)
            if (resolved != latest) {
                merged[key] = resolved
                mutated = true
            }
        }

        return TickStateCommitResult(
            mergedStates = merged,
            persistedAny = mutated,
            discardedStaleReset = false
        )
    }

    private fun mergeSingleKey(
        latest: AppRuntimeState?,
        prev: AppRuntimeState?,
        next: AppRuntimeState
    ): AppRuntimeState {
        if (latest == null || latest == prev) {
            return next
        }
        // 跨日已被并发写入更新，保留最新日期状态
        if (latest.dateKey != next.dateKey && latest.dateKey > next.dateKey) {
            return latest
        }

        val prevGrantSeq = prev?.bonusGrantEpochSec ?: 0L
        val prevBonus = prev?.bonusGraceUntilEpochSec ?: 0L
        val prevExclude = prev?.bonusExcludeSharedUntilEpochSec ?: 0L
        val bonusGrantedConcurrently =
            latest.bonusGrantEpochSec > prevGrantSeq ||
                latest.bonusGraceUntilEpochSec > prevBonus ||
                latest.bonusExcludeSharedUntilEpochSec > prevExclude

        if (bonusGrantedConcurrently) {
            val deltaToday = (next.todayUsedSec - (prev?.todayUsedSec ?: 0)).coerceAtLeast(0)
            val excludeSharedNow = latest.bonusExcludeSharedRemainingSec > 0 || (
                latest.bonusExcludeSharedUntilEpochSec > latest.lastForegroundEpochSec &&
                    latest.bonusExcludeSharedUntilEpochSec > next.lastForegroundEpochSec
                )
            return latest.copy(
                todayUsedSec = if (excludeSharedNow) latest.todayUsedSec else latest.todayUsedSec + deltaToday,
                lastForegroundEpochSec = maxOf(latest.lastForegroundEpochSec, next.lastForegroundEpochSec),
                cooldownUntilEpochSec = 0L,
                currentSessionUsedSec = 0,
                warnedInCurrentSession = false
            )
        }

        // 兜底合并：保留更大的已用时长、最新活跃时间戳与冷却；对前台扣减或入睡清零的 bonusRemainingSec 取较小值防止旧快照复活已用额度
        val prevHadBonus = prev != null && prev.hasAnyPersistedBonusFields()
        val nextClearedAllBonus = !next.hasAnyPersistedBonusFields()
        val mergedGrantSeq = maxOf(latest.bonusGrantEpochSec, next.bonusGrantEpochSec)
        val mergedBonusRem = if (prevHadBonus && nextClearedAllBonus) {
            0
        } else if (mergedGrantSeq > 0L) {
            minOf(latest.bonusRemainingSec, next.bonusRemainingSec)
        } else {
            maxOf(latest.bonusRemainingSec, next.bonusRemainingSec)
        }
        val mergedExcludeRem = if (prevHadBonus && nextClearedAllBonus) {
            0
        } else if (mergedGrantSeq > 0L) {
            minOf(latest.bonusExcludeSharedRemainingSec, next.bonusExcludeSharedRemainingSec).coerceAtMost(mergedBonusRem)
        } else {
            maxOf(latest.bonusExcludeSharedRemainingSec, next.bonusExcludeSharedRemainingSec)
        }
        val bonusExhaustedInNext = (mergedGrantSeq > 0L && mergedBonusRem <= 0) || (prevHadBonus && nextClearedAllBonus)
        return next.copy(
            todayUsedSec = maxOf(latest.todayUsedSec, next.todayUsedSec),
            currentSessionUsedSec = if (next.cooldownUntilEpochSec > 0L) {
                0
            } else {
                maxOf(latest.currentSessionUsedSec, next.currentSessionUsedSec)
            },
            lastForegroundEpochSec = maxOf(latest.lastForegroundEpochSec, next.lastForegroundEpochSec),
            cooldownUntilEpochSec = maxOf(latest.cooldownUntilEpochSec, next.cooldownUntilEpochSec),
            bonusRemainingSec = mergedBonusRem,
            bonusGrantedTotalSec = if (bonusExhaustedInNext) 0 else maxOf(latest.bonusGrantedTotalSec, next.bonusGrantedTotalSec),
            bonusExcludeSharedRemainingSec = if (bonusExhaustedInNext) 0 else mergedExcludeRem,
            bonusGrantEpochSec = mergedGrantSeq,
            bonusGraceUntilEpochSec = if (bonusExhaustedInNext) 0L else maxOf(latest.bonusGraceUntilEpochSec, next.bonusGraceUntilEpochSec),
            bonusExcludeSharedUntilEpochSec = if (bonusExhaustedInNext) {
                0L
            } else {
                maxOf(latest.bonusExcludeSharedUntilEpochSec, next.bonusExcludeSharedUntilEpochSec)
            },
            warnedInCurrentSession = latest.warnedInCurrentSession || next.warnedInCurrentSession
        )
    }
}

/**
 * 纯 JVM 调试模拟临近超时计算器（P2 模拟边界全面修复）：
 * - 显式拦截 blocked（工作日禁止）与不限时规则；
 * - 校验并钳制 reserveSec，保证绝不大于等于单次上限或日限额；
 * - 当日已用时长已满或 dailyQuota < singleSessionLimit 时，自动把 todayUsedSec 同步回拨至留足 safeReserve，
 *   彻底修复“模拟剩 30 秒却瞬间被日限额锁死”的边界 bug；
 * - 联动检查跨分类共享总时长池，必要时回拨或返回清晰提示，并彻底清理加时与不计共享标志。
 */
object NearTimeoutSimulator {

    sealed class SimulationOutcome {
        data class Rejected(val message: String) : SimulationOutcome()
        data class Ready(
            val updatedState: AppRuntimeState,
            val effectiveReserveSec: Int,
            val clearAppOwnOverrides: Boolean,
            val warningNote: String? = null
        ) : SimulationOutcome()
    }

    fun computeNearTimeoutState(
        appLabel: String,
        stateKey: String,
        packageName: String,
        effectiveRule: ScheduleRule,
        currentState: AppRuntimeState?,
        reserveSec: Int,
        nowEpochSec: Long,
        today: LocalDate,
        otherCategoriesPoolUsedSec: Int = 0,
        tightestPoolLimitSec: Int = 0
    ): SimulationOutcome {
        if (effectiveRule.blocked) {
            return SimulationOutcome.Rejected("「$appLabel」当前日期处于禁止使用状态，无法模拟倒计时")
        }
        val singleLimit = effectiveRule.singleSessionLimitSec
        val dailyQuota = effectiveRule.dailyQuotaSec
        if (singleLimit <= 0 && dailyQuota <= 0) {
            return SimulationOutcome.Rejected("「$appLabel」当前为不限时规则，无需模拟超时")
        }

        val minCap = listOf(singleLimit, dailyQuota).filter { it > 0 }.minOrNull() ?: 0
        if (minCap <= 1) {
            return SimulationOutcome.Rejected("「$appLabel」当前时长上限过短（${minCap} 秒），无法模拟倒计时")
        }

        val safeReserve = reserveSec.coerceIn(1, 300).coerceAtMost(minCap - 1)
        val todayKey = today.toString()
        val cur = currentState?.takeIf { it.dateKey == todayKey }
            ?: AppRuntimeState(stateKey, todayKey)

        var nextSessionUsed: Int
        var nextTodayUsed: Int

        when {
            singleLimit > 0 && dailyQuota > 0 -> {
                if (dailyQuota < singleLimit) {
                    nextTodayUsed = (dailyQuota - safeReserve).coerceAtLeast(0)
                    nextSessionUsed = minOf(nextTodayUsed, (singleLimit - safeReserve).coerceAtLeast(0))
                } else {
                    nextSessionUsed = (singleLimit - safeReserve).coerceAtLeast(0)
                    val maxAllowedToday = (dailyQuota - safeReserve).coerceAtLeast(0)
                    nextTodayUsed = maxOf(cur.todayUsedSec, nextSessionUsed).coerceAtMost(maxAllowedToday)
                }
            }
            singleLimit > 0 -> {
                nextSessionUsed = (singleLimit - safeReserve).coerceAtLeast(0)
                nextTodayUsed = maxOf(cur.todayUsedSec, nextSessionUsed)
            }
            else -> {
                nextSessionUsed = 0
                nextTodayUsed = (dailyQuota - safeReserve).coerceAtLeast(0)
            }
        }

        var warningNote: String? = null
        if (tightestPoolLimitSec > 0) {
            val poolRoomForThisKey = (tightestPoolLimitSec - otherCategoriesPoolUsedSec - safeReserve)
            if (poolRoomForThisKey < 0) {
                warningNote = "注意：所属跨分类共享总池已被其他分类占满或临近上限，实测可能立即触发总池拦截"
            } else if (nextTodayUsed > poolRoomForThisKey) {
                nextTodayUsed = poolRoomForThisKey.coerceAtLeast(0)
                if (singleLimit <= 0) {
                    warningNote = "已自动结合跨分类共享总池剩余额度调整模拟基准"
                }
            }
        }

        val nextState = cur.copy(
            dateKey = todayKey,
            todayUsedSec = nextTodayUsed,
            currentSessionUsedSec = nextSessionUsed,
            lastForegroundEpochSec = nowEpochSec,
            cooldownUntilEpochSec = 0L,
            bonusRemainingSec = 0,
            bonusGrantedTotalSec = 0,
            bonusExcludeSharedRemainingSec = 0,
            bonusGraceUntilEpochSec = 0L,
            bonusExcludeSharedUntilEpochSec = 0L,
            warnedInCurrentSession = false
        )

        return SimulationOutcome.Ready(
            updatedState = nextState,
            effectiveReserveSec = safeReserve,
            clearAppOwnOverrides = stateKey != packageName,
            warningNote = warningNote
        )
    }
}

/**
 * 纯 JVM Device Owner 窗口与锁屏通知策略矩阵（P1 统一策略单一真源）：
 * 1. 全模式统一关闭 DISALLOW_CREATE_WINDOWS，避免 KioskController 与 GuardDeviceAdminReceiver 互相覆写，
 *    保护网课连麦浮窗/画中画与到期前 Toast 提醒正常显示；
 * 2. LOCKED 受控锁定模式下强制禁用锁屏通知与锁屏敏感通知内容，阻断在锁屏界面直接点击推送通知绕过受控桌面拉起应用；
 *    临时回桌面、永久解开及解除 Device Owner 时恢复默认放行。
 */
object KioskEnforcementPolicy {

    /** 对应 android.app.admin.DevicePolicyManager.LOCK_TASK_FEATURE_* 标准位掩码常量 */
    const val FEATURE_SYSTEM_INFO = 1 shl 0      // 1: 显示状态栏电量、Wi-Fi、信号等只读系统信息（不允许下拉）
    const val FEATURE_NOTIFICATIONS = 1 shl 1    // 2: 下拉通知栏（严禁开启，防下拉逃逸）
    const val FEATURE_HOME = 1 shl 2             // 4: 允许返回受控主桌面
    const val FEATURE_OVERVIEW = 1 shl 3         // 8: 最近任务列表（严禁开启）
    const val FEATURE_GLOBAL_ACTIONS = 1 shl 4   // 16: 电源菜单（默认关闭）
    const val FEATURE_KEYGUARD = 1 shl 5         // 32: 锁屏键盘保护

    data class DeviceOwnerWindowAndKeyguardPolicy(
        val disallowCreateWindows: Boolean,
        val disableKeyguardSecureNotifications: Boolean,
        val disableKeyguardUnredactedNotifications: Boolean,
        val lockTaskFeaturesMask: Int
    )

    fun defaultLockTaskFeaturesMask(): Int =
        FEATURE_SYSTEM_INFO or FEATURE_HOME or FEATURE_KEYGUARD

    fun resolveForMode(mode: GuardMode): DeviceOwnerWindowAndKeyguardPolicy {
        val lockKeyguardNotifications = mode == GuardMode.LOCKED
        return DeviceOwnerWindowAndKeyguardPolicy(
            disallowCreateWindows = false,
            disableKeyguardSecureNotifications = lockKeyguardNotifications,
            disableKeyguardUnredactedNotifications = lockKeyguardNotifications,
            lockTaskFeaturesMask = defaultLockTaskFeaturesMask()
        )
    }
}

/**
 * 纯 JVM 临时加时前台净额扣减、跨日边界封顶与分类共享状态对齐策略：
 * 1. 前台净使用时长扣减（P0 修复退回主界面仍在倒计时扣时）：授予加时写入 `bonusRemainingSec`（仅当前台 `isForegroundTick == true` 时扣减，
 *    退回受控桌面或息屏完全冻结不掉秒），`bonusGraceUntilEpochSec` 仅作为当日至次日 `00:30` 的有效期天际线；
 * 2. 单次与累计叠加硬上限 MAX_STACKED_BONUS_SEC（180 分钟），杜绝多次重放或连点无限累加；
 * 3. 跨自然日午夜防穿透：次日 `00:30` 后昨日残留加时自动归零失效，杜绝穿透凌晨 01:00~08:00 睡眠保护；
 * 4. 整机停用锁（DeviceFrozen）生效期间严禁写入任何临时加时；
 * 5. 分类启用 sharedTimingEnabled（stateKey = __cat__<id>）时，仅清零残留 currentSessionUsedSec，
 *    保留同分类冷却时间戳避免未获批同分类其他应用搭便车免冷却；且加时耗尽瞬间由状态机强制补进休息冷却。
 */
object TemporaryBonusPolicy {

    const val MAX_SINGLE_BONUS_MINUTES = 180
    const val MAX_STACKED_BONUS_SEC = 180 * 60L
    const val MAX_CROSS_MIDNIGHT_CARRY_SEC = 30 * 60L
    const val DEFAULT_BONUS_EXPIRY_BUFFER_MIN = 30
    const val BONUS_EXPIRY_BUFFER_UNLIMITED = 0
    const val MAX_BONUS_EXPIRY_BUFFER_MIN = 240

    fun computeBonusValidityUntil(
        nowEpochSec: Long,
        bonusRemainingSec: Int,
        nextMidnightEpochSec: Long,
        expiryBufferMinutes: Int = DEFAULT_BONUS_EXPIRY_BUFFER_MIN
    ): Long {
        val midnightTailCap = if (nextMidnightEpochSec > nowEpochSec) {
            nextMidnightEpochSec + MAX_CROSS_MIDNIGHT_CARRY_SEC
        } else {
            nowEpochSec + MAX_STACKED_BONUS_SEC
        }
        if (expiryBufferMinutes <= BONUS_EXPIRY_BUFFER_UNLIMITED) {
            return maxOf(midnightTailCap, nowEpochSec + 60L)
        }
        val safeBufSec = expiryBufferMinutes.coerceIn(1, MAX_BONUS_EXPIRY_BUFFER_MIN) * 60L
        val rawUntil = nowEpochSec + bonusRemainingSec.coerceAtLeast(0).toLong() + safeBufSec
        return minOf(rawUntil, midnightTailCap).coerceAtLeast(nowEpochSec + 60L)
    }

    fun normalizeBonusAcrossDay(
        stateDateKey: String,
        today: LocalDate,
        bonusUntilEpochSec: Long,
        nowEpochSec: Long,
        todayStartEpochSec: Long? = null
    ): Long {
        if (bonusUntilEpochSec <= nowEpochSec) return 0L
        val todayKey = today.toString()
        if (stateDateKey == todayKey) {
            return bonusUntilEpochSec
        }
        val yesterdayKey = today.minusDays(1).toString()
        if (stateDateKey != yesterdayKey) {
            return 0L
        }
        val midnightCap = if (todayStartEpochSec != null && todayStartEpochSec > 0L) {
            todayStartEpochSec + MAX_CROSS_MIDNIGHT_CARRY_SEC
        } else {
            nowEpochSec + MAX_CROSS_MIDNIGHT_CARRY_SEC
        }
        val clamped = minOf(bonusUntilEpochSec, midnightCap)
        return if (clamped > nowEpochSec) clamped else 0L
    }

    fun normalizeBonusStateAcrossDay(
        raw: AppRuntimeState,
        today: LocalDate,
        nowEpochSec: Long,
        todayStartEpochSec: Long? = null,
        expiryBufferMinutes: Int = BONUS_EXPIRY_BUFFER_UNLIMITED
    ): AppRuntimeState {
        val todayKey = today.toString()
        val normGraceUntil = normalizeBonusAcrossDay(
            stateDateKey = raw.dateKey,
            today = today,
            bonusUntilEpochSec = raw.bonusGraceUntilEpochSec,
            nowEpochSec = nowEpochSec,
            todayStartEpochSec = todayStartEpochSec
        )
        val normExcludeUntil = normalizeBonusAcrossDay(
            stateDateKey = raw.dateKey,
            today = today,
            bonusUntilEpochSec = raw.bonusExcludeSharedUntilEpochSec,
            nowEpochSec = nowEpochSec,
            todayStartEpochSec = todayStartEpochSec
        )

        if (raw.dateKey == todayKey) {
            var effectiveGraceUntil = raw.bonusGraceUntilEpochSec
            var effectiveExcludeUntil = raw.bonusExcludeSharedUntilEpochSec
            // 对升级前遗留或缩窄缓冲后的旧超长有效期（如旧版写死次日 00:30）按当前全局缓冲回溯收紧
            if (expiryBufferMinutes > BONUS_EXPIRY_BUFFER_UNLIMITED &&
                raw.bonusGrantEpochSec > 0L &&
                effectiveGraceUntil > 0L
            ) {
                val baseGrantedSec = maxOf(raw.bonusGrantedTotalSec, raw.bonusRemainingSec).coerceAtLeast(60)
                val safeBufSec = expiryBufferMinutes.coerceIn(1, MAX_BONUS_EXPIRY_BUFFER_MIN) * 60L
                val retroCap = raw.bonusGrantEpochSec + baseGrantedSec.toLong() + safeBufSec
                if (effectiveGraceUntil > retroCap) {
                    effectiveGraceUntil = retroCap
                }
                if (effectiveExcludeUntil > retroCap) {
                    effectiveExcludeUntil = retroCap
                }
            }
            if (effectiveGraceUntil in 1L..nowEpochSec) {
                return raw.copy(
                    bonusRemainingSec = 0,
                    bonusGrantedTotalSec = 0,
                    bonusExcludeSharedRemainingSec = 0,
                    bonusGraceUntilEpochSec = 0L,
                    bonusExcludeSharedUntilEpochSec = 0L
                )
            }
            val cappedRem = raw.bonusRemainingSec.coerceIn(0, MAX_STACKED_BONUS_SEC.toInt())
            return if (cappedRem == raw.bonusRemainingSec &&
                effectiveGraceUntil == raw.bonusGraceUntilEpochSec &&
                effectiveExcludeUntil == raw.bonusExcludeSharedUntilEpochSec
            ) {
                raw
            } else {
                raw.copy(
                    bonusRemainingSec = cappedRem,
                    bonusExcludeSharedRemainingSec = raw.bonusExcludeSharedRemainingSec.coerceIn(0, cappedRem),
                    bonusGraceUntilEpochSec = effectiveGraceUntil,
                    bonusExcludeSharedUntilEpochSec = effectiveExcludeUntil
                )
            }
        }

        // 跨日归一：清零今日累计与会话计数，昨日残留加时最多携带至次日 00:30
        if (normGraceUntil <= nowEpochSec) {
            return raw.copy(
                dateKey = todayKey,
                todayUsedSec = 0,
                currentSessionUsedSec = 0,
                bonusRemainingSec = 0,
                bonusGrantedTotalSec = 0,
                bonusExcludeSharedRemainingSec = 0,
                bonusGraceUntilEpochSec = 0L,
                bonusExcludeSharedUntilEpochSec = 0L,
                warnedInCurrentSession = false
            )
        }

        val maxCarrySec = (normGraceUntil - nowEpochSec).toInt().coerceIn(0, MAX_CROSS_MIDNIGHT_CARRY_SEC.toInt())
        val rawRem = if (raw.bonusGrantEpochSec > 0L || raw.bonusRemainingSec > 0) {
            raw.bonusRemainingSec
        } else {
            maxCarrySec
        }
        val carriedRem = minOf(rawRem, maxCarrySec).coerceAtLeast(0)
        val carriedExclude = minOf(raw.bonusExcludeSharedRemainingSec, carriedRem).coerceAtLeast(0)
        return raw.copy(
            dateKey = todayKey,
            todayUsedSec = 0,
            currentSessionUsedSec = 0,
            bonusRemainingSec = carriedRem,
            bonusGrantedTotalSec = if (carriedRem > 0) maxOf(raw.bonusGrantedTotalSec, carriedRem) else 0,
            bonusExcludeSharedRemainingSec = carriedExclude,
            bonusGraceUntilEpochSec = if (carriedRem > 0) normGraceUntil else 0L,
            bonusExcludeSharedUntilEpochSec = if (carriedExclude > 0) normExcludeUntil else 0L,
            warnedInCurrentSession = false
        )
    }

    fun applyBoundedBonusGrant(
        states: Map<String, AppRuntimeState>,
        packageName: String,
        stateKey: String,
        minutes: Int,
        nowEpochSec: Long,
        today: LocalDate,
        nextMidnightEpochSec: Long,
        excludeFromShared: Boolean,
        deviceFrozen: Boolean,
        expiryBufferMinutes: Int = DEFAULT_BONUS_EXPIRY_BUFFER_MIN
    ): Map<String, AppRuntimeState> {
        if (deviceFrozen || packageName.isBlank()) return states
        val safeMinutes = minutes.coerceIn(1, MAX_SINGLE_BONUS_MINUTES)
        val addSec = safeMinutes * 60
        val todayKey = today.toString()
        val all = LinkedHashMap<String, AppRuntimeState>(states)

        val rawApp = all[packageName] ?: AppRuntimeState(packageName, todayKey)
        val normalizedApp = normalizeBonusStateAcrossDay(
            raw = rawApp,
            today = today,
            nowEpochSec = nowEpochSec
        )

        val carriedRem = normalizedApp.effectiveBonusRemainingSec(nowEpochSec)
        val newBonusRem = (carriedRem + addSec).coerceIn(60, MAX_STACKED_BONUS_SEC.toInt())
        val prevTotal = if (carriedRem > 0) normalizedApp.bonusGrantedTotalSec else 0
        val newBonusTotal = maxOf(prevTotal, newBonusRem).coerceAtMost(MAX_STACKED_BONUS_SEC.toInt())
        val carriedExclude = normalizedApp.bonusExcludeSharedRemainingSec.coerceIn(0, carriedRem)
        val newExcludeRem = if (excludeFromShared) {
            (carriedExclude + addSec).coerceAtMost(newBonusRem)
        } else {
            carriedExclude
        }

        val validityUntil = computeBonusValidityUntil(
            nowEpochSec = nowEpochSec,
            bonusRemainingSec = newBonusRem,
            nextMidnightEpochSec = nextMidnightEpochSec,
            expiryBufferMinutes = expiryBufferMinutes
        )
        val nextGrantSeq = maxOf(nowEpochSec, rawApp.bonusGrantEpochSec + 1L)

        all[packageName] = normalizedApp.copy(
            cooldownUntilEpochSec = 0L,
            currentSessionUsedSec = 0,
            bonusRemainingSec = newBonusRem,
            bonusGrantedTotalSec = newBonusTotal,
            bonusExcludeSharedRemainingSec = newExcludeRem,
            bonusGrantEpochSec = nextGrantSeq,
            bonusGraceUntilEpochSec = validityUntil,
            bonusExcludeSharedUntilEpochSec = if (newExcludeRem > 0) validityUntil else 0L,
            warnedInCurrentSession = false
        )

        if (stateKey.isNotBlank() && stateKey != packageName) {
            val rawCat = all[stateKey]
            if (rawCat != null) {
                val catBase = if (rawCat.dateKey != todayKey) {
                    rawCat.copy(
                        dateKey = todayKey,
                        todayUsedSec = 0,
                        currentSessionUsedSec = 0,
                        cooldownUntilEpochSec = 0L,
                        bonusRemainingSec = 0,
                        bonusGrantedTotalSec = 0,
                        bonusExcludeSharedRemainingSec = 0,
                        bonusGraceUntilEpochSec = 0L,
                        bonusExcludeSharedUntilEpochSec = 0L,
                        warnedInCurrentSession = false
                    )
                } else {
                    rawCat.copy(
                        currentSessionUsedSec = 0,
                        warnedInCurrentSession = false
                    )
                }
                all[stateKey] = catBase
            }
        }
        return all
    }

    /**
     * 一键将指定应用的临时剩余时长精确覆写为目标分钟数：
     * - minutes <= 0：立即清零该应用的临时加时额度（整机停用状态下亦允许清零）；
     * - minutes > 0：将剩余时长直接设为 minutes（1..180 分），并按全局缓冲规则刷新有效期天际线。
     */
    fun applyExactBonusRemaining(
        states: Map<String, AppRuntimeState>,
        packageName: String,
        stateKey: String,
        minutes: Int,
        nowEpochSec: Long,
        today: LocalDate,
        nextMidnightEpochSec: Long,
        excludeFromShared: Boolean = false,
        deviceFrozen: Boolean = false,
        expiryBufferMinutes: Int = DEFAULT_BONUS_EXPIRY_BUFFER_MIN
    ): Map<String, AppRuntimeState> {
        if (packageName.isBlank()) return states
        val todayKey = today.toString()
        val all = LinkedHashMap<String, AppRuntimeState>(states)

        if (minutes <= 0) {
            val rawApp = all[packageName] ?: return all
            all[packageName] = rawApp.copy(
                bonusRemainingSec = 0,
                bonusGrantedTotalSec = 0,
                bonusExcludeSharedRemainingSec = 0,
                bonusGraceUntilEpochSec = 0L,
                bonusExcludeSharedUntilEpochSec = 0L,
                warnedInCurrentSession = false
            )
            return all
        }

        if (deviceFrozen) return states
        val safeMinutes = minutes.coerceIn(1, MAX_SINGLE_BONUS_MINUTES)
        val exactSec = safeMinutes * 60
        val rawApp = all[packageName] ?: AppRuntimeState(packageName, todayKey)
        val normalizedApp = normalizeBonusStateAcrossDay(
            raw = rawApp,
            today = today,
            nowEpochSec = nowEpochSec
        )
        val validityUntil = computeBonusValidityUntil(
            nowEpochSec = nowEpochSec,
            bonusRemainingSec = exactSec,
            nextMidnightEpochSec = nextMidnightEpochSec,
            expiryBufferMinutes = expiryBufferMinutes
        )
        val nextGrantSeq = maxOf(nowEpochSec, rawApp.bonusGrantEpochSec + 1L)
        val newExcludeRem = if (excludeFromShared) exactSec else 0

        all[packageName] = normalizedApp.copy(
            cooldownUntilEpochSec = 0L,
            currentSessionUsedSec = 0,
            bonusRemainingSec = exactSec,
            bonusGrantedTotalSec = exactSec,
            bonusExcludeSharedRemainingSec = newExcludeRem,
            bonusGrantEpochSec = nextGrantSeq,
            bonusGraceUntilEpochSec = validityUntil,
            bonusExcludeSharedUntilEpochSec = if (newExcludeRem > 0) validityUntil else 0L,
            warnedInCurrentSession = false
        )

        if (stateKey.isNotBlank() && stateKey != packageName) {
            val rawCat = all[stateKey]
            if (rawCat != null) {
                val catBase = if (rawCat.dateKey != todayKey) {
                    rawCat.copy(
                        dateKey = todayKey,
                        todayUsedSec = 0,
                        currentSessionUsedSec = 0,
                        cooldownUntilEpochSec = 0L,
                        bonusRemainingSec = 0,
                        bonusGrantedTotalSec = 0,
                        bonusExcludeSharedRemainingSec = 0,
                        bonusGraceUntilEpochSec = 0L,
                        bonusExcludeSharedUntilEpochSec = 0L,
                        warnedInCurrentSession = false
                    )
                } else {
                    rawCat.copy(
                        currentSessionUsedSec = 0,
                        warnedInCurrentSession = false
                    )
                }
                all[stateKey] = catBase
            }
        }
        return all
    }

    /**
     * 切入严格专注/停用模式时清零残留的临时加时额度（「清旧留新」）：
     * - 清零 bonusRemainingSec / bonusGrantedTotalSec / bonusExcludeSharedRemainingSec /
     *   bonusGraceUntilEpochSec / bonusExcludeSharedUntilEpochSec 与 warnedInCurrentSession；
     * - 保留 todayUsedSec、currentSessionUsedSec、cooldownUntilEpochSec、bonusGrantEpochSec 不受影响；
     * - keepPackages 中指定的包名（如单应用专注目标自身）可保留既有加时。
     */
    fun revokeAllActiveBonuses(
        states: Map<String, AppRuntimeState>,
        keepPackages: Set<String> = emptySet()
    ): Pair<Map<String, AppRuntimeState>, Int> {
        if (states.isEmpty()) return states to 0
        val updated = LinkedHashMap<String, AppRuntimeState>(states.size)
        var revokedCount = 0
        for ((key, st) in states) {
            val hasAnyBonus = st.bonusRemainingSec > 0 ||
                st.bonusGrantedTotalSec > 0 ||
                st.bonusExcludeSharedRemainingSec > 0 ||
                st.bonusGraceUntilEpochSec > 0L ||
                st.bonusExcludeSharedUntilEpochSec > 0L
            if (hasAnyBonus && key !in keepPackages) {
                updated[key] = st.copy(
                    bonusRemainingSec = 0,
                    bonusGrantedTotalSec = 0,
                    bonusExcludeSharedRemainingSec = 0,
                    bonusGraceUntilEpochSec = 0L,
                    bonusExcludeSharedUntilEpochSec = 0L,
                    warnedInCurrentSession = false
                )
                revokedCount += 1
            } else {
                updated[key] = st
            }
        }
        return updated to revokedCount
    }
}
