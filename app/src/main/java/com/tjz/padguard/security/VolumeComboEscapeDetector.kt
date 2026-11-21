package com.tjz.padguard.security

/**
 * 物理双音量键同时长按 5 秒紧急逃生检测器（纯状态机，支持纯 JVM 单元测试）：
 * - 仅当「音量上」与「音量下」同时处于按下态并持续满 holdDurationMs（默认 5000ms）时触发；
 * - 单按任意音量键绝不触发，任意一键松开立即重置计时，零误触。
 */
class VolumeComboEscapeDetector(
    private val holdDurationMs: Long = DEFAULT_HOLD_MS
) {
    private var upDown: Boolean = false
    private var downDown: Boolean = false
    private var comboStartMs: Long = -1L
    private var firedInCurrentHold: Boolean = false

    fun onKeyDown(isVolumeUp: Boolean, isVolumeDown: Boolean, nowMs: Long): Boolean {
        if (isVolumeUp) upDown = true
        if (isVolumeDown) downDown = true
        if (upDown && downDown) {
            if (comboStartMs < 0L) {
                comboStartMs = nowMs
                firedInCurrentHold = false
            }
            if (!firedInCurrentHold && (nowMs - comboStartMs) >= holdDurationMs) {
                firedInCurrentHold = true
                return true
            }
        }
        return false
    }

    fun onKeyUp(isVolumeUp: Boolean, isVolumeDown: Boolean) {
        if (isVolumeUp) upDown = false
        if (isVolumeDown) downDown = false
        if (!upDown || !downDown) {
            comboStartMs = -1L
            firedInCurrentHold = false
        }
    }

    fun isBothHeld(): Boolean = upDown && downDown

    fun checkTimerElapsed(nowMs: Long): Boolean {
        if (upDown && downDown && comboStartMs >= 0L && !firedInCurrentHold && (nowMs - comboStartMs) >= holdDurationMs) {
            firedInCurrentHold = true
            return true
        }
        return false
    }

    fun reset() {
        upDown = false
        downDown = false
        comboStartMs = -1L
        firedInCurrentHold = false
    }

    companion object {
        const val DEFAULT_HOLD_MS = 5000L
    }
}
