package com.tjz.padguard.engine

/**
 * 纯 JVM 计时循环节拍与单调时间步长状态机（P0 核心计时防停摆加固）：
 * - 息屏/非交互状态下绝不终止调度，切换为 5 秒低频自愈心跳，避免锁屏推送唤醒竞态导致计时永久停摆；
 * - 亮屏后按 1 秒节拍调度，基于单调时钟计算真实步长：
 *   1. 850ms 内的重复唤醒（如 onStartCommand + SCREEN_ON + USER_PRESENT 连发）返回 deltaSec = 0，杜绝重复扣时；
 *   2. 轻微调度抖动（如 1.2s / 2.4s）通过毫秒结余精确补偿，单次最大追赶 5 秒；
 *   3. 超过 15 秒的大断层（如 Doze 唤醒）重置结余并仅记 1 秒，防止误把休眠时间扣给应用。
 */
class TickSchedulerState {

    private var lastTickElapsedMs: Long = 0L
    private var carryMs: Long = 0L

    @Synchronized
    fun nextScheduleDelayMs(isInteractive: Boolean): Long {
        return if (isInteractive) ACTIVE_TICK_INTERVAL_MS else IDLE_HEARTBEAT_INTERVAL_MS
    }

    @Synchronized
    fun onTickStep(nowElapsedMs: Long, isInteractive: Boolean): Int {
        if (!isInteractive) {
            lastTickElapsedMs = 0L
            carryMs = 0L
            return 0
        }
        if (lastTickElapsedMs <= 0L || nowElapsedMs < lastTickElapsedMs) {
            lastTickElapsedMs = nowElapsedMs
            carryMs = 0L
            return 1
        }
        val elapsed = nowElapsedMs - lastTickElapsedMs
        if (elapsed < MIN_DELTA_STEP_MS) {
            return 0
        }
        if (elapsed > MAX_CONTINUOUS_GAP_MS) {
            lastTickElapsedMs = nowElapsedMs
            carryMs = 0L
            return 1
        }

        val totalMs = elapsed + carryMs
        val rawSec = ((totalMs + EARLY_TOLERANCE_MS) / 1000L).toInt()
        if (rawSec <= 0) {
            lastTickElapsedMs = nowElapsedMs
            carryMs = totalMs.coerceIn(0L, 999L)
            return 0
        }

        val clampedSec = rawSec.coerceAtMost(MAX_SINGLE_TICK_DELTA_SEC)
        lastTickElapsedMs = nowElapsedMs
        carryMs = if (rawSec > MAX_SINGLE_TICK_DELTA_SEC) {
            0L
        } else {
            (totalMs - clampedSec * 1000L).coerceIn(-EARLY_TOLERANCE_MS, 999L)
        }
        return clampedSec
    }

    @Synchronized
    fun reset() {
        lastTickElapsedMs = 0L
        carryMs = 0L
    }

    companion object {
        const val ACTIVE_TICK_INTERVAL_MS: Long = 1_000L
        const val IDLE_HEARTBEAT_INTERVAL_MS: Long = 5_000L
        const val MIN_DELTA_STEP_MS: Long = 850L
        const val EARLY_TOLERANCE_MS: Long = 150L
        const val MAX_CONTINUOUS_GAP_MS: Long = 15_000L
        const val MAX_SINGLE_TICK_DELTA_SEC: Int = 5
    }
}

enum class UsageEventKind {
    ACTIVITY_RESUMED,
    KEYGUARD_SHOWN,
    KEYGUARD_HIDDEN,
    SCREEN_NON_INTERACTIVE,
    SCREEN_INTERACTIVE
}

data class ObservedUsageEvent(
    val eventTimeWallMs: Long,
    val kind: UsageEventKind,
    val packageName: String? = null
)

