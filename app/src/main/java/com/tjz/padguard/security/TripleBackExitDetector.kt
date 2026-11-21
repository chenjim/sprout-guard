package com.tjz.padguard.security

/**
 * 全面屏连续返回 3 次触发家长验证退出检测器：
 * - 2.5 秒窗口内第 1 次返回：静默记录
 * - 第 2 次返回：返回 SHOW_HINT（Toast 提示「再返回一次，验证家长身份退出青芽」）
 * - 第 3 次返回：返回 TRIGGER_EXIT（弹出家长刷脸/密码验证，验证通过后退出青芽回到系统桌面）
 */
class TripleBackExitDetector(
    private val windowMs: Long = 2500L
) {
    enum class Outcome { NONE, SHOW_HINT, TRIGGER_EXIT }

    private var count = 0
    private var lastBackAtMs = 0L

    fun onBackPressed(nowElapsedMs: Long): Outcome {
        if (lastBackAtMs == 0L || (nowElapsedMs - lastBackAtMs) > windowMs) {
            count = 1
            lastBackAtMs = nowElapsedMs
            return Outcome.NONE
        }
        count++
        lastBackAtMs = nowElapsedMs
        return when {
            count == 2 -> Outcome.SHOW_HINT
            count >= 3 -> {
                reset()
                Outcome.TRIGGER_EXIT
            }
            else -> Outcome.NONE
        }
    }

    fun reset() {
        count = 0
        lastBackAtMs = 0L
    }
}
