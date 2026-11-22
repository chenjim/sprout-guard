package com.tjz.padguard.remote

import com.tjz.padguard.util.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64

class RemoteEnvelopeV2AndReplayTest {

    @Test
    fun rejectsTamperedReqIdAndCrossDirectionReflection() {
        val rootKey = MqttRemoteConfig.deriveHardenedE2eeKey(
            remotePassphrase = "ParentPass2026Ab",
            passphraseSalt = "0123456789abcdef0123456789abcdef",
            channelKey = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
            iterations = 20_000
        )
        val cmdTopic = "st/v1/11223344556677889900aabb/cmd"

        // 1. 生成合法的 s2c 回执（绑定 req_1 与 seq=1763700010000）
        val validReply = LanRemoteCrypto.encryptV2(
            rootKey = rootKey,
            direction = LanRemoteCrypto.DIR_S2C,
            contextId = cmdTopic,
            reqId = "req_1",
            seq = 1_763_700_010_000L,
            plaintextUtf8 = """{"ok":true,"message":"已开启写作业模式"}""",
            ivHex = "aabbccddeeff001122334455"
        )
        assertEquals(
            """{"ok":true,"message":"已开启写作业模式"}""",
            LanRemoteCrypto.decryptV2(
                rootKey = rootKey,
                expectedDirection = LanRemoteCrypto.DIR_S2C,
                expectedContextId = cmdTopic,
                envelope = validReply,
                expectedReqId = "req_1",
                expectedSeq = 1_763_700_010_000L
            )
        )

        // 断言 1：攻击者截获旧 s2c 回执并将外层 reqId 篡改为客户端当前挂起的 "req_2" -> MAC 覆盖 reqId，验签必然返回 null！
        val tamperedReqIdReply = validReply.copy(reqId = "req_2")
        assertNull(
            LanRemoteCrypto.decryptV2(
                rootKey = rootKey,
                expectedDirection = LanRemoteCrypto.DIR_S2C,
                expectedContextId = cmdTopic,
                envelope = tamperedReqIdReply,
                expectedReqId = "req_2",
                expectedSeq = 1_763_700_010_000L
            )
        )
        assertNull(
            LanRemoteCrypto.decryptV2(
                rootKey = rootKey,
                expectedDirection = LanRemoteCrypto.DIR_S2C,
                expectedContextId = cmdTopic,
                envelope = tamperedReqIdReply
            )
        )

        // 断言 2：方向反射攻击——将客户端发出的合法 c2s 密文原样反射喂给客户端 s2c 解密器 -> 必须返回 null！
        val validClientReq = LanRemoteCrypto.encryptV2(
            rootKey = rootKey,
            direction = LanRemoteCrypto.DIR_C2S,
            contextId = cmdTopic,
            reqId = "req_reflect",
            seq = 1_763_700_020_000L,
            plaintextUtf8 = """{"action":"get_status"}""",
            ivHex = "11223344556677889900aabb"
        )
        assertNull(
            LanRemoteCrypto.decryptV2(
                rootKey = rootKey,
                expectedDirection = LanRemoteCrypto.DIR_S2C,
                expectedContextId = cmdTopic,
                envelope = validClientReq,
                expectedReqId = "req_reflect",
                expectedSeq = 1_763_700_020_000L
            )
        )

        // 输出确定性跨语言测试向量供 scripts/verify_security_gates.py (Node.js) 验证互通
        val vectorDir = File(System.getProperty("user.dir"), "build/security-test-vectors").apply { mkdirs() }
        val c2sPlain = """{"action":"get_status"}"""
        val s2cPlain = """{"ok":true,"message":"已开启写作业模式"}"""
        val vectorJson = buildString {
            append("{\n")
            append("  \"passphrase\": ").append(MiniJson.quote("ParentPass2026Ab")).append(",\n")
            append("  \"kdfSalt\": ").append(MiniJson.quote("0123456789abcdef0123456789abcdef")).append(",\n")
            append("  \"channelKey\": ").append(MiniJson.quote("fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")).append(",\n")
            append("  \"kdfIter\": 20000,\n")
            append("  \"rootKeyHex\": ").append(MiniJson.quote(LanRemoteCrypto.bytesToHex(rootKey))).append(",\n")
            append("  \"cmdTopic\": ").append(MiniJson.quote(cmdTopic)).append(",\n")
            append("  \"c2sEnvelope\": ").append(validClientReq.toJsonString()).append(",\n")
            append("  \"c2sPlaintext\": ").append(MiniJson.quote(c2sPlain)).append(",\n")
            append("  \"s2cEnvelope\": ").append(validReply.toJsonString()).append(",\n")
            append("  \"s2cPlaintext\": ").append(MiniJson.quote(s2cPlain)).append("\n")
            append("}\n")
        }
        File(vectorDir, "remote_v2_vectors.json").writeText(vectorJson, StandardCharsets.UTF_8)
    }