/**
 * 纯 JVM 多源前台包名融合追踪器（P0 解决 HyperOS/MIUI UsageEvents 延迟漏事件与锁屏通知直开盲区）：
 * 1. UsageStatsManager 事件源：游标仅推进至实际观测到的最新事件时间戳（保留 2 秒重叠），绝不盲目推进到 nowMs；
 *    当前台未知时自动扩大至 60 秒 / 300 秒回溯找回前台应用，并防御系统挂钟回拨；
 * 2. GuardAccessibilityService 实时窗口源：严格过滤 Toast、SystemUI、android 系统框、输入法软键盘及本应用悬浮手势条，
 *    在 UsageEvents 延迟或锁屏推送直开瞬间秒级捕获真实前台应用；
 * 3. 本应用受控桌面显式生命周期源：KidsLauncherActivity.onResume 明确标记回到本应用，防止踢回后重复误触发拦截；
 *    onAppCardClicked 提供 4 秒短生命周期启动提示，弥合启动初期事件空白。
 */
class ForegroundPackageTracker {

    private var lastUsageEventWallMs: Long = 0L
    private var usageFgPkg: String? = null
    private var usageFgElapsedMs: Long = 0L
    private var recoveryDeepLookbackAttempted: Boolean = false

    private var a11yFgPkg: String? = null
    private var a11yFgElapsedMs: Long = 0L

    private var ownForegroundElapsedMs: Long = 0L

    private var launchHintPkg: String? = null
    private var launchHintElapsedMs: Long = 0L

    @Synchronized
    fun computeUsageQueryBeginMs(nowWallMs: Long): Long {
        if (lastUsageEventWallMs > nowWallMs + WALL_CLOCK_SKEW_TOLERANCE_MS) {
            lastUsageEventWallMs = 0L
        }
        val activeCursor = lastUsageEventWallMs
        if (usageFgPkg != null && activeCursor in (nowWallMs - ACTIVE_CURSOR_MAX_AGE_MS)..nowWallMs) {
            return (activeCursor - CURSOR_OVERLAP_MS).coerceAtLeast(0L)
        }
        val lookback = if (recoveryDeepLookbackAttempted) {
            DEEP_RECOVERY_LOOKBACK_MS
        } else {
            RECOVERY_LOOKBACK_MS
        }
        return (nowWallMs - lookback).coerceAtLeast(0L)
    }

    @Synchronized
    fun onUsageEventsBatch(
        events: List<ObservedUsageEvent>,
        nowWallMs: Long,
        nowElapsedMs: Long,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        ignoredPackages: Set<String> = DEFAULT_IGNORED_USAGE_PACKAGES
    ) {
        if (lastUsageEventWallMs > nowWallMs + WALL_CLOCK_SKEW_TOLERANCE_MS) {
            lastUsageEventWallMs = 0L
        }

        var maxSeenWallMs = lastUsageEventWallMs
        var latestResumedPkg: String? = null
        var latestResumedWallMs = Long.MIN_VALUE
        var latestClearWallMs = Long.MIN_VALUE
        var latestWakeWallMs = Long.MIN_VALUE

        for (ev in events) {
            if (ev.eventTimeWallMs > maxSeenWallMs) {
                maxSeenWallMs = ev.eventTimeWallMs
            }
            when (ev.kind) {
                UsageEventKind.ACTIVITY_RESUMED -> {
                    val pkg = ev.packageName?.trim().orEmpty()
                    if (pkg.isNotEmpty() && pkg !in ignoredPackages && ev.eventTimeWallMs >= latestResumedWallMs) {
                        latestResumedPkg = pkg
                        latestResumedWallMs = ev.eventTimeWallMs
                    }
                }
                UsageEventKind.KEYGUARD_SHOWN,
                UsageEventKind.SCREEN_NON_INTERACTIVE -> {
                    if (ev.eventTimeWallMs >= latestClearWallMs) {
                        latestClearWallMs = ev.eventTimeWallMs
                    }
                }
                UsageEventKind.KEYGUARD_HIDDEN,
                UsageEventKind.SCREEN_INTERACTIVE -> {
                    if (ev.eventTimeWallMs >= latestWakeWallMs) {
                        latestWakeWallMs = ev.eventTimeWallMs
                    }
                }
            }
        }

        // 游标仅推进至真实观测到的最大事件时间，不盲目推进到 nowWallMs
        if (maxSeenWallMs > lastUsageEventWallMs) {
            lastUsageEventWallMs = maxSeenWallMs
        }

        val unlockedAndInteractive = isInteractive && !isKeyguardLocked
        val hasValidResume = latestResumedPkg != null && (
            latestResumedWallMs >= latestClearWallMs ||
                (unlockedAndInteractive && latestWakeWallMs >= latestClearWallMs)
            )

        if (hasValidResume) {
            usageFgPkg = latestResumedPkg
            val ageMs = (nowWallMs - latestResumedWallMs).coerceIn(0L, DEEP_RECOVERY_LOOKBACK_MS)
            usageFgElapsedMs = (nowElapsedMs - ageMs).coerceAtLeast(1L)
            recoveryDeepLookbackAttempted = false
        } else if (latestClearWallMs > Long.MIN_VALUE && (!isInteractive || isKeyguardLocked)) {
            usageFgPkg = null
            usageFgElapsedMs = nowElapsedMs
            recoveryDeepLookbackAttempted = false
        } else if (usageFgPkg == null) {
            recoveryDeepLookbackAttempted = true
        }
    }

