package com.tjz.padguard.remote

import com.tjz.padguard.policy.GuardMode
import java.security.SecureRandom

/**
 * 本地 AI 助手托管配置（ADB Loopback MCP / REST API）纯 JVM 会话与安全策略管理器：
 * - 零落盘：所有一次性 6 位配对码、256-bit 会话令牌与配置回滚快照仅驻留内存，进程重启即彻底作废；
 * - 强时效：每次家长在平板端验证身份后签发短期授权（15~60 分钟），到期自动失效；
 * - 防穷举：6 位配对码仅可兑换 1 次，连续输错 5 次立即作废当前配对码并锁定；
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
        val expiresAtMs: Long
    )

    data class StatusSnapshot(
        val state: SessionState,
        val clientName: String,
        val pairingCode: String,
        val remainingSec: Int,
        val expiresAtMs: Long,
        val snapshotCount: Int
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

    private val lock = Any()
    private var state: SessionState = SessionState.IDLE
    private var clientName: String = ""
    private var pairingCode: String = ""
    private var pairFailCount: Int = 0
    private var accessToken: String = ""
    private var boundMcpSessionId: String = ""
    private var expiresAtMs: Long = 0L

    private val configSnapshots = ArrayDeque<Pair<String, String>>()

    fun startPairing(
        clientName: String = "WorkBuddy",
        ttlMinutes: Int = DEFAULT_TTL_MINUTES,
        nowMs: Long = System.currentTimeMillis()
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

        PairingInfo(
            pairingCode = code,
            clientName = safeClient,
            createdAtMs = nowMs,
            expiresAtMs = exp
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
            snapshotCount = configSnapshots.size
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
    }

    companion object {
        const val DEFAULT_PORT = 18765
        const val MIN_TTL_MINUTES = 5
        const val DEFAULT_TTL_MINUTES = 30
        const val MAX_TTL_MINUTES = 60
        const val MAX_PAIR_FAILURES = 5
        const val MAX_CONFIG_SNAPSHOTS = 5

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
    }
}
