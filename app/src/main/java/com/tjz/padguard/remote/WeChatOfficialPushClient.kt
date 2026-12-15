package com.tjz.padguard.remote

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.util.MiniJson
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 方案 A（主推）：微信公众平台「官方测试号」零服务器推送客户端 + 统一微信通知调度器
 * - 直连腾讯官方 https://api.weixin.qq.com，无需第三方服务、无需家长装额外 App；
 * - 使用 stable_token 获取稳定凭据（多台孩子设备同时使用不会互相顶掉 token）；
 * - 支持平板一键生成官方临时二维码 + 有限轮询关注者列表自动回填 OpenID（零复制粘贴）；
 * - 自动读取并解析测试号模板字段（{{xxx.DATA}}），无需手填 template_id 即可自动匹配；
 * - 严格剥离控制台 URL 中的 #cfg / #k 片段，绝不泄露 E2EE 密钥。
 */
object WeChatOfficialPushClient {

    const val SANDBOX_LOGIN_URL = "https://mp.weixin.qq.com/debug/cgi-bin/sandbox?t=sandbox/login"
    const val API_STABLE_TOKEN = "https://api.weixin.qq.com/cgi-bin/stable_token"
    const val API_QRCODE_CREATE = "https://api.weixin.qq.com/cgi-bin/qrcode/create"
    const val API_USER_GET = "https://api.weixin.qq.com/cgi-bin/user/get"
    const val API_USER_INFO = "https://api.weixin.qq.com/cgi-bin/user/info"
    const val API_TEMPLATE_LIST = "https://api.weixin.qq.com/cgi-bin/template/get_all_private_template"
    const val API_TEMPLATE_SEND = "https://api.weixin.qq.com/cgi-bin/message/template/send"

    const val RECOMMENDED_TEMPLATE_TITLE = "青芽守护提醒"
    const val RECOMMENDED_TEMPLATE_BODY =
        "事项：{{title.DATA}}\n设备：{{device.DATA}}\n详情：{{detail.DATA}}\n时间：{{time.DATA}}"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_URL_LENGTH = 380
    private const val MAX_APPROVAL_URL_LENGTH = 560
    private val SAFE_WX_TICKET_REGEX = Regex("^[A-Za-z0-9_-]{32,360}$")

