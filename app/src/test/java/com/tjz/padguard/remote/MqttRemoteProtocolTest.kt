package com.tjz.padguard.remote

import com.tjz.padguard.security.TotpExtensionVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MqttRemoteProtocolTest {

    @Test
    fun mqttPacketCodecEncodesAndDecodesPublishAndVarintLength() {
        val longPayload = "x".repeat(300) // > 127 bytes to exercise 2-byte MQTT varint remaining length
        val topic = "st/v1/abcdef0123456789abcdef01/cmd"
        val raw = MqttPacketCodec.encodePublish(topic, longPayload)

        val pkt = MqttPacketCodec.readPacket(ByteArrayInputStream(raw))
        assertNotNull(pkt)
        assertEquals(MqttPacketCodec.TYPE_PUBLISH, pkt!!.type)

        val decoded = MqttPacketCodec.decodePublish(pkt)
        assertNotNull(decoded)
        assertEquals(topic, decoded!!.topic)
        assertEquals(longPayload, decoded.payloadUtf8)
    }

    @Test
    fun mqttConnectAndSubscribePacketsEncodeCleanly() {
        val conn = MqttPacketCodec.encodeConnect("st_client_1", 45, "user", "pass")
        assertEquals(MqttPacketCodec.TYPE_CONNECT, (conn[0].toInt() and 0xFF) ushr 4)

        val sub = MqttPacketCodec.encodeSubscribe(7, "st/v1/test/cmd")
        assertEquals(MqttPacketCodec.TYPE_SUBSCRIBE, (sub[0].toInt() and 0xFF) ushr 4)
    }

    @Test
    fun mqttE2eeKeyAndWebExporterNeverLeakPin() {
        val cfg = MqttRemoteConfig(
            enabled = true,
            channelKey = "TESTCHANNELKEY123456"
        )
        val salt = TotpExtensionVerifier.generateSaltHex()
        val pinHash = TotpExtensionVerifier.hashPin("884422", salt)
        val key = MqttRemoteConfig.deriveE2eeKey(pinHash, cfg.effectiveChannelKey())

        val env = LanRemoteCrypto.encrypt(key, """{"action":"get_status"}""", seq = 1763700000000L)
        assertEquals("""{"action":"get_status"}""", LanRemoteCrypto.decrypt(key, env))

        val html = MqttRemoteWebExporter.buildStandaloneHtml(cfg, salt, "Xiaomi Pad")
        assertTrue(html.contains(cfg.wssUrl))
        assertTrue(html.contains(cfg.cmdTopic()))
        assertFalse(html.contains("884422"))
        assertFalse(html.contains(pinHash))

        val onlineUrl = MqttRemoteWebExporter.buildOnlineConsoleUrl(
            cfg = cfg,
            pinSalt = salt,
            pinMode = "PIN6",
            deviceLabel = "Xiaomi Pad",
            appVersion = "v3.19.0",
            versionCode = 235
        )
        assertTrue(onlineUrl.startsWith("${MqttRemoteWebExporter.GITLAB_PAGES_BASE_URL}#cfg="))
        assertFalse(onlineUrl.contains("884422"))
        assertFalse(onlineUrl.contains(pinHash))
    }
}
