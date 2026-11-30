package com.tjz.padguard.remote

import com.tjz.padguard.policy.GuardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSessionAndSecurityTest {

    @Test
    fun pairingCodeExchangeIsOneTimeAndUnlocksSession() {
        val mgr = McpSessionManager()
        val t0 = 1_000_000L
        val info = mgr.startPairing(clientName = "WorkBuddy", ttlMinutes = 30, nowMs = t0)
        assertEquals(6, info.pairingCode.length)
        assertTrue(info.pairingCode.all { it.isDigit() })
        assertEquals(McpSessionManager.SessionState.AWAITING_PAIR, mgr.status(t0).state)

        val bad = mgr.exchangePairingCode("000000", nowMs = t0 + 1000L)
        assertTrue(bad is McpSessionManager.ExchangeResult.Failed)

        val ok = mgr.exchangePairingCode(info.pairingCode, mcpSessionId = "sid_1", nowMs = t0 + 2000L)
        assertTrue(ok is McpSessionManager.ExchangeResult.Success)
        val token = (ok as McpSessionManager.ExchangeResult.Success).accessToken
        assertEquals(64, token.length)
        assertTrue(mgr.validateBearerToken(token, nowMs = t0 + 3000L))
        assertTrue(mgr.isAuthorizedForMcp(bearerToken = null, mcpSessionId = "sid_1", nowMs = t0 + 3000L))
        assertFalse(mgr.isAuthorizedForMcp(bearerToken = null, mcpSessionId = "sid_other", nowMs = t0 + 3000L))

        val replay = mgr.exchangePairingCode(info.pairingCode, nowMs = t0 + 4000L)
        assertTrue(replay is McpSessionManager.ExchangeResult.Failed)
    }

    @Test
    fun fiveWrongPairingAttemptsRevokeSession() {
        val mgr = McpSessionManager()
        val t0 = 2_000_000L
        val info = mgr.startPairing(clientName = "WorkBuddy", ttlMinutes = 15, nowMs = t0)
        val wrongCode = if (info.pairingCode == "111111") "222222" else "111111"

        repeat(4) {
            val res = mgr.exchangePairingCode(wrongCode, nowMs = t0 + it * 100L)
            assertTrue(res is McpSessionManager.ExchangeResult.Failed)
            assertFalse((res as McpSessionManager.ExchangeResult.Failed).revoked)
        }
        val fifth = mgr.exchangePairingCode(wrongCode, nowMs = t0 + 500L)
        assertTrue(fifth is McpSessionManager.ExchangeResult.Failed)
        assertTrue((fifth as McpSessionManager.ExchangeResult.Failed).revoked)
        assertEquals(McpSessionManager.SessionState.IDLE, mgr.status(t0 + 600L).state)
    }

    @Test
    fun expiredSessionAutomaticallyInvalidatesToken() {
        val mgr = McpSessionManager()
        val t0 = 3_000_000L
        val info = mgr.startPairing(clientName = "WorkBuddy", ttlMinutes = 15, nowMs = t0)
        val ok = mgr.exchangePairingCode(info.pairingCode, nowMs = t0 + 1000L) as McpSessionManager.ExchangeResult.Success
        assertTrue(mgr.validateBearerToken(ok.accessToken, nowMs = t0 + 14 * 60_000L))
        assertFalse(mgr.validateBearerToken(ok.accessToken, nowMs = t0 + 15 * 60_000L + 1L))
        assertEquals(McpSessionManager.SessionState.IDLE, mgr.status(t0 + 15 * 60_000L + 2L).state)
    }

    @Test
    fun securityPolicyBlocksSystemPackagesPermanentUnlockAndNonLoopback() {
        assertTrue(McpSessionManager.isForbiddenPackage("com.tjz.padguard", "com.tjz.padguard"))
        assertTrue(McpSessionManager.isForbiddenPackage("com.tjz.padguard", "com.android.settings"))
        assertTrue(McpSessionManager.isForbiddenPackage("com.tjz.padguard", "com.miui.packageinstaller"))
        assertFalse(McpSessionManager.isForbiddenPackage("com.tjz.padguard", "tv.danmaku.bili"))

        assertFalse(McpSessionManager.isAllowedGuardMode(GuardMode.PERMANENT_UNLOCKED))
        assertTrue(McpSessionManager.isAllowedGuardMode(GuardMode.LOCKED))

        assertTrue(McpSessionManager.isLoopbackAddress("127.0.0.1"))
        assertTrue(McpSessionManager.isLoopbackAddress("::1"))
        assertFalse(McpSessionManager.isLoopbackAddress("192.168.1.10"))
        assertFalse(McpSessionManager.isLoopbackAddress("0.0.0.0"))
    }

    @Test
    fun configSnapshotStackSupportsRollbackAndBoundsSize() {
        val mgr = McpSessionManager()
        for (i in 1..7) {
            mgr.saveConfigSnapshot("""{"v":$i}""", "变更 $i")
        }
        assertEquals(McpSessionManager.MAX_CONFIG_SNAPSHOTS, mgr.snapshotCount())
        val last = mgr.popLastConfigSnapshot()
        assertNotNull(last)
        assertEquals("""{"v":7}""", last!!.first)
        assertEquals("变更 7", last.second)

        repeat(4) { assertNotNull(mgr.popLastConfigSnapshot()) }
        assertNull(mgr.popLastConfigSnapshot())
    }
}