    @Test
    fun persistentReplayWindowBlocksReplayAcrossProcessRestartAndEviction() {
        val t0 = 1_795_300_000_000L
        val window1 = LanRemoteCrypto.MqttReplayWindow()

        assertTrue(window1.canAccept("req_bonus_01", t0, t0 + 200L))
        assertTrue(window1.checkAndRecord("req_bonus_01", t0, t0 + 200L))
        assertFalse(window1.canAccept("req_bonus_01", t0, t0 + 500L))

        // 模拟应用进程重启：从持久化 JSON 重建防重放滑动窗口
        val persistedJson = window1.toJsonString()
        val restoredWindow = LanRemoteCrypto.MqttReplayWindow.fromJsonString(persistedJson)
        assertNotNull(restoredWindow)

        // 重启后 3 分钟窗口内重放同一 reqId 与 seq -> 必须拒绝执行！
        assertFalse(restoredWindow.canAccept("req_bonus_01", t0, t0 + 15_000L))
        assertFalse(restoredWindow.checkAndRecord("req_bonus_01", t0, t0 + 15_000L))

        // 连续写入 40 条更新的合法请求将早期条目挤出 32 条去重表后，水位线 minAllowedTsMs 依然阻止旧请求重放
        for (i in 1..40) {
            val ts = t0 + i * 1_000L
            assertTrue(restoredWindow.checkAndRecord("req_new_$i", ts, ts))
        }
        assertFalse(restoredWindow.canAccept("req_bonus_01", t0, t0 + 45_000L))
        assertFalse(restoredWindow.checkAndRecord("req_bonus_01", t0, t0 + 45_000L))
    }

    @Test
    fun onlineConsoleUrlCfgFragmentNeverContainsLongTermKeysOrPassphrase() {
        val passphrase = MqttRemoteConfig.generateStrongPassphrase(12)
        val chKey = MqttRemoteConfig.generateChannelKey256Hex()
        val salt = LanRemoteCrypto.randomHex(16)
        val rootKey = MqttRemoteConfig.deriveHardenedE2eeKey(passphrase, salt, chKey, iterations = 20_000)
        val rootKeyHex = LanRemoteCrypto.bytesToHex(rootKey)

        val cfg = MqttRemoteConfig(
            enabled = true,
            channelKey = chKey,
            passphraseSalt = salt,
            e2eeKeyHex = rootKeyHex,
            kdfIterations = 20_000,
            remotePassphrase = passphrase
        )
        val url = MqttRemoteWebExporter.buildOnlineConsoleUrl(
            cfg = cfg,
            pinSalt = "aabbccddeeff0011",
            pinMode = "PIN6",
            deviceLabel = "Xiaomi Pad 5",
            appVersion = "v3.26.1",
            versionCode = 248
        )
        val encodedCfg = url.substringAfter("#cfg=")
        val decodedJsonStr = String(Base64.getUrlDecoder().decode(encodedCfg), StandardCharsets.UTF_8)
        val decodedObj = MiniJson.parseObject(decodedJsonStr)
        assertNotNull(decodedObj)

        assertFalse("Must NOT contain sessionKey", decodedObj!!.containsKey("sessionKey"))
        assertFalse("Must NOT contain e2eeKeyHex", decodedObj.containsKey("e2eeKeyHex"))
        assertFalse("Must NOT contain remotePassphrase", decodedObj.containsKey("remotePassphrase"))
        assertFalse("Must NOT contain grantKey", decodedObj.containsKey("grantKey"))
        assertFalse(decodedJsonStr.contains(rootKeyHex, ignoreCase = true))
        assertFalse(decodedJsonStr.contains(passphrase))
    }

