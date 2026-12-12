package com.tjz.padguard.remote

import android.content.Context
import android.os.Build
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.policy.PinVerifyOutcome
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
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
 * 极轻零依赖内嵌局域网 / Tailscale HTTP 服务器（VULN-03 / VULN-10 / VULN-11 加固版）：
 * - 默认关闭（仅当家长显式开启手机远程控制时启动）；
 * - 使用有界线程池（2..6 线程 + 16 队列）与单连接 6s 硬截止时间，彻底防止慢速连接耗尽线程/FD；
 * - challenges（上限 64）与 sessions（上限 8）有界 LRU/FIFO 淘汰，修改密码或重置密钥立即清空全部会话；
 * - /api/login 统一接入 5 次错误锁定 60 秒防爆破并触发微信安全告警；
 * - /api/rpc 升级为 Protocol v2 方向子密钥分离 + sessionId/reqId/seq 完整 AAD 绑定。
 */
class LanRemoteServer(private val appContext: Context) {

    private data class ChallengeEntry(val nonce: String, val expiresAtMs: Long)
    private data class SessionEntry(val sessionKey: ByteArray, var lastSeq: Long, val expiresAtMs: Long)

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private var acceptThread: Thread? = null

    private val stateLock = Any()
    private val challenges = LinkedHashMap<String, ChallengeEntry>()
    private val sessions = LinkedHashMap<String, SessionEntry>()
    private val grantReplayWindows = LinkedHashMap<String, LanRemoteCrypto.MqttReplayWindow>()

    @Volatile
    private var serverStartMs: Long = System.currentTimeMillis()

    fun isRunning(): Boolean = running.get()

    fun start(port: Int) {
        if (!running.compareAndSet(false, true)) return
        serverStartMs = System.currentTimeMillis()
        activeInstance = this
        val threadSeq = AtomicInteger(1)
        val factory = ThreadFactory { r ->
            Thread(r, "SproutGuard-LanWorker-${threadSeq.getAndIncrement()}").apply { isDaemon = true }
        }
        val pool = ThreadPoolExecutor(
            2,
            6,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(16),
            factory
        )
        workerPool = pool
        acceptThread = Thread {
            runCatching {
                val ss = ServerSocket(port)
                serverSocket = ss
                while (running.get() && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    try {
                        pool.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        runCatching { client.close() }
                    }
                }
            }
            running.set(false)
        }.apply {
            name = "SproutGuard-LanAccept"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        clearSessions()
    }

    fun clearSessions() {
        synchronized(stateLock) {
            challenges.clear()
            sessions.clear()
            grantReplayWindows.clear()
        }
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

            val (status, contentType, respBody) = when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    Triple("200 OK", "text/html; charset=utf-8", LanRemoteWebHtml.renderHtml())
                }
                method == "GET" && path == "/api/challenge" -> {
                    Triple("200 OK", "application/json; charset=utf-8", handleChallenge())
                }
                method == "GET" && path == "/api/peers" -> {
                    Triple("200 OK", "application/json; charset=utf-8", handlePeers())
                }
                method == "POST" && path == "/api/login" -> {
                    Triple("200 OK", "application/json; charset=utf-8", handleLogin(bodyStr))
                }
                method == "POST" && path == "/api/rpc" -> {
                    val gid = headers["x-grant-id"].orEmpty().trim().lowercase()
                    val sid = headers["x-session-id"].orEmpty().trim()
                    val rpcResp = if (gid.isNotEmpty()) {
                        handleGrantRpc(gid, bodyStr)
                    } else {
                        handleRpc(sid, bodyStr)
                    }
                    Triple("200 OK", "application/json; charset=utf-8", rpcResp)
                }
                else -> Triple("404 Not Found", "text/plain; charset=utf-8", "Not Found")
            }