    @Synchronized
    fun onAccessibilityWindowChanged(
        pkg: String?,
        className: String?,
        ownPackage: String,
        activeImePkg: String?,
        isImeSystemOrNoLauncher: Boolean,
        nowElapsedMs: Long,
        isInputMethodWindow: Boolean = false,
        isRegisteredActivity: Boolean? = null
    ): Boolean {
        val cleanPkg = pkg?.trim().orEmpty()
        if (cleanPkg.isEmpty()) return false
        if (isTransientAccessibilityWindow(
                pkg = cleanPkg,
                className = className,
                ownPackage = ownPackage,
                activeImePkg = activeImePkg,
                isImeSystemOrNoLauncher = isImeSystemOrNoLauncher,
                isInputMethodWindow = isInputMethodWindow,
                isRegisteredActivity = isRegisteredActivity
            )
        ) {
            return false
        }
        a11yFgPkg = cleanPkg
        a11yFgElapsedMs = nowElapsedMs
        return true
    }

    @Synchronized
    fun onLauncherAppLaunched(pkg: String?, nowElapsedMs: Long) {
        val cleanPkg = pkg?.trim().orEmpty()
        if (cleanPkg.isEmpty()) return
        launchHintPkg = cleanPkg
        launchHintElapsedMs = nowElapsedMs
    }

    @Synchronized
    fun onOwnLauncherResumed(nowElapsedMs: Long) {
        launchHintPkg = null
        launchHintElapsedMs = 0L
        ownForegroundElapsedMs = nowElapsedMs
    }

    @Synchronized
    fun onScreenOff() {
        usageFgPkg = null
        usageFgElapsedMs = 0L
        a11yFgPkg = null
        a11yFgElapsedMs = 0L
        launchHintPkg = null
        launchHintElapsedMs = 0L
        recoveryDeepLookbackAttempted = false
    }

    @Synchronized
    fun resolveCurrentForeground(
        ownPackage: String,
        nowElapsedMs: Long,
        isInteractive: Boolean,
        isKeyguardLocked: Boolean
    ): String? {
        if (!isInteractive) return null

        var bestPkg: String? = null
        var bestTs: Long = 0L

        // 1. UsageStatsManager 权威事件源
        val uPkg = usageFgPkg
        if (uPkg != null && usageFgElapsedMs > bestTs) {
            bestPkg = uPkg
            bestTs = usageFgElapsedMs
        }

        // 2. GuardAccessibilityService 实时窗口源（时间戳严格更新时立即补位）
        val aPkg = a11yFgPkg
        if (aPkg != null && a11yFgElapsedMs > bestTs) {
            bestPkg = aPkg
            bestTs = a11yFgElapsedMs
        }

        // 3. 受控桌面显式 onResume 信号（防止刚踢回桌面时旧 UsageEvents 触发重复拦截）
        if (ownForegroundElapsedMs > bestTs) {
            bestPkg = ownPackage
            bestTs = ownForegroundElapsedMs
        }

        // 4. 桌面点击启动应用的 4 秒短时提示（仅在未锁屏且尚无更新事件覆盖时生效）
        val hPkg = launchHintPkg
        if (!isKeyguardLocked &&
            hPkg != null &&
            launchHintElapsedMs > 0L &&
            (nowElapsedMs - launchHintElapsedMs) in 0L..LAUNCH_HINT_TTL_MS &&
            launchHintElapsedMs > bestTs
        ) {
            bestPkg = hPkg
        }

        return bestPkg
    }

