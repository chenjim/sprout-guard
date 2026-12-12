package com.tjz.padguard.remote

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 开源中立、零外部依赖的 HookLink v1 通用网关客户端协议（可复用于任意 Android/JVM 应用）：
 * - mDNS 自动发现（_hooklink._tcp.）免输 IP；
 * - 两阶段预承诺 ECDH P-256 + 全抄本 HKDF-SHA256 + 6 位 SAS 核对码 / Flow B HMAC 证明 + PSK 混入（密钥与票据绝不裸传）；
 * - 标准化 Webhook JSON v1 + HMAC-SHA256 防篡改防重放；
 * - 严格传输安全校验：公网仅允许 HTTPS，明文 HTTP 仅限私网/Tailscale/.local（port >= 1024），禁止重定向与回环/链路本地 SSRF；
 * - 可选双向反向控制通道（通过同一 ECDH 会话加密下发无 PIN 可撤销最小权限授权）。
 */
data class HookLinkConfig(
    val enabled: Boolean = false,
    val gatewayName: String = "",
    val webhookUrl: String = "",
    val clientId: String = "",
    val hmacSecret: String = "",
    val suppressDirectWeChatOnSuccess: Boolean = true,
    val notifyBonusRequest: Boolean = true,
    val notifySecurityAlert: Boolean = true,
    val notifyDailyReport: Boolean = true,
    val pairedGrantId: String = ""
) {
    fun isActive(): Boolean = enabled && HookLinkClient.isSafeEndpointUrlSyntax(webhookUrl)

    fun statusSummary(): String = when {
        !enabled -> "未启用"
        webhookUrl.isBlank() -> "未配置地址"
        gatewayName.isNotBlank() -> "已连接：$gatewayName"
        else -> "已配置 Webhook"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("gatewayName", gatewayName)
        put("webhookUrl", webhookUrl)
        put("clientId", clientId)
        put("hmacSecret", hmacSecret)
        put("suppressDirectWeChatOnSuccess", suppressDirectWeChatOnSuccess)
        put("notifyBonusRequest", notifyBonusRequest)
        put("notifySecurityAlert", notifySecurityAlert)
        put("notifyDailyReport", notifyDailyReport)
        put("pairedGrantId", pairedGrantId)
    }

    companion object {
        fun fromJson(obj: JSONObject): HookLinkConfig = HookLinkConfig(
            enabled = obj.optBoolean("enabled", false),
            gatewayName = obj.optString("gatewayName", ""),
            webhookUrl = obj.optString("webhookUrl", ""),
            clientId = obj.optString("clientId", ""),
            hmacSecret = obj.optString("hmacSecret", ""),
            suppressDirectWeChatOnSuccess = obj.optBoolean("suppressDirectWeChatOnSuccess", true),
            notifyBonusRequest = obj.optBoolean("notifyBonusRequest", true),
            notifySecurityAlert = obj.optBoolean("notifySecurityAlert", true),
            notifyDailyReport = obj.optBoolean("notifyDailyReport", true),
            pairedGrantId = obj.optString("pairedGrantId", "")
        )
    }
}

data class DiscoveredHookGateway(
    val name: String,
    val host: String,
    val port: Int,
    val tailscaleIp: String = ""
) {
    fun baseUrl(): String = "http://$host:$port"
}

data class HookLinkPairUri(
    val gatewayBaseUrl: String,
    val claimToken: String,
    val gatewayName: String
)

data class HookLinkEvent(
    val eventId: String = "evt_" + LanRemoteCrypto.randomHex(10),
    val eventType: String, // approval_request | security_alert | daily_report | metrics | test
    val severity: String = "info", // ok | info | warn | error
    val occurredAtEpochSec: Long = System.currentTimeMillis() / 1000L,
    val appId: String = "pad-time-guard",
    val appName: String = "青芽守护",
    val deviceLabel: String = "",
    val title: String,
    val detail: String,
    val dedupKey: String = "",
    val payload: JSONObject = JSONObject()
) {
    fun toJsonString(): String = JSONObject().apply {
        put("schemaVersion", 1)
        put("eventId", eventId)
        put("eventType", eventType)
        put("severity", severity)
        put("occurredAtEpochSec", occurredAtEpochSec)
        put("appId", appId)
        put("appName", appName)
        put("deviceLabel", deviceLabel)
        put("title", title)
        put("detail", detail)
        if (dedupKey.isNotBlank()) put("dedupKey", dedupKey)
        if (payload.length() > 0) put("payload", payload)
    }.toString()
}

