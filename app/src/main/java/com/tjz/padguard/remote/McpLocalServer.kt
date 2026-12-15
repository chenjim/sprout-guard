package com.tjz.padguard.remote

import android.content.Context
import com.tjz.padguard.BuildConfig
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 青芽守护极简零依赖本机 Loopback MCP + REST 服务：
 * - 严格仅绑定 127.0.0.1:18765（局域网完全不可见，仅支持通过 USB ADB forward 接入）；
 * - 默认关闭；仅当家长在平板端通过 PIN/指纹认证后按需开启，到期自动停止；
 * - 同时兼容：
 *   1. POST /mcp —— MCP Streamable HTTP（JSON-RPC 2.0，支持 tools / resources / prompts 及会话内 6 位码解锁）
 *   2. POST /api/authorize + POST /api/tool + GET /api/tools —— 供 WorkBuddy / Claude / Codex 通过 Skill + curl 零配置直连
 */
class McpLocalServer(
    private val appContext: Context,
    private val sessionManager: McpSessionManager = McpSessionManager.global
) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private var acceptThread: Thread? = null
    @Volatile
    private var lanModeEnabled: Boolean = false

    fun isRunning(): Boolean = running.get()

    fun isLanMode(): Boolean = lanModeEnabled

    fun start(port: Int = McpSessionManager.DEFAULT_PORT, allowLan: Boolean = false): Boolean {
        if (!running.compareAndSet(false, true)) return true
        lanModeEnabled = allowLan
        val threadSeq = AtomicInteger(1)
        val factory = ThreadFactory { r ->
            Thread(r, "SproutGuard-McpWorker-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        val pool = ThreadPoolExecutor(
            2,
            4,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(16),
            factory
        )
        workerPool = pool
        return try {
            val ss = if (allowLan) {
                ServerSocket(port, 16)
            } else {
                ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
            }
            serverSocket = ss
            acceptThread = Thread {
                runCatching {
                    while (running.get() && !ss.isClosed) {
                        val client = runCatching { ss.accept() }.getOrNull() ?: break
                        val remoteIp = client.inetAddress?.hostAddress
                        if (!McpSessionManager.isAllowedRemoteAddress(remoteIp, lanModeEnabled)) {
                            runCatching { client.close() }
                            continue
                        }
                        try {
                            pool.execute { handleClient(client) }
                        } catch (_: RejectedExecutionException) {
                            runCatching { client.close() }
                        }
                    }
                }
                running.set(false)
            }.apply {
                name = "SproutGuard-McpAccept"
                isDaemon = true
                start()
            }
            true
        } catch (_: Throwable) {
            running.set(false)
            runCatching { pool.shutdownNow() }
            workerPool = null
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = SOCKET_SO_TIMEOUT_MS
            val deadlineNano = System.nanoTime() + CONNECTION_DEADLINE_NS
            val input = BufferedInputStream(s.getInputStream())
            val headerBytes = readUntilHeadersEnd(input, deadlineNano) ?: return
            val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
                }
            }

            val contentLen = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, MAX_BODY_BYTES)
            val bodyBytes = if (contentLen > 0) {
                readExactWithDeadline(input, contentLen, deadlineNano) ?: return
            } else {
                ByteArray(0)
            }
            val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)

            if (!sessionManager.isActive()) {
                val expired = JSONObject().apply {
                    put("ok", false)
                    put("error", "本次 AI 助手授权已过期或已吊销，请在平板重新验证开启")
                }.toString()
                writeHttp(s, "403 Forbidden", "application/json; charset=utf-8", expired)
                stop()
                return
            }

            val isLoopback = McpSessionManager.isLoopbackAddress(s.inetAddress?.hostAddress)
            val bearer = extractBearer(headers["authorization"])
            val mcpSid = headers["mcp-session-id"].orEmpty().trim()
            val aiSid = headers["x-ai-session"].orEmpty().trim()

            when {
                method == "GET" && path == "/health" -> {
                    val st = sessionManager.status()
                    val resp = JSONObject().apply {
                        put("ok", true)
                        put("service", "sproutguard-local-mcp")
                        put("version", BuildConfig.VERSION_NAME)
                        put("port", McpSessionManager.DEFAULT_PORT)
                        put("state", st.state.name)
                        put("clientName", st.clientName)
                        put("remainingSec", st.remainingSec)
                        put("allowLan", st.allowLan)
                        put("e2eeRequired", !isLoopback)
                    }.toString()
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", resp)
                }
                method == "POST" && path == "/api/pair-e2ee" -> {
                    val req = runCatching { JSONObject(bodyStr) }.getOrNull()
                    if (req == null) {
                        writeHttp(s, "400 Bad Request", "application/json; charset=utf-8", """{"ok":false,"error":"JSON 格式错误"}""")
                        return
                    }
                    val clientPub = req.optString("clientPub", "")
                    val clientNonce = req.optString("clientNonce", "")
                    val claimProof = req.optString("claimProof", "")
                    val resp = when (val res = sessionManager.exchangeLanEcdhPairing(clientPub, clientNonce, claimProof)) {
                        is McpSessionManager.LanEcdhResult.Success -> {
                            AuditLogStore.get(appContext).logEvent(
                                AuditEventType.POLICY_CHANGE,
                                "AI 助手加密配对成功（${res.clientName}）",
                                "已通过 ECDH P-256 + 6 位码 PSK 建立应用层端到端加密会话"
                            )
                            JSONObject().apply {
                                put("ok", true)
                                put("sessionId", res.sessionId)
                                put("serverPub", res.serverPubB64)
                                put("clientName", res.clientName)
                                put("expiresAtMs", res.expiresAtMs)
                                put("instructions", MCP_INSTRUCTIONS)
                            }.toString()
                        }
                        is McpSessionManager.LanEcdhResult.Failed -> {
                            if (res.revoked) stop()
                            JSONObject().apply {
                                put("ok", false)
                                put("error", res.reason)
                                put("remainingAttempts", res.remainingAttempts)
                            }.toString()
                        }
                    }
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", resp)
                }
                method == "POST" && path == "/api/rpc-e2ee" -> {
                    val env = LanRemoteCrypto.EnvelopeV2.fromJsonString(bodyStr)
                    if (env == null || aiSid.isEmpty()) {
                        writeHttp(s, "400 Bad Request", "application/json; charset=utf-8", """{"ok":false,"error":"缺少有效的加密信封或 X-AI-Session 头"}""")
                        return
                    }
                    val decrypted = sessionManager.decryptLanRpcRequest(aiSid, env)
                    if (decrypted == null) {
                        writeHttp(s, "401 Unauthorized", "application/json; charset=utf-8", """{"ok":false,"error":"密文验签失败、重放拦截或会话已过期"}""")
                        return
                    }
                    val (plainJsonStr, sessionKey) = decrypted
                    val req = runCatching { JSONObject(plainJsonStr) }.getOrNull()
                    val plainResp = if (req == null) {
                        JSONObject().put("ok", false).put("error", "明文 JSON 格式错误")
                    } else {
                        when (req.optString("action", "").trim()) {
                            "list_tools" -> JSONObject().apply {
                                put("ok", true)
                                put("instructions", MCP_INSTRUCTIONS)
                                put("tools", McpToolExecutor.listToolDefinitions())
                            }
                            "call_tool" -> {
                                val toolName = req.optString("name", "").trim()
                                val toolArgs = req.optJSONObject("arguments") ?: JSONObject()
                                McpToolExecutor.executeTool(appContext, toolName, toolArgs, sessionManager)
                            }
                            else -> JSONObject().put("ok", false).put("error", "不支持的操作，请使用 list_tools 或 call_tool")
                        }
                    }
                    val respEnv = sessionManager.encryptLanRpcResponse(
                        sessionId = aiSid,
                        key = sessionKey,
                        reqId = env.reqId,
                        seq = env.seq,
                        plaintextUtf8 = plainResp.toString()
                    )
                    val wrapper = JSONObject().apply {
                        put("ok", true)
                        put("envelope", respEnv.toJson())
                    }.toString()
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", wrapper)
                }
                !isLoopback -> {
                    val err = JSONObject().apply {
                        put("ok", false)
                        put("error", "局域网接入禁止明文接口，请使用 POST /api/pair-e2ee 加密握手并调用 POST /api/rpc-e2ee")
                    }.toString()
                    writeHttp(s, "403 Forbidden", "application/json; charset=utf-8", err)
                }
                method == "POST" && path == "/api/authorize" -> {
                    val req = runCatching { JSONObject(bodyStr) }.getOrNull()
                    val code = req?.optString("code", "").orEmpty()
                    val resp = when (val res = sessionManager.exchangePairingCode(code)) {
                        is McpSessionManager.ExchangeResult.Success -> {
                            AuditLogStore.get(appContext).logEvent(
                                AuditEventType.POLICY_CHANGE,
                                "AI 助手配对成功（${res.clientName}）",
                                "已通过本机 ADB 6 位配对码解锁本次会话"
                            )
                            JSONObject().apply {
                                put("ok", true)
                                put("token", res.accessToken)
                                put("clientName", res.clientName)
                                put("expiresAtMs", res.expiresAtMs)
                                put("instructions", MCP_INSTRUCTIONS)
                            }.toString()
                        }
                        is McpSessionManager.ExchangeResult.Failed -> {
                            if (res.revoked) stop()
                            JSONObject().apply {
                                put("ok", false)
                                put("error", res.reason)
                                put("remainingAttempts", res.remainingAttempts)
                            }.toString()
                        }
                    }
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", resp)
                }
                method == "GET" && path == "/api/tools" -> {
                    val resp = JSONObject().apply {
                        put("ok", true)
                        put("instructions", MCP_INSTRUCTIONS)
                        put("tools", McpToolExecutor.listToolDefinitions())
                    }.toString()
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", resp)
                }
                method == "POST" && path == "/api/tool" -> {
                    if (!sessionManager.validateBearerToken(bearer)) {
                        val err = JSONObject().apply {
                            put("ok", false)
                            put("error", "未授权或令牌已过期，请先调用 POST /api/authorize 提交平板屏幕上的 6 位配对码")
                        }.toString()
                        writeHttp(s, "401 Unauthorized", "application/json; charset=utf-8", err)
                        return
                    }
                    val req = runCatching { JSONObject(bodyStr) }.getOrNull()
                        ?: run {
                            writeHttp(s, "400 Bad Request", "application/json; charset=utf-8", """{"ok":false,"error":"JSON 格式错误"}""")
                            return
                        }
                    val toolName = req.optString("name", "").trim()
                    val toolArgs = req.optJSONObject("arguments") ?: JSONObject()
                    val result = McpToolExecutor.executeTool(appContext, toolName, toolArgs, sessionManager)
                    writeHttp(s, "200 OK", "application/json; charset=utf-8", result.toString())
                }
                method == "POST" && path == "/mcp" -> {
                    val (httpStatus, extraHeaders, respJson) = handleMcpJsonRpc(bodyStr, bearer, mcpSid)
                    writeHttp(s, httpStatus, "application/json; charset=utf-8", respJson, extraHeaders)
                }
                else -> {
                    writeHttp(s, "404 Not Found", "application/json; charset=utf-8", """{"ok":false,"error":"Not Found"}""")
                }
            }
        }
    }

    private fun handleMcpJsonRpc(
        bodyStr: String,
        bearer: String?,
        incomingSessionId: String
    ): Triple<String, Map<String, String>, String> {
        val req = runCatching { JSONObject(bodyStr) }.getOrNull()
            ?: return Triple("400 Bad Request", emptyMap(), jsonRpcError(JSONObject.NULL, -32700, "Parse error"))
        val id: Any = if (req.has("id")) req.get("id") else JSONObject.NULL
        val method = req.optString("method", "").trim()
        val params = req.optJSONObject("params") ?: JSONObject()

        if (method == "notifications/initialized" || method.startsWith("notifications/")) {
            return Triple("202 Accepted", emptyMap(), "")
        }

        return when (method) {
            "initialize" -> {
                val newSid = incomingSessionId.ifBlank { LanRemoteCrypto.randomHex(12) }
                val result = JSONObject().apply {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", JSONObject().apply {
                        put("tools", JSONObject().apply { put("listChanged", false) })
                        put("resources", JSONObject().apply { put("subscribe", false); put("listChanged", false) })
                        put("prompts", JSONObject().apply { put("listChanged", false) })
                    })
                    put("serverInfo", JSONObject().apply {
                        put("name", "sproutguard-local-mcp")
                        put("version", BuildConfig.VERSION_NAME)
                    })
                    put("instructions", MCP_INSTRUCTIONS)
                }
                Triple("200 OK", mapOf("Mcp-Session-Id" to newSid), jsonRpcResult(id, result))
            }
            "ping" -> Triple("200 OK", emptyMap(), jsonRpcResult(id, JSONObject()))
            "tools/list" -> {
                val result = JSONObject().apply {
                    put("tools", McpToolExecutor.listToolDefinitions())
                }
                Triple("200 OK", emptyMap(), jsonRpcResult(id, result))
            }
            "tools/call" -> {
                val toolName = params.optString("name", "").trim()
                val toolArgs = params.optJSONObject("arguments") ?: JSONObject()
                if (toolName == "authorize_session") {
                    val code = toolArgs.optString("code", "")
                    val ex = sessionManager.exchangePairingCode(code, incomingSessionId)
                    val out = when (ex) {
                        is McpSessionManager.ExchangeResult.Success -> {
                            AuditLogStore.get(appContext).logEvent(
                                AuditEventType.POLICY_CHANGE,
                                "AI 助手 MCP 配对成功（${ex.clientName}）",
                                "已通过 6 位配对码解锁本地 MCP 会话"
                            )
                            mcpToolContent(
                                JSONObject().apply {
                                    put("ok", true)
                                    put("clientName", ex.clientName)
                                    put("message", "授权成功！现在可以读取设备配置、扫描应用并按家长要求调整全部控时规则。")
                                }.toString(),
                                isError = false
                            )
                        }
                        is McpSessionManager.ExchangeResult.Failed -> {
                            if (ex.revoked) stop()
                            mcpToolContent(ex.reason, isError = true)
                        }
                    }
                    return Triple("200 OK", emptyMap(), jsonRpcResult(id, out))
                }

                if (!sessionManager.isAuthorizedForMcp(bearer, incomingSessionId)) {
                    val msg = "本次 MCP 会话尚未解锁。请先请家长查看平板屏幕上显示的 6 位一次性配对码，然后调用 authorize_session(code=\"6位数字\") 完成授权。"
                    return Triple("200 OK", emptyMap(), jsonRpcResult(id, mcpToolContent(msg, isError = true)))
                }

                val execResult = McpToolExecutor.executeTool(appContext, toolName, toolArgs, sessionManager)
                val isErr = !execResult.optBoolean("ok", true)
                Triple("200 OK", emptyMap(), jsonRpcResult(id, mcpToolContent(execResult.toString(2), isError = isErr)))
            }
            "resources/list" -> {
                val arr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("uri", "sproutguard://docs/parent-guide")
                        put("name", "青芽守护家长控时概念与引导手册")
                        put("description", "用通俗大白话解释四维控时优先级、单应用专注、写作业模式、共享总时长池与安全红线")
                        put("mimeType", "text/markdown")
                    })
                    put(JSONObject().apply {
                        put("uri", "sproutguard://docs/rule-recipes")
                        put("name", "常见家庭控时配方库")
                        put("description", "幼小衔接护眼、小学生写作业、周末娱乐总池、多孩子分权等成熟参考配置")
                        put("mimeType", "text/markdown")
                    })
                }
                Triple("200 OK", emptyMap(), jsonRpcResult(id, JSONObject().put("resources", arr)))
            }
            "resources/read" -> {
                val uri = params.optString("uri", "").trim()
                val assetName = when (uri) {
                    "sproutguard://docs/parent-guide" -> "mcp/parent-guide.md"
                    "sproutguard://docs/rule-recipes" -> "mcp/rule-recipes.md"
                    else -> null
                }
                if (assetName == null) {
                    return Triple("200 OK", emptyMap(), jsonRpcError(id, -32602, "未知资源 URI：$uri"))
                }
                val text = readAssetText(assetName)
                val contents = JSONArray().apply {
                    put(JSONObject().apply {
                        put("uri", uri)
                        put("mimeType", "text/markdown")
                        put("text", text)
                    })
                }
                Triple("200 OK", emptyMap(), jsonRpcResult(id, JSONObject().put("contents", contents)))
            }
            "prompts/list" -> {
                val arr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("name", "first_setup_wizard")
                        put("description", "首次配置向导：用 3 个简单问题帮家长从零配好应用分类、护眼时长与睡眠保护")
                    })
                    put(JSONObject().apply {
                        put("name", "single_app_restriction")
                        put("description", "限制孩子只能用某款或某几款软件（自动区分临时单应用专注 vs 长期桌面白名单）")
                        put("arguments", JSONArray().apply {
                            put(JSONObject().apply {
                                put("name", "app_name")
                                put("description", "家长提到的软件名称")
                                put("required", false)
                            })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "app_rule_advisor")
                        put("description", "给某款软件（如 B 站、游戏、网课）提供合理的护眼与防沉迷规则建议并一键应用")
                        put("arguments", JSONArray().apply {
                            put(JSONObject().apply {
                                put("name", "app_name")
                                put("description", "要咨询或设置的软件名称")
                                put("required", false)
                            })
                        })
                    })
                }
                Triple("200 OK", emptyMap(), jsonRpcResult(id, JSONObject().put("prompts", arr)))
            }
            "prompts/get" -> {
                val promptName = params.optString("name", "").trim()
                val pArgs = params.optJSONObject("arguments") ?: JSONObject()
                val appName = pArgs.optString("app_name", "").trim()
                val promptText = when (promptName) {
                    "first_setup_wizard" ->
                        "请先调用 get_device_overview 和 list_apps 了解这台设备的已装软件和当前设置，然后用亲切的大白话问我 3 个简单问题（孩子年龄段、主要用来上网课还是看动画/玩游戏、晚上几点睡觉），根据我的回答生成一套清晰的配置方案，列出改动清单等我确认后再一次性帮我配置好。"
                    "single_app_restriction" ->
                        "我想限制孩子只能用${if (appName.isNotEmpty()) "「$appName」" else "指定的软件"}。请先调用 list_apps 确认平板上是否已安装并找到准确包名，然后用一句话向我确认：我是想『现在临时只用这 1 个软件（单应用专注）』，还是『以后桌面长期只留这几个软件（调整桌面白名单）』，确认后再帮我执行。"
                    "app_rule_advisor" ->
                        "我想了解一下${if (appName.isNotEmpty()) "「$appName」" else "某个软件"}怎么设置更合理。请先读取 sproutguard://docs/rule-recipes 与 list_apps，结合青芽守护的四维控时规则（单次时长、强制休息、工作日/周末日限、共享总时长池）给出 2 个简单选项，等我挑选后直接帮我设置好。"
                    else -> return Triple("200 OK", emptyMap(), jsonRpcError(id, -32602, "未知提示模板：$promptName"))
                }
                val messages = JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONObject().apply {
                            put("type", "text")
                            put("text", promptText)
                        })
                    })
                }
                Triple("200 OK", emptyMap(), jsonRpcResult(id, JSONObject().put("messages", messages)))
            }
            else -> Triple("200 OK", emptyMap(), jsonRpcError(id, -32601, "Method not found: $method"))
        }
    }

    private fun readAssetText(path: String): String {
        return runCatching {
            appContext.assets.open(path).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }.getOrDefault("# 青芽守护指南\n\n未找到内置文档：$path")
    }

    private fun mcpToolContent(text: String, isError: Boolean): JSONObject = JSONObject().apply {
        put("content", JSONArray().apply {
            put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            })
        })
        if (isError) put("isError", true)
    }

    private fun jsonRpcResult(id: Any, result: JSONObject): String = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }.toString()

    private fun jsonRpcError(id: Any, code: Int, message: String): String = JSONObject().apply {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", JSONObject().apply {
            put("code", code)
            put("message", message)
        })
    }.toString()

    private fun extractBearer(authHeader: String?): String {
        val raw = authHeader?.trim().orEmpty()
        if (raw.startsWith("Bearer ", ignoreCase = true)) {
            return raw.substring(7).trim()
        }
        return ""
    }

    private fun writeHttp(
        s: Socket,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val respBytes = body.toByteArray(StandardCharsets.UTF_8)
        val out = s.getOutputStream()
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(respBytes.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        if (respBytes.isNotEmpty()) {
            out.write(respBytes)
        }
        out.flush()
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream, deadlineNano: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < MAX_HEADER_BYTES && System.nanoTime() < deadlineNano) {
            val b = try {
                input.read()
            } catch (_: IOException) {
                return null
            }
            if (b < 0) return null
            out.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun readExactWithDeadline(input: BufferedInputStream, len: Int, deadlineNano: Long): ByteArray? {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len && System.nanoTime() < deadlineNano) {
            val r = try {
                input.read(buf, offset, len - offset)
            } catch (_: IOException) {
                return null
            }
            if (r < 0) return null
            offset += r
        }
        return if (offset == len) buf else null
    }

    companion object {
        private const val SOCKET_SO_TIMEOUT_MS = 4000
        private const val CONNECTION_DEADLINE_NS = 12_000_000_000L
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 256 * 1024

        const val MCP_INSTRUCTIONS = """你是「青芽守护 (SproutGuard)」的家庭控时配置助手。家长可能完全不懂专业术语，请始终用亲切、通俗的大白话沟通：
1. 若会话未解锁，请先请家长看一眼平板屏幕上显示的 6 位一次性配对码，调用 authorize_session(code) 解锁。
2. 动手修改任何配置前，先调用 get_device_overview 和 list_apps 摸清现状；在执行批量修改前，先用 2~4 条简洁大白话列出改动清单请家长确认。
3. 准确区分家长意图：
   - “现在/临时只让用某一个软件” -> 使用 set_single_focus（单应用专注）；
   - “以后桌面只留这几个软件” -> 使用 set_launcher_whitelist（hideOthers=true）；
   - “写作业期间只留学习软件” -> 使用 set_homework_mode；
   - “这个软件怎么设更合理” -> 读取 sproutguard://docs/rule-recipes，给出 2 个简单方案让家长选。
4. 每次修改前系统都会自动保存快照，如家长不满意可随时调用 rollback_last_config 一键恢复。
5. 安全红线：严禁尝试永久解控、修改家长密码、清除人脸或放行系统设置/安装器。"""

        @Volatile
        private var activeServer: McpLocalServer? = null

        @Synchronized
        fun startAuthorizedPairing(
            context: Context,
            clientName: String = "WorkBuddy",
            ttlMinutes: Int = McpSessionManager.DEFAULT_TTL_MINUTES,
            allowLan: Boolean = false
        ): McpSessionManager.PairingInfo? {
            val appCtx = context.applicationContext
            val info = McpSessionManager.global.startPairing(clientName, ttlMinutes, allowLan = allowLan)
            val current = activeServer
            if (current != null && current.isRunning()) {
                if (current.isLanMode() == allowLan) {
                    return info
                }
                runCatching { current.stop() }
                activeServer = null
            }
            val server = McpLocalServer(appCtx, McpSessionManager.global)
            if (!server.start(McpSessionManager.DEFAULT_PORT, allowLan = allowLan)) {
                McpSessionManager.global.revoke()
                return null
            }
            activeServer = server
            return info
        }

        @Synchronized
        fun stopAndRevoke(context: Context? = null) {
            val wasActive = McpSessionManager.global.isActive()
            McpSessionManager.global.revoke()
            runCatching { activeServer?.stop() }
            activeServer = null
            if (wasActive && context != null) {
                AuditLogStore.get(context).logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "AI 助手本地授权已关闭",
                    "已停止 127.0.0.1:${McpSessionManager.DEFAULT_PORT} 并吊销本次令牌"
                )
            }
        }
    }
}