    private val ioExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "SproutGuard-WxOfficial").apply { isDaemon = true }
        }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val tokenLock = Any()

    @Volatile
    private var cachedTokenAppId: String = ""
    @Volatile
    private var cachedAccessToken: String = ""
    @Volatile
    private var cachedTokenExpireMs: Long = 0L

    @Volatile
    private var cachedTemplateAppId: String = ""
    @Volatile
    private var cachedTemplateInfo: TemplateDescriptor? = null

    val bonusRequestThrottle = PushThrottle(cooldownMs = 60_000L)
    val securityAlertThrottle = PushThrottle(cooldownMs = 300_000L)

    data class TemplateDescriptor(
        val templateId: String,
        val title: String,
        val placeholderKeys: List<String>
    )

    data class BindQrSession(
        val qrContentUrl: String,
        val ticket: String,
        val baselineOpenIds: Set<String>,
        val scene: String = ""
    )

    class PushThrottle(private val cooldownMs: Long) {
        private val lastSentMap = ConcurrentHashMap<String, Long>()

        fun tryAcquire(key: String, nowMs: Long = System.currentTimeMillis()): Long {
            val prev = lastSentMap[key]
            if (prev != null && nowMs >= prev && (nowMs - prev) < cooldownMs) {
                return cooldownMs - (nowMs - prev)
            }
            lastSentMap[key] = nowMs
            return 0L
        }

        fun clear() {
            lastSentMap.clear()
        }
    }

    fun canChildRequestBonus(
        context: Context,
        builtInAppId: String = WeChatPushConfig.builtInAppId(),
        builtInSecret: String = WeChatPushConfig.builtInAppSecret()
    ): Boolean {
        val store = PolicyStore.get(context)
        val cfg = store.getWeChatPushConfig()
        val hookCfg = store.getHookLinkConfig()
        val mqttCfg = store.getMqttRemoteConfig()
        val wechatActive = cfg.isAnyPushChannelActive(builtInAppId, builtInSecret) && cfg.notifyBonusRequest
        val hookActive = hookCfg.isActive() && hookCfg.notifyBonusRequest
        val remoteConsoleActive = store.lanRemoteEnabled || mqttCfg.enabled || store.listPairedRemoteGrants().isNotEmpty()
        return wechatActive || hookActive || remoteConsoleActive
    }

    fun sanitizeConsoleUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val noFragment = trimmed.substringBefore('#').trim()
        val noQuery = noFragment.substringBefore('?').trim()
        if (!noQuery.startsWith("https://", ignoreCase = true) &&
            !noQuery.startsWith("http://", ignoreCase = true)
        ) {
            return ""
        }
        val normalized = MqttRemoteConfig.normalizeConsoleBaseUrl(noQuery)
        return if (normalized.length <= MAX_URL_LENGTH) normalized else ""
    }

    /**
     * 生成孩子微信解锁申请专属跳转链接：
     * - 先经 sanitizeConsoleUrl 强制归一到 `/remote/` 并剥离任何 `#cfg=` 残留；
     * - 再挂载仅限本单 15 分钟有效、不含包名与主密钥的单次审批票据 `?wxreq=`（兼容微信内置浏览器与安全跳转页）。
     */
    fun buildBonusApprovalJumpUrl(rawConsoleUrl: String, wxTicketToken: String): String {
        val safeBase = sanitizeConsoleUrl(rawConsoleUrl)
        if (safeBase.isEmpty()) return ""
        val cleanTicket = wxTicketToken.trim()
        if (!SAFE_WX_TICKET_REGEX.matches(cleanTicket)) return safeBase
        val full = "$safeBase?wxreq=$cleanTicket"
        return if (full.length <= MAX_APPROVAL_URL_LENGTH) full else safeBase
    }

    internal fun escapeJson(s: String): String = buildString(s.length + 16) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    fun parseTemplatePlaceholders(templateContent: String): List<String> {
        val matches = Regex("\\{\\{\\s*([A-Za-z0-9_]+)\\.DATA\\s*\\}\\}").findAll(templateContent)
        val keys = LinkedHashSet<String>()
        for (m in matches) {
            keys.add(m.groupValues[1])
        }
        return keys.toList()
    }

    /**
     * 动态将语义字段映射到用户测试号模板中的任意占位符：
     * - 支持推荐模板 {{title.DATA}} / {{device.DATA}} / {{detail.DATA}} / {{time.DATA}}
     * - 也自动兼容单字段模板（如 {{content.DATA}}）或通用 {{first.DATA}} / {{keyword1.DATA}} 等写法
     */
    fun mapFieldsToTemplateData(
        placeholderKeys: List<String>,
        title: String,
        device: String,
        detail: String,
        timeText: String
    ): LinkedHashMap<String, String> {
        val result = LinkedHashMap<String, String>()
        if (placeholderKeys.isEmpty()) {
            result["title"] = title
            result["device"] = device
            result["detail"] = detail
            result["time"] = timeText
            return result
        }
        if (placeholderKeys.size == 1) {
            result[placeholderKeys[0]] = "$title\n设备：$device\n$detail\n时间：$timeText"
            return result
        }

        val fallbackQueue = ArrayDeque<String>()
        fallbackQueue.add(title)
        fallbackQueue.add(device)
        fallbackQueue.add(detail)
        fallbackQueue.add(timeText)

        for (key in placeholderKeys) {
            val lower = key.lowercase()
            val value = when {
                lower.contains("title") || lower == "first" || lower == "thing1" || lower == "keyword1" -> title
                lower.contains("device") || lower.contains("name") || lower == "thing2" || lower == "keyword2" -> device
                lower.contains("time") || lower.contains("date") || lower == "time1" || lower == "keyword4" -> timeText
                lower.contains("detail") || lower.contains("content") || lower.contains("msg") ||
                    lower.contains("remark") || lower == "thing3" || lower == "keyword3" -> detail
                else -> if (fallbackQueue.isNotEmpty()) fallbackQueue.removeFirst() else detail
            }
            result[key] = value
        }
        return result
    }

    fun buildTemplateSendPayloadJson(
        toUserOpenId: String,
        templateId: String,
        consoleUrl: String,
        fields: Map<String, String>,
        wxQuickTicket: String = ""
    ): String {
        val safeUrl = if (wxQuickTicket.isNotBlank()) {
            buildBonusApprovalJumpUrl(consoleUrl, wxQuickTicket)
        } else {
            sanitizeConsoleUrl(consoleUrl)
        }
        return buildString {
            append('{')
            append("\"touser\":\"").append(escapeJson(toUserOpenId.trim())).append("\",")
            append("\"template_id\":\"").append(escapeJson(templateId.trim())).append("\",")
            if (safeUrl.isNotEmpty()) {
                append("\"url\":\"").append(escapeJson(safeUrl)).append("\",")
            }
            append("\"data\":{")
            var first = true
            for ((k, v) in fields) {
                if (!first) append(',')
                first = false
                append('"').append(escapeJson(k)).append("\":{\"value\":\"")
                append(escapeJson(v)).append("\"}")
            }
            append("}}")
        }
    }

    fun parseStableTokenResponse(body: String): Result<Pair<String, Long>> {
        val errCode = extractJsonInt(body, "errcode") ?: 0
        if (errCode != 0) {
            val errMsg = extractJsonString(body, "errmsg").orEmpty()
            return Result.failure(IllegalStateException("微信凭据错误($errCode)：$errMsg"))
        }
        val token = extractJsonString(body, "access_token").orEmpty()
        val expiresIn = extractJsonLong(body, "expires_in") ?: 7200L
        if (token.isBlank()) {
            return Result.failure(IllegalStateException("微信未返回 access_token"))
        }
        return Result.success(token to expiresIn)
    }

    fun parseFollowerOpenIds(body: String): Result<List<String>> {
        val errCode = extractJsonInt(body, "errcode") ?: 0
        if (errCode != 0) {
            val errMsg = extractJsonString(body, "errmsg").orEmpty()
            return Result.failure(IllegalStateException("获取关注列表失败($errCode)：$errMsg"))
        }
        val m = Regex("\"openid\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL).find(body)
            ?: return Result.success(emptyList())
        val items = Regex("\"([^\"]+)\"").findAll(m.groupValues[1])
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        return Result.success(items)
    }

    fun parseTemplateListResponse(body: String): Result<List<TemplateDescriptor>> {
        val errCode = extractJsonInt(body, "errcode") ?: 0
        if (errCode != 0) {
            val errMsg = extractJsonString(body, "errmsg").orEmpty()
            return Result.failure(IllegalStateException("读取消息模板失败($errCode)：$errMsg"))
        }
        val arrayInner = extractJsonArrayInner(body, "template_list")
            ?: return Result.success(emptyList())
        val rawObjects = splitTopLevelJsonObjects(arrayInner)
        val list = mutableListOf<TemplateDescriptor>()
        for (rawObj in rawObjects) {
            val tid = extractJsonString(rawObj, "template_id").orEmpty()
            if (tid.isBlank()) continue
            val title = extractJsonString(rawObj, "title").orEmpty()
            val content = extractJsonString(rawObj, "content").orEmpty()
            list.add(
                TemplateDescriptor(
                    templateId = tid,
                    title = title,
                    placeholderKeys = parseTemplatePlaceholders(content)
                )
            )
        }
        return Result.success(list)
    }

    private fun extractJsonArrayInner(json: String, key: String): String? {
        val keyMatch = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\\[").find(json) ?: return null
        val startIdx = keyMatch.range.last + 1
        var inString = false
        var escaped = false
        var depth = 1
        for (i in startIdx until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[' -> depth += 1
                ']' -> {
                    depth -= 1
                    if (depth == 0) {
                        return json.substring(startIdx, i)
                    }
                }
            }
        }
        return null
    }

    private fun splitTopLevelJsonObjects(arrayInner: String): List<String> {
        val objects = mutableListOf<String>()
        var inString = false
        var escaped = false
        var depth = 0
        var startIdx = -1
        for (i in arrayInner.indices) {
            val c = arrayInner[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) startIdx = i
                    depth += 1
                }
                '}' -> {
                    if (depth > 0) {
                        depth -= 1
                        if (depth == 0 && startIdx >= 0) {
                            objects.add(arrayInner.substring(startIdx, i + 1))
                            startIdx = -1
                        }
                    }
                }
            }
        }
        return objects
    }

    fun fetchStableAccessToken(appId: String, appSecret: String, forceRefresh: Boolean = false): Result<String> {
        val cleanId = appId.trim()
        val cleanSecret = appSecret.trim()
        if (cleanId.isBlank() || cleanSecret.isBlank()) {
            return Result.failure(IllegalStateException("尚未配置微信测试号 AppID / AppSecret"))
        }
        val now = System.currentTimeMillis()
        synchronized(tokenLock) {
            if (!forceRefresh &&
                cachedTokenAppId == cleanId &&
                cachedAccessToken.isNotBlank() &&
                now < cachedTokenExpireMs - 180_000L
            ) {
                return Result.success(cachedAccessToken)
            }
        }
        return runCatching {
            val req = "{" +
                "\"grant_type\":\"client_credential\"," +
                "\"appid\":\"${escapeJson(cleanId)}\"," +
                "\"secret\":\"${escapeJson(cleanSecret)}\"," +
                "\"force_refresh\":$forceRefresh" +
                "}"
            val resp = httpPostJson(API_STABLE_TOKEN, req)
            val (token, expiresIn) = parseStableTokenResponse(resp).getOrThrow()
            synchronized(tokenLock) {
                cachedTokenAppId = cleanId
                cachedAccessToken = token
                cachedTokenExpireMs = System.currentTimeMillis() + expiresIn * 1000L
            }
            token
        }
    }

    fun listFollowerOpenIdsSync(appId: String, appSecret: String): Result<List<String>> = runCatching {
        val token = fetchStableAccessToken(appId, appSecret).getOrThrow()
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val resp = httpGetText("$API_USER_GET?access_token=$encoded")
        parseFollowerOpenIds(resp).getOrThrow()
    }

    @Suppress("UNUSED_PARAMETER")
    fun createBindQrSessionSync(appId: String, appSecret: String, parentName: String): Result<BindQrSession> =
        createBindQrSessionWithTransport(
            appId = appId,
            appSecret = appSecret,
            parentName = parentName,
            tokenFetcher = { id, secret -> fetchStableAccessToken(id, secret) },
            httpGet = { url -> httpGetText(url) },
            httpPost = { url, body -> httpPostJson(url, body) }
        )

    @Suppress("UNUSED_PARAMETER")
    internal fun createBindQrSessionWithTransport(
        appId: String,
        appSecret: String,
        parentName: String,
        tokenFetcher: (String, String) -> Result<String>,
        httpGet: (String) -> String,
        httpPost: (String, String) -> String
    ): Result<BindQrSession> = runCatching {
        val token = tokenFetcher(appId, appSecret).getOrThrow()
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val fResp = httpGet("$API_USER_GET?access_token=$encoded")
        val baseline = parseFollowerOpenIds(fResp).getOrThrow().toSet()

        val scene = "sg_${LanRemoteCrypto.randomHex(6)}"
        val body = "{" +
            "\"expire_seconds\":300," +
            "\"action_name\":\"QR_STR_SCENE\"," +
            "\"action_info\":{\"scene\":{\"scene_str\":\"$scene\"}}" +
            "}"
        val resp = httpPost("$API_QRCODE_CREATE?access_token=$encoded", body)
        val errCode = extractJsonInt(resp, "errcode") ?: 0
        if (errCode != 0) {
            val errMsg = extractJsonString(resp, "errmsg").orEmpty()
            throw IllegalStateException("申请微信二维码失败($errCode)：$errMsg")
        }
        val ticket = extractJsonString(resp, "ticket").orEmpty()
        val qrUrl = extractJsonString(resp, "url").orEmpty()
        if (qrUrl.isBlank()) {
            throw IllegalStateException("微信接口未返回二维码内容")
        }
        BindQrSession(qrContentUrl = qrUrl, ticket = ticket, baselineOpenIds = baseline, scene = scene)
    }

    fun isFollowerSceneCompatible(userInfoJson: String, expectedScene: String): Boolean {
        val obj = MiniJson.parseObject(userInfoJson) ?: return false
        val errRaw = obj["errcode"]
        val errCode = when (errRaw) {
            is Number -> errRaw.toInt()
            is String -> errRaw.trim().toIntOrNull()
            else -> null
        }
        if (errCode != null && errCode != 0) return false
        val qrSceneStr = MiniJson.optString(obj, "qr_scene_str", "").trim()
        val cleanExpected = expectedScene.trim()
        if (qrSceneStr.isNotBlank() && cleanExpected.isNotBlank() && qrSceneStr != cleanExpected) {
            return false
        }
        return true
    }

    fun verifyCandidateFollowerSceneSync(
        appId: String,
        appSecret: String,
        openId: String,
        expectedScene: String
    ): Boolean {
        val cleanOpenId = openId.trim()
        if (cleanOpenId.isBlank()) return false
        return runCatching {
            val token = fetchStableAccessToken(appId, appSecret).getOrThrow()
            val encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
            val encodedOpenId = URLEncoder.encode(cleanOpenId, StandardCharsets.UTF_8.name())
            val resp = httpGetText("$API_USER_INFO?access_token=$encodedToken&openid=$encodedOpenId&lang=zh_CN")
            isFollowerSceneCompatible(resp, expectedScene)
        }.getOrElse { false }
    }

    private fun resolveTemplateSync(
        appId: String,
        token: String,
        manualTemplateId: String
    ): Result<TemplateDescriptor> = runCatching {
        val preferredId = manualTemplateId.trim()
        val cached = cachedTemplateInfo
        if (cached != null && cachedTemplateAppId == appId) {
            if (preferredId.isBlank() || cached.templateId == preferredId) {
                return@runCatching cached
            }
        }
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val resp = httpGetText("$API_TEMPLATE_LIST?access_token=$encoded")
        val templates = parseTemplateListResponse(resp).getOrThrow()
        val chosen = if (preferredId.isNotBlank()) {
            templates.firstOrNull { it.templateId == preferredId }
                ?: TemplateDescriptor(preferredId, RECOMMENDED_TEMPLATE_TITLE, listOf("title", "device", "detail", "time"))
        } else {
            templates.firstOrNull { it.title.contains("青芽") }
                ?: templates.firstOrNull()
                ?: throw IllegalStateException("测试号尚未创建消息模板：请在测试号网页点「新增测试模板」后再试")
        }
        cachedTemplateAppId = appId
        cachedTemplateInfo = chosen
        chosen
    }

    fun sendVerificationCardToOpenIdSync(
        cfg: WeChatPushConfig,
        openId: String,
        parentName: String,
        verifyCode: String,
        consoleBaseUrl: String
    ): Result<Unit> = runCatching {
        val appId = cfg.effectiveAppId()
        val appSecret = cfg.effectiveAppSecret()
        if (appId.isBlank() || appSecret.isBlank()) {
            throw IllegalStateException("未配置微信测试号 AppID / AppSecret")
        }
        val token = fetchStableAccessToken(appId, appSecret).getOrThrow()
        val template = resolveTemplateSync(appId, token, cfg.templateId).getOrThrow()
        val device = deviceModelLabel()
        val timeText = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        val fields = mapFieldsToTemplateData(
            template.placeholderKeys,
            title = "绑定验证「$parentName」· 验证码 $verifyCode",
            device = device,
            detail = "若这是您的微信，请在平板上点击验证码「$verifyCode」完成绑定（收到本卡片即代表微信推送已连通）。",
            timeText = timeText
        )
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val payload = buildTemplateSendPayloadJson(
            toUserOpenId = openId.trim(),
            templateId = template.templateId,
            consoleUrl = consoleBaseUrl,
            fields = fields
        )
        val resp = httpPostJson("$API_TEMPLATE_SEND?access_token=$encoded", payload)
        val errCode = extractJsonInt(resp, "errcode") ?: 0
        if (errCode != 0) {
            throw IllegalStateException("微信错误($errCode)：${extractJsonString(resp, "errmsg").orEmpty()}")
        }
    }

    fun sendOfficialTemplateSync(
        cfg: WeChatPushConfig,
        title: String,
        detail: String,
        consoleBaseUrl: String,
        builtInAppId: String = WeChatPushConfig.builtInAppId(),
        builtInSecret: String = WeChatPushConfig.builtInAppSecret(),
        wxQuickTicket: String = ""
    ): Result<Int> = runCatching {
        val appId = cfg.effectiveAppId(builtInAppId)
        val appSecret = cfg.effectiveAppSecret(builtInSecret)
        if (appId.isBlank() || appSecret.isBlank()) {
            throw IllegalStateException("未配置微信测试号 AppID / AppSecret")
        }
        if (cfg.parents.isEmpty()) {
            throw IllegalStateException("尚未绑定任何家长微信号")
        }
        val token = fetchStableAccessToken(appId, appSecret).getOrThrow()
        val template = resolveTemplateSync(appId, token, cfg.templateId).getOrThrow()
        val device = deviceModelLabel()
        val timeText = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        val fields = mapFieldsToTemplateData(template.placeholderKeys, title, device, detail, timeText)
        val encoded = URLEncoder.encode(token, StandardCharsets.UTF_8.name())

        var successCount = 0
        var lastError = ""
        for (parent in cfg.parents) {
            val payload = buildTemplateSendPayloadJson(
                toUserOpenId = parent.openId,
                templateId = template.templateId,
                consoleUrl = consoleBaseUrl,
                fields = fields,
                wxQuickTicket = wxQuickTicket
            )
            val resp = httpPostJson("$API_TEMPLATE_SEND?access_token=$encoded", payload)
            val errCode = extractJsonInt(resp, "errcode") ?: 0
            if (errCode == 0) {
                successCount += 1
            } else {
                lastError = "微信错误($errCode)：${extractJsonString(resp, "errmsg").orEmpty()}"
            }
        }
        if (successCount == 0) {
            throw IllegalStateException(lastError.ifBlank { "模板消息发送失败" })
        }
        successCount
    }

    /**
     * 统一分发到所有已启用的微信官方渠道（方案 A 官方测试号 + 方案 B iLink Bot 双向通道）
     */
    fun dispatchNotificationSync(
        context: Context,
        cfg: WeChatPushConfig,
        title: String,
        detail: String,
        consoleBaseUrl: String,
        wxQuickTicket: String = ""
    ): Result<String> {
        val results = mutableListOf<String>()
        val errors = mutableListOf<String>()

        if (cfg.hasOfficialCredentials() && cfg.parents.isNotEmpty()) {
            val rA = sendOfficialTemplateSync(
                cfg = cfg,
                title = title,
                detail = detail,
                consoleBaseUrl = consoleBaseUrl,
                wxQuickTicket = wxQuickTicket
            )
            if (rA.isSuccess) {
                results.add("官方测试号(${rA.getOrNull()}人)")
            } else {
                errors.add("官方测试号：${rA.exceptionOrNull()?.message ?: "发送失败"}")
            }
        }

        if (cfg.ilinkBot.isActive()) {
            val device = deviceModelLabel()
            val cleanUrl = if (wxQuickTicket.isNotBlank()) {
                buildBonusApprovalJumpUrl(consoleBaseUrl, wxQuickTicket)
            } else {
                sanitizeConsoleUrl(consoleBaseUrl)
            }
            val textMsg = buildString {
                append("【青芽守护】").append(title).append("\n")
                append("设备：").append(device).append("\n")
                append(detail)
                if (cleanUrl.isNotBlank()) {
                    append("\n点此选择时长并审批：").append(cleanUrl)
                }
            }
            val rB = WeChatIlinkBotClient.sendTextToBoundParentSync(context, cfg.ilinkBot, textMsg)
            if (rB.isSuccess) {
                results.add("iLink Bot")
            } else {
                errors.add("iLink Bot：${rB.exceptionOrNull()?.message ?: "发送失败"}")
            }
        }

        return if (results.isNotEmpty()) {
            Result.success("已送达 ${results.joinToString(" + ")}")
        } else {
            Result.failure(
                IllegalStateException(
                    errors.joinToString("；").ifBlank { "尚未绑定任何可用的微信官方推送通道" }
                )
            )
        }
    }

    fun sendOfficialTestMessageAsync(
        context: Context,
        cfg: WeChatPushConfig,
        onResult: (Result<String>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val consoleUrl = PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl()
        ioExecutor.execute {
            val res = when {
                !cfg.hasOfficialCredentials() ->
                    Result.failure(IllegalStateException("请先填入您自己的测试号 AppID 和 AppSecret"))
                cfg.parents.isEmpty() ->
                    Result.failure(IllegalStateException("请先扫码绑定至少一位家长微信"))
                else -> sendOfficialTemplateSync(
                    cfg = cfg,
                    title = "微信测试号推送测试成功",
                    detail = "点击本消息卡片可直接打开青芽在线远程控制台，一键加时或锁屏。",
                    consoleBaseUrl = consoleUrl
                ).map { count -> "已送达微信测试号（${count} 位家长）" }
            }
            mainHandler.post { onResult(res) }
        }
    }

    fun sendIlinkTestMessageAsync(
        context: Context,
        cfg: WeChatPushConfig,
        onResult: (Result<String>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val consoleUrl = sanitizeConsoleUrl(PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl())
        ioExecutor.execute {
            val res = if (!cfg.ilinkBot.isBound()) {
                Result.failure(IllegalStateException("尚未绑定 iLink 机器人，请先扫码绑定"))
            } else {
                val device = deviceModelLabel()
                val textMsg = buildString {
                    append("【青芽守护】iLink 机器人测试成功\n")
                    append("设备：").append(device).append("\n")
                    append("可直接回复「状态 / 锁屏 / 写作业」遥控设备。")
                    if (consoleUrl.isNotBlank()) {
                        append("\n在线控制台：").append(consoleUrl)
                    }
                }
                WeChatIlinkBotClient.sendTextToBoundParentSync(appCtx, cfg.ilinkBot, textMsg)
                    .map { "已送达 iLink 机器人" }
            }
            mainHandler.post { onResult(res) }
        }
    }

    fun sendTestMessageAsync(
        context: Context,
        cfg: WeChatPushConfig,
        onResult: (Result<String>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val consoleUrl = PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl()
        ioExecutor.execute {
            val res = dispatchNotificationSync(
                context = appCtx,
                cfg = cfg,
                title = "微信官方推送测试成功",
                detail = "点击本消息卡片可直接打开青芽在线远程控制台，一键加时或锁屏。",
                consoleBaseUrl = consoleUrl
            )
            mainHandler.post { onResult(res) }
        }
    }

    fun sendBindWelcomeAsync(context: Context, cfg: WeChatPushConfig, parentName: String) {
        val appCtx = context.applicationContext
        val consoleUrl = PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl()
        ioExecutor.execute {
            runCatching {
                sendOfficialTemplateSync(
                    cfg = cfg,
                    title = "家长「$parentName」绑定成功",
                    detail = "已接入孩子加时申请、安全告警与晚间日报；点本卡片即可打开远程控制台。",
                    consoleBaseUrl = consoleUrl
                )
            }
        }
    }

    fun requestBonusFromChildAsync(
        context: Context,
        appLabel: String,
        packageName: String,
        todayUsedMinutes: Int,
        onResult: (Result<PendingBonusRequest>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val store = PolicyStore.get(appCtx)
        val nowSec = System.currentTimeMillis() / 1000L
        val targetCheck = RemoteAccessPolicy.validateRemoteTargetApp(
            selfPackageName = appCtx.packageName,
            targetPackageName = packageName,
            rulesByPackage = store.getAllRules(),
            deviceFrozen = store.isDeviceFrozenEffective(nowSec),
            requireNotFrozen = true
        )
        val verifiedRule = when (targetCheck) {
            is RemoteAccessPolicy.TargetValidation.Allowed -> targetCheck.rule
            is RemoteAccessPolicy.TargetValidation.Rejected -> {
                mainHandler.post { onResult(Result.failure(IllegalStateException(targetCheck.reason))) }
                return
            }
        }
        val cfg = store.getWeChatPushConfig()
        val hookCfg = store.getHookLinkConfig()
        val mqttCfgPre = store.getMqttRemoteConfig()
        val wechatActive = cfg.isAnyPushChannelActive() && cfg.notifyBonusRequest
        val hookActive = hookCfg.isActive() && hookCfg.notifyBonusRequest
        val remoteConsoleActive = store.lanRemoteEnabled || mqttCfgPre.enabled || store.listPairedRemoteGrants().isNotEmpty()
        if (!wechatActive && !hookActive && !remoteConsoleActive) {
            mainHandler.post { onResult(Result.failure(IllegalStateException("家长尚未开启远程审批通道，可在「家长设置 → 手机远程控制」或「远程通知与审批」中开启"))) }
            return
        }
        val remainMs = bonusRequestThrottle.tryAcquire("bonus:${verifiedRule.packageName}")
        if (remainMs > 0L) {
            val sec = ((remainMs + 999L) / 1000L).coerceAtLeast(1L)
            mainHandler.post { onResult(Result.failure(IllegalStateException("刚刚已经通知过家长啦，请 ${sec} 秒后再试"))) }
            return
        }
        val verifiedLabel = verifiedRule.appLabel.ifBlank { appLabel }
        val activeChild = store.getActiveChildProfile()
        val displayChildPrefix = if (activeChild != null) "「${activeChild.name}」" else "孩子"
        val pendingReq = store.createPendingBonusRequest(
            packageName = verifiedRule.packageName,
            appLabel = verifiedLabel,
            requestedMinutes = 15,
            todayUsedMinutes = todayUsedMinutes,
            nowEpochSec = nowSec,
            childId = activeChild?.id.orEmpty(),
            childName = activeChild?.name.orEmpty()
        )
        // 立即确保后台 MQTT 通道在线订阅，哪怕家长此前未手动打开远程控制总开关也能秒收家长审批回执
        com.tjz.padguard.service.UsageMonitorService.syncLanRemoteServer(appCtx)
        val mqttCfg = store.getMqttRemoteConfig()
        val consoleUrl = sanitizeConsoleUrl(mqttCfg.effectiveConsoleBaseUrl())
        val wxTicket = WxQuickApprovalTicket.encodeToken(mqttCfg, pendingReq)
        ioExecutor.execute {
            val title = "${displayChildPrefix}申请临时解锁「$verifiedLabel」"
            val detail = "今日已用 ${pendingReq.todayUsedMinutes} 分钟 · 点本卡片即可选择放行时长并一键同意（15 分钟有效；iLink 也可回复「同意 15」或「拒绝」）。"
            var hookDelivered = false
            var hookMsg = ""
            if (hookActive) {
                val hlEvent = HookLinkEvent(
                    eventType = "approval_request",
                    severity = "warn",
                    deviceLabel = deviceModelLabel(),
                    title = title,
                    detail = "今日已用 ${pendingReq.todayUsedMinutes} 分钟，申请放行 ${pendingReq.requestedMinutes} 分钟",
                    dedupKey = "bonus:${verifiedRule.packageName}",
                    payload = JSONObject().apply {
                        put("requestId", pendingReq.requestId)
                        put("packageName", verifiedRule.packageName)
                        put("appLabel", verifiedLabel)
                        put("requestedMinutes", pendingReq.requestedMinutes)
                        put("todayUsedMinutes", pendingReq.todayUsedMinutes)
                        put("expiresAtEpochSec", pendingReq.expiresAtEpochSec)
                        put("childId", pendingReq.childId)
                        put("childName", pendingReq.childName)
                        put("approveAction", "approve_bonus_request")
                        put("rejectAction", "reject_bonus_request")
                    }
                )
                val hRes = HookLinkClient.sendEventSync(hookCfg, hlEvent)
                if (hRes.isSuccess) {
                    hookDelivered = true
                    hookMsg = hRes.getOrNull().orEmpty()
                }
            }

            val skipWeChat = hookDelivered && hookCfg.suppressDirectWeChatOnSuccess
            val res = if (skipWeChat || !wechatActive) {
                when {
                    hookDelivered -> Result.success(hookMsg)
                    remoteConsoleActive -> Result.success("已提交远程申请，家长打开手机控制台即可审批")
                    else -> Result.failure(IllegalStateException("通用网关不可达且未配置微信兜底通道"))
                }
            } else {
                val wxRes = dispatchNotificationSync(
                    context = appCtx,
                    cfg = cfg,
                    title = title,
                    detail = detail,
                    consoleBaseUrl = consoleUrl,
                    wxQuickTicket = wxTicket
                )
                if (wxRes.isSuccess || hookDelivered) {
                    if (wxRes.isSuccess) wxRes else Result.success(hookMsg)
                } else if (remoteConsoleActive) {
                    Result.success("已提交远程申请，家长可在手机控制台审批")
                } else {
                    wxRes
                }
            }
            if (res.isSuccess) {
                AuditLogStore.get(appCtx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "${displayChildPrefix}发起远程解锁申请「$verifiedLabel」",
                    "已生成 15 分钟有效单次待批单并通知家长选择放行时长",
                    verifiedRule.packageName
                )
                mainHandler.post { onResult(Result.success(pendingReq)) }
            } else {
                mainHandler.post {
                    onResult(Result.failure(res.exceptionOrNull() ?: IllegalStateException("发送远程通知失败")))
                }
            }
        }
    }

    fun sendSecurityAlertAsync(
        context: Context,
        alertKey: String,
        title: String,
        detail: String
    ) {
        val appCtx = context.applicationContext
        val store = PolicyStore.get(appCtx)
        val cfg = store.getWeChatPushConfig()
        val hookCfg = store.getHookLinkConfig()
        val wechatActive = cfg.isAnyPushChannelActive() && cfg.notifySecurityAlert
        val hookActive = hookCfg.isActive() && hookCfg.notifySecurityAlert
        if (!wechatActive && !hookActive) return
        if (securityAlertThrottle.tryAcquire("alert:$alertKey") > 0L) return
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()
        ioExecutor.execute {
            runCatching {
                var hookDelivered = false
                if (hookActive) {
                    val ev = HookLinkEvent(
                        eventType = "security_alert",
                        severity = "error",
                        deviceLabel = deviceModelLabel(),
                        title = "安全告警：$title",
                        detail = detail,
                        dedupKey = alertKey,
                        payload = JSONObject().put("alertKey", alertKey)
                    )
                    hookDelivered = HookLinkClient.sendEventSync(hookCfg, ev).isSuccess
                }
                if (wechatActive && !(hookDelivered && hookCfg.suppressDirectWeChatOnSuccess)) {
                    dispatchNotificationSync(
                        context = appCtx,
                        cfg = cfg,
                        title = "安全告警：$title",
                        detail = detail,
                        consoleBaseUrl = consoleUrl
                    )
                }
            }
        }
    }

    fun sendDailyReportAsync(
        context: Context,
        dateKey: String,
        manual: Boolean = false,
        onResult: ((Result<String>) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val store = PolicyStore.get(appCtx)
        val cfg = store.getWeChatPushConfig()
        val hookCfg = store.getHookLinkConfig()
        val wechatActive = cfg.isAnyPushChannelActive() && (manual || cfg.notifyDailyReport)
        val hookActive = hookCfg.isActive() && (manual || hookCfg.notifyDailyReport)
        if (!manual && !wechatActive && !hookActive) return
        val audit = AuditLogStore.get(appCtx)
        val report = audit.getDailyReport(dateKey)
        val enrolledPairs = com.tjz.padguard.security.ChildFaceStore.get(appCtx)
            .getProfiles()
            .map { it.id to it.name }
        val detail = report.formatWeChatReportDetail(
            multiChildEffective = store.isMultiChildEffective(),
            enrolledProfiles = enrolledPairs
        )
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()

        ioExecutor.execute {
            var hookDelivered = false
            var hookMsg = ""
            if (hookActive) {
                val ev = HookLinkEvent(
                    eventType = "daily_report",
                    severity = "info",
                    deviceLabel = deviceModelLabel(),
                    title = "每日用机日报（$dateKey）",
                    detail = detail,
                    dedupKey = "daily:$dateKey",
                    payload = JSONObject().apply {
                        put("dateKey", dateKey)
                        put("totalUsageSec", report.totalUsageSec)
                        put("totalLaunches", report.totalLaunches)
                        put("totalBlocks", report.totalBlocks)
                    }
                )
                val hRes = HookLinkClient.sendEventSync(hookCfg, ev)
                if (hRes.isSuccess) {
                    hookDelivered = true
                    hookMsg = hRes.getOrNull().orEmpty()
                }
            }
            val skipWeChat = hookDelivered && hookCfg.suppressDirectWeChatOnSuccess
            val res = if (skipWeChat || !wechatActive) {
                if (hookDelivered) Result.success(hookMsg)
                else Result.failure(IllegalStateException("尚未配置任何可用的推送通道"))
            } else {
                val wxRes = dispatchNotificationSync(
                    context = appCtx,
                    cfg = cfg,
                    title = "每日用机日报（$dateKey）",
                    detail = detail,
                    consoleBaseUrl = consoleUrl
                )
                if (wxRes.isSuccess || !hookDelivered) wxRes else Result.success(hookMsg)
            }
            if (res.isSuccess && !manual) {
                val latest = store.getWeChatPushConfig()
                store.saveWeChatPushConfig(latest.copy(lastDailyReportDate = dateKey))
            }
            if (onResult != null) {
                mainHandler.post { onResult(res) }
            }
        }
    }

    private fun deviceModelLabel(): String =
        "${Build.BRAND} ${Build.MODEL}".trim().ifBlank { "青芽守护设备" }

    internal fun httpPostJson(
        urlStr: String,
        bodyJson: String,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
        }
        return try {
            conn.outputStream.use { out ->
                out.write(bodyJson.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = readStreamText(stream)
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: ${text.take(120)}")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    internal fun httpGetText(
        urlStr: String,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = readStreamText(stream)
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: ${text.take(120)}")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun readStreamText(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    internal fun extractJsonInt(json: String, key: String): Int? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    internal fun extractJsonLong(json: String, key: String): Long? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    internal fun extractJsonString(json: String, key: String): String? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json) ?: return null
        return unescapeJsonString(m.groupValues[1])
    }

    private fun unescapeJsonString(raw: String): String = buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> append('"')
                    '\\' -> append('\\')
                    '/' -> append('/')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    'u' -> {
                        val decoded = if (i + 5 < raw.length) {
                            raw.substring(i + 2, i + 6).toIntOrNull(16)
                        } else null
                        if (decoded != null) {
                            append(decoded.toChar())
                            i += 4
                        } else {
                            append('u')
                        }
                    }
                    else -> append(next)
                }
                i += 2
            } else {
                append(c)
                i += 1
            }
        }
    }
}
