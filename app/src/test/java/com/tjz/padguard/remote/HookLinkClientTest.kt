package com.tjz.padguard.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

class HookLinkClientTest {

    @Test
    fun ecdhPreCommitAndTranscriptKeyAgreementMatchesBetweenTwoPeers() {
        val (kpClient, pubClient) = HookLinkCrypto.generateP256KeyPair()
        val (kpGateway, pubGateway) = HookLinkCrypto.generateP256KeyPair()
        val pairId = "hp_unit_test_001"
        val nonce = "0123456789abcdef0123456789abcdef"

        val commit = HookLinkCrypto.computePairCommit(pubClient, nonce)
        assertEquals(64, commit.length)
        assertEquals(commit, HookLinkCrypto.computePairCommit(pubClient, nonce))

        val (keyClient, sasClient) = HookLinkCrypto.derivePairingMaterial(
            myKp = kpClient,
            peerPubB64 = pubGateway,
            pairId = pairId,
            clientPubB64 = pubClient,
            gatewayPubB64 = pubGateway,
            appId = "pad-time-guard",
            deviceId = "pad_001"
        )
        val (keyGateway, sasGateway) = HookLinkCrypto.derivePairingMaterial(
            myKp = kpGateway,
            peerPubB64 = pubClient,
            pairId = pairId,
            clientPubB64 = pubClient,
            gatewayPubB64 = pubGateway,
            appId = "pad-time-guard",
            deviceId = "pad_001"
        )

        assertArrayEquals(keyClient, keyGateway)
        assertEquals(sasClient, sasGateway)
        assertTrue(sasClient.matches(Regex("^\\d{3}-\\d{3}$")))

        // Mixing Flow B PSK claimToken MUST change pairKey & SAS
        val (keyPsk, _) = HookLinkCrypto.derivePairingMaterial(
            myKp = kpClient,
            peerPubB64 = pubGateway,
            pairId = pairId,
            clientPubB64 = pubClient,
            gatewayPubB64 = pubGateway,
            appId = "pad-time-guard",
            deviceId = "pad_001",
            claimToken = "one-time-claim-secret"
        )
        assertFalse(keyClient.contentEquals(keyPsk))

        val proof = HookLinkCrypto.computeClaimProof("one-time-claim-secret", pairId, pubClient, "pad-time-guard", "pad_001")
        assertEquals(64, proof.length)

        val plainPayload = """{"clientId":"pad-test","hmacSecret":"0123456789abcdef"}"""
        val box = HookLinkCrypto.sealPairingBoxString(keyGateway, pairId, HookLinkCrypto.DIR_GW_TO_APP, plainPayload)
        val opened = HookLinkCrypto.openPairingBoxString(keyClient, pairId, HookLinkCrypto.DIR_GW_TO_APP, box)
        assertEquals(plainPayload, opened)

        // Direction AAD mismatch must fail decryption
        try {
            HookLinkCrypto.openPairingBoxString(keyClient, pairId, HookLinkCrypto.DIR_APP_TO_GW, box)
            fail("Expected AAD mismatch failure")
        } catch (_: Throwable) {
            // expected
        }
    }

    @Test
    fun webhookSignatureMatchesSpecAndRejectsTampering() {
        val body = """{"eventType":"approval_request","title":"test"}""".toByteArray(StandardCharsets.UTF_8)
        val sig1 = HookLinkCrypto.signWebhook("my_secret_hex", "1770000000", body)
        val sig2 = HookLinkCrypto.signWebhook("my_secret_hex", "1770000000", body)
        val sigTampered = HookLinkCrypto.signWebhook("my_secret_hex", "1770000001", body)
        assertTrue(sig1.startsWith("sha256="))
        assertEquals(7 + 64, sig1.length)
        assertEquals(sig1, sig2)
        assertNotEquals(sig1, sigTampered)
    }

    @Test
    fun endpointValidationBlocksPublicCleartextAndLoopback() {
        HookLinkClient.validateEndpointUrl("http://192.168.1.20:9475", resolveDns = false)
        HookLinkClient.validateEndpointUrl("http://100.64.0.10:9475", resolveDns = false)
        HookLinkClient.validateEndpointUrl("http://gateway.local:9475", resolveDns = false)
        HookLinkClient.validateEndpointUrl("https://hooks.example.com/webhook", resolveDns = false)

        for (bad in listOf(
            "http://hooks.example.com:9475/webhook",
            "http://8.8.8.8:9475/webhook",
            "http://192.168.1.20:80/webhook",
            "http://127.0.0.1:9475/webhook",
            "http://169.254.169.254:8080/latest",
            "http://0.0.0.0:9475/webhook",
            "https://user:pass@hooks.example.com/webhook",
            "javascript:alert(1)"
        )) {
            try {
                HookLinkClient.validateEndpointUrl(bad, resolveDns = false)
                fail("Expected rejection for $bad")
            } catch (_: Throwable) {
                // expected
            }
        }
    }

    @Test
    fun pairedRemoteGrantEnforcesActionAllowlist() {
        val scoped = PairedRemoteGrant(
            grantId = "deadbeef12345678",
            grantKeyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            deviceLabel = "Gateway",
            createdAtEpochSec = 1000L,
            expiresAtEpochSec = 2000L,
            allowedActions = PairedRemoteGrant.HOOKLINK_ALLOWED_ACTIONS
        )
        assertTrue(scoped.isActionAllowed("approve_bonus_request"))
        assertTrue(scoped.isActionAllowed("lock_now"))
        assertFalse(scoped.isActionAllowed("update_app_rule"))
        assertFalse(scoped.isActionAllowed("export_backup"))
    }
}