            val respBytes = respBody.toByteArray(StandardCharsets.UTF_8)
            val out = s.getOutputStream()
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${respBytes.size}\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(respBytes)
            out.flush()
        }
    }

    private fun handlePeers(): String {
        val arr = org.json.JSONArray()
        LanNsdDiscoveryManager.listPeers().forEach { peer ->
            arr.put(JSONObject().apply {
                put("name", peer.deviceModel)
                put("appVersion", peer.appVersion)
                put("host", peer.host)
                put("port", peer.port)
                put("url", peer.baseUrl())
            })
        }
        return JSONObject().apply {
            put("ok", true)
            put("peers", arr)
        }.toString()
    }

    private fun handleChallenge(): String {
        val now = System.currentTimeMillis()
        val store = PolicyStore.get(appContext)
        val saltAndHash = store.getPinSaltAndHash()
        val nonce = LanRemoteCrypto.randomHex(16)
        synchronized(stateLock) {
            val iter = challenges.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.expiresAtMs < now) iter.remove()
            }
            while (challenges.size >= MAX_CHALLENGES) {
                val oldestKey = challenges.keys.firstOrNull() ?: break
                challenges.remove(oldestKey)
            }
            challenges[nonce] = ChallengeEntry(nonce, now + 60_000L)
        }
        return JSONObject().apply {
            put("nonce", nonce)
            put("pinConfigured", saltAndHash != null)
            put("pinSalt", saltAndHash?.first.orEmpty())
            put("deviceModel", "${Build.BRAND} ${Build.MODEL}".trim())
        }.toString()
    }

    private fun handleLogin(body: String): String {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return """{"ok":false,"error":"请求格式错误"}"""
        val nonce = req.optString("nonce", "").trim()
        val proof = req.optString("proof", "").trim()
        val nowMs = System.currentTimeMillis()
        val entry = synchronized(stateLock) {
            challenges.remove(nonce)
        }
        if (entry == null || entry.expiresAtMs < nowMs) {
            return """{"ok":false,"error":"登录挑战已过期，请重试"}"""
        }
        val store = PolicyStore.get(appContext)
        val saltAndHash = store.getPinSaltAndHash()
            ?: return """{"ok":false,"error":"设备尚未设置家长密码"}"""

        when (val outcome = store.verifyLanLoginProofWithLockout(nonce, proof, nowMs / 1000L)) {
            is PinVerifyOutcome.LockedOut -> {
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.PIN_FAIL,
                    "局域网远程登录连错已锁定",
                    "剩余冷却 ${outcome.remainingSec} 秒"
                )
                WeChatOfficialPushClient.sendSecurityAlertAsync(
                    appContext,
                    alertKey = "lan_login_lockout",
                    title = "局域网远程控制台登录连错锁定",
                    detail = "检测到局域网 /api/login 连续密码或密钥错误，已自动锁定 ${outcome.remainingSec} 秒"
                )
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "连续验证失败过多，请 ${outcome.remainingSec} 秒后再试")
                }.toString()
            }
            is PinVerifyOutcome.Invalid -> {
                AuditLogStore.get(appContext).logEvent(
                    AuditEventType.PIN_FAIL,
                    "局域网远程登录验证失败",
                    "剩余机会 ${outcome.remainingAttempts} 次"
                )
                return JSONObject().apply {
                    put("ok", false)
                    put("error", "家长密码或访问密钥错误（还可重试 ${outcome.remainingAttempts} 次）")
                }.toString()
            }
            is PinVerifyOutcome.Success -> Unit
        }

        val sessionId = LanRemoteCrypto.randomHex(16)
        val sessionKey = LanRemoteCrypto.deriveSessionKey(
            saltAndHash.second,
            nonce,
            store.getLanRemoteSecret()
        )
        synchronized(stateLock) {
            val iter = sessions.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.expiresAtMs < nowMs) iter.remove()
            }
            while (sessions.size >= MAX_SESSIONS) {
                val oldestKey = sessions.keys.firstOrNull() ?: break
                sessions.remove(oldestKey)
            }
            sessions[sessionId] = SessionEntry(
                sessionKey = sessionKey,
                lastSeq = 0L,
                expiresAtMs = nowMs + SESSION_TTL_MS
            )
        }
        return JSONObject().apply {
            put("ok", true)
            put("sessionId", sessionId)
        }.toString()
    }

    /**
     * 免 PIN 可撤销授权（PairedRemoteGrant）局域网 E2EE Protocol v2 RPC 通道：
     * - 通过 X-Grant-Id 查找有效授权（支持平板单点随时吊销）；
     * - 强制上下文绑定 contextId = "lan-grant:$grantId" + 120s 滑动防重放窗口；
     * - 无需在外部网关保存家长 6 位 PIN。
     */
    private fun handleGrantRpc(grantId: String, body: String): String {
        if (grantId.isEmpty() || grantId.length > 32 || grantId.contains('|')) {
            return """{"ok":false,"error":"无效授权标识"}"""
        }
        val store = PolicyStore.get(appContext)
        val grant = store.findValidPairedRemoteGrant(grantId)
            ?: return """{"ok":false,"error":"授权已过期或已吊销，请重新配对"}"""
        val rootKey = LanRemoteCrypto.hexToBytes(grant.grantKeyHex)
            ?: return """{"ok":false,"error":"授权密钥异常"}"""

        val reqObj = runCatching { JSONObject(body) }.getOrNull()
            ?: return """{"ok":false,"error":"加密请求格式错误"}"""
        val env = LanRemoteCrypto.EnvelopeV2.fromJson(reqObj)
            ?: return """{"ok":false,"error":"加密协议版本不兼容或字段非法"}"""

        val nowMs = System.currentTimeMillis()
        // Cross-restart replay floor: reject envelopes timestamped before current server start
        if (env.seq < serverStartMs) {
            return """{"ok":false,"error":"请求已过期（服务已重启），请重新发起"}"""
        }
        val replayWin = synchronized(stateLock) {
            grantReplayWindows.getOrPut(grantId) { LanRemoteCrypto.MqttReplayWindow() }
        }
        if (!replayWin.canAccept(env.reqId, env.seq, nowMs)) {
            return """{"ok":false,"error":"检测到重放或超时请求，已拒绝"}"""
        }

        val ctxId = "lan-grant:$grantId"
        val plaintext = LanRemoteCrypto.decryptV2(
            rootKey = rootKey,
            expectedDirection = LanRemoteCrypto.DIR_C2S,
            expectedContextId = ctxId,
            envelope = env
        ) ?: return """{"ok":false,"error":"密文校验失败，已拒绝"}"""

        val rpcAction = runCatching { JSONObject(plaintext).optString("action", "").trim() }.getOrDefault("")
        if (rpcAction.isEmpty() || !grant.isActionAllowed(rpcAction)) {
            return """{"ok":false,"error":"该授权无权执行操作($rpcAction)，已拒绝"}"""
        }

        if (!replayWin.checkAndRecord(env.reqId, env.seq, nowMs)) {
            return """{"ok":false,"error":"检测到并发重放请求，已拒绝"}"""
        }

        val resultJson = RemoteRpcEngine.execute(appContext, plaintext)
        val respEnv = LanRemoteCrypto.encryptV2(
            rootKey = rootKey,
            direction = LanRemoteCrypto.DIR_S2C,
            contextId = ctxId,
            reqId = env.reqId,
            seq = env.seq,
            plaintextUtf8 = resultJson
        )
        return JSONObject().apply {
            put("ok", true)
            put("envelope", respEnv.toJson())
        }.toString()
    }

    private fun handleRpc(sessionId: String, body: String): String {
        if (sessionId.isEmpty() || sessionId.contains('|')) {
            return """{"ok":false,"error":"无效会话标识"}"""
        }
        val now = System.currentTimeMillis()
        val session = synchronized(stateLock) {
            val s = sessions[sessionId]
            if (s != null && s.expiresAtMs < now) {
                sessions.remove(sessionId)
                null
            } else {
                s
            }
        } ?: return """{"ok":false,"error":"会话已过期，请刷新重新验证"}"""

        val reqObj = runCatching { JSONObject(body) }.getOrNull()
            ?: return """{"ok":false,"error":"加密请求格式错误"}"""
        val env = LanRemoteCrypto.EnvelopeV2.fromJson(reqObj)
            ?: return """{"ok":false,"error":"加密协议版本不兼容或字段非法，请刷新页面"}"""

        synchronized(session) {
            if (env.seq <= session.lastSeq) {
                return """{"ok":false,"error":"检测到重放请求，已拒绝"}"""
            }
            val plaintext = LanRemoteCrypto.decryptV2(
                rootKey = session.sessionKey,
                expectedDirection = LanRemoteCrypto.DIR_C2S,
                expectedContextId = sessionId,
                envelope = env
            ) ?: return """{"ok":false,"error":"密文校验失败，已拒绝"}"""
            session.lastSeq = env.seq

            val resultJson = RemoteRpcEngine.execute(appContext, plaintext)
            val respEnv = LanRemoteCrypto.encryptV2(
                rootKey = session.sessionKey,
                direction = LanRemoteCrypto.DIR_S2C,
                contextId = sessionId,
                reqId = env.reqId,
                seq = env.seq,
                plaintextUtf8 = resultJson
            )
            return JSONObject().apply {
                put("ok", true)
                put("envelope", respEnv.toJson())
            }.toString()
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream, deadlineNano: Long): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < MAX_HEADER_BYTES) {
            if (System.nanoTime() > deadlineNano) return null
            val b = try {
                input.read()
            } catch (_: IOException) {
                return null
            }
            if (b == -1) return null
            baos.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return baos.toByteArray() else 0
                else -> 0
            }
        }
        return null
    }

    private fun readExactWithDeadline(input: BufferedInputStream, len: Int, deadlineNano: Long): ByteArray? {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            if (System.nanoTime() > deadlineNano) return null
            val n = try {
                input.read(buf, offset, len - offset)
            } catch (_: IOException) {
                return null
            }
            if (n <= 0) return null
            offset += n
        }
        return buf
    }

    companion object {
        private const val SOCKET_SO_TIMEOUT_MS = 5_000
        private const val CONNECTION_DEADLINE_NS = 6_000_000_000L
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 128 * 1024
        private const val MAX_CHALLENGES = 64
        private const val MAX_SESSIONS = 8
        private const val SESSION_TTL_MS = 30 * 60 * 1000L

        @Volatile
        private var activeInstance: LanRemoteServer? = null

        fun clearAllActiveSessions() {
            activeInstance?.clearSessions()
        }

        /** 枚举本机可用的局域网 IPv4（含 Tailscale 100.x.y.z 地址） */
        fun listLocalAccessIps(): List<Pair<String, String>> {
            val result = mutableListOf<Pair<String, String>>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            val tag = when {
                                ip.startsWith("100.") -> "Tailscale / 组网"
                                ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.") -> "局域网 Wi-Fi"
                                else -> ni.name
                            }
                            result.add(tag to ip)
                        }
                    }
                }
            }
            return result.distinctBy { it.second }
        }
    }
}
