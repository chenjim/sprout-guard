package com.tjz.padguard.remote

import android.content.Context
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 方案 B（收纳于高级展开区）：微信官方 iLink Bot（Clawbot 同款双向长轮询通道）
 * - 零服务器、零网页建号：平板直接向 https://ilinkai.weixin.qq.com 申请登录二维码，微信扫一扫即可绑定；
 * - 支持在个人微信「微信Clawbot」窗口直接发文字控制平板（状态 / 锁屏 / 写作业 / 停用 / 解锁 / 加时 / 帮助）；
 * - 限制说明：单微信号仅能绑定 1 个 Clawbot 通道（会与 Hermes / OpenClaw 互斥）；超过 24 小时未发消息时主动推送会暂停。
 */
class WeChatIlinkBotClient(private val appContext: Context) {

    private val running = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    var isConnected: Boolean = false
        private set
    @Volatile
    var lastStatusText: String = "未启用"
        private set
    @Volatile
    var activeConfigSignature: String = ""
        private set

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        activeClient = this
        workerThread = Thread {
            runLoop()
        }.apply {
            name = "SproutGuard-WxIlinkBot"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        isConnected = false
        lastStatusText = "已停止"
        activeConfigSignature = ""
        if (activeClient === this) {
            activeClient = null
        }
        notifyConfigChanged()
        workerThread?.interrupt()
        workerThread = null
    }

    fun restart() {
        stop()
        notifyConfigChanged()
        start()
    }

