package com.tjz.padguard.security

import com.tjz.padguard.security.ParentAuthSessionManager.HighRiskAction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentAuthSessionManagerTest {

    @Test
    fun backgroundPauseRevokesExemptionAndIdleTimeoutExpiresSession() {
        val mgr = ParentAuthSessionManager(initialEpoch = 1L)
        val t0 = 100_000L

        mgr.grantSession(t0)
        assertTrue(mgr.isParentExemptNow(t0 + 1_000L))

        // 进入后台（未开启系统设置 3 分钟宽限，超过 3 秒内部子页面切换期后立即不再后台豁免）
        mgr.onPagePaused(t0 + 2_000L)
        assertFalse(mgr.isParentExemptNow(t0 + 10_000L))

        // 后台停留 5 分 01 秒（不调 onResume），会话彻底过期
        val tAfter5m01s = t0 + 5 * 60_000L + 1_000L
        assertFalse(mgr.isParentExemptNow(tAfter5m01s))
        assertFalse(mgr.onPageResumed(tAfter5m01s))
    }

    @Test
    fun externalSettingsGraceExpiresStrictlyAfterThreeMinutes() {
        val mgr = ParentAuthSessionManager(initialEpoch = 1L)
        val t0 = 200_000L

        mgr.grantSession(t0)
        mgr.grantExternalSettingsGrace(t0 + 1_000L)
        mgr.onPagePaused(t0 + 1_500L)

        // 2 分钟内停留在外部系统设置：仍在维护宽限窗口内
        assertTrue(mgr.isParentExemptNow(t0 + 120_000L))
        assertFalse(mgr.consumeExpiredExternalGraceRelock(t0 + 120_000L))

        // 3 分 01 秒后仍未返回本应用：必须立即撤销豁免并触发监控服务重锁信号
        val tAfter3m01s = t0 + 1_000L + 3 * 60_000L + 1_000L
        assertFalse(mgr.isParentExemptNow(tAfter3m01s))
        assertTrue(mgr.consumeExpiredExternalGraceRelock(tAfter3m01s))
    }

    @Test
    fun activityRecreationNeverAutoRenewsExpiredSessionAndHardCapHolds() {
        val mgr = ParentAuthSessionManager(initialEpoch = 1L)
        val t0 = 500_000L

        mgr.grantSession(t0)
        val tExpired = t0 + 5 * 60_000L + 500L

        // 会话过期后模拟 Activity 重建（onCreate + onResume），未重验密码绝不自动续期
        assertFalse(mgr.onPageCreated(tExpired))
        assertFalse(mgr.onPageResumed(tExpired))
        assertFalse(mgr.isParentExemptNow(tExpired))

        // 验证 20 分钟硬上限：即使每 4 分钟持续触屏交互，满 20 分钟仍强制过期
        val t1 = 1_000_000L
        mgr.grantSession(t1)
        for (min in 4..16 step 4) {
            val tick = t1 + min * 60_000L
            mgr.onUserInteraction(tick)
            assertTrue(mgr.isParentExemptNow(tick))
        }
        assertFalse(mgr.isParentExemptNow(t1 + 20 * 60_000L + 1L))
    }

    @Test
    fun highRiskActionsRequireBoundStepUpTokenAndEpochBumpRevokesEverything() {
        val mgr = ParentAuthSessionManager(initialEpoch = 10L)
        val t0 = 300_000L

        mgr.grantSession(t0)
        assertTrue(mgr.isParentExemptNow(t0 + 1_000L))

        // 普通家长会话未经过密码二次验证，禁止执行任何高危操作
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 1_000L))
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.ENABLE_PERMANENT_UNLOCK, t0 + 1_000L))
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.RELEASE_DEVICE_OWNER, t0 + 1_000L))

        // 通过密码重验签发绑定 CHANGE_PIN 的 3 分钟短期票据
        mgr.grantStepUpToken(HighRiskAction.CHANGE_PIN, t0 + 2_000L)
        assertTrue(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 10_000L))
        assertTrue(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 62_001L))
        // 动作隔离：CHANGE_PIN 票据绝不能用于 RELEASE_DEVICE_OWNER 或 MANAGE_REMOTE_SECRET
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.RELEASE_DEVICE_OWNER, t0 + 10_000L))
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.MANAGE_REMOTE_SECRET, t0 + 10_000L))

        // 超过 3 分钟（180 秒）票据自动失效
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 182_000L))

        // 重新签发票据后调用 bumpCredentialEpoch()：所有内存会话与高危票据必须立即全部作废
        mgr.grantStepUpToken(HighRiskAction.MANAGE_TOTP_SECRET, t0 + 185_000L)
        assertTrue(mgr.canExecuteHighRiskAction(HighRiskAction.MANAGE_TOTP_SECRET, t0 + 186_000L))

        mgr.bumpCredentialEpoch()
        assertFalse(mgr.isParentExemptNow(t0 + 186_500L))
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.MANAGE_TOTP_SECRET, t0 + 186_500L))
    }

    @Test
    fun stepUpTokenConsumeIsSingleUseAndCappedBySessionHardDeadline() {
        val mgr = ParentAuthSessionManager(initialEpoch = 1L)
        val t0 = 500_000L

        mgr.grantSession(t0)
        mgr.grantStepUpToken(HighRiskAction.MANAGE_PARENT_FACE, t0 + 1_000L)
        assertTrue(mgr.consumeHighRiskAction(HighRiskAction.MANAGE_PARENT_FACE, t0 + 30_000L))
        // 一次性消费：同一票据严禁重复消费
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.MANAGE_PARENT_FACE, t0 + 30_001L))
        assertFalse(mgr.consumeHighRiskAction(HighRiskAction.MANAGE_PARENT_FACE, t0 + 30_001L))

        // 保持会话活跃至第 19 分钟后签发票据，票据过期时间仍受 20 分钟硬上限截断
        for (min in 4..16 step 4) {
            mgr.onUserInteraction(t0 + min * 60_000L)
        }
        val t19m = t0 + 19 * 60_000L
        mgr.onUserInteraction(t19m)
        mgr.grantStepUpToken(HighRiskAction.RELEASE_DEVICE_OWNER, t19m)
        assertTrue(mgr.canExecuteHighRiskAction(HighRiskAction.RELEASE_DEVICE_OWNER, t19m + 30_000L))
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.RELEASE_DEVICE_OWNER, t0 + 20 * 60_000L))
    }

    @Test
    fun stepUpTokenRequiresActiveExemptSessionAndClearsOnPauseOrRevoke() {
        val mgr = ParentAuthSessionManager(initialEpoch = 1L)
        val t0 = 800_000L

        // 未建立有效家长会话时，禁止执行或消费高危动作
        mgr.grantStepUpToken(HighRiskAction.CHANGE_PIN, t0)
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 100L))
        assertFalse(mgr.consumeHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 100L))

        // 无宽限切后台时，canExecute/consume 返回 false 并清空残留票据（回前台也不可复用）
        mgr.grantSession(t0)
        mgr.grantStepUpToken(HighRiskAction.CHANGE_PIN, t0 + 1_000L)
        mgr.onPagePaused(t0 + 5_000L)
        assertFalse(mgr.canExecuteHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 6_000L))
        assertTrue(mgr.onPageResumed(t0 + 7_000L))
        assertFalse(mgr.consumeHighRiskAction(HighRiskAction.CHANGE_PIN, t0 + 7_500L))

        // 内部子页 3 秒切换与外部 SAF 3 分钟宽限期内可消费，超期后失败并清理
        mgr.grantStepUpToken(HighRiskAction.MANAGE_PARENT_FACE, t0 + 10_000L)
        mgr.markInternalNavigation(t0 + 10_500L)
        mgr.onPagePaused(t0 + 10_600L)
        assertTrue(mgr.consumeHighRiskAction(HighRiskAction.MANAGE_PARENT_FACE, t0 + 12_000L))

        assertTrue(mgr.onPageResumed(t0 + 13_000L))
        mgr.grantStepUpToken(HighRiskAction.IMPORT_CONFIG_BACKUP, t0 + 14_000L)
        mgr.grantExternalSettingsGrace(t0 + 14_500L)
        mgr.onPagePaused(t0 + 14_600L)
        assertTrue(mgr.canExecuteHighRiskAction(HighRiskAction.IMPORT_CONFIG_BACKUP, t0 + 120_000L))
        assertTrue(mgr.consumeHighRiskAction(HighRiskAction.IMPORT_CONFIG_BACKUP, t0 + 120_500L))

        // revokeSession 立即清空票据
        assertTrue(mgr.onPageResumed(t0 + 130_000L))
        mgr.grantStepUpToken(HighRiskAction.ENABLE_PERMANENT_UNLOCK, t0 + 131_000L)
        mgr.revokeSession()
        assertFalse(mgr.consumeHighRiskAction(HighRiskAction.ENABLE_PERMANENT_UNLOCK, t0 + 131_500L))
    }
}
