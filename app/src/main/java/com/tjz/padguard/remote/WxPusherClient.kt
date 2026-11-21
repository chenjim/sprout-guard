package com.tjz.padguard.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.tjz.padguard.BuildConfig
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PolicyStore
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 零服务器微信消息推送客户端（基于 WxPusher 官方 HTTPS 接口，零第三方网络依赖）：
 * - 扫码绑定：POST /api/fun/create/qrcode 生成临时带参二维码 + GET /api/fun/scan-qrcode-uid 有限轮询拿 UID；
 * - 标准推送：POST /api/send/message（推送给所有已扫码绑定的家长 UID）；
 * - 极简推送：POST /api/send/message/simple-push（免注册 SPT 备选模式）；
 * - 隐私安全：强制剥离远程控制台 URL 中的 #cfg / #k 片段，绝不向第三方泄露任何 E2EE 密钥或口令。
 */
object WxPusherClient {

    const val API_CREATE_QRCODE = "https://wxpusher.zjiecode.com/api/fun/create/qrcode"
    const val API_SCAN_QRCODE_UID = "https://wxpusher.zjiecode.com/api/fun/scan-qrcode-uid"
    const val API_SEND_MESSAGE = "https://wxpusher.zjiecode.com/api/send/message"
    const val API_SIMPLE_PUSH = "https://wxpusher.zjiecode.com/api/send/message/simple-push"
    const val ADMIN_CONSOLE_URL = "https://wxpusher.zjiecode.com/admin/"
    const val SPT_GUIDE_URL = "https://wxpusher.zjiecode.com/docs/spt.html"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_URL_LENGTH = 380

