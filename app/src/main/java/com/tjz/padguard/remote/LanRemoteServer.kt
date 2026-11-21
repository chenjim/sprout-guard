package com.tjz.padguard.remote

import android.content.Context
import android.os.Build
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 极轻零依赖内嵌局域网 / Tailscale HTTP 服务器：
 * - 监听 0.0.0.0:8765，天然同时支持家庭 Wi-Fi 局域网与 Tailscale / EasyTier 虚拟内网
 * - 全部敏感交互均通过 LanRemoteCrypto 做应用层端到端加密，零证书红屏警告
 */
class LanRemoteServer(private val appContext: Context) {

    private data class ChallengeEntry(val nonce: String, val expiresAtMs: Long)
    private data class SessionEntry(val sessionKey: ByteArray, var lastSeq: Long, val expiresAtMs: Long)

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerPool: ExecutorService? = null
    private var acceptThread: Thread? = null

    private val challenges = ConcurrentHashMap<String, ChallengeEntry>()
    private val sessions = ConcurrentHashMap<String, SessionEntry>()

    fun isRunning(): Boolean = running.get()

    fun start(port: Int) {
        if (!running.compareAndSet(false, true)) return
        workerPool = Executors.newCachedThreadPool()
        acceptThread = Thread {
            runCatching {
                val ss = ServerSocket(port)
                serverSocket = ss
                while (running.get() && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    workerPool?.execute { handleClient(client) }
                }
            }
            running.set(false)
        }.apply {
            name = "SproutGuard-LanRemote"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        challenges.clear()
        sessions.clear()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 8000
            val input = BufferedInputStream(s.getInputStream())
            val headerBytes = readUntilHeadersEnd(input) ?: return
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

            val contentLen = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 256 * 1024)
            val bodyBytes = if (contentLen > 0) readExact(input, contentLen) else ByteArray(0)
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
                    val sid = headers["x-session-id"].orEmpty()
                    Triple("200 OK", "application/json; charset=utf-8", handleRpc(sid, bodyStr))
                }
                else -> Triple("404 Not Found", "text/plain; charset=utf-8", "Not Found")
            }

            val respBytes = respBody.toByteArray(StandardCharsets.UTF_8)
            val out = s.getOutputStream()
            val head = "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${respBytes.size}\r\n" +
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
        challenges.entries.removeIf { it.value.expiresAtMs < now }
        val store = PolicyStore.get(appContext)
        val saltAndHash = store.getPinSaltAndHash()
        val nonce = LanRemoteCrypto.randomHex(16)
        challenges[nonce] = ChallengeEntry(nonce, now + 60_000L)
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
        val nonce = req.optString("nonce", "")
        val proof = req.optString("proof", "")
        val entry = challenges.remove(nonce)
        if (entry == null || entry.expiresAtMs < System.currentTimeMillis()) {
            return """{"ok":false,"error":"登录挑战已过期，请重试"}"""
        }
        val store = PolicyStore.get(appContext)
        val (_, expectedPinHash) = store.getPinSaltAndHash()
            ?: return """{"ok":false,"error":"设备尚未设置家长密码"}"""
        val lanSecret = store.getLanRemoteSecret()
        val expectedProof = LanRemoteCrypto.computeLoginProof(expectedPinHash, nonce, lanSecret)
        if (!LanRemoteCrypto.constantTimeEquals(expectedProof, proof)) {
            return """{"ok":false,"error":"家长密码或访问密钥错误"}"""
        }
        val sessionId = LanRemoteCrypto.randomHex(16)
        val sessionKey = LanRemoteCrypto.deriveSessionKey(expectedPinHash, nonce, lanSecret)
        sessions[sessionId] = SessionEntry(
            sessionKey = sessionKey,
            lastSeq = 0L,
            expiresAtMs = System.currentTimeMillis() + 30 * 60 * 1000L
        )
        return JSONObject().apply {
            put("ok", true)
            put("sessionId", sessionId)
        }.toString()
    }

    private fun handleRpc(sessionId: String, body: String): String {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { it.value.expiresAtMs < now }
        val session = sessions[sessionId]
            ?: return """{"ok":false,"error":"会话已过期，请刷新重新验证"}"""
        val reqObj = runCatching { JSONObject(body) }.getOrNull()
            ?: return """{"ok":false,"error":"加密请求格式错误"}"""
        val env = LanRemoteCrypto.EncryptedEnvelope(
            ivHex = reqObj.optString("iv", ""),
            seq = reqObj.optLong("seq", -1L),
            ctHex = reqObj.optString("ct", ""),
            macHex = reqObj.optString("mac", "")
        )
        synchronized(session) {
            if (env.seq <= session.lastSeq) {
                return """{"ok":false,"error":"检测到重放请求，已拒绝"}"""
            }
            val plaintext = LanRemoteCrypto.decrypt(session.sessionKey, env)
                ?: return """{"ok":false,"error":"密文校验失败，已拒绝"}"""
            session.lastSeq = env.seq

            val resultJson = RemoteRpcEngine.execute(appContext, plaintext)
            val respEnv = LanRemoteCrypto.encrypt(session.sessionKey, resultJson, env.seq)
            return JSONObject().apply {
                put("ok", true)
                put("envelope", JSONObject().apply {
                    put("iv", respEnv.ivHex)
                    put("seq", respEnv.seq)
                    put("ct", respEnv.ctHex)
                    put("mac", respEnv.macHex)
                })
            }.toString()
        }
    }

    private fun readUntilHeadersEnd(input: BufferedInputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (baos.size() < 16384) {
            val b = input.read()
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

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }

    companion object {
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