data class HookLinkPairStartResult(
    val pairId: String,
    val gatewayName: String,
    val sasCode: String,
    val pairKey: ByteArray,
    val status: String, // pending | approved
    val immediateCreds: HookLinkPairedCreds? = null
)

data class HookLinkPairedCreds(
    val clientId: String,
    val hmacSecret: String,
    val webhookUrl: String,
    val gatewayName: String
)

object HookLinkCrypto {
    const val DIR_GW_TO_APP = "gw2app"
    const val DIR_APP_TO_GW = "app2gw"

    private val rng = SecureRandom()

    fun generateP256KeyPair(): Pair<KeyPair, String> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val raw65 = encodeUncompressedP256(pub.w)
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(raw65)
        return kp to b64
    }

    /** Phase-1 pre-commitment hash: SHA256("hl-commit|" + clientPubB64 + "|" + clientNonce). */
    fun computePairCommit(clientPubB64: String, clientNonce: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("hl-commit|".toByteArray(StandardCharsets.UTF_8))
        md.update(clientPubB64.trim().toByteArray(StandardCharsets.UTF_8))
        md.update("|".toByteArray(StandardCharsets.UTF_8))
        md.update(clientNonce.trim().toByteArray(StandardCharsets.UTF_8))
        return LanRemoteCrypto.bytesToHex(md.digest())
    }

    /** Flow B possession proof: HMAC-SHA256(claimToken, "hooklink:v1:claim|" + pairId + "|" + clientPub + "|" + appId + "|" + deviceId). */
    fun computeClaimProof(
        claimToken: String,
        pairId: String,
        clientPubB64: String,
        appId: String,
        deviceId: String
    ): String {
        val msg = "hooklink:v1:claim|${pairId.trim()}|${clientPubB64.trim()}|${appId.trim()}|${deviceId.trim()}"
        return LanRemoteCrypto.bytesToHex(
            hmacSha256(
                claimToken.trim().toByteArray(StandardCharsets.UTF_8),
                msg.toByteArray(StandardCharsets.UTF_8)
            )
        )
    }

    /**
     * Full-transcript ECDH P-256 + HKDF-SHA256 derivation with optional Flow B claimToken PSK.
     * Byte-for-byte compatible with Go `hooklink.DerivePairingMaterial`.
     */
    fun derivePairingMaterial(
        myKp: KeyPair,
        peerPubB64: String,
        pairId: String,
        clientPubB64: String,
        gatewayPubB64: String,
        appId: String,
        deviceId: String,
        claimToken: String = ""
    ): Pair<ByteArray, String> {
        val raw65 = Base64.getUrlDecoder().decode(peerPubB64.trim())
        require(raw65.size == 65 && raw65[0] == 0x04.toByte()) { "Invalid P-256 uncompressed public key" }
        val x = BigInteger(1, raw65.copyOfRange(1, 33))
        val y = BigInteger(1, raw65.copyOfRange(33, 65))

        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val peerPub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myKp.private)
        ka.doPhase(peerPub, true)
        val shared = ka.generateSecret()

        val cleanToken = claimToken.trim()
        val ikm = if (cleanToken.isNotEmpty()) {
            val tokBytes = cleanToken.toByteArray(StandardCharsets.UTF_8)
            ByteArray(shared.size + tokBytes.size).also {
                System.arraycopy(shared, 0, it, 0, shared.size)
                System.arraycopy(tokBytes, 0, it, shared.size, tokBytes.size)
            }
        } else {
            shared
        }

        val transcript = "${pairId.trim()}|${clientPubB64.trim()}|${gatewayPubB64.trim()}|${appId.trim()}|${deviceId.trim()}"
        val salt = MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(StandardCharsets.UTF_8))

        val pairKey = hkdfSha256(ikm, salt, "hooklink:v1:pair-enc".toByteArray(StandardCharsets.UTF_8), 32)
        val sasBytes = hkdfSha256(ikm, salt, "hooklink:v1:sas".toByteArray(StandardCharsets.UTF_8), 4)
        val num = (((sasBytes[0].toLong() and 0xFF) shl 24) or
            ((sasBytes[1].toLong() and 0xFF) shl 16) or
            ((sasBytes[2].toLong() and 0xFF) shl 8) or
            (sasBytes[3].toLong() and 0xFF)) % 1_000_000L
        val sasCode = "%03d-%03d".format(num / 1000L, num % 1000L)
        return pairKey to sasCode
    }

    fun sealPairingBoxString(pairKey: ByteArray, pairId: String, direction: String, plaintextUtf8: String): String {
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(pairKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("hooklink:v1:pair:$pairId:$direction".toByteArray(StandardCharsets.UTF_8))
        val ct = cipher.doFinal(plaintextUtf8.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(nonce.size + ct.size)
        System.arraycopy(nonce, 0, combined, 0, nonce.size)
        System.arraycopy(ct, 0, combined, nonce.size, ct.size)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
    }

    fun openPairingBoxString(pairKey: ByteArray, pairId: String, direction: String, boxB64: String): String {
        val raw = Base64.getUrlDecoder().decode(boxB64.trim())
        require(raw.size > 28) { "Encrypted pairing box too short" }
        val nonce = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(pairKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("hooklink:v1:pair:$pairId:$direction".toByteArray(StandardCharsets.UTF_8))
        val plain = cipher.doFinal(ct)
        return String(plain, StandardCharsets.UTF_8)
    }

    fun sealPairingBox(pairKey: ByteArray, pairId: String, direction: String, payloadJson: JSONObject): String =
        sealPairingBoxString(pairKey, pairId, direction, payloadJson.toString())

    fun openPairingBox(pairKey: ByteArray, pairId: String, direction: String, boxB64: String): JSONObject =
        JSONObject(openPairingBoxString(pairKey, pairId, direction, boxB64))

    fun signWebhook(secret: String, timestamp: String, rawBodyBytes: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        mac.update(timestamp.toByteArray(StandardCharsets.UTF_8))
        mac.update('.'.code.toByte())
        mac.update(rawBodyBytes)
        return "sha256=" + LanRemoteCrypto.bytesToHex(mac.doFinal())
    }

    private fun encodeUncompressedP256(w: ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        writeUnsigned32(w.affineX, out, 1)
        writeUnsigned32(w.affineY, out, 33)
        return out
    }

    private fun writeUnsigned32(bi: BigInteger, dst: ByteArray, offset: Int) {
        val b = bi.toByteArray()
        val srcStart = if (b.size > 32) b.size - 32 else 0
        val len = minOf(b.size, 32)
        System.arraycopy(b, srcStart, dst, offset + (32 - len), len)
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArrayOutputStream(outLen)
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < outLen) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(outLen)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}

object HookLinkClient {
    const val MDNS_SERVICE_TYPE = "_hooklink._tcp."

    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /**
     * Fast non-blocking syntax check (safe on UI thread) to verify URL scheme, absence of userinfo,
     * and non-public cleartext constraints. Full DNS/IP resolution runs in [validateEndpointUrl].
     */
    fun isSafeEndpointUrlSyntax(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val u = runCatching { URL(trimmed) }.getOrNull() ?: return false
        val scheme = u.protocol.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (!u.userInfo.isNullOrEmpty()) return false
        val host = u.host?.trim()?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "0.0.0.0" || host == "::1" || host.startsWith("127.") || host.startsWith("169.254.")) {
            return false
        }
        if (scheme == "http") {
            val port = u.port
            if (port !in 1024..65535) return false
            if (host.endsWith(".local")) return true
            if (IPV4_LITERAL.matches(host)) {
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
                return isPrivateOrTailscaleAddress(addr)
            }
            // Reject public domain names over plaintext http://
            return false
        }
        return true
    }

    fun isPrivateOrTailscaleAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return false
        }
        return when (addr) {
            is Inet4Address -> {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                when {
                    b0 == 10 -> true
                    b0 == 172 && b1 in 16..31 -> true
                    b0 == 192 && b1 == 168 -> true
                    b0 == 100 && b1 in 64..127 -> true // Tailscale CGNAT
                    else -> false
                }
            }
            is Inet6Address -> {
                val b0 = addr.address[0].toInt() and 0xFF
                (b0 and 0xFE) == 0xFC // RFC 4193 ULA (includes Tailscale fd7a:115c:a1e0::/48)
            }
            else -> false
        }
    }

    /**
     * Full endpoint validation before any network I/O:
     * - Rejects non-http(s), credentials in URL, loopback, 0.0.0.0, link-local (169.254/16), multicast.
     * - Public hosts MUST use https://.
     * - Plaintext http:// is ONLY allowed for RFC1918 private IPs, Tailscale 100.64.0.0/10, ULA, or `.local`
     *   with explicit port in 1024..65535, and every resolved IP MUST pass [isPrivateOrTailscaleAddress].
     */
    fun validateEndpointUrl(rawUrl: String, resolveDns: Boolean = true) {
        val trimmed = rawUrl.trim()
        val u = runCatching { URL(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("无效的网关地址")
        val scheme = u.protocol.lowercase()
        require(scheme == "http" || scheme == "https") { "仅允许 http/https 协议" }
        require(u.userInfo.isNullOrEmpty()) { "网关地址不得包含账号密码" }
        val host = u.host?.trim()?.lowercase().orEmpty()
        require(host.isNotEmpty()) { "网关地址缺少主机名" }
        require(host != "localhost" && host != "0.0.0.0" && host != "::1" && !host.startsWith("127.") && !host.startsWith("169.254.")) {
            "禁止访问回环或链路本地地址"
        }

        if (scheme == "http") {
            require(u.port in 1024..65535) { "明文 HTTP 网关必须指定 1024-65535 端口" }
            if (!host.endsWith(".local")) {
                require(IPV4_LITERAL.matches(host) || host.contains(':')) {
                    "公网域名必须使用 HTTPS，明文 HTTP 仅限局域网/Tailscale IP 或 .local"
                }
            }
        }

        if (resolveDns) {
            val addrs = InetAddress.getAllByName(host)
            require(addrs.isNotEmpty()) { "无法解析主机名: $host" }
            for (addr in addrs) {
                require(!addr.isLoopbackAddress && !addr.isAnyLocalAddress && !addr.isLinkLocalAddress && !addr.isMulticastAddress) {
                    "禁止访问回环/链路本地 IP: ${addr.hostAddress}"
                }
                if (scheme == "http") {
                    require(isPrivateOrTailscaleAddress(addr)) {
                        "明文 HTTP 仅允许局域网或 Tailscale 私网 IP，已拦截: ${addr.hostAddress}"
                    }
                }
            }
        }
    }

    fun parsePairingUri(raw: String): Result<HookLinkPairUri> = runCatching {
        val trimmed = raw.trim()
        require(trimmed.startsWith("hooklink://", ignoreCase = true)) { "不是有效的 hooklink:// 配对链接" }
        val uri = Uri.parse(trimmed)
        val baseUrl = uri.getQueryParameter("url")?.trim().orEmpty().trimEnd('/')
        val token = uri.getQueryParameter("token")?.trim().orEmpty()
        val name = uri.getQueryParameter("name")?.trim().orEmpty().ifBlank { "局域网网关" }
        validateEndpointUrl(baseUrl, resolveDns = false)
        require(token.length >= 16) { "配对链接缺少有效一次性票据" }
        HookLinkPairUri(gatewayBaseUrl = baseUrl, claimToken = token, gatewayName = name)
    }

    fun discoverGateways(context: Context, timeoutMs: Long = 2500L): List<DiscoveredHookGateway> {
        val found = CopyOnWriteArrayList<DiscoveredHookGateway>()
        val nsd = runCatching { context.applicationContext.getSystemService(NsdManager::class.java) }.getOrNull()
            ?: return emptyList()
        val latch = CountDownLatch(1)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            @Suppress("DEPRECATION")
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("hooklink", ignoreCase = true)) return
                runCatching {
                    nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            val addr = si.host ?: return
                            val host = addr.hostAddress ?: return
                            if (host.contains(':') || si.port !in 1024..65535) return
                            if (!isPrivateOrTailscaleAddress(addr)) return
                            val name = si.attributes["name"]?.toString(StandardCharsets.UTF_8)?.trim()
                                ?.ifBlank { si.serviceName } ?: si.serviceName
                            val tsIp = si.attributes["ts"]?.toString(StandardCharsets.UTF_8)?.trim().orEmpty()
                            val gw = DiscoveredHookGateway(name = name, host = host, port = si.port, tailscaleIp = tsIp)
                            if (found.none { it.host == gw.host && it.port == gw.port }) {
                                found.add(gw)
                            }
                            latch.countDown()
                        }
                    })
                }
            }
        }

        return runCatching {
            nsd.discoverServices(MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (found.isNotEmpty()) Thread.sleep(300)
            runCatching { nsd.stopServiceDiscovery(listener) }
            found.toList()
        }.getOrDefault(emptyList())
    }

    /**
     * Executes the hardened 2-step Pre-Committed ECDH pairing flow:
     *   1. POST /hooklink/v1/pair/start with clientCommit = SHA256("hl-commit|" + clientPub + "|" + clientNonce)
     *   2. POST /hooklink/v1/pair/reveal with (pairId, clientPub, clientNonce, optional claimProof HMAC)
     * Plaintext claimToken NEVER crosses the wire and is mixed as PSK into HKDF-SHA256.
     */
    fun startPairing(
        gatewayBaseUrl: String,
        appId: String,
        appName: String,
        deviceId: String,
        deviceLabel: String,
        claimToken: String = ""
    ): Result<HookLinkPairStartResult> = runCatching {
        validateEndpointUrl(gatewayBaseUrl)
        val (kp, pubB64) = HookLinkCrypto.generateP256KeyPair()
        val clientNonce = LanRemoteCrypto.randomHex(16)
        val commitHex = HookLinkCrypto.computePairCommit(pubB64, clientNonce)

        // Phase 1: pre-commit before learning gatewayPub
        val startJson = JSONObject().apply {
            put("appId", appId)
            put("appName", appName)
            put("deviceId", deviceId)
            put("deviceLabel", deviceLabel)
            put("clientCommit", commitHex)
        }
        val base = gatewayBaseUrl.trimEnd('/')
        val startResp = postJson("$base/hooklink/v1/pair/start", startJson.toString(), timeoutMs = 5000)
        val startObj = JSONObject(startResp)
        require(startObj.optBoolean("ok", false)) { startObj.optString("error", "发起配对失败") }

        val pairId = startObj.getString("pairId")
        val gwPub = startObj.getString("gatewayPub")
        val gwName = startObj.optString("gatewayName", "局域网网关")

        // Phase 2: reveal clientPub + clientNonce (+ Flow B HMAC claimProof bound to transcript)
        val revealJson = JSONObject().apply {
            put("pairId", pairId)
            put("clientPub", pubB64)
            put("clientNonce", clientNonce)
            if (claimToken.isNotBlank()) {
                put("claimProof", HookLinkCrypto.computeClaimProof(claimToken, pairId, pubB64, appId, deviceId))
            }
        }
        val revealResp = postJson("$base/hooklink/v1/pair/reveal", revealJson.toString(), timeoutMs = 5000)
        val revealObj = JSONObject(revealResp)
        require(revealObj.optBoolean("ok", false)) { revealObj.optString("error", "配对确认失败") }

        val status = revealObj.optString("status", "pending")
        val (pairKey, sasCode) = HookLinkCrypto.derivePairingMaterial(
            myKp = kp,
            peerPubB64 = gwPub,
            pairId = pairId,
            clientPubB64 = pubB64,
            gatewayPubB64 = gwPub,
            appId = appId,
            deviceId = deviceId,
            claimToken = claimToken
        )

        var creds: HookLinkPairedCreds? = null
        val encCreds = revealObj.optString("encryptedCreds", "")
        if (status == "approved" && encCreds.isNotBlank()) {
            val dec = HookLinkCrypto.openPairingBox(pairKey, pairId, HookLinkCrypto.DIR_GW_TO_APP, encCreds)
            creds = parseCreds(dec, gwName)
        }
        HookLinkPairStartResult(
            pairId = pairId,
            gatewayName = gwName,
            sasCode = sasCode,
            pairKey = pairKey,
            status = status,
            immediateCreds = creds
        )
    }

    fun pollPairingStatus(
        gatewayBaseUrl: String,
        pairId: String,
        pairKey: ByteArray,
        fallbackGatewayName: String
    ): Result<Pair<String, HookLinkPairedCreds?>> = runCatching {
        validateEndpointUrl(gatewayBaseUrl)
        val url = "${gatewayBaseUrl.trimEnd('/')}/hooklink/v1/pair/status?pairId=${Uri.encode(pairId)}"
        val resp = getText(url, timeoutMs = 4000)
        val obj = JSONObject(resp)
        val status = obj.optString("status", "expired")
        val encCreds = obj.optString("encryptedCreds", "")
        val creds = if ((status == "approved" || status == "completed") && encCreds.isNotBlank()) {
            val dec = HookLinkCrypto.openPairingBox(pairKey, pairId, HookLinkCrypto.DIR_GW_TO_APP, encCreds)
            parseCreds(dec, fallbackGatewayName)
        } else {
            null
        }
        status to creds
    }

    fun uploadReverseControl(
        gatewayBaseUrl: String,
        pairId: String,
        pairKey: ByteArray,
        lanEndpointUrl: String,
        grantId: String,
        grantKeyHex: String,
        actions: JSONArray
    ): Result<Unit> = runCatching {
        validateEndpointUrl(gatewayBaseUrl)
        validateEndpointUrl(lanEndpointUrl, resolveDns = false)
        val controlPayload = JSONObject().apply {
            put("control", JSONObject().apply {
                put("transport", "lan_rpc_v2")
                put("endpointUrl", lanEndpointUrl)
                put("grantId", grantId)
                put("grantKeyHex", grantKeyHex)
            })
            put("actions", actions)
        }
        val box = HookLinkCrypto.sealPairingBox(pairKey, pairId, HookLinkCrypto.DIR_APP_TO_GW, controlPayload)
        val body = JSONObject().apply {
            put("pairId", pairId)
            put("encryptedControl", box)
        }
        val resp = postJson("${gatewayBaseUrl.trimEnd('/')}/hooklink/v1/pair/control", body.toString(), timeoutMs = 5000)
        val obj = JSONObject(resp)
        require(obj.optBoolean("ok", false)) { obj.optString("error", "注册双向控制通道失败") }
    }

    fun sendEventSync(cfg: HookLinkConfig, event: HookLinkEvent, timeoutMs: Int = 4000): Result<String> = runCatching {
        require(cfg.isActive()) { "HookLink 未启用或地址非法" }
        validateEndpointUrl(cfg.webhookUrl)
        val rawBody = event.toJsonString()
        val bodyBytes = rawBody.toByteArray(StandardCharsets.UTF_8)
        val ts = (System.currentTimeMillis() / 1000L).toString()

        val conn = (URL(cfg.webhookUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("X-HookLink-Version", "1")
            setRequestProperty("X-HookLink-Event", event.eventType)
            setRequestProperty("X-HookLink-Event-Id", event.eventId)
            setRequestProperty("X-HookLink-Timestamp", ts)
            if (cfg.clientId.isNotBlank()) {
                setRequestProperty("X-HookLink-Client-Id", cfg.clientId)
            }
            if (cfg.hmacSecret.isNotBlank()) {
                setRequestProperty("X-HookLink-Signature", HookLinkCrypto.signWebhook(cfg.hmacSecret, ts, bodyBytes))
            }
        }
        try {
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            require(code in 200..299) { "HTTP $code ${respText.take(120)}" }
            "已送达网关(${cfg.gatewayName.ifBlank { "Webhook" }})"
        } finally {
            conn.disconnect()
        }
    }

    private fun parseCreds(obj: JSONObject, fallbackName: String): HookLinkPairedCreds {
        val webhookUrl = obj.getString("webhookUrl")
        validateEndpointUrl(webhookUrl, resolveDns = false)
        return HookLinkPairedCreds(
            clientId = obj.getString("clientId"),
            hmacSecret = obj.getString("hmacSecret"),
            webhookUrl = webhookUrl,
            gatewayName = obj.optString("gatewayName", fallbackName)
        )
    }

    private fun postJson(urlStr: String, body: String, timeoutMs: Int): String {
        validateEndpointUrl(urlStr)
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && !text.trimStart().startsWith("{")) {
                error("HTTP $code: ${text.take(120)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun getText(urlStr: String, timeoutMs: Int): String {
        validateEndpointUrl(urlStr)
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = false
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && !text.trimStart().startsWith("{")) {
                error("HTTP $code: ${text.take(120)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
