package com.tjz.padguard.security

/**
 * 纯 JVM 家长授权会话与高危二次验证（Step-Up Auth）状态机：
 * - 不依赖 android.os.SystemClock，所有方法显式传入 nowElapsedMs 以便确定性 JUnit 单测；
 * - 维护单调递增 credentialEpoch，修改密码/安全问题/远控密钥时立即吊销全部旧会话与旧票据；
 * - 区分前台活跃、内部子页面短切换（3 秒）、显式跳转系统设置维护宽限期（3 分钟），杜绝切后台永久免管控；
 * - 禁止 Activity 重建（onCreate）自动续期已过期会话；
 * - 高危操作必须经过近期密码验证（签发绑定动作类型的 3 分钟提交窗口短期票据，受会话硬上限约束且单次消费即失效）。
 */
class ParentAuthSessionManager(
    initialEpoch: Long = 1L,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val hardTimeoutMs: Long = DEFAULT_HARD_TIMEOUT_MS
) {

    enum class HighRiskAction {
        CHANGE_PIN,
        CHANGE_SECURITY_QUESTIONS,
        MANAGE_PARENT_FACE,
        ENABLE_PERMANENT_UNLOCK,
        MANAGE_TOTP_SECRET,
        MANAGE_REMOTE_SECRET,
        IMPORT_CONFIG_BACKUP,
        RELEASE_DEVICE_OWNER
    }

    data class SessionSnapshot(
        val epoch: Long,
        val grantedAtElapsedMs: Long,
        val idleDeadlineElapsedMs: Long,
        val hardDeadlineElapsedMs: Long,
        val inForeground: Boolean,
        val internalTransitionUntilElapsedMs: Long,
        val externalSettingsGraceUntilElapsedMs: Long
    )

    private data class StepUpToken(
        val action: HighRiskAction,
        val epoch: Long,
        val expiresAtElapsedMs: Long
    )

    private val lock = Any()
    private var credentialEpoch: Long = initialEpoch.coerceAtLeast(1L)
    private var session: SessionSnapshot? = null
    private var stepUpToken: StepUpToken? = null
    private var emergencyRecoveryVisibleUntilElapsedMs: Long = 0L
    private var emergencyDialGraceUntilElapsedMs: Long = 0L
    private var pendingExternalGraceRelockCheck: Boolean = false

    fun currentCredentialEpoch(): Long = synchronized(lock) { credentialEpoch }

    fun syncCredentialEpoch(persistedEpoch: Long) = synchronized(lock) {
        val normalized = persistedEpoch.coerceAtLeast(1L)
        if (normalized != credentialEpoch) {
            credentialEpoch = maxOf(credentialEpoch, normalized)
            session = null
            stepUpToken = null
            pendingExternalGraceRelockCheck = false
        }
    }

    /** 每次修改 PIN、重置安全问题或轮换远控密钥时递增 Epoch，立即作废所有内存会话与高危票据 */
    fun bumpCredentialEpoch(): Long = synchronized(lock) {
        credentialEpoch += 1L
        session = null
        stepUpToken = null
        pendingExternalGraceRelockCheck = false
        credentialEpoch
    }

    /** 仅在家长密码或刷脸验证通过后调用，开启新一轮受限家长会话 */
    fun grantSession(nowElapsedMs: Long): SessionSnapshot = synchronized(lock) {
        val hardDeadline = nowElapsedMs + hardTimeoutMs
        val idleDeadline = minOf(nowElapsedMs + idleTimeoutMs, hardDeadline)
        val created = SessionSnapshot(
            epoch = credentialEpoch,
            grantedAtElapsedMs = nowElapsedMs,
            idleDeadlineElapsedMs = idleDeadline,
            hardDeadlineElapsedMs = hardDeadline,
            inForeground = true,
            internalTransitionUntilElapsedMs = nowElapsedMs + INTERNAL_TRANSITION_GRACE_MS,
            externalSettingsGraceUntilElapsedMs = 0L
        )
        session = created
        pendingExternalGraceRelockCheck = false
        created
    }

    fun revokeSession() = synchronized(lock) {
        session = null
        stepUpToken = null
        pendingExternalGraceRelockCheck = false
    }

    /**
     * Activity.onCreate 检查：严禁在此重置或自动续期时间戳！
     * 若当前无有效会话或已超时，返回 false，调用方应立即 finish()。
     */
    fun onPageCreated(nowElapsedMs: Long): Boolean = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        session != null
    }

    /**
     * Activity.onResume 检查：仅当会话仍在有效期内才切回前台并顺延空闲截止时间（绝不超过 20 分钟硬上限）。
     */
    fun onPageResumed(nowElapsedMs: Long): Boolean = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return false
        val nextIdle = minOf(nowElapsedMs + idleTimeoutMs, cur.hardDeadlineElapsedMs)
        session = cur.copy(
            inForeground = true,
            idleDeadlineElapsedMs = nextIdle,
            internalTransitionUntilElapsedMs = 0L,
            externalSettingsGraceUntilElapsedMs = 0L
        )
        pendingExternalGraceRelockCheck = false
        true
    }

    /** 用户触屏/按键交互续期 +5 分钟空闲窗口，但绝不超过首次授权起 +20 分钟硬上限 */
    fun onUserInteraction(nowElapsedMs: Long) = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return
        if (!cur.inForeground) return
        val nextIdle = minOf(nowElapsedMs + idleTimeoutMs, cur.hardDeadlineElapsedMs)
        session = cur.copy(idleDeadlineElapsedMs = nextIdle)
    }

    /** 本应用内部家长子页面切换（如打开使用报告、守护模式指南、反向扫码页）短期过渡标记 */
    fun markInternalNavigation(nowElapsedMs: Long) = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return
        val until = minOf(nowElapsedMs + INTERNAL_TRANSITION_GRACE_MS, cur.hardDeadlineElapsedMs)
        session = cur.copy(internalTransitionUntilElapsedMs = until)
    }

    /** 仅当家长主动点击跳转系统设置（使用情况/无障碍/通知/文件保存器）时授予 3 分钟外部维护窗口 */
    fun grantExternalSettingsGrace(
        nowElapsedMs: Long,
        graceMs: Long = EXTERNAL_SETTINGS_GRACE_MS
    ) = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return
        val effectiveGrace = graceMs.coerceIn(1_000L, EXTERNAL_SETTINGS_GRACE_MS)
        val until = minOf(nowElapsedMs + effectiveGrace, cur.hardDeadlineElapsedMs)
        val extendedIdle = minOf(maxOf(cur.idleDeadlineElapsedMs, until), cur.hardDeadlineElapsedMs)
        session = cur.copy(
            idleDeadlineElapsedMs = extendedIdle,
            externalSettingsGraceUntilElapsedMs = until
        )
        pendingExternalGraceRelockCheck = true
    }

    /** Activity.onPause：切入后台后若未处于内部切换或 3 分钟系统设置窗口，立即停止后台无限豁免 */
    fun onPagePaused(nowElapsedMs: Long) = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return
        session = cur.copy(inForeground = false)
    }

    /**
     * 当前时刻是否豁免受控拦截：
     * - 会话不存在、Epoch 不匹配、超过空闲 5 分钟或硬上限 20 分钟 -> 立即撤销并返回 false；
     * - 处于前台家长页 -> true；
     * - 处于后台 -> 仅在内部子页切换窗口或 3 分钟系统设置维护窗口内返回 true，超时立即返回 false。
     */
    fun isParentExemptNow(nowElapsedMs: Long): Boolean = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return false
        if (cur.inForeground) return true
        if (nowElapsedMs < cur.internalTransitionUntilElapsedMs) return true
        if (cur.externalSettingsGraceUntilElapsedMs > 0L) {
            if (nowElapsedMs < cur.externalSettingsGraceUntilElapsedMs) {
                return true
            }
            // 3 分钟外部设置宽限期已满：立即吊销后台会话，强制下次重验并由监控服务重锁桌面
            session = null
            stepUpToken = null
            return false
        }
        false
    }

    /** 距离当前前台空闲超时的剩余毫秒数（<=0 表示已过期） */
    fun remainingIdleMs(nowElapsedMs: Long): Long = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val cur = session ?: return 0L
        val deadline = minOf(cur.idleDeadlineElapsedMs, cur.hardDeadlineElapsedMs)
        (deadline - nowElapsedMs).coerceAtLeast(0L)
    }

    /** 供 UsageMonitorService 检测：3 分钟外部系统设置宽限期是否刚刚到期需要立即拉回受控桌面 */
    fun consumeExpiredExternalGraceRelock(nowElapsedMs: Long): Boolean = synchronized(lock) {
        if (!pendingExternalGraceRelockCheck) return false
        if (isParentExemptNow(nowElapsedMs)) return false
        pendingExternalGraceRelockCheck = false
        session = null
        stepUpToken = null
        true
    }

    /** 高危操作通过 verifyPinWithLockout 后签发绑定动作类型的 3 分钟短期票据（受会话硬上限约束） */
    fun grantStepUpToken(
        action: HighRiskAction,
        nowElapsedMs: Long,
        ttlMs: Long = STEP_UP_TOKEN_TTL_MS
    ) = synchronized(lock) {
        pruneExpiredLocked(nowElapsedMs)
        val safeTtl = ttlMs.coerceIn(1_000L, STEP_UP_TOKEN_TTL_MS)
        val rawExpiry = nowElapsedMs + safeTtl
        val activeSession = session
        val cappedExpiry = if (activeSession != null) {
            minOf(rawExpiry, activeSession.hardDeadlineElapsedMs)
        } else {
            rawExpiry
        }
        if (cappedExpiry <= nowElapsedMs) {
            stepUpToken = null
            return
        }
        stepUpToken = StepUpToken(
            action = action,
            epoch = credentialEpoch,
            expiresAtElapsedMs = cappedExpiry
        )
    }

    fun canExecuteHighRiskAction(action: HighRiskAction, nowElapsedMs: Long): Boolean = synchronized(lock) {
        if (!isParentExemptNow(nowElapsedMs)) {
            stepUpToken = null
            return false
        }
        val token = stepUpToken ?: return false
        if (token.epoch != credentialEpoch || nowElapsedMs >= token.expiresAtElapsedMs) {
            stepUpToken = null
            return false
        }
        token.action == action
    }

    fun consumeHighRiskAction(action: HighRiskAction, nowElapsedMs: Long): Boolean = synchronized(lock) {
        if (!canExecuteHighRiskAction(action, nowElapsedMs)) return false
        stepUpToken = null
        true
    }

    // ---- 急救逃生页 90 秒受限防抢焦窗口（仅暂停桌面拉回，绝不放行第三方 App） ----

    fun enterEmergencyRecoveryWindow(
        nowElapsedMs: Long,
        windowMs: Long = EMERGENCY_RECOVERY_WINDOW_MS
    ) = synchronized(lock) {
        val clamped = windowMs.coerceIn(1_000L, EMERGENCY_RECOVERY_WINDOW_MS)
        emergencyRecoveryVisibleUntilElapsedMs = nowElapsedMs + clamped
    }

    fun exitEmergencyRecoveryWindow() = synchronized(lock) {
        emergencyRecoveryVisibleUntilElapsedMs = 0L
    }

    fun isEmergencyRecoveryWindowActive(nowElapsedMs: Long): Boolean = synchronized(lock) {
        val until = emergencyRecoveryVisibleUntilElapsedMs
        if (until <= 0L) return false
        if (nowElapsedMs >= until) {
            emergencyRecoveryVisibleUntilElapsedMs = 0L
            return false
        }
        true
    }

    // ---- 紧急呼叫短期发起窗口 ----

    fun markEmergencyDialInitiated(
        nowElapsedMs: Long,
        graceMs: Long = EMERGENCY_CALL_GRACE_MS
    ) = synchronized(lock) {
        val clamped = graceMs.coerceIn(5_000L, EMERGENCY_CALL_GRACE_MS)
        emergencyDialGraceUntilElapsedMs = nowElapsedMs + clamped
    }

    fun isEmergencyDialGraceActive(nowElapsedMs: Long): Boolean = synchronized(lock) {
        val until = emergencyDialGraceUntilElapsedMs
        if (until <= 0L) return false
        if (nowElapsedMs >= until) {
            emergencyDialGraceUntilElapsedMs = 0L
            return false
        }
        true
    }

    private fun pruneExpiredLocked(nowElapsedMs: Long) {
        val cur = session
        if (cur != null) {
            val expired = cur.epoch != credentialEpoch ||
                nowElapsedMs >= cur.hardDeadlineElapsedMs ||
                nowElapsedMs >= cur.idleDeadlineElapsedMs
            if (expired) {
                session = null
                stepUpToken = null
            }
        }
        val tok = stepUpToken
        if (tok != null && (tok.epoch != credentialEpoch || nowElapsedMs >= tok.expiresAtElapsedMs)) {
            stepUpToken = null
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5 * 60 * 1000L
        const val DEFAULT_HARD_TIMEOUT_MS: Long = 20 * 60 * 1000L
        const val EXTERNAL_SETTINGS_GRACE_MS: Long = 3 * 60 * 1000L
        const val INTERNAL_TRANSITION_GRACE_MS: Long = 3_000L
        const val STEP_UP_TOKEN_TTL_MS: Long = 180_000L
        const val EMERGENCY_RECOVERY_WINDOW_MS: Long = 90_000L
        const val EMERGENCY_CALL_GRACE_MS: Long = 120_000L

        val global = ParentAuthSessionManager()
    }
}
