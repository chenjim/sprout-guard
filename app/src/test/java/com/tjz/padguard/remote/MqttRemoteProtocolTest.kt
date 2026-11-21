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
    fun mqttE2eeKeyAndWebExporterNeverLeakPassphrase() {
        val generated = MqttRemoteConfig.generateStrongPassphrase()
        val chKey = MqttRemoteConfig.generateChannelKey256Hex()
        val kdfSalt = LanRemoteCrypto.randomHex(16)
        val key = MqttRemoteConfig.deriveHardenedE2eeKey(generated, kdfSalt, chKey, iterations = 20_000)
        val keyHex = LanRemoteCrypto.bytesToHex(key)

        val cfg = MqttRemoteConfig(
            enabled = true,
            channelKey = chKey,
            passphraseSalt = kdfSalt,
            e2eeKeyHex = keyHex,
            kdfIterations = 20_000
        )
        val salt = TotpExtensionVerifier.generateSaltHex()

        val env = LanRemoteCrypto.encrypt(key, """{"action":"get_status"}""", seq = 1763700000000L)
        assertEquals("""{"action":"get_status"}""", LanRemoteCrypto.decrypt(key, env))

        val html = MqttRemoteWebExporter.buildStandaloneHtml(cfg, salt, "Xiaomi Pad")
        assertTrue(html.contains(cfg.wssUrl))
        assertTrue(html.contains(cfg.cmdTopic()))
        assertTrue(html.contains("SproutGuard-MQTT-v2:"))
        assertFalse(html.contains(generated))
        assertFalse(html.contains(keyHex))

        val onlineUrl = MqttRemoteWebExporter.buildOnlineConsoleUrl(
            cfg = cfg,
            pinSalt = salt,
            pinMode = "PIN6",
            deviceLabel = "Xiaomi Pad",
            appVersion = "v3.23.1",
            versionCode = 240
        )
        assertTrue(onlineUrl.startsWith("https://altjz.gitlab.io/sprout-guard/remote/#cfg="))
        assertFalse(onlineUrl.contains(generated))
        assertFalse(onlineUrl.contains(keyHex))
    }

    @Test
    fun hardenedPbkdf2PassphraseAndCustomConsoleUrlNeverLeakSecrets() {
        assertNotNull(MqttRemoteConfig.validateRemotePassphrase("123456"))
        assertNotNull(MqttRemoteConfig.validateRemotePassphrase("1234567890"))
        assertNotNull(MqttRemoteConfig.validateRemotePassphrase("abcdefghij"))
        assertNotNull(MqttRemoteConfig.validateRemotePassphrase("Abcd 123456"))

        val generated = MqttRemoteConfig.generateStrongPassphrase()
        assertEquals(null, MqttRemoteConfig.validateRemotePassphrase(generated))

        val chKey = MqttRemoteConfig.generateChannelKey256Hex()
        assertEquals(64, chKey.length)
        val salt = LanRemoteCrypto.randomHex(16)
        val derived = MqttRemoteConfig.deriveHardenedE2eeKey(generated, salt, chKey, iterations = 20_000)
        assertEquals(32, derived.size)
        val derivedHex = LanRemoteCrypto.bytesToHex(derived)

        val env = LanRemoteCrypto.encrypt(derived, """{"action":"set_device_freeze","enabled":true}""", seq = 1763700001000L)
        assertEquals("""{"action":"set_device_freeze","enabled":true}""", LanRemoteCrypto.decrypt(derived, env))

        val customCfg = MqttRemoteConfig(
            enabled = true,
            channelKey = chKey,
            consoleBaseUrl = "https://remote.example.pages.dev",
            passphraseSalt = salt,
            e2eeKeyHex = derivedHex,
            kdfIterations = 20_000
        )
        val url = MqttRemoteWebExporter.buildOnlineConsoleUrl(customCfg, "pinsalt", "PIN6", "Xiaomi MIX 2S", "v3.21.0", 237)
        assertTrue(url.startsWith("https://remote.example.pages.dev/#cfg="))
        assertFalse(url.contains(generated))
        assertFalse(url.contains(derivedHex))
    }

    @Test
    fun bruteForceGuardTripsOnFifthFailureAndResetsAfterWindow() {
        val guard = MqttBruteForceGuard(maxConsecutiveFailures = 5, lockoutDurationMs = 600_000L)
        val t0 = 1_763_700_000_000L
        repeat(4) {
            assertFalse(guard.recordFailure(t0 + it * 1000L))
            assertFalse(guard.isLockedOut(t0 + it * 1000L))
        }
        assertTrue(guard.recordFailure(t0 + 4000L))
        assertTrue(guard.isLockedOut(t0 + 5000L))
        assertTrue(guard.remainingLockoutSec(t0 + 5000L) > 500)
        assertFalse(guard.isLockedOut(t0 + 4000L + 600_001L))
    }

    @Test
    fun emqxServerlessHelpersAndConnectionSignatureDetectCredentialChanges() {
        assertEquals("a1b2c3.ala.cn-hangzhou.emqxsl.cn", MqttRemoteConfig.normalizeHost("mqtts://a1b2c3.ala.cn-hangzhou.emqxsl.cn:8883/"))
        assertEquals("wss://a1b2c3.ala.cn-hangzhou.emqxsl.cn:8084/mqtt", MqttRemoteConfig.buildWssUrlForHost("a1b2c3.ala.cn-hangzhou.emqxsl.cn"))
        assertEquals("", MqttRemoteConfig.buildWssUrlForHost("   "))

        assertTrue(MqttRemoteClient.isIpLiteral("192.168.1.10"))
        assertTrue(MqttRemoteClient.isIpLiteral("2408:8207::1"))
        assertFalse(MqttRemoteClient.isIpLiteral("a1b2c3.ala.cn-hangzhou.emqxsl.cn"))

        val base = MqttRemoteConfig(
            enabled = true,
            host = "a1b2c3.ala.cn-hangzhou.emqxsl.cn",
            tcpPort = 8883,
            useTls = true,
            username = "parent1",
            password = "secret1",
            channelKey = "A".repeat(64)
        )
        assertFalse(base.connectionSignature() == base.copy(username = "parent2").connectionSignature())
        assertFalse(base.connectionSignature() == base.copy(password = "secret2").connectionSignature())
        assertFalse(base.connectionSignature() == base.copy(useTls = false).connectionSignature())
        assertFalse(base.connectionSignature().contains("secret1"))
    }
}
