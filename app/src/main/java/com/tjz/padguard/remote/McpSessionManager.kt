package com.tjz.padguard.remote

import com.tjz.padguard.policy.GuardMode
import java.net.InetAddress
import java.security.SecureRandom

/**
 * AI 助手托管配置（本机 ADB Loopback + 局域网 ECDH 加密通道）纯 JVM 会话与安全策略管理器：
 * - 零落盘：所有一次性 6 位配对码、256-bit 会话令牌、ECDH 会话密钥与配置回滚快照仅驻留内存，进程重启即彻底作废；
 * - 强时效：每次家长在平板端验证身份后签发短期授权（15~60 分钟），到期自动失效；
 * - 防穷举：6 位配对码仅可兑换 1 次，连续输错 5 次立即作废当前配对码并锁定；
 * - 局域网端到端加密：局域网模式强制使用 ECDH P-256 + 6 位码 PSK 握手（6 位码不明文上网）与 Protocol v2 加密 RPC；
 * - 硬禁区：严禁操作本应用自身与系统设置/安装器/权限控制器，严禁永久解控或修改家长凭据。
 */
class McpSessionManager(
    private val random: SecureRandom = SecureRandom()
) {

    enum class SessionState {
        IDLE,
        AWAITING_PAIR,
        AUTHORIZED
    }

    data class PairingInfo(
        val pairingCode: String,
        val clientName: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val allowLan: Boolean = false
    )

    data class StatusSnapshot(
        val state: SessionState,
        val clientName: String,
        val pairingCode: String,
        val remainingSec: Int,
        val expiresAtMs: Long,
        val snapshotCount: Int,
        val allowLan: Boolean = false
    )

    sealed class ExchangeResult {
        data class Success(
            val accessToken: String,
            val expiresAtMs: Long,
            val clientName: String
        ) : ExchangeResult()

        data class Failed(
            val reason: String,
            val remainingAttempts: Int,
            val revoked: Boolean = false
        ) : ExchangeResult()
    }

    sealed class LanEcdhResult {
        data class Success(
            val sessionId: String,
            val serverPubB64: String,
            val expiresAtMs: Long,
            val clientName: String
        ) : LanEcdhResult()

        data class Failed(
            val reason: String,
            val remainingAttempts: Int,
            val revoked: Boolean = false
        ) : LanEcdhResult()
    }

    private val lock = Any()
    private var state: SessionState = SessionState.IDLE
    private var clientName: String = ""
    private var pairingCode: String = ""
    private var pairFailCount: Int = 0
    private var accessToken: String = ""
    private var boundMcpSessionId: String = ""
    private var expiresAtMs: Long = 0L
    private var allowLan: Boolean = false
    private var e2eeSessionId: String = ""
    private var e2eeSessionKey: ByteArray? = null
    private var e2eeReplayWindow = LanRemoteCrypto.MqttReplayWindow()

    private val configSnapshots = ArrayDeque<Pair<String, String>>()

    fun startPairing(
        clientName: String = "WorkBuddy",
        ttlMinutes: Int = DEFAULT_TTL_MINUTES,
        nowMs: Long = System.currentTimeMillis(),
        allowLan: Boolean = false
    ): PairingInfo = synchronized(lock) {
        val safeClient = clientName.trim().take(40).ifBlank { "AI 助手" }
        val safeTtlMin = ttlMinutes.coerceIn(MIN_TTL_MINUTES, MAX_TTL_MINUTES)
        val codeInt = random.nextInt(900_000) + 100_000
        val code = codeInt.toString()
        val exp = nowMs + safeTtlMin * 60_000L

        this.state = SessionState.AWAITING_PAIR
        this.clientName = safeClient
        this.pairingCode = code
        this.pairFailCount = 0
        this.accessToken = ""
        this.boundMcpSessionId = ""
        this.expiresAtMs = exp
        this.allowLan = allowLan
        this.e2eeSessionId = ""
        this.e2eeSessionKey = null
        this.e2eeReplayWindow = LanRemoteCrypto.MqttReplayWindow()

        PairingInfo(
            pairingCode = code,
            clientName = safeClient,
            createdAtMs = nowMs,
            expiresAtMs = exp,
            allowLan = allowLan
        )
    }

    fun exchangePairingCode(
        inputCode: String,
        mcpSessionId: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): ExchangeResult = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        if (state != SessionState.AWAITING_PAIR || pairingCode.isEmpty()) {
            return ExchangeResult.Failed(
                reason = "当前没有等待配对的授权码，请先在平板上验证家长身份并开启 AI 助手授权",
                remainingAttempts = 0,
                revoked = false
            )
        }
        val clean = inputCode.trim().replace(" ", "").replace("-", "")
        if (clean.length != 6 || !clean.all { it.isDigit() }) {
            pairFailCount += 1
            val left = (MAX_PAIR_FAILURES - pairFailCount).coerceAtLeast(0)
            if (left <= 0) {
                revokeLocked()
                return ExchangeResult.Failed(
                    reason = "配对码连续输错次数过多，本次授权已自动作废，请在平板重新授权",
                    remainingAttempts = 0,
                    revoked = true
                )
            }
            return ExchangeResult.Failed(
                reason = "配对码格式应为 6 位数字（还可重试 $left 次）",
                remainingAttempts = left,
                revoked = false
            )
        }
        if (!LanRemoteCrypto.constantTimeEquals(pairingCode, clean)) {
            pairFailCount += 1
            val left = (MAX_PAIR_FAILURES - pairFailCount).coerceAtLeast(0)
            if (left <= 0) {
                revokeLocked()
                return ExchangeResult.Failed(
                    reason = "配对码连续输错 5 次，本次授权已自动作废，请在平板重新验证开启",
                    remainingAttempts = 0,
                    revoked = true
                )
            }
            return ExchangeResult.Failed(
                reason = "6 位配对码不正确（还可重试 $left 次）",
                remainingAttempts = left,
                revoked = false
            )
        }

        val token = LanRemoteCrypto.randomHex(32)
        state = SessionState.AUTHORIZED
        pairingCode = ""
        pairFailCount = 0
        accessToken = token
        boundMcpSessionId = mcpSessionId.trim()
        ExchangeResult.Success(
            accessToken = token,
            expiresAtMs = expiresAtMs,
            clientName = clientName
        )
    }

    /**
     * 局域网免明文 ECDH P-256 + 6 位码 PSK 加密握手：
     * - 客户端不发送明文 6 位码，而是提交 claimProof = HMAC-SHA256(code, "hooklink:v1:claim|nonce|clientPub|ai-config|lan")；
     * - 校验通过后双方用 ECDH 共享密钥 + 6 位码 PSK 通过 HKDF-SHA256 派生本次 256-bit 会话密钥，后续全走 Protocol v2 密文。
     */
    fun exchangeLanEcdhPairing(
        clientPubB64: String,
        clientNonce: String,
        claimProofHex: String,
        nowMs: Long = System.currentTimeMillis()
    ): LanEcdhResult = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        if (state != SessionState.AWAITING_PAIR || pairingCode.isEmpty()) {
            return LanEcdhResult.Failed(
                reason = "当前没有等待配对的授权码，请先在平板上验证家长身份并开启 AI 助手授权",
                remainingAttempts = 0,
                revoked = false
            )
        }
        val cleanPub = clientPubB64.trim()
        val cleanNonce = clientNonce.trim()
        val cleanProof = claimProofHex.trim().lowercase()
        if (cleanPub.length < 40 || cleanNonce.length < 8 || cleanProof.length != 64) {
            return recordLanPairFailureLocked("加密握手参数不完整")
        }
        val expectedProof = HookLinkCrypto.computeClaimProof(
            claimToken = pairingCode,
            pairId = cleanNonce,
            clientPubB64 = cleanPub,
            appId = AI_E2EE_APP_ID,
            deviceId = AI_E2EE_DEV_ID
        )
        if (!LanRemoteCrypto.constantTimeEquals(expectedProof, cleanProof)) {
            return recordLanPairFailureLocked("6 位配对码校验失败")
        }

        val sessionId = "ai_" + LanRemoteCrypto.randomHex(10)
        val derived = runCatching {
            val (srvKp, srvPubB64) = HookLinkCrypto.generateP256KeyPair()
            val (pairKey, _) = HookLinkCrypto.derivePairingMaterial(
                myKp = srvKp,
                peerPubB64 = cleanPub,
                pairId = sessionId,
                clientPubB64 = cleanPub,
                gatewayPubB64 = srvPubB64,
                appId = AI_E2EE_APP_ID,
                deviceId = AI_E2EE_DEV_ID,
                claimToken = pairingCode
            )
            srvPubB64 to pairKey
        }.getOrElse {
            return recordLanPairFailureLocked("客户端公钥无效")
        }

        state = SessionState.AUTHORIZED
        pairingCode = ""
        pairFailCount = 0
        e2eeSessionId = sessionId
        e2eeSessionKey = derived.second
        e2eeReplayWindow = LanRemoteCrypto.MqttReplayWindow()
        LanEcdhResult.Success(
            sessionId = sessionId,
            serverPubB64 = derived.first,
            expiresAtMs = expiresAtMs,
            clientName = clientName
        )
    }

    private fun recordLanPairFailureLocked(prefix: String): LanEcdhResult.Failed {
        pairFailCount += 1
        val left = (MAX_PAIR_FAILURES - pairFailCount).coerceAtLeast(0)
        if (left <= 0) {
            revokeLocked()
            return LanEcdhResult.Failed(
                reason = "配对码连续输错 5 次，本次授权已自动作废，请在平板重新验证开启",
                remainingAttempts = 0,
                revoked = true
            )
        }
        return LanEcdhResult.Failed(
            reason = "$prefix（还可重试 $left 次）",
            remainingAttempts = left,
            revoked = false
        )
    }

    fun decryptLanRpcRequest(
        sessionId: String?,
        envelope: LanRemoteCrypto.EnvelopeV2,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<String, ByteArray>? = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        val cleanSid = sessionId?.trim().orEmpty()
        val key = e2eeSessionKey ?: return null
        if (state != SessionState.AUTHORIZED || e2eeSessionId.isEmpty() || cleanSid.isEmpty()) {
            return null
        }
        if (!LanRemoteCrypto.constantTimeEquals(e2eeSessionId, cleanSid)) {
            return null
        }
        if (!e2eeReplayWindow.canAccept(envelope.reqId, envelope.seq, nowMs)) {
            return null
        }
        val ctxId = "$AI_E2EE_CTX_PREFIX$cleanSid"
        val plain = LanRemoteCrypto.decryptV2(
            rootKey = key,
            expectedDirection = LanRemoteCrypto.DIR_C2S,
            expectedContextId = ctxId,
            envelope = envelope
        ) ?: return null
        if (!e2eeReplayWindow.checkAndRecord(envelope.reqId, envelope.seq, nowMs)) {
            return null
        }
        plain to key.copyOf()
    }

    fun encryptLanRpcResponse(
        sessionId: String,
        key: ByteArray,
        reqId: String,
        seq: Long,
        plaintextUtf8: String
    ): LanRemoteCrypto.EnvelopeV2 {
        val ctxId = "$AI_E2EE_CTX_PREFIX${sessionId.trim()}"
        return LanRemoteCrypto.encryptV2(
            rootKey = key,
            direction = LanRemoteCrypto.DIR_S2C,
            contextId = ctxId,
            reqId = reqId,
            seq = seq,
            plaintextUtf8 = plaintextUtf8
        )
    }

    fun validateBearerToken(
        token: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        val clean = token?.trim().orEmpty()
        if (state != SessionState.AUTHORIZED || accessToken.isEmpty() || clean.isEmpty()) {
            return false
        }
        LanRemoteCrypto.constantTimeEquals(accessToken, clean)
    }

    fun isAuthorizedForMcp(
        bearerToken: String?,
        mcpSessionId: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        if (state != SessionState.AUTHORIZED || accessToken.isEmpty()) {
            return false
        }
        val cleanBearer = bearerToken?.trim().orEmpty()
        if (cleanBearer.isNotEmpty() && LanRemoteCrypto.constantTimeEquals(accessToken, cleanBearer)) {
            return true
        }
        val cleanSid = mcpSessionId?.trim().orEmpty()
        if (cleanSid.isNotEmpty() && boundMcpSessionId.isNotEmpty() &&
            LanRemoteCrypto.constantTimeEquals(boundMcpSessionId, cleanSid)
        ) {
            return true
        }
        boundMcpSessionId.isEmpty() && cleanBearer.isEmpty()
    }

    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        state != SessionState.IDLE
    }

    fun status(nowMs: Long = System.currentTimeMillis()): StatusSnapshot = synchronized(lock) {
        pruneIfExpiredLocked(nowMs)
        val remSec = if (state == SessionState.IDLE || expiresAtMs <= nowMs) {
            0
        } else {
            ((expiresAtMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        }
        StatusSnapshot(
            state = state,
            clientName = clientName,
            pairingCode = if (state == SessionState.AWAITING_PAIR) pairingCode else "",
            remainingSec = remSec,
            expiresAtMs = expiresAtMs,
            snapshotCount = configSnapshots.size,
            allowLan = allowLan
        )
    }

    fun revoke() = synchronized(lock) {
        revokeLocked()
    }

    fun saveConfigSnapshot(snapshotJson: String, note: String) = synchronized(lock) {
        if (snapshotJson.isBlank()) return@synchronized
        configSnapshots.addLast(snapshotJson to note.trim().ifBlank { "配置变更前快照" })
        while (configSnapshots.size > MAX_CONFIG_SNAPSHOTS) {
            configSnapshots.removeFirst()
        }
    }

    fun popLastConfigSnapshot(): Pair<String, String>? = synchronized(lock) {
        if (configSnapshots.isEmpty()) null else configSnapshots.removeLast()
    }

    fun snapshotCount(): Int = synchronized(lock) {
        configSnapshots.size
    }

    private fun pruneIfExpiredLocked(nowMs: Long) {
        if (state != SessionState.IDLE && expiresAtMs > 0L && nowMs >= expiresAtMs) {
            revokeLocked()
        }
    }

    private fun revokeLocked() {
        state = SessionState.IDLE
        clientName = ""
        pairingCode = ""
        pairFailCount = 0
        accessToken = ""
        boundMcpSessionId = ""
        expiresAtMs = 0L
        allowLan = false
        e2eeSessionId = ""
        e2eeSessionKey = null
        e2eeReplayWindow = LanRemoteCrypto.MqttReplayWindow()
    }

    companion object {
        const val DEFAULT_PORT = 18765
        const val MIN_TTL_MINUTES = 5
        const val DEFAULT_TTL_MINUTES = 30
        const val MAX_TTL_MINUTES = 60
        const val MAX_PAIR_FAILURES = 5
        const val MAX_CONFIG_SNAPSHOTS = 5
        const val AI_E2EE_APP_ID = "ai-config"
        const val AI_E2EE_DEV_ID = "lan"
        const val AI_E2EE_CTX_PREFIX = "ai-e2ee:"

        val global = McpSessionManager()

        private val FORBIDDEN_SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.settings",
            "com.android.systemui",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.xiaomi.permissioncontroller",
            "com.lbe.security.miui",
            "com.miui.securitycenter"
        )

        fun isForbiddenPackage(selfPackageName: String, targetPackageName: String): Boolean {
            val clean = targetPackageName.trim()
            if (clean.isEmpty()) return true
            return clean == selfPackageName || clean in FORBIDDEN_SYSTEM_PACKAGES
        }

        fun isAllowedGuardMode(mode: GuardMode): Boolean {
            return RemoteAccessPolicy.isAllowedRemoteGuardMode(mode)
        }

        fun isLoopbackAddress(hostAddress: String?): Boolean {
            val clean = hostAddress?.trim()?.lowercase().orEmpty()
            return clean == "127.0.0.1" || clean == "::1" || clean == "0:0:0:0:0:0:0:1"
        }

        fun isAllowedRemoteAddress(hostAddress: String?, allowLan: Boolean): Boolean {
            if (isLoopbackAddress(hostAddress)) return true
            if (!allowLan) return false
            val clean = hostAddress?.trim()?.substringBefore('%').orEmpty()
            if (clean.isEmpty()) return false
            val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return false
            return HookLinkClient.isPrivateOrTailscaleAddress(addr)
        }
    }
}
