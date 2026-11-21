package com.tjz.padguard.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WxPusherClientTest {

    @Test
    fun appTokenAndSptValidationAndMaskingWork() {
        assertNull(WxPusherConfig.validateAppToken(""))
        assertNull(WxPusherConfig.validateAppToken("AT_abc1234567890"))
        assertNotNull(WxPusherConfig.validateAppToken("SPT_wrongprefix"))
        assertNotNull(WxPusherConfig.validateAppToken("AT_short"))
        assertNotNull(WxPusherConfig.validateAppToken("AT_has space 12345"))

        val (valid, invalid) = WxPusherConfig.parseSptList(
            "SPT_1111111111\nSPT_2222222222, SPT_1111111111 ; bad_token"
        )
        assertEquals(listOf("SPT_1111111111", "SPT_2222222222"), valid)
        assertEquals(listOf("bad_token"), invalid)

        assertEquals(
            "AT_manual123456",
            WxPusherConfig.resolveEffectiveAppToken("AT_manual123456", "AT_builtin999999")
        )
        assertEquals(
            "AT_builtin999999",
            WxPusherConfig.resolveEffectiveAppToken("", "AT_builtin999999")
        )
        assertEquals("AT_1234...8901", WxPusherConfig.maskSecret("AT_12345678901"))
    }

    @Test
    fun sanitizeConsoleUrlNeverLeaksCfgFragmentOrQuery() {
        val rawWithCfg = "https://altjz.gitlab.io/sprout-guard/remote/#cfg=eyJ3c3MiOiJ3c3M6Ly90ZXN0In0"
        assertEquals(
            "https://altjz.gitlab.io/sprout-guard/remote/",
            WxPusherClient.sanitizeConsoleUrl(rawWithCfg)
        )
        val rawWithQuery = "https://remote.example.com/app/?token=secret#k=12345"
        assertEquals(
            "https://remote.example.com/app/",
            WxPusherClient.sanitizeConsoleUrl(rawWithQuery)
        )
        assertEquals("", WxPusherClient.sanitizeConsoleUrl("javascript:alert(1)"))
    }

    @Test
    fun createQrAndScanUidResponsesParseBothFormats() {
        val createResp = """
            {
              "code": 1000,
              "msg": "处理成功",
              "data": {
                "expires": 1763799000000,
                "code": "QR_CODE_987654",
                "shortUrl": "https:\/\/wxpusher.zjiecode.com\/api\/qrcode\/demo.jpg",
                "extra": "sg_parent_1",
                "url": "https:\/\/mp.weixin.qq.com\/cgi-bin\/showqrcode?ticket=abc"
              },
              "success": true
            }
        """.trimIndent()
        val parsed = WxPusherClient.parseCreateQrResponse(createResp)
        assertTrue(parsed.isSuccess)
        val session = parsed.getOrThrow()
        assertEquals("QR_CODE_987654", session.code)
        assertEquals("https://wxpusher.zjiecode.com/api/qrcode/demo.jpg", session.qrImageUrl)
        assertEquals("https://mp.weixin.qq.com/cgi-bin/showqrcode?ticket=abc", session.fallbackUrl)

        // 格式 A：data 直接为字符串 UID
        val scanStrResp = """{"code":1000,"msg":"处理成功","data":"UID_abcdef1234567890","success":true}"""
        val resA = WxPusherClient.parseScanUidResponse(scanStrResp)
        assertTrue(resA is WxPusherClient.ScanUidResult.Bound)
        assertEquals("UID_abcdef1234567890", (resA as WxPusherClient.ScanUidResult.Bound).uid)

        // 格式 B：data 为 JSON 对象包含 uid 字段
        val scanObjResp = """{"code":1000,"msg":"处理成功","data":{"uid":"UID_zyxwvu9876543210","appId":97},"success":true}"""
        val resB = WxPusherClient.parseScanUidResponse(scanObjResp)
        assertTrue(resB is WxPusherClient.ScanUidResult.Bound)
        assertEquals("UID_zyxwvu9876543210", (resB as WxPusherClient.ScanUidResult.Bound).uid)

        // 未扫码等待状态
        val waitResp = """{"code":10002,"msg":"用户尚未扫码","data":null,"success":false}"""
        assertTrue(WxPusherClient.parseScanUidResponse(waitResp) is WxPusherClient.ScanUidResult.Waiting)
    }

    @Test
    fun buildSendPayloadsStripSecretsAndFormatCorrectly() {
        val appPayload = WxPusherClient.buildAppSendPayloadJson(
            appToken = "AT_testtoken123456",
            uids = listOf("UID_parent_1", "UID_parent_2"),
            summary = "申请加时「哔哩哔哩」+15分",
            htmlContent = "<h3>测试</h3>",
            consoleUrl = "https://altjz.gitlab.io/sprout-guard/remote/#cfg=SECRET_SHOULD_BE_STRIPPED"
        )
        assertTrue(appPayload.contains("\"appToken\":\"AT_testtoken123456\""))
        assertTrue(appPayload.contains("\"uids\":[\"UID_parent_1\",\"UID_parent_2\"]"))
        assertTrue(appPayload.contains("\"url\":\"https://altjz.gitlab.io/sprout-guard/remote/\""))
        assertFalse(appPayload.contains("SECRET_SHOULD_BE_STRIPPED"))

        val singleSpt = WxPusherClient.buildSimplePushPayloadJson(
            spts = listOf("SPT_1234567890"),
            summary = "测试单人",
            htmlContent = "<p>ok</p>",
            consoleUrl = "https://altjz.gitlab.io/sprout-guard/remote/"
        )
        assertTrue(singleSpt.contains("\"spt\":\"SPT_1234567890\""))
        assertFalse(singleSpt.contains("\"sptList\""))

        val multiSpt = WxPusherClient.buildSimplePushPayloadJson(
            spts = listOf("SPT_1234567890", "SPT_0987654321"),
            summary = "测试多人",
            htmlContent = "<p>ok</p>",
            consoleUrl = ""
        )
        assertTrue(multiSpt.contains("\"sptList\":[\"SPT_1234567890\",\"SPT_0987654321\"]"))
    }

    @Test
    fun obfuscatedBuiltInTokenRoundTripAndHidesPlaintext() {
        val raw = "AT_demoSecretToken9876543210"
        val mask = intArrayOf(0x3A, 0x91, 0xC4, 0x17, 0x5E, 0x82, 0xF0, 0x29)
        val encoded = WxPusherConfig.encodeObfuscatedToken(raw, mask)
        assertEquals(raw.length, encoded.size)
        // 混淆后字节数组不应直接暴露明文前缀 "AT_"
        assertFalse(
            encoded[0] == 'A'.code && encoded[1] == 'T'.code && encoded[2] == '_'.code
        )
        assertEquals(raw, WxPusherConfig.decodeObfuscatedToken(mask, encoded))
        assertEquals("", WxPusherConfig.decodeObfuscatedToken(IntArray(0), IntArray(0)))
    }

    @Test
    fun throttleCooldownBlocksRepeatedRequestsUntilWindowExpires() {
        val throttle = WxPusherClient.PushThrottle(cooldownMs = 60_000L)
        assertEquals(0L, throttle.tryAcquire("bonus:com.demo", nowMs = 10_000L))
        assertEquals(40_000L, throttle.tryAcquire("bonus:com.demo", nowMs = 30_000L))
        assertEquals(0L, throttle.tryAcquire("bonus:com.other", nowMs = 30_000L))
        assertEquals(0L, throttle.tryAcquire("bonus:com.demo", nowMs = 70_001L))
    }
}
