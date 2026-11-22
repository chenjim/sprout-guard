package com.tjz.padguard.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOfficialPushTest {

    @Test
    fun credentialsValidationAndObfuscationRoundTripWork() {
        assertNull(WeChatPushConfig.validateAppId(""))
        assertNull(WeChatPushConfig.validateAppId("wx1234567890abcdef"))
        assertNotNull(WeChatPushConfig.validateAppId("bad_prefix_12345"))
        assertNotNull(WeChatPushConfig.validateAppId("wx123"))

        assertNull(WeChatPushConfig.validateAppSecret(""))
        assertNull(WeChatPushConfig.validateAppSecret("abcdef0123456789abcdef0123456789"))
        assertNotNull(WeChatPushConfig.validateAppSecret("short"))

        val secret = "wx9f8e7d6c5b4a3210"
        val mask = intArrayOf(0x41, 0xA9, 0x12, 0xEE, 0x57, 0x83, 0x0C, 0x7D)
        val encoded = WeChatPushConfig.encodeObfuscatedSecret(secret, mask)
        assertEquals(secret.length, encoded.size)
        assertFalse(encoded[0] == 'w'.code && encoded[1] == 'x'.code)
        assertEquals(secret, WeChatPushConfig.decodeObfuscatedSecret(mask, encoded))
    }

    @Test
    fun officialSandboxApiResponsesAndTemplateMappingParseCleanly() {
        val tokenResp = """{"access_token":"TOK_1234567890","expires_in":7200}"""
        val tok = WeChatOfficialPushClient.parseStableTokenResponse(tokenResp).getOrThrow()
        assertEquals("TOK_1234567890", tok.first)
        assertEquals(7200L, tok.second)

        val followerResp = """
            {"total":2,"count":2,"data":{"openid":["oParentAAA111","oParentBBB222"]},"next_openid":"oParentBBB222"}
        """.trimIndent()
        val followers = WeChatOfficialPushClient.parseFollowerOpenIds(followerResp).getOrThrow()
        assertEquals(listOf("oParentAAA111", "oParentBBB222"), followers)

        val tplResp = """
            {
              "template_list": [
                {
                  "template_id": "TPL_SPROUT_001",
                  "title": "青芽守护提醒",
                  "content": "事项：{{title.DATA}}\n设备：{{device.DATA}}\n详情：{{detail.DATA}}\n时间：{{time.DATA}}"
                }
              ]
            }
        """.trimIndent()
        val templates = WeChatOfficialPushClient.parseTemplateListResponse(tplResp).getOrThrow()
        assertEquals(1, templates.size)
        assertEquals("TPL_SPROUT_001", templates[0].templateId)
        assertEquals(listOf("title", "device", "detail", "time"), templates[0].placeholderKeys)

        val mapped = WeChatOfficialPushClient.mapFieldsToTemplateData(
            placeholderKeys = templates[0].placeholderKeys,
            title = "孩子申请 B站 +15 分",
            device = "Xiaomi Pad 5",
            detail = "今日已用 30 分钟",
            timeText = "20:15:00"
        )
        assertEquals("孩子申请 B站 +15 分", mapped["title"])
        assertEquals("Xiaomi Pad 5", mapped["device"])

        val payload = WeChatOfficialPushClient.buildTemplateSendPayloadJson(
            toUserOpenId = "oParentAAA111",
            templateId = "TPL_SPROUT_001",
            consoleUrl = "https://altjz.gitlab.io/sprout-guard/remote/#cfg=SECRET_KEY_NEVER_LEAK",
            fields = mapped
        )
        assertTrue(payload.contains("\"touser\":\"oParentAAA111\""))
        assertTrue(payload.contains("\"url\":\"https://altjz.gitlab.io/sprout-guard/remote/\""))
        assertFalse(payload.contains("SECRET_KEY_NEVER_LEAK"))
    }

    @Test
    fun ilinkBotQrPollAndNaturalCommandsParseCorrectly() {
        val waitRes = WeChatIlinkBotClient.parseQrPollResponse("""{"status":"wait"}""")
        assertTrue(waitRes is WeChatIlinkBotClient.QrPollResult.Waiting)

        val confirmedResp = """
            {"status":"confirmed","bot_token":"ilink_tok_abc","ilink_bot_id":"bot_01","baseurl":"https://ilinkai.weixin.qq.com","ilink_user_id":"wx_parent_01"}
        """.trimIndent()
        val conf = WeChatIlinkBotClient.parseQrPollResponse(confirmedResp)
        assertTrue(conf is WeChatIlinkBotClient.QrPollResult.Confirmed)
        assertEquals("ilink_tok_abc", (conf as WeChatIlinkBotClient.QrPollResult.Confirmed).botToken)
        assertEquals("wx_parent_01", conf.userId)

        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("状态") is WeChatIlinkBotClient.ParsedCommand.Status)
        assertTrue(WeChatIlinkBotClient.parseNaturalCommand("锁屏") is WeChatIlinkBotClient.ParsedCommand.LockNow)
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.HomeworkMode(true),
            WeChatIlinkBotClient.parseNaturalCommand("写作业")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.HomeworkMode(false),
            WeChatIlinkBotClient.parseNaturalCommand("退出写作业")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.DeviceFreeze(true),
            WeChatIlinkBotClient.parseNaturalCommand("停用")
        )
        assertEquals(
            WeChatIlinkBotClient.ParsedCommand.GrantBonus("哔哩哔哩", 20),
            WeChatIlinkBotClient.parseNaturalCommand("加时 哔哩哔哩 20")
        )
    }

    @Test
    fun throttleCooldownBlocksRepeatedNotifications() {
        val throttle = WeChatOfficialPushClient.PushThrottle(cooldownMs = 60_000L)
        assertEquals(0L, throttle.tryAcquire("bonus:com.demo", nowMs = 10_000L))
        assertEquals(40_000L, throttle.tryAcquire("bonus:com.demo", nowMs = 30_000L))
        assertEquals(0L, throttle.tryAcquire("bonus:com.demo", nowMs = 70_001L))
    }

    @Test
    fun ilinkResponseAndInboundGuardsRejectUnboundDisabledAndStaleGeneration() {
        val activeBot = WeChatIlinkBotConfig(
            enabled = true,
            botToken = "tok_live_1",
            boundUserId = "wx_parent_1"
        )

        // 正常匹配代际与凭证时放行
        assertTrue(
            WeChatIlinkBotClient.shouldProcessIlinkResponse(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = activeBot
            )
        )
        assertTrue(
            WeChatIlinkBotClient.shouldAcceptIlinkInboundMessage(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = activeBot,
                fromUserId = "wx_parent_1"
            )
        )

        // 代际不匹配（如长轮询期间发生解绑/重绑/停止）必须拒绝
        assertFalse(
            WeChatIlinkBotClient.shouldProcessIlinkResponse(
                isRunning = true,
                reqGen = 3L,
                currentGen = 4L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = activeBot
            )
        )

        // 已停用或已解绑（boundUserId 为空）必须拒绝
        val disabledBot = activeBot.copy(enabled = false)
        val unboundBot = activeBot.copy(botToken = "", boundUserId = "")
        assertFalse(
            WeChatIlinkBotClient.shouldProcessIlinkResponse(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = disabledBot
            )
        )
        assertFalse(
            WeChatIlinkBotClient.shouldAcceptIlinkInboundMessage(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "",
                reqBoundUserId = "",
                latestBot = unboundBot,
                fromUserId = "wx_parent_1"
            )
        )

        // fromUserId 为空或来自其他微信用户必须拒绝
        assertFalse(
            WeChatIlinkBotClient.shouldAcceptIlinkInboundMessage(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = activeBot,
                fromUserId = ""
            )
        )
        assertFalse(
            WeChatIlinkBotClient.shouldAcceptIlinkInboundMessage(
                isRunning = true,
                reqGen = 3L,
                currentGen = 3L,
                reqToken = "tok_live_1",
                reqBoundUserId = "wx_parent_1",
                latestBot = activeBot,
                fromUserId = "wx_stranger_99"
            )
        )
    }

    @Test
    fun officialFollowerSceneCompatibilityAndBaselineFailureFailClosed() {
        // 匹配当前会话 scene_str -> 允许进入确认弹窗
        assertTrue(
            WeChatOfficialPushClient.isFollowerSceneCompatible(
                userInfoJson = """{"subscribe":1,"openid":"oUser1","qr_scene_str":"sg_abc123"}""",
                expectedScene = "sg_abc123"
            )
        )
        // 无 qr_scene_str 时保持兼容（后续仍由平板确认弹窗兜底）
        assertTrue(
            WeChatOfficialPushClient.isFollowerSceneCompatible(
                userInfoJson = """{"subscribe":1,"openid":"oUser1","qr_scene_str":""}""",
                expectedScene = "sg_abc123"
            )
        )
        // 其他设备的 scene_str -> 明确拒绝
        assertFalse(
            WeChatOfficialPushClient.isFollowerSceneCompatible(
                userInfoJson = """{"subscribe":1,"openid":"oUserOther","qr_scene_str":"sg_other999"}""",
                expectedScene = "sg_abc123"
            )
        )
        // 接口返回 errcode != 0 -> 拒绝
        assertFalse(
            WeChatOfficialPushClient.isFollowerSceneCompatible(
                userInfoJson = """{"errcode":40013,"errmsg":"invalid openid"}""",
                expectedScene = "sg_abc123"
            )
        )

        // 拉取基线关注列表失败时必须快速失败，绝不允许回退成空集合
        var qrCreateCalled = false
        val failedSession = WeChatOfficialPushClient.createBindQrSessionWithTransport(
            appId = "wx1234567890abcdef",
            appSecret = "secret1234567890abcdef",
            parentName = "爸爸",
            tokenFetcher = { _, _ -> Result.success("tok_test") },
            httpGet = { """{"errcode":40001,"errmsg":"invalid credential"}""" },
            httpPost = { _, _ ->
                qrCreateCalled = true
                """{"ticket":"t1","url":"https://weixin.qq.com/q/test"}"""
            }
        )
        assertTrue(failedSession.isFailure)
        assertFalse(qrCreateCalled)
    }
}