    private fun runLoop() {
        var backoffMs = 3000L
        try {
            while (running.get()) {
                val store = PolicyStore.get(appContext)
                val bot = store.getWeChatPushConfig().ilinkBot
                if (!bot.isActive()) {
                    isConnected = false
                    lastStatusText = "未启用"
                    break
                }
                activeConfigSignature = "${bot.botToken}:${bot.boundUserId}:${bot.effectiveBaseUrl()}"
                val reqGen = currentGeneration()
                val reqToken = bot.botToken
                val reqBoundUser = bot.boundUserId
                try {
                    lastStatusText = "长轮询监听中..."
                    val headers = buildAuthHeaders(reqToken)
                    val reqBody = "{" +
                        "\"get_updates_buf\":\"${WeChatOfficialPushClient.escapeJson(bot.syncCursor)}\"," +
                        "\"base_info\":{\"channel_version\":\"$CHANNEL_VERSION\"}" +
                        "}"
                    val resp = WeChatOfficialPushClient.httpPostJson(
                        urlStr = "${bot.effectiveBaseUrl()}/ilink/bot/getupdates",
                        bodyJson = reqBody,
                        headers = headers,
                        readTimeoutMs = 40_000
                    )
                    val latestAfterResp = store.getWeChatPushConfig().ilinkBot
                    if (!shouldProcessIlinkResponse(
                            isRunning = running.get(),
                            reqGen = reqGen,
                            currentGen = currentGeneration(),
                            reqToken = reqToken,
                            reqBoundUserId = reqBoundUser,
                            latestBot = latestAfterResp
                        )
                    ) {
                        isConnected = false
                        lastStatusText = "配置已变更，已丢弃过期响应"
                        break
                    }
                    isConnected = true
                    backoffMs = 3000L
                    val root = JSONObject(resp)
                    val ret = root.optInt("ret", 0)
                    if (ret == -14) {
                        lastStatusText = "会话已失效，请在高级设置重新扫码绑定"
                        backoffMs = 30_000L
                    } else if (ret != 0) {
                        lastStatusText = "微信通道返回 ret=$ret，重试中"
                    } else {
                        lastStatusText = "已连通（${latestAfterResp.parentName}）"
                        val nextBuf = root.optString("get_updates_buf", "")
                        if (nextBuf.isNotBlank() && nextBuf != latestAfterResp.syncCursor) {
                            val latest = store.getWeChatPushConfig()
                            if (shouldProcessIlinkResponse(
                                    isRunning = running.get(),
                                    reqGen = reqGen,
                                    currentGen = currentGeneration(),
                                    reqToken = reqToken,
                                    reqBoundUserId = reqBoundUser,
                                    latestBot = latest.ilinkBot
                                )
                            ) {
                                store.saveWeChatPushConfig(
                                    latest.copy(ilinkBot = latest.ilinkBot.copy(syncCursor = nextBuf))
                                )
                            }
                        }
                        val msgs = root.optJSONArray("msgs")
                        if (msgs != null) {
                            for (i in 0 until msgs.length()) {
                                if (!running.get() || reqGen != currentGeneration()) break
                                val msg = msgs.optJSONObject(i) ?: continue
                                handleInboundMessage(store, msg, reqGen, reqToken, reqBoundUser)
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    if (!running.get() || reqGen != currentGeneration()) break
                    isConnected = true
                    lastStatusText = "已连通（${bot.parentName}）"
                    continue
                } catch (e: Throwable) {
                    if (!running.get() || reqGen != currentGeneration()) break
                    isConnected = false
                    lastStatusText = "重连中（${e.message?.take(24) ?: "网络波动"}）"
                }

                if (!running.get() || reqGen != currentGeneration()) break
                try {
                    Thread.sleep(backoffMs)
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            }
        } finally {
            running.set(false)
            isConnected = false
            if (activeClient === this) {
                activeClient = null
            }
        }
    }

    private fun handleInboundMessage(
        store: PolicyStore,
        msg: JSONObject,
        reqGen: Long,
        reqToken: String,
        reqBoundUser: String
    ) {
        val msgType = msg.optInt("message_type", 0)
        if (msgType != 1) return
        val fromUser = msg.optString("from_user_id", "").trim()
        val ctxToken = msg.optString("context_token", "").trim()
        val latestCfg = store.getWeChatPushConfig()
        val bot = latestCfg.ilinkBot
        if (!shouldAcceptIlinkInboundMessage(
                isRunning = running.get(),
                reqGen = reqGen,
                currentGen = currentGeneration(),
                reqToken = reqToken,
                reqBoundUserId = reqBoundUser,
                latestBot = bot,
                fromUserId = fromUser
            )
        ) {
            return
        }
        val updatedBot = if (ctxToken.isNotBlank()) {
            val next = bot.copy(
                lastContextToken = ctxToken,
                lastContextEpochSec = System.currentTimeMillis() / 1000L
            )
            store.saveWeChatPushConfig(latestCfg.copy(ilinkBot = next))
            next
        } else {
            bot
        }

        val items = msg.optJSONArray("item_list") ?: return
        val textParts = mutableListOf<String>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optInt("type", 0) == 1) {
                val t = item.optJSONObject("text_item")?.optString("text", "")?.trim().orEmpty()
                if (t.isNotBlank()) textParts.add(t)
            }
        }
        val inboundText = textParts.joinToString(" ").trim()
        if (inboundText.isBlank()) return

        val replyText = executeNaturalCommand(appContext, inboundText)
        runCatching {
            sendTextToBoundParentSync(appContext, updatedBot, replyText, explicitContextToken = ctxToken)
        }
    }

    sealed class ParsedCommand {
        object Help : ParsedCommand()
        object Status : ParsedCommand()
        object LockNow : ParsedCommand()
        data class ApprovePending(val minutes: Int = 15) : ParsedCommand()
        object RejectPending : ParsedCommand()
        data class HomeworkMode(val enabled: Boolean) : ParsedCommand()
        data class DeviceFreeze(val enabled: Boolean) : ParsedCommand()
        data class GrantBonus(val appHint: String, val minutes: Int) : ParsedCommand()
    }

    data class QrLoginSession(
        val qrcode: String,
        val qrContentUrl: String
    )

    sealed class QrPollResult {
        object Waiting : QrPollResult()
        object Scanned : QrPollResult()
        object Expired : QrPollResult()
        data class Confirmed(
            val botToken: String,
            val botId: String,
            val baseUrl: String,
            val userId: String
        ) : QrPollResult()
        data class Error(val message: String) : QrPollResult()
    }

    companion object {
        const val CHANNEL_VERSION = "1.0.2"
        const val DEFAULT_BASE_URL = WeChatIlinkBotConfig.DEFAULT_BASE_URL
        private val rng = SecureRandom()
        private val configGeneration = AtomicLong(1L)
        @Volatile
        private var activeClient: WeChatIlinkBotClient? = null

        fun currentGeneration(): Long = configGeneration.get()

        fun notifyConfigChanged() {
            configGeneration.incrementAndGet()
            val client = activeClient ?: return
            val latestBot = runCatching {
                PolicyStore.get(client.appContext).getWeChatPushConfig().ilinkBot
            }.getOrNull()
            val latestSig = if (latestBot != null && latestBot.isActive()) {
                "${latestBot.botToken}:${latestBot.boundUserId}:${latestBot.effectiveBaseUrl()}"
            } else {
                ""
            }
            if (latestBot == null || !latestBot.isActive() || latestSig != client.activeConfigSignature) {
                activeClient = null
                client.stop()
            }
        }

        fun shouldProcessIlinkResponse(
            isRunning: Boolean,
            reqGen: Long,
            currentGen: Long,
            reqToken: String,
            reqBoundUserId: String,
            latestBot: WeChatIlinkBotConfig
        ): Boolean {
            if (!isRunning) return false
            if (reqGen != currentGen) return false
            if (!latestBot.isActive()) return false
            if (latestBot.botToken != reqToken) return false
            if (latestBot.boundUserId != reqBoundUserId) return false
            return true
        }

        fun shouldAcceptIlinkInboundMessage(
            isRunning: Boolean,
            reqGen: Long,
            currentGen: Long,
            reqToken: String,
            reqBoundUserId: String,
            latestBot: WeChatIlinkBotConfig,
            fromUserId: String
        ): Boolean {
            if (!shouldProcessIlinkResponse(isRunning, reqGen, currentGen, reqToken, reqBoundUserId, latestBot)) {
                return false
            }
            val cleanFrom = fromUserId.trim()
            return cleanFrom.isNotBlank() && cleanFrom == latestBot.boundUserId
        }

        private fun randomWechatUin(): String {
            val v = (rng.nextInt() and 0x7FFFFFFF).toLong() + 100_000L
            return Base64.getEncoder().encodeToString(v.toString().toByteArray(StandardCharsets.UTF_8))
        }

        private fun buildAuthHeaders(botToken: String): Map<String, String> = mapOf(
            "AuthorizationType" to "ilink_bot_token",
            "Authorization" to "Bearer ${botToken.trim()}",
            "X-WECHAT-UIN" to randomWechatUin()
        )

        fun createQrLoginSessionSync(baseUrl: String = DEFAULT_BASE_URL): Result<QrLoginSession> = runCatching {
            val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
            val resp = WeChatOfficialPushClient.httpGetText("$cleanBase/ilink/bot/get_bot_qrcode?bot_type=3")
            val qrcode = WeChatOfficialPushClient.extractJsonString(resp, "qrcode").orEmpty()
            val qrContent = WeChatOfficialPushClient.extractJsonString(resp, "qrcode_img_content").orEmpty()
            if (qrcode.isBlank() || qrContent.isBlank()) {
                throw IllegalStateException("微信 iLink 接口未返回有效登录二维码")
            }
            QrLoginSession(qrcode = qrcode, qrContentUrl = qrContent)
        }

        fun pollQrStatusSync(qrcode: String, baseUrl: String = DEFAULT_BASE_URL): QrPollResult {
            return runCatching {
                val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
                val encoded = URLEncoder.encode(qrcode.trim(), StandardCharsets.UTF_8.name())
                val resp = WeChatOfficialPushClient.httpGetText(
                    urlStr = "$cleanBase/ilink/bot/get_qrcode_status?qrcode=$encoded",
                    headers = mapOf("iLink-App-ClientVersion" to "1"),
                    readTimeoutMs = 35_000
                )
                parseQrPollResponse(resp, cleanBase)
            }.getOrElse { e ->
                if (e is SocketTimeoutException) QrPollResult.Waiting
                else QrPollResult.Error(e.message ?: "网络波动")
            }
        }

        fun parseQrPollResponse(body: String, fallbackBaseUrl: String = DEFAULT_BASE_URL): QrPollResult {
            val status = WeChatOfficialPushClient.extractJsonString(body, "status").orEmpty().lowercase()
            return when (status) {
                "wait", "" -> QrPollResult.Waiting
                "scaned", "scanned" -> QrPollResult.Scanned
                "expired" -> QrPollResult.Expired
                "confirmed" -> {
                    val token = WeChatOfficialPushClient.extractJsonString(body, "bot_token").orEmpty()
                    val botId = WeChatOfficialPushClient.extractJsonString(body, "ilink_bot_id").orEmpty()
                    val base = WeChatOfficialPushClient.extractJsonString(body, "baseurl").orEmpty()
                        .ifBlank { fallbackBaseUrl }
                    val userId = WeChatOfficialPushClient.extractJsonString(body, "ilink_user_id").orEmpty()
                    if (token.isBlank() || userId.isBlank()) {
                        QrPollResult.Error("微信确认后未返回完整 token/userId")
                    } else {
                        QrPollResult.Confirmed(token, botId, base, userId)
                    }
                }
                else -> QrPollResult.Error("未知扫码状态：$status")
            }
        }

        @Suppress("UNUSED_PARAMETER")
        fun sendTextToBoundParentSync(
            context: Context,
            bot: WeChatIlinkBotConfig,
            text: String,
            explicitContextToken: String = ""
        ): Result<Unit> = runCatching {
            if (!bot.isBound()) throw IllegalStateException("iLink Bot 尚未扫码绑定")
            val ctxToken = explicitContextToken.trim().ifBlank { bot.lastContextToken.trim() }
            if (ctxToken.isBlank()) {
                throw IllegalStateException("尚未收到您的首条微信消息，请先在微信给「微信Clawbot」发一句「状态」激活回复通道")
            }
            val clientId = "sg_${System.currentTimeMillis()}_${LanRemoteCrypto.randomHex(3)}"
            val payload = "{" +
                "\"msg\":{" +
                "\"from_user_id\":\"\"," +
                "\"to_user_id\":\"${WeChatOfficialPushClient.escapeJson(bot.boundUserId)}\"," +
                "\"client_id\":\"$clientId\"," +
                "\"message_type\":2," +
                "\"message_state\":2," +
                "\"context_token\":\"${WeChatOfficialPushClient.escapeJson(ctxToken)}\"," +
                "\"item_list\":[{\"type\":1,\"text_item\":{\"text\":\"${WeChatOfficialPushClient.escapeJson(text)}\"}}]" +
                "}," +
                "\"base_info\":{\"channel_version\":\"$CHANNEL_VERSION\"}" +
                "}"
            val resp = WeChatOfficialPushClient.httpPostJson(
                urlStr = "${bot.effectiveBaseUrl()}/ilink/bot/sendmessage",
                bodyJson = payload,
                headers = buildAuthHeaders(bot.botToken)
            )
            val ret = WeChatOfficialPushClient.extractJsonInt(resp, "ret") ?: 0
            if (ret != 0) {
                val errMsg = WeChatOfficialPushClient.extractJsonString(resp, "errmsg").orEmpty()
                throw IllegalStateException("iLink 发送失败(ret=$ret)：${errMsg.ifBlank { "可能超过 24 小时未互动，请发「状态」刷新" }}")
            }
        }

        /** 解析家长在微信对话框里发送的简短中文遥控指令 */
        fun parseNaturalCommand(rawText: String): ParsedCommand {
            val text = rawText.trim()
            val lower = text.lowercase()
            if (text.isEmpty() || lower == "help" || text == "帮助" || text == "菜单" || text == "指令") {
                return ParsedCommand.Help
            }
            if (text == "状态" || text == "查状态" || text == "今日" || text == "日报" || lower == "status") {
                return ParsedCommand.Status
            }
            if (text == "锁屏" || text == "回桌面" || text == "锁定" || lower == "lock") {
                return ParsedCommand.LockNow
            }
            val approveMatch = Regex(
                "^(?:同意|允许|批准|准了|ok|agree)(?:\\s*\\+?\\s*(\\d{1,3})\\s*(?:分钟|分|m|min)?)?$",
                RegexOption.IGNORE_CASE
            ).matchEntire(text)
            if (approveMatch != null) {
                val mins = approveMatch.groupValues[1].toIntOrNull()?.coerceIn(5, 180) ?: 15
                return ParsedCommand.ApprovePending(minutes = mins)
            }
            if (text == "拒绝" || text == "不同意" || text == "不准" || lower == "reject") {
                return ParsedCommand.RejectPending
            }
            if (text.contains("退出写作业") || text.contains("关闭写作业") || text.contains("结束写作业")) {
                return ParsedCommand.HomeworkMode(false)
            }
            if (text.contains("写作业")) {
                return ParsedCommand.HomeworkMode(true)
            }
            if (text.contains("解除停用") || text.contains("取消停用") || text == "解锁" || text == "恢复使用") {
                return ParsedCommand.DeviceFreeze(false)
            }
            if (text.contains("整机停用") || text == "停用" || text == "全锁") {
                return ParsedCommand.DeviceFreeze(true)
            }
            if (text.startsWith("加时") || text.startsWith("放行") || text.contains("加时")) {
                val mins = Regex("(\\d{1,3})").find(text)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(5, 180) ?: 15
                val hint = text
                    .replace(Regex("加时|放行|分钟|分|\\d+"), " ")
                    .trim()
                return ParsedCommand.GrantBonus(appHint = hint, minutes = mins)
            }
            return ParsedCommand.Help
        }

        fun executeNaturalCommand(context: Context, rawText: String): String {
            return when (val cmd = parseNaturalCommand(rawText)) {
                is ParsedCommand.Help -> {
                    "🌱 青芽守护微信遥控指令：\n" +
                        "• 同意 [分钟] / 拒绝 — 审批孩子解锁申请（如「同意」默认 15 分，或「同意 30」）\n" +
                        "• 状态 — 查看今日总时长与受控应用\n" +
                        "• 加时 应用名 15 — 给指定应用临时放行 15 分钟\n" +
                        "• 写作业 / 退出写作业 — 一键仅留学习应用\n" +
                        "• 停用 / 解除停用 — 一键整机停用锁\n" +
                        "• 锁屏 — 立即返回青芽守护桌面"
                }
                is ParsedCommand.Status -> {
                    val statusObj = runCatching { JSONObject(RemoteRpcEngine.execute(context, """{"action":"get_status"}""")) }
                        .getOrNull() ?: return "获取设备状态失败"
                    val dev = statusObj.optString("deviceModel", "青芽设备")
                    val used = statusObj.optString("todayUsageText", "0秒")
                    val blocks = statusObj.optInt("todayBlocks", 0)
                    val hw = if (statusObj.optBoolean("homeworkStudyOnly", false)) "写作业中" else "常规模式"
                    val frozen = if (statusObj.optBoolean("deviceFrozen", false)) "（整机已停用）" else ""
                    val multiChild = statusObj.optBoolean("multiChildActive", false)
                    val childSummaryLines = buildString {
                        if (multiChild) {
                            val activeName = statusObj.optString("activeChildName", "")
                            val renewalDue = statusObj.optBoolean("childRenewalRequired", false)
                            append("\n👨‍👩‍👧‍👦 当前使用人：")
                            when {
                                activeName.isBlank() -> append("待刷脸认领")
                                renewalDue -> append("$activeName（待眨眼复核）")
                                else -> append(activeName)
                            }
                            val childrenArr = statusObj.optJSONArray("children")
                            if (childrenArr != null && childrenArr.length() > 0) {
                                for (i in 0 until childrenArr.length()) {
                                    val c = childrenArr.optJSONObject(i) ?: continue
                                    append("\n  - ").append(c.optString("name"))
                                        .append("：今日 ").append(c.optString("todayUsageText", "0秒"))
                                        .append("（拦截 ").append(c.optInt("todayBlocks", 0)).append(" 次）")
                                }
                            }
                        }
                    }
                    val apps = statusObj.optJSONArray("apps")
                    val appLines = buildString {
                        if (apps != null) {
                            val maxShow = minOf(apps.length(), 6)
                            for (i in 0 until maxShow) {
                                val a = apps.optJSONObject(i) ?: continue
                                val remain = a.optInt("remainMin", -1)
                                val remainStr = if (remain < 0) "不限时" else "剩${remain}分"
                                append("\n• ").append(a.optString("label"))
                                    .append("：已用").append(a.optInt("todayUsedMin", 0)).append("分 / ").append(remainStr)
                            }
                        }
                    }
                    "🌱 $dev · $hw$frozen\n今日总计：$used（拦截 $blocks 次）$childSummaryLines$appLines\n\n回复「加时 应用名 15」或「写作业 / 停用 / 锁屏」可直接控制。"
                }
                is ParsedCommand.LockNow -> {
                    val res = JSONObject(RemoteRpcEngine.execute(context, """{"action":"lock_now"}"""))
                    res.optString("message", res.optString("error", "已执行锁屏"))
                }
                is ParsedCommand.ApprovePending -> {
                    val res = JSONObject(
                        RemoteRpcEngine.execute(
                            context,
                            """{"action":"approve_bonus_request","minutes":${cmd.minutes},"excludeShared":true}"""
                        )
                    )
                    res.optString("message", res.optString("error", "暂无可审批的解锁申请"))
                }
                is ParsedCommand.RejectPending -> {
                    val res = JSONObject(RemoteRpcEngine.execute(context, """{"action":"reject_bonus_request"}"""))
                    res.optString("message", res.optString("error", "暂无待处理的加时申请"))
                }
                is ParsedCommand.HomeworkMode -> {
                    val res = JSONObject(
                        RemoteRpcEngine.execute(context, """{"action":"set_homework_mode","enabled":${cmd.enabled}}""")
                    )
                    res.optString("message", res.optString("error", "已更新写作业模式"))
                }
                is ParsedCommand.DeviceFreeze -> {
                    val res = JSONObject(
                        RemoteRpcEngine.execute(context, """{"action":"set_device_freeze","enabled":${cmd.enabled}}""")
                    )
                    res.optString("message", res.optString("error", "已更新停用状态"))
                }
                is ParsedCommand.GrantBonus -> {
                    val store = PolicyStore.get(context)
                    val allowedRules = store.getAllRules().values.filter {
                        it.allowedInLauncher && it.packageName != context.packageName
                    }
                    val target = if (cmd.appHint.isNotBlank()) {
                        allowedRules.firstOrNull { it.appLabel.equals(cmd.appHint, ignoreCase = true) }
                            ?: allowedRules.firstOrNull { it.appLabel.contains(cmd.appHint, ignoreCase = true) }
                            ?: allowedRules.firstOrNull { cmd.appHint.contains(it.appLabel, ignoreCase = true) }
                    } else {
                        null
                    }
                    if (target == null) {
                        val names = allowedRules.take(8).joinToString("、") { it.appLabel }
                        "未匹配到应用「${cmd.appHint.ifBlank { "未指定" }}」，请按格式发送：加时 应用名 15\n当前已开放：$names"
                    } else {
                        val req = JSONObject().apply {
                            put("action", "grant_bonus")
                            put("packageName", target.packageName)
                            put("minutes", cmd.minutes)
                        }.toString()
                        val res = JSONObject(RemoteRpcEngine.execute(context, req))
                        res.optString("message", res.optString("error", "已放行"))
                    }
                }
            }
        }
    }
}
