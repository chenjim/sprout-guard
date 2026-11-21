package com.tjz.padguard.remote

/**
 * 公网 MQTT 通道在线防爆破熔断器（纯 JVM，可直接单测）：
 * - 连续收到 5 次解密或 HMAC 校验失败的非法密文，立即触发熔断并静默锁定 10 分钟；
 * - 任意一次合法解密成功自动清零失败计数。
 */
class MqttBruteForceGuard(
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_FAILURES,
    private val lockoutDurationMs: Long = DEFAULT_LOCKOUT_MS
) {
    private var consecutiveFailures: Int = 0
    private var lockedUntilMs: Long = 0L

    @Synchronized
    fun isLockedOut(nowMs: Long): Boolean {
        if (lockedUntilMs <= 0L) return false
        if (nowMs >= lockedUntilMs) {
            lockedUntilMs = 0L
            consecutiveFailures = 0
            return false
        }
        return true
    }

    @Synchronized
    fun remainingLockoutSec(nowMs: Long): Int {
        if (!isLockedOut(nowMs)) return 0
        return (((lockedUntilMs - nowMs) + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    /** 记录一次非法密文；返回 true 表示刚刚触发熔断锁定 */
    @Synchronized
    fun recordFailure(nowMs: Long): Boolean {
        consecutiveFailures++
        if (consecutiveFailures >= maxConsecutiveFailures) {
            consecutiveFailures = 0
            lockedUntilMs = nowMs + lockoutDurationMs
            return true
        }
        return false
    }

    @Synchronized
    fun recordSuccess() {
        consecutiveFailures = 0
        lockedUntilMs = 0L
    }

    companion object {
        const val DEFAULT_MAX_FAILURES = 5
        const val DEFAULT_LOCKOUT_MS = 10 * 60 * 1000L
    }
}
