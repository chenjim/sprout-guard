package com.tjz.padguard.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReverseQrPairingTest {

    @Test
    fun parsePairingQrAndEncryptRoundTrip() {
        val pk = LanRemoteCrypto.randomHex(32)
        val qr = "sproutpair://v1?pid=pair_abcd1234&pk=$pk&host=broker.emqx.io&port=8883&tls=1"
        val req = ReverseQrPairingProtocol.parsePairingQr(qr)
        assertNotNull(req)
        assertEquals("pair_abcd1234", req!!.pairId)
        assertEquals("st/pair/v1/pair_abcd1234", req.pairTopic())
        assertTrue(req.useTls)

        val samplePayload = """{"wss":"wss://broker.emqx.io:8084/mqtt","lanUrl":"http://192.168.1.20:8765/#k=ABC"}"""
        val envStr = ReverseQrPairingProtocol.buildEncryptedPairingEnvelope(req, samplePayload, seq = 1763700002000L)
        assertNotNull(envStr)
        assertFalse(envStr!!.contains("192.168.1.20"))

        val ivMatch = Regex("\"iv\":\"([^\"]+)\"").find(envStr)!!.groupValues[1]
        val ctMatch = Regex("\"ct\":\"([^\"]+)\"").find(envStr)!!.groupValues[1]
        val macMatch = Regex("\"mac\":\"([^\"]+)\"").find(envStr)!!.groupValues[1]
        val decrypted = LanRemoteCrypto.decrypt(
            LanRemoteCrypto.hexToBytes(pk)!!,
            LanRemoteCrypto.EncryptedEnvelope(ivMatch, 1763700002000L, ctMatch, macMatch)
        )
        assertEquals(samplePayload, decrypted)

        assertNull(ReverseQrPairingProtocol.parsePairingQr("https://example.com"))
        assertNull(ReverseQrPairingProtocol.parsePairingQr("sproutpair://v1?pid=short&pk=123"))
    }
}
