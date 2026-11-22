package com.tjz.padguard.remote

/**
 * 公网 MQTT 通道抗 DoS 非阻塞令牌桶限流与分客户端熔断器（纯 JVM，可直接单测）：
 * - 修复「5 条垃圾密文即全局断连锁定 10 分钟」导致的外部自残 DoS 漏洞；
 * - 对整个通道采用非阻塞令牌桶（默认每秒最多 5 次验签解密，超出速率直接丢弃报文，绝不断开合法 MQTT 连接）；
 * - 若 1 分钟窗口内累计丢弃/验签失败超过 30 条异常报文，节流触发 1 次安全告警（每 10 分钟最多告警 1 次）；
 * - 若攻击针对某个短期反向扫码授权 grantId，连续 5 次失败仅单独冻结该 grantId 10 分钟，完全不影响主口令与其他已授权客户端。
 */
class MqttBruteForceGuard(
    private val maxDecryptPerSec: Int = DEFAULT_MAX_DECRYPT_PER_SEC,
    private val anomalyThresholdPerMin: Int = DEFAULT_ANOMALY_THRESHOLD_PER_MIN,
    private val alertCooldownMs: Long = DEFAULT_ALERT_COOLDOWN_MS,
    private val maxGrantFailures: Int = DEFAULT_MAX_GRANT_FAILURES,
    private val grantFreezeDurationMs: Long = DEFAULT_GRANT_FREEZE_MS
) {
    private data class GrantGuardState(
        var consecutiveFailures: Int = 0,
        var frozenUntilMs: Long = 0L
    )

    private var availableTokens: Double = maxDecryptPerSec.toDouble()
    private var lastRefillMs: Long = 0L

    private val anomalyTimestampsMs = ArrayDeque<Long>()
    private var lastAlertSentAtMs: Long = 0L

    private val grantStates = LinkedHashMap<String, GrantGuardState>()

    /**
     * 尝试获取一次验签解密令牌（非阻塞）：
     * - 返回 true：允许进入 HMAC 校验；
     * - 返回 false：当前突发速率超限，调用方直接丢弃该报文，保持 MQTT 长连接不断开。
     */
    @Synchronized
    fun tryAcquireVerifyPermit(nowMs: Long): Boolean {
        if (lastRefillMs == 0L || nowMs < lastRefillMs) {
            lastRefillMs = nowMs
            availableTokens = maxDecryptPerSec.toDouble()
        } else {
            val elapsedSec = (nowMs - lastRefillMs).toDouble() / 1000.0
            availableTokens = minOf(
                maxDecryptPerSec.toDouble(),
                availableTokens + elapsedSec * maxDecryptPerSec.toDouble()
            )
            lastRefillMs = nowMs
        }
        if (availableTokens < 1.0) {
            return false
        }
        availableTokens -= 1.0
        return true
    }

    /**
     * 记录一次非法报文或超速丢弃；返回 true 表示 1 分钟内异常超过阈值且到达节流告警窗口（仅发告警，不断连）。
     */
    @Synchronized
    fun recordAnomalyAndShouldAlert(nowMs: Long): Boolean {
        val cutoff = nowMs - 60_000L
        while (anomalyTimestampsMs.isNotEmpty() && anomalyTimestampsMs.first() < cutoff) {
            anomalyTimestampsMs.removeFirst()
        }
        anomalyTimestampsMs.addLast(nowMs)
        if (anomalyTimestampsMs.size >= anomalyThresholdPerMin) {
            if (lastAlertSentAtMs == 0L || (nowMs - lastAlertSentAtMs) >= alertCooldownMs) {
                lastAlertSentAtMs = nowMs
                anomalyTimestampsMs.clear()
                return true
            }
        }
        return false
    }

    @Synchronized
    fun isGrantFrozen(grantId: String, nowMs: Long): Boolean {
        val st = grantStates[grantId] ?: return false
        if (st.frozenUntilMs <= 0L) return false
        if (nowMs >= st.frozenUntilMs) {
            st.frozenUntilMs = 0L
            st.consecutiveFailures = 0
            return false
        }
        return true
    }

    /** 记录特定短期授权 grantId 的验签失败；返回 true 表示该 grantId 刚刚被单独冻结 */
    @Synchronized
    fun recordGrantFailure(grantId: String, nowMs: Long): Boolean {
        if (grantId.isBlank()) return false
        if (grantStates.size >= 32 && !grantStates.containsKey(grantId)) {
            val firstKey = grantStates.keys.firstOrNull()
            if (firstKey != null) grantStates.remove(firstKey)
        }
        val st = grantStates.getOrPut(grantId) { GrantGuardState() }
        st.consecutiveFailures += 1
        if (st.consecutiveFailures >= maxGrantFailures) {
            st.consecutiveFailures = 0
            st.frozenUntilMs = nowMs + grantFreezeDurationMs
            return true
        }
        return false
    }

    @Synchronized
    fun recordGrantSuccess(grantId: String) {
        if (grantId.isBlank()) return
        grantStates.remove(grantId)
    }

    companion object {
        const val DEFAULT_MAX_DECRYPT_PER_SEC = 5
        const val DEFAULT_ANOMALY_THRESHOLD_PER_MIN = 30
        const val DEFAULT_ALERT_COOLDOWN_MS = 10 * 60 * 1000L
        const val DEFAULT_MAX_GRANT_FAILURES = 5
        const val DEFAULT_GRANT_FREEZE_MS = 10 * 60 * 1000L
    }
}
