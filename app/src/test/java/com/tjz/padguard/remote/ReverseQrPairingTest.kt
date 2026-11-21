package com.tjz.padguard.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReverseQrPairingTest {

    @Test
    fun parsePairingQrRejectsPlaintextOrUntrustedHostAndEncryptsWithProtocolV2() {
        val pk = LanRemoteCrypto.randomHex(32)
        val qr = "sproutpair://v1?pid=pair_abcd1234&pk=$pk&host=broker.emqx.io&port=8883&tls=1"
        val req = ReverseQrPairingProtocol.parsePairingQr(qr)
        assertNotNull(req)
        assertEquals("pair_abcd1234", req!!.pairId)
        assertEquals("st/pair/v1/pair_abcd1234", req.pairTopic())
        assertTrue(req.useTls)

        val samplePayload = """{"wss":"wss://broker.emqx.io:8084/mqtt","grantId":"g12345678","lanUrl":"http://192.168.1.20:8765/#k=ABC"}"""
        val envStr = ReverseQrPairingProtocol.buildEncryptedPairingEnvelope(req, samplePayload, seq = 1763700002000L)
        assertNotNull(envStr)
        assertFalse(envStr!!.contains("192.168.1.20"))

        val decrypted = ReverseQrPairingProtocol.decryptPairingEnvelope(req, envStr)
        assertEquals(samplePayload, decrypted)

        // 严禁 tls=0 明文降级配对
        val cleartextQr = "sproutpair://v1?pid=pair_abcd1234&pk=$pk&host=broker.emqx.io&port=1883&tls=0"
        assertNull(ReverseQrPairingProtocol.parsePairingQr(cleartextQr))

        // 严禁未配置的任意未知内网/外部主机 SSRF 诱导连接
        val untrustedHostQr = "sproutpair://v1?pid=pair_abcd1234&pk=$pk&host=evil-mitm.attacker.org&port=8883&tls=1"
        assertNull(ReverseQrPairingProtocol.parsePairingQr(untrustedHostQr))

        // 当且仅当家长已在设备中显式配置自建 Broker 时允许该主机
        val customConfigured = ReverseQrPairingProtocol.parsePairingQr(
            raw = "sproutpair://v1?pid=pair_abcd1234&pk=$pk&host=mqtt.myhome.example&port=8883&tls=1",
            configuredHost = "mqtt.myhome.example"
        )
        assertNotNull(customConfigured)

        assertNull(ReverseQrPairingProtocol.parsePairingQr("https://example.com"))
        assertNull(ReverseQrPairingProtocol.parsePairingQr("sproutpair://v1?pid=short&pk=123"))
    }
}
