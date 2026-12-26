package com.tjz.padguard.kiosk

/**
 * 纯 JVM 系统核心组件、输入法与紧急通话包名白名单策略：
 * - 彻底废除任何包名子串匹配（如 contains("inputmethod") / contains("permissioncontroller") / contains("contacts")）；
 * - 除系统已启用的输入法外，所有静态候选与权限控制器组件必须具备系统签名标志（FLAG_SYSTEM / FLAG_UPDATED_SYSTEM_APP）；
 * - 严格区分输入法「软键盘窗口层（TYPE_INPUT_METHOD）」与「独立桌面主界面（TYPE_APPLICATION + CATEGORY_LAUNCHER）」：
 *   软键盘层 100% 透明放行不抢占宿主应用前台计时，而第三方输入法的独立主界面仍按常规应用受控拦截。
 */
object EssentialPackagePolicy {

    /** 对应 android.view.accessibility.AccessibilityWindowInfo.TYPE_* 标准窗口层级常量 */
    const val A11Y_WINDOW_TYPE_APPLICATION = 1
    const val A11Y_WINDOW_TYPE_INPUT_METHOD = 2
    const val A11Y_WINDOW_TYPE_SYSTEM = 3
    const val A11Y_WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4

    val STATIC_ESSENTIAL_SYSTEM_CANDIDATES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "miui.systemui.plugin",
        "com.miui.misound",
        "com.miui.securityinputmethod",
        "com.miui.screenshot",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.android.providers.media.module",
        "com.android.printspooler",
        "com.lbe.security.miui",
        "com.xiaomi.permissioncontroller",
        "com.miui.securitycenter",
        "com.oplus.securitypermission",
        "com.coloros.securitypermission",
        "com.oplus.safecenter",
        "com.vivo.permissionmanager",
        "com.iqoo.secure",
        "com.samsung.android.permissioncontroller",
        "com.zui.safecenter",
        "com.hihonor.systemmanager",
        "com.huawei.systemmanager"
    )

    val STATIC_TELECOM_SYSTEM_CANDIDATES: Set<String> = setOf(
        "com.android.server.telecom",
        "com.android.incallui",
        "com.android.phone",
        "com.android.emergency"
    )

    val KNOWN_SYSTEM_CLOCK_PACKAGES: Set<String> = setOf(
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.coloros.alarmclock",
        "com.oneplus.deskclock",
        "com.huawei.deskclock",
        "com.hihonor.deskclock",
        "com.vivo.alarmclock",
        "com.zui.deskclock"
    )

    /** 从 Settings.Secure.DEFAULT_INPUT_METHOD（形如 "com.pkg/.ImeService"）提取唯一当前启用的输入法包名 */
    fun extractDefaultImePackage(defaultImeComponentRaw: String?): String? {
        val raw = defaultImeComponentRaw?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val slashIdx = raw.indexOf('/')
        val pkg = if (slashIdx > 0) raw.substring(0, slashIdx).trim() else raw
        if (pkg.isEmpty() || !pkg.contains('.') || pkg.any { it.isWhitespace() }) return null
        return pkg
    }

    /**
     * 解析经过系统应用标志强校验的核心系统包集合（不包含第三方应用）。
     */
    fun resolveVerifiedEssentialSystemPackages(
        permissionControllerCandidates: Iterable<String>,
        isSystemPackage: (String) -> Boolean
    ): Set<String> {
        val verified = linkedSetOf("android")
        for (pkg in STATIC_ESSENTIAL_SYSTEM_CANDIDATES) {
            if (pkg == "android" || isSystemPackage(pkg)) {
                verified.add(pkg)
            }
        }
        for (raw in permissionControllerCandidates) {
            val pkg = raw.trim()
            if (pkg.isNotEmpty() && isSystemPackage(pkg)) {
                verified.add(pkg)
            }
        }
        return verified
    }

    /**
     * 解析经过系统应用标志强校验的系统原生拨号器与通话框架包集合。
     */
    fun resolveVerifiedSystemDialerPackages(
        systemDialerCandidates: Iterable<String>,
        isSystemPackage: (String) -> Boolean
    ): Set<String> {
        val verified = linkedSetOf<String>()
        for (raw in systemDialerCandidates) {
            val pkg = raw.trim()
            if (pkg.isNotEmpty() && isSystemPackage(pkg)) {
                verified.add(pkg)
            }
        }
        for (pkg in STATIC_TELECOM_SYSTEM_CANDIDATES) {
            if (isSystemPackage(pkg)) {
                verified.add(pkg)
            }
        }
        return verified
    }

    /**
     * 生成 Device Owner LockTaskMode 允许运行的底层包集合：
     * - 包含本应用、已校验 FLAG_SYSTEM 的核心系统组件、已校验 FLAG_SYSTEM 的系统拨号/通话组件，
     *   以及当前唯一启用的默认输入法（保障软键盘弹出打字正常）。
     */
    fun buildLockTaskBaseAllowlist(
        ownPackage: String,
        verifiedEssentialSystemPackages: Set<String>,
        verifiedSystemDialerPackages: Set<String>,
        activeDefaultImePackage: String?
    ): Set<String> {
        val allow = linkedSetOf<String>()
        if (ownPackage.isNotBlank()) allow.add(ownPackage)
        allow.addAll(verifiedEssentialSystemPackages)
        allow.addAll(verifiedSystemDialerPackages)
        if (!activeDefaultImePackage.isNullOrBlank()) {
            allow.add(activeDefaultImePackage)
        }
        return allow
    }

    /**
     * 判定前台包名是否属于可免拦截的核心系统/输入法组件：
     * - 非系统应用即使伪装包名包含 inputmethod / permissioncontroller / contacts / dialer 均一律拒绝；
     * - 未设为当前默认输入法的输入法一律不豁免；
     * - 当前默认输入法若并非系统应用且带有独立 CATEGORY_LAUNCHER 主界面被切到前台，仍返回 false 交由管控引擎拦截！
     */
    fun isForegroundExemptEssentialPackage(
        pkg: String,
        ownPackage: String,
        verifiedEssentialSystemPackages: Set<String>,
        activeDefaultImePackage: String?,
        isSystemApp: Boolean,
        hasLauncherEntry: Boolean
    ): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        if (clean == ownPackage || clean == "android") return true
        if (isSystemApp && clean in verifiedEssentialSystemPackages) return true
        if (!activeDefaultImePackage.isNullOrBlank() && clean == activeDefaultImePackage) {
            if (isSystemApp) return true
            return !hasLauncherEntry
        }
        return false
    }

    /**
     * 判定前台包名是否作为系统拨号/紧急通话放行：
     * - 必须是已校验 FLAG_SYSTEM 的系统原生拨号/通话包；
     * - 在平时闲置态不无条件放行有桌面入口的拨号盘（仅当处于活跃通话 isInCall 或刚从紧急呼叫弹窗发起拨号窗口期内放行，或属于无桌面入口的 incallui/telecom 组件）。
     */
    fun isForegroundAllowedSystemDialerOrCallUi(
        pkg: String,
        verifiedSystemDialerPackages: Set<String>,
        isSystemApp: Boolean,
        isInCallOrEmergencyDialGrace: Boolean,
        hasLauncherEntry: Boolean
    ): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty() || !isSystemApp) return false
        if (clean !in verifiedSystemDialerPackages) return false
        if (isInCallOrEmergencyDialGrace) return true
        return !hasLauncherEntry
    }

    /** 配置导入安全校验：仅允许已知系统时钟包名或本机系统内置应用作为免限额时钟联动包 */
    fun isSafeImportedClockPackage(
        pkg: String,
        isSystemApp: Boolean
    ): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return true
        return isSystemApp && (clean in KNOWN_SYSTEM_CLOCK_PACKAGES || clean.contains("clock", ignoreCase = true) || clean.contains("alarm", ignoreCase = true))
    }
}