    @Synchronized
    fun lastObservedUsageEventWallMs(): Long = lastUsageEventWallMs

    companion object {
        const val CURSOR_OVERLAP_MS: Long = 2_000L
        const val ACTIVE_CURSOR_MAX_AGE_MS: Long = 30_000L
        const val RECOVERY_LOOKBACK_MS: Long = 60_000L
        const val DEEP_RECOVERY_LOOKBACK_MS: Long = 300_000L
        const val LAUNCH_HINT_TTL_MS: Long = 4_000L
        const val WALL_CLOCK_SKEW_TOLERANCE_MS: Long = 5_000L

        val DEFAULT_IGNORED_USAGE_PACKAGES: Set<String> = setOf(
            "android",
            "com.android.systemui",
            "miui.systemui.plugin",
            "com.miui.securityinputmethod",
            "com.miui.screenshot"
        )

        /** 展示层分钟数四舍五入（避免 1分55秒 被整除截断为 1分） */
        fun toRoundedUsageMinutes(seconds: Int): Int {
            val safe = seconds.coerceAtLeast(0)
            return (safe + 30) / 60
        }

        /**
         * 过滤瞬态系统/悬浮窗口，避免误将 Toast、音量条、通知栏、软键盘或本应用边缘手势条当成前台应用切换。
         */
        fun isTransientAccessibilityWindow(
            pkg: String,
            className: String?,
            ownPackage: String,
            activeImePkg: String?,
            isImeSystemOrNoLauncher: Boolean,
            isInputMethodWindow: Boolean = false,
            isRegisteredActivity: Boolean? = null
        ): Boolean {
            val cleanPkg = pkg.trim()
            if (cleanPkg.isEmpty()) return true
            if (isInputMethodWindow) return true
            if (cleanPkg == "android" || cleanPkg == "com.android.systemui") return true

            val cls = className?.trim().orEmpty()
            if (cls.contains("Toast", ignoreCase = true)) return true

            // 本应用仅认可真实 Activity 窗口，忽略 EdgeGestureOverlayManager 等无障碍悬浮条或系统弹窗
            if (cleanPkg == ownPackage) {
                if (cls.isEmpty() || !cls.endsWith("Activity")) {
                    return true
                }
            }

            // 忽略软键盘与输入法悬浮窗（带独立桌面入口的第三方默认输入法如豆包输入法，仅放行其真实注册的独立 Activity）
            if (!activeImePkg.isNullOrBlank() && cleanPkg == activeImePkg) {
                if (isImeSystemOrNoLauncher) return true
                if (isRegisteredActivity == false) return true
                if (isRegisteredActivity == null && isLikelyTransientImeClassName(cls)) return true
            }
            return false
        }

        internal fun isLikelyTransientImeClassName(className: String): Boolean {
            if (className.isEmpty()) return true
            val lower = className.lowercase()
            if (lower.contains("softinput") ||
                lower.contains("inputmethod") ||
                lower.contains("keyboard") ||
                lower.contains("popupwindow") ||
                lower.contains("toast")
            ) {
                return true
            }
            if ((lower.startsWith("android.widget.") ||
                    lower.startsWith("android.view.") ||
                    lower.startsWith("android.inputmethodservice.") ||
                    lower.startsWith("androidx.")) &&
                !lower.endsWith("activity")
            ) {
                return true
            }
            return false
        }
    }
}