    private val ioExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "SproutGuard-WxPusher").apply { isDaemon = true }
        }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    val bonusRequestThrottle = PushThrottle(cooldownMs = 60_000L)
    val securityAlertThrottle = PushThrottle(cooldownMs = 300_000L)

    data class QrSession(
        val code: String,
        val qrImageUrl: String,
        val fallbackUrl: String,
        val expiresMs: Long
    )

    sealed class ScanUidResult {
        data class Bound(val uid: String) : ScanUidResult()
        object Waiting : ScanUidResult()
        data class Error(val message: String) : ScanUidResult()
    }

    /** 轻量冷却节流器：返回 0 表示允许发送，否则返回剩余冷却毫秒数 */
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

        fun remainingMs(key: String, nowMs: Long = System.currentTimeMillis()): Long {
            val prev = lastSentMap[key] ?: return 0L
            val diff = nowMs - prev
            return if (diff in 0 until cooldownMs) cooldownMs - diff else 0L
        }

        fun clear() {
            lastSentMap.clear()
        }
    }

    fun canChildRequestBonus(
        context: Context,
        builtInAppToken: String = BuildConfig.WXPUSHER_DEFAULT_APP_TOKEN
    ): Boolean {
        val cfg = PolicyStore.get(context).getWxPusherConfig()
        return cfg.isActive(builtInAppToken) && cfg.notifyBonusRequest
    }

    /**
     * 安全底线：剥离 URL 中的 #fragment（如 #cfg=... / #k=...）与敏感查询参数，
     * 仅保留干净的控制台基础网址，并确保长度小于 WxPusher 400 字符上限。
     */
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
        return if (noQuery.length <= MAX_URL_LENGTH) noQuery else ""
    }

    fun escapeHtml(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun truncateSummary(raw: String, maxLen: Int = 20): String {
        val clean = raw.replace('\n', ' ').replace('\r', ' ').trim()
        if (clean.length <= maxLen) return clean
        return clean.take((maxLen - 1).coerceAtLeast(1)) + "…"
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

    fun buildCreateQrRequestJson(appToken: String, extra: String, validTimeSec: Int = 300): String {
        val safeExtra = extra.trim().take(60).ifBlank { "sproutguard" }
        val safeValid = validTimeSec.coerceIn(60, 1800)
        return buildString {
            append('{')
            append("\"appToken\":\"").append(escapeJson(appToken.trim())).append("\",")
            append("\"extra\":\"").append(escapeJson(safeExtra)).append("\",")
            append("\"validTime\":").append(safeValid)
            append('}')
        }
    }

    fun buildAppSendPayloadJson(
        appToken: String,
        uids: List<String>,
        summary: String,
        htmlContent: String,
        consoleUrl: String
    ): String {
        val safeUrl = sanitizeConsoleUrl(consoleUrl)
        val safeSummary = truncateSummary(summary, 28)
        return buildString {
            append('{')
            append("\"appToken\":\"").append(escapeJson(appToken.trim())).append("\",")
            append("\"content\":\"").append(escapeJson(htmlContent)).append("\",")
            append("\"summary\":\"").append(escapeJson(safeSummary)).append("\",")
            append("\"contentType\":2,")
            append("\"uids\":[")
            uids.forEachIndexed { idx, uid ->
                if (idx > 0) append(',')
                append('"').append(escapeJson(uid.trim())).append('"')
            }
            append("],")
            if (safeUrl.isNotEmpty()) {
                append("\"url\":\"").append(escapeJson(safeUrl)).append("\",")
            }
            append("\"verifyPayType\":0")
            append('}')
        }
    }

    fun buildSimplePushPayloadJson(
        spts: List<String>,
        summary: String,
        htmlContent: String,
        consoleUrl: String
    ): String {
        val safeUrl = sanitizeConsoleUrl(consoleUrl)
        val safeSummary = truncateSummary(summary, 28)
        return buildString {
            append('{')
            append("\"content\":\"").append(escapeJson(htmlContent)).append("\",")
            append("\"summary\":\"").append(escapeJson(safeSummary)).append("\",")
            append("\"contentType\":2,")
            if (spts.size == 1) {
                append("\"spt\":\"").append(escapeJson(spts[0].trim())).append('"')
            } else {
                append("\"sptList\":[")
                spts.forEachIndexed { idx, spt ->
                    if (idx > 0) append(',')
                    append('"').append(escapeJson(spt.trim())).append('"')
                }
                append(']')
            }
            if (safeUrl.isNotEmpty()) {
                append(",\"url\":\"").append(escapeJson(safeUrl)).append('"')
            }
            append('}')
        }
    }

    fun parseCreateQrResponse(responseBody: String): Result<QrSession> {
        val apiCode = extractJsonInt(responseBody, "code")
        val msg = extractJsonString(responseBody, "msg").orEmpty()
        if (apiCode != 1000) {
            return Result.failure(IllegalStateException(msg.ifBlank { "创建二维码失败（code=$apiCode）" }))
        }
        val qrCode = extractJsonString(responseBody, "code", skipFirstKeyMatch = true).orEmpty()
        val shortUrl = extractJsonString(responseBody, "shortUrl").orEmpty()
        val url = extractJsonString(responseBody, "url").orEmpty()
        val expires = extractJsonLong(responseBody, "expires") ?: (System.currentTimeMillis() + 300_000L)
        if (qrCode.isBlank() || (shortUrl.isBlank() && url.isBlank())) {
            return Result.failure(IllegalStateException("WxPusher 未返回有效二维码信息"))
        }
        return Result.success(
            QrSession(
                code = qrCode,
                qrImageUrl = shortUrl.ifBlank { url },
                fallbackUrl = url.ifBlank { shortUrl },
                expiresMs = expires
            )
        )
    }

    /**
     * 解析 /api/fun/scan-qrcode-uid 返回：
     * 兼容 data 为纯字符串 "UID_xxx" 以及 data 为对象 {"uid":"UID_xxx", ...} 两种官方格式。
     */
    fun parseScanUidResponse(responseBody: String): ScanUidResult {
        val apiCode = extractJsonInt(responseBody, "code")
        if (apiCode == 1000) {
            val uidFromField = extractJsonString(responseBody, "uid")?.trim().orEmpty()
            if (uidFromField.startsWith("UID_") && uidFromField.length >= 10) {
                return ScanUidResult.Bound(uidFromField)
            }
            val uidFromData = extractJsonString(responseBody, "data")?.trim().orEmpty()
            if (uidFromData.startsWith("UID_") && uidFromData.length >= 10) {
                return ScanUidResult.Bound(uidFromData)
            }
            return ScanUidResult.Waiting
        }
        if (apiCode == 10002 || apiCode == 10003 || apiCode == 1004) {
            return ScanUidResult.Waiting
        }
        val msg = extractJsonString(responseBody, "msg").orEmpty()
        // 常见“用户尚未扫码”提示统一归类为等待
        if (msg.contains("未扫") || msg.contains("等待") || msg.contains("不存在")) {
            return ScanUidResult.Waiting
        }
        return ScanUidResult.Error(msg.ifBlank { "查询扫码状态失败（code=$apiCode）" })
    }

    fun parseSendResponse(responseBody: String): Result<Unit> {
        val apiCode = extractJsonInt(responseBody, "code")
        val msg = extractJsonString(responseBody, "msg").orEmpty()
        return if (apiCode == 1000) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(msg.ifBlank { "推送失败（code=$apiCode）" }))
        }
    }

    fun createQrSession(appToken: String, deviceHint: String = "sprout"): Result<QrSession> = runCatching {
        val cleanToken = appToken.trim()
        if (cleanToken.isBlank()) throw IllegalArgumentException("尚未配置 WxPusher AppToken")
        val extra = "sg_${deviceHint.take(16)}_${LanRemoteCrypto.randomHex(4)}"
        val reqBody = buildCreateQrRequestJson(cleanToken, extra, validTimeSec = 300)
        val respBody = httpPostJson(API_CREATE_QRCODE, reqBody)
        parseCreateQrResponse(respBody).getOrThrow()
    }

    fun downloadQrBitmap(session: QrSession): Bitmap? {
        val urls = listOf(session.qrImageUrl, session.fallbackUrl).distinct().filter { it.isNotBlank() }
        for (u in urls) {
            val bytes = runCatching { httpGetBytes(u) }.getOrNull() ?: continue
            val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            if (bmp != null) return bmp
        }
        return null
    }

    fun pollScanUidOnce(code: String): ScanUidResult {
        return runCatching {
            val encoded = URLEncoder.encode(code.trim(), StandardCharsets.UTF_8.name())
            val body = httpGetText("$API_SCAN_QRCODE_UID?code=$encoded")
            parseScanUidResponse(body)
        }.getOrElse { e ->
            ScanUidResult.Error(e.message ?: "网络请求异常")
        }
    }

    fun sendNotificationSync(
        cfg: WxPusherConfig,
        summary: String,
        htmlContent: String,
        consoleBaseUrl: String,
        builtInAppToken: String = BuildConfig.WXPUSHER_DEFAULT_APP_TOKEN
    ): Result<String> {
        val token = cfg.effectiveAppToken(builtInAppToken)
        val uids = if (token.isNotBlank()) cfg.parents.map { it.uid }.distinct() else emptyList()
        val spts = cfg.spts.distinct()
        if (uids.isEmpty() && spts.isEmpty()) {
            return Result.failure(IllegalStateException("尚未绑定任何微信接收人（请先扫码绑定或填写 SPT）"))
        }

        val errors = mutableListOf<String>()
        var sentCount = 0

        if (uids.isNotEmpty()) {
            val payload = buildAppSendPayloadJson(token, uids, summary, htmlContent, consoleBaseUrl)
            val res = runCatching {
                val resp = httpPostJson(API_SEND_MESSAGE, payload)
                parseSendResponse(resp).getOrThrow()
            }
            if (res.isSuccess) {
                sentCount += uids.size
            } else {
                errors.add("扫码绑定通道：${res.exceptionOrNull()?.message ?: "发送失败"}")
            }
        }

        if (spts.isNotEmpty()) {
            val payload = buildSimplePushPayloadJson(spts, summary, htmlContent, consoleBaseUrl)
            val res = runCatching {
                val resp = httpPostJson(API_SIMPLE_PUSH, payload)
                parseSendResponse(resp).getOrThrow()
            }
            if (res.isSuccess) {
                sentCount += spts.size
            } else {
                errors.add("极简 SPT 通道：${res.exceptionOrNull()?.message ?: "发送失败"}")
            }
        }

        return if (sentCount > 0) {
            Result.success("已推送至 $sentCount 个微信")
        } else {
            Result.failure(IllegalStateException(errors.joinToString("；").ifBlank { "微信推送失败" }))
        }
    }

    fun sendTestMessageAsync(
        context: Context,
        cfg: WxPusherConfig,
        onResult: (Result<String>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val device = deviceModelLabel()
        val consoleUrl = PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl()
        val html = buildCardHtml(
            badge = "测试推送",
            title = "微信推送已连通",
            rows = listOf(
                "设备名称" to device,
                "接收状态" to cfg.recipientSummary(),
                "后续操作" to "收到提醒后点击下方「阅读原文」即可直接打开青芽远程控制台加时或锁屏"
            )
        )
        ioExecutor.execute {
            val res = sendNotificationSync(
                cfg = cfg,
                summary = "青芽守护：$device 推送测试成功",
                htmlContent = html,
                consoleBaseUrl = consoleUrl
            )
            mainHandler.post { onResult(res) }
        }
    }

    fun sendBindWelcomeAsync(context: Context, cfg: WxPusherConfig, parentName: String) {
        val appCtx = context.applicationContext
        val device = deviceModelLabel()
        val consoleUrl = PolicyStore.get(appCtx).getMqttRemoteConfig().effectiveConsoleBaseUrl()
        val html = buildCardHtml(
            badge = "绑定成功",
            title = "欢迎家长「$parentName」接入青芽守护",
            rows = listOf(
                "已绑定设备" to device,
                "支持提醒" to "孩子申请加时、异常安全告警、晚间用机日报",
                "快捷控制" to "点下方「阅读原文」可直达在线远程控制台（首次请先在微信内扫一次平板绑定码）"
            )
        )
        ioExecutor.execute {
            runCatching {
                sendNotificationSync(
                    cfg = cfg,
                    summary = "青芽守护：已绑定 $device",
                    htmlContent = html,
                    consoleBaseUrl = consoleUrl
                )
            }
        }
    }

    fun requestBonusFromChildAsync(
        context: Context,
        appLabel: String,
        packageName: String,
        requestedMinutes: Int,
        todayUsedMinutes: Int,
        onResult: (Result<String>) -> Unit
    ) {
        val appCtx = context.applicationContext
        val store = PolicyStore.get(appCtx)
        val cfg = store.getWxPusherConfig()
        if (!cfg.isActive() || !cfg.notifyBonusRequest) {
            mainHandler.post { onResult(Result.failure(IllegalStateException("家长尚未开启微信加时申请"))) }
            return
        }
        val remainMs = bonusRequestThrottle.tryAcquire("bonus:$packageName")
        if (remainMs > 0L) {
            val sec = ((remainMs + 999L) / 1000L).coerceAtLeast(1L)
            mainHandler.post { onResult(Result.failure(IllegalStateException("刚刚已经通知过家长啦，请 ${sec} 秒后再试"))) }
            return
        }

        val device = deviceModelLabel()
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()
        val html = buildCardHtml(
            badge = "加时申请",
            title = "孩子申请给「$appLabel」加时 $requestedMinutes 分钟",
            rows = listOf(
                "设备" to device,
                "申请应用" to appLabel,
                "申请时长" to "+$requestedMinutes 分钟",
                "今日已用" to "${todayUsedMinutes} 分钟",
                "处理方式" to "点击下方「阅读原文」打开远程控制台一键放行或忽略"
            )
        )
        ioExecutor.execute {
            val res = sendNotificationSync(
                cfg = cfg,
                summary = "申请加时「$appLabel」+${requestedMinutes}分",
                htmlContent = html,
                consoleBaseUrl = consoleUrl
            )
            if (res.isSuccess) {
                AuditLogStore.get(appCtx).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "孩子微信申请加时「$appLabel」+${requestedMinutes}分",
                    "已通过 WxPusher 通知家长微信",
                    packageName
                )
            }
            mainHandler.post { onResult(res) }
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
        val cfg = store.getWxPusherConfig()
        if (!cfg.isActive() || !cfg.notifySecurityAlert) return
        if (securityAlertThrottle.tryAcquire("alert:$alertKey") > 0L) return

        val device = deviceModelLabel()
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()
        val html = buildCardHtml(
            badge = "安全告警",
            title = title,
            rows = listOf(
                "设备" to device,
                "告警详情" to detail,
                "建议" to "如非家长本人操作，可点击下方「阅读原文」查看审计日志或一键整机停用"
            ),
            accentColor = "#FF3B30"
        )
        ioExecutor.execute {
            runCatching {
                sendNotificationSync(
                    cfg = cfg,
                    summary = "安全告警：$title",
                    htmlContent = html,
                    consoleBaseUrl = consoleUrl
                )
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
        val cfg = store.getWxPusherConfig()
        if (!manual && (!cfg.isActive() || !cfg.notifyDailyReport)) return
        if (manual && !cfg.hasAnyRecipient()) {
            if (onResult != null) {
                mainHandler.post { onResult(Result.failure(IllegalStateException("请先扫码绑定家长微信或填写 SPT"))) }
            }
            return
        }

        val audit = AuditLogStore.get(appCtx)
        val report = audit.getDailyReport(dateKey)
        val device = deviceModelLabel()
        val consoleUrl = store.getMqttRemoteConfig().effectiveConsoleBaseUrl()

        val catLines = report.categoryBreakdown().take(5).joinToString("<br/>") { (catName, sec) ->
            "• ${escapeHtml(catName)}：${escapeHtml(audit.formatDurationDetail(sec))}"
        }.ifBlank { "当日暂无使用记录" }

        val topApps = report.apps.values
            .filter { it.totalSec > 0 }
            .sortedByDescending { it.totalSec }
            .take(5)
            .joinToString("<br/>") { app ->
                "• ${escapeHtml(app.appLabel)}：${escapeHtml(audit.formatDurationDetail(app.totalSec))}（拦截 ${app.blockCount} 次）"
            }.ifBlank { "无" }

        val totalText = audit.formatDurationDetail(report.totalUsageSec)
        val html = buildString {
            append("<div style='font-family:-apple-system,PingFang SC,sans-serif;line-height:1.65;color:#1C1C1E;'>")
            append("<div style='display:inline-block;padding:2px 10px;border-radius:999px;background:#E8F8ED;color:#1D8F3E;font-size:12px;font-weight:600;'>每日用机日报</div>")
            append("<h3 style='margin:10px 0 8px;font-size:17px;'>").append(escapeHtml(device)).append(" · ").append(escapeHtml(dateKey)).append("</h3>")
            append("<p style='margin:6px 0;'><b>总计使用：</b>").append(escapeHtml(totalText))
            append("<br/><b>启动 / 拦截：</b>").append(report.totalLaunches).append(" 次 / ").append(report.totalBlocks).append(" 次</p>")
            append("<p style='margin:10px 0 4px;'><b>分类时长分布</b></p><p style='margin:0;color:#48484A;'>").append(catLines).append("</p>")
            append("<p style='margin:10px 0 4px;'><b>常用应用 Top 5</b></p><p style='margin:0;color:#48484A;'>").append(topApps).append("</p>")
            append("<p style='margin:12px 0 0;font-size:12px;color:#8E8E93;'>点击下方「阅读原文」可进入青芽在线远程控制台调整规则。</p>")
            append("</div>")
        }

        ioExecutor.execute {
            val res = sendNotificationSync(
                cfg = cfg,
                summary = "用机日报($dateKey)：共$totalText",
                htmlContent = html,
                consoleBaseUrl = consoleUrl
            )
            if (res.isSuccess && !manual) {
                val latest = store.getWxPusherConfig()
                store.saveWxPusherConfig(latest.copy(lastDailyReportDate = dateKey))
            }
            if (onResult != null) {
                mainHandler.post { onResult(res) }
            }
        }
    }

    private fun buildCardHtml(
        badge: String,
        title: String,
        rows: List<Pair<String, String>>,
        accentColor: String = "#007AFF"
    ): String = buildString {
        append("<div style='font-family:-apple-system,PingFang SC,sans-serif;line-height:1.65;color:#1C1C1E;'>")
        append("<div style='display:inline-block;padding:2px 10px;border-radius:999px;background:#F2F2F7;color:")
        append(accentColor).append(";font-size:12px;font-weight:600;'>").append(escapeHtml(badge)).append("</div>")
        append("<h3 style='margin:10px 0 10px;font-size:17px;'>").append(escapeHtml(title)).append("</h3>")
        for ((k, v) in rows) {
            append("<p style='margin:4px 0;'><b>").append(escapeHtml(k)).append("：</b>")
            append(escapeHtml(v)).append("</p>")
        }
        append("</div>")
    }

    private fun deviceModelLabel(): String =
        "${Build.BRAND} ${Build.MODEL}".trim().ifBlank { "青芽守护设备" }

    private fun httpPostJson(urlStr: String, bodyJson: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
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

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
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

    private fun httpGetBytes(urlStr: String, depth: Int = 0): ByteArray {
        if (depth > 3) throw IllegalStateException("重定向次数过多")
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }
        return try {
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location").orEmpty().trim()
                if (loc.isNotBlank()) {
                    return httpGetBytes(loc, depth + 1)
                }
            }
            if (code !in 200..299) {
                throw IllegalStateException("下载二维码失败（HTTP $code）")
            }
            val buf = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val chunk = ByteArray(4096)
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    buf.write(chunk, 0, n)
                }
            }
            buf.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun readStreamText(stream: InputStream?): String {
        if (stream == null) return ""
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    // ---- 轻量纯 Kotlin JSON 提取工具（无 android.jar stub 依赖，方便 JVM 单元测试） ----

    internal fun extractJsonInt(json: String, key: String): Int? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    internal fun extractJsonLong(json: String, key: String): Long? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    internal fun extractJsonString(json: String, key: String, skipFirstKeyMatch: Boolean = false): String? {
        val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val matches = pattern.findAll(json).toList()
        val chosen = if (skipFirstKeyMatch) {
            if (matches.size >= 2) matches[1] else matches.firstOrNull()
        } else {
            matches.firstOrNull()
        } ?: return null
        return unescapeJsonString(chosen.groupValues[1])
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