    @Test
    fun anomalyRingBufferEnforcesThresholdAndCooldownUnderFlood() {
        val guard = MqttBruteForceGuard(
            maxDecryptPerSec = 5,
            anomalyThresholdPerMin = 30,
            alertCooldownMs = 600_000L
        )
        val t0 = 1_795_400_000_000L

        // 前 29 条异常不触发告警，第 30 条触发首次告警
        for (i in 0 until 29) {
            assertFalse(guard.recordAnomalyAndShouldAlert(t0 + i * 100L))
        }
        assertTrue(guard.recordAnomalyAndShouldAlert(t0 + 2_900L))

        // 冷却期内持续注入 10,000 条洪水报文：O(1) 常数内存，绝不重复触发告警
        for (i in 0 until 10_000) {
            assertFalse(guard.recordAnomalyAndShouldAlert(t0 + 3_000L + i * 50L))
        }

        // 冷却期（10 分钟）结束后，前 29 条不告警，第 30 条再次触发告警
        val tAfterCooldown = t0 + 2_900L + 600_000L + 70_000L
        for (i in 0 until 29) {
            assertFalse(guard.recordAnomalyAndShouldAlert(tAfterCooldown + i * 100L))
        }
        assertTrue(guard.recordAnomalyAndShouldAlert(tAfterCooldown + 2_900L))
    }

    @Test
    fun forgedGidPacketsCannotFreezeValidGrant() {
        val guard = MqttBruteForceGuard(
            maxDecryptPerSec = 100,
            anomalyThresholdPerMin = 30,
            alertCooldownMs = 600_000L
        )
        val cmdTopic = "st/v1/11223344556677889900aabb/cmd"
        val legitimateKey = LanRemoteCrypto.hexToBytes(
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        )!!
        val attackerKey = LanRemoteCrypto.hexToBytes(
            "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100"
        )!!

        val t0 = 1_795_500_000_000L
        // 攻击者连续发送 20 条伪造相同 gid 的错误密文报文
        for (i in 0 until 20) {
            val forgedEnv = LanRemoteCrypto.encryptV2(
                rootKey = attackerKey,
                direction = LanRemoteCrypto.DIR_C2S,
                contextId = cmdTopic,
                reqId = "forged_$i",
                seq = t0 + i,
                plaintextUtf8 = """{"action":"lock_now"}"""
            )
            val (plain, _) = MqttRemoteClient.decryptVerifiedCommand(
                rateGuard = guard,
                cmdTopic = cmdTopic,
                rootKey = legitimateKey,
                envelope = forgedEnv,
                nowMs = t0 + i * 10L
            )
            assertNull(plain)
        }

        // 合法家长持有同一 grantId 密钥发出的有效指令必须立刻成功解密，绝不能被伪造报文冻结
        val validEnv = LanRemoteCrypto.encryptV2(
            rootKey = legitimateKey,
            direction = LanRemoteCrypto.DIR_C2S,
            contextId = cmdTopic,
            reqId = "legit_1",
            seq = t0 + 1_000L,
            plaintextUtf8 = """{"action":"get_status"}"""
        )
        val (validPlain, shouldAlert) = MqttRemoteClient.decryptVerifiedCommand(
            rateGuard = guard,
            cmdTopic = cmdTopic,
            rootKey = legitimateKey,
            envelope = validEnv,
            nowMs = t0 + 1_000L
        )
        assertFalse(shouldAlert)
        assertEquals("""{"action":"get_status"}""", validPlain)
    }
}
