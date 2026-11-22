package com.tjz.padguard.remote

import com.tjz.padguard.security.TotpExtensionVerifier
import com.tjz.padguard.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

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
    fun mqttE2eeKeyAndWebExporterNeverLeakPassphraseOrSessionKeyInDecodedCfg() {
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
            kdfIterations = 20_000,
            remotePassphrase = generated
        )
        assertTrue(cfg.toString().contains("e2eeKeyHex=***"))
        assertFalse(cfg.toString().contains(keyHex))
        assertFalse(cfg.toString().contains(generated))

        val salt = TotpExtensionVerifier.generateSaltHex()
        val env = LanRemoteCrypto.encryptV2(
            rootKey = key,
            direction = LanRemoteCrypto.DIR_C2S,
            contextId = cfg.cmdTopic(),
            reqId = "req_test_1",
            seq = 1763700000000L,
            plaintextUtf8 = """{"action":"get_status"}"""
        )
        assertEquals(
            """{"action":"get_status"}""",
            LanRemoteCrypto.decryptV2(
                rootKey = key,
                expectedDirection = LanRemoteCrypto.DIR_C2S,
                expectedContextId = cfg.cmdTopic(),
                envelope = env
            )
        )

        val html = MqttRemoteWebExporter.buildStandaloneHtml(cfg, salt, "Xiaomi Pad")
        assertTrue(html.contains(cfg.wssUrl))
        assertTrue(html.contains(cfg.cmdTopic()))
        assertTrue(html.contains("SproutGuard-MQTT-v2:"))
        assertFalse(html.contains("Math.random"))
        assertFalse(html.contains(generated))
        assertFalse(html.contains(keyHex))

        val onlineUrl = MqttRemoteWebExporter.buildOnlineConsoleUrl(
            cfg = cfg,
            pinSalt = salt,
            pinMode = "PIN6",
            deviceLabel = "Xiaomi Pad",
            appVersion = "v3.26.1",
            versionCode = 248
        )
        assertTrue(onlineUrl.startsWith("https://altjz.gitlab.io/sprout-guard/remote/#cfg="))
        assertFalse(onlineUrl.contains(generated))
        assertFalse(onlineUrl.contains(keyHex))

        // Base64URL 解码 #cfg= JSON 并断言绝不含长期根密钥或口令
        val b64Cfg = onlineUrl.substringAfter("#cfg=")
        val decodedJson = String(Base64.getUrlDecoder().decode(b64Cfg), StandardCharsets.UTF_8)
        val parsed = MiniJson.parseObject(decodedJson)
        assertNotNull(parsed)
        assertFalse(parsed!!.containsKey("sessionKey"))
        assertFalse(parsed.containsKey("e2eeKeyHex"))
        assertFalse(parsed.containsKey("remotePassphrase"))
        assertFalse(decodedJson.contains(keyHex, ignoreCase = true))
        assertFalse(decodedJson.contains(generated))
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

        val customCfg = MqttRemoteConfig(
            enabled = true,
            channelKey = chKey,
            consoleBaseUrl = "https://remote.example.pages.dev",
            passphraseSalt = salt,
            e2eeKeyHex = derivedHex,
            kdfIterations = 20_000,
            remotePassphrase = generated
        )
        val url = MqttRemoteWebExporter.buildOnlineConsoleUrl(customCfg, "pinsalt", "PIN6", "Xiaomi MIX 2S", "v3.26.1", 248)
        assertTrue(url.startsWith("https://remote.example.pages.dev/#cfg="))
        val decoded = String(Base64.getUrlDecoder().decode(url.substringAfter("#cfg=")), StandardCharsets.UTF_8)
        assertFalse(decoded.contains("sessionKey"))
        assertFalse(decoded.contains("e2eeKeyHex"))
        assertFalse(decoded.contains("remotePassphrase"))
        assertFalse(decoded.contains(derivedHex))
    }

    @Test
    fun tokenBucketRateLimiterNeverDisconnectsChannelAndFreezesRogueGrantIndependently() {
        val guard = MqttBruteForceGuard(
            maxDecryptPerSec = 5,
            anomalyThresholdPerMin = 10,
            alertCooldownMs = 600_000L,
            maxGrantFailures = 5,
            grantFreezeDurationMs = 600_000L
        )
        val t0 = 1_763_700_000_000L

        // 同一秒内前 5 次请求获准验签，第 6 次起被非阻塞丢弃
        repeat(5) { assertTrue(guard.tryAcquireVerifyPermit(t0)) }
        assertFalse(guard.tryAcquireVerifyPermit(t0 + 50L))

        // 1 秒后令牌自动恢复，合法主口令请求继续畅通（绝不会因外部垃圾报文断连锁定 10 分钟）
        assertTrue(guard.tryAcquireVerifyPermit(t0 + 1_050L))

        // 单个异常短期授权 grant_bad 连续失败 5 次仅冻结自身，不影响其他 grant_good
        repeat(4) {
            assertFalse(guard.recordGrantFailure("grant_bad", t0 + 2_000L + it * 100L))
            assertFalse(guard.isGrantFrozen("grant_bad", t0 + 2_000L + it * 100L))
        }
        assertTrue(guard.recordGrantFailure("grant_bad", t0 + 2_500L))
        assertTrue(guard.isGrantFrozen("grant_bad", t0 + 3_000L))
        assertFalse(guard.isGrantFrozen("grant_good", t0 + 3_000L))
        assertFalse(guard.isGrantFrozen("grant_bad", t0 + 2_500L + 600_001L))
    }
}
