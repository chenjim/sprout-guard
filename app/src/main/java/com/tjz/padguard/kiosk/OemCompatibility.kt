package com.tjz.padguard.kiosk

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.tjz.padguard.security.ParentAuthSessionManager

/**
 * 全品牌 Android 厂商兼容适配层（VULN-04 / VULN-05 加固版）：
 * - 彻底移除所有包名子串模糊匹配（如 inputmethod / permissioncontroller / contacts / dialer）；
 * - 所有系统核心组件与原生拨号器均强制校验 ApplicationInfo.FLAG_SYSTEM 或 FLAG_UPDATED_SYSTEM_APP；
 * - 精确识别已启用输入法的软键盘层与系统瞬态覆盖层，同时对非系统第三方输入法的独立桌面 Activity 保持管控拦截。
 */
object OemCompatibility {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedVerifiedEssentialSystemPkgs: Set<String>? = null

    @Volatile
    private var cachedVerifiedTransientSystemOverlayPkgs: Set<String>? = null

    @Volatile
    private var cachedVerifiedSystemDialerPkgs: Set<String>? = null

    @Volatile
    private var cachedSystemHomePkg: String? = null

    private val STATIC_SENSITIVE_SETTINGS = setOf(
        "com.android.settings",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.oplus.appdetail",
        "com.samsung.android.packageinstaller",
        "com.vivo.appinstaller"
    )

    fun isXiaomiFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    fun isTablet(context: Context): Boolean {
        return context.resources.configuration.smallestScreenWidthDp >= 600
    }

    fun isPhone(context: Context): Boolean = !isTablet(context)

    fun isDarkThemeActive(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    fun shouldKeepTransparentStatusBarOnLauncher(context: Context): Boolean = isPhone(context)

    fun applyCutoutMode(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val lp = activity.window.attributes
                if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                    lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    activity.window.attributes = lp
                }
            }
        }
    }

    /**
     * 适配小米 MIUI 12 / 12.5（如 MIX 2S Android 10）浅色背景深色状态栏文字与图标：
     * MIUI 除标准 SYSTEM_UI_FLAG_LIGHT_STATUS_BAR 外还依赖私有 EXTRA_FLAG_STATUS_BAR_DARK_MODE，
     * 缺失时状态栏时间与电池图标可能渲染为纯白色而在 #F2F2F7 浅灰背景上“隐身”。
     */
    private fun applyMiuiLightStatusBarIcons(window: android.view.Window, darkIcons: Boolean) {
        if (!isXiaomiFamily()) return
        runCatching {
            val lpClass = Class.forName("android.view.MiuiWindowManager\$LayoutParams")
            val field = lpClass.getField("EXTRA_FLAG_STATUS_BAR_DARK_MODE")
            val darkModeFlag = field.getInt(lpClass)
            val setExtraFlags = window.javaClass.getMethod(
                "setExtraFlags",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            setExtraFlags.invoke(window, if (darkIcons) darkModeFlag else 0, darkModeFlag)
        }
    }

    @Suppress("DEPRECATION")
    private fun ensureLegacySystemBarFlags(window: android.view.Window, darkIcons: Boolean) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            var vis = window.decorView.systemUiVisibility
            // 清除可能触发 MIUI 12 顶栏时间/电量被连带收起的沉浸隐藏标志
            vis = vis and View.SYSTEM_UI_FLAG_FULLSCREEN.inv()
            vis = vis and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION.inv()
            vis = vis and View.SYSTEM_UI_FLAG_IMMERSIVE.inv()
            vis = vis and View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY.inv()
            vis = vis or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            vis = if (darkIcons) {
                vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            } else {
                vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vis = if (darkIcons) {
                    vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                } else {
                    vis and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                }
            }
            window.decorView.systemUiVisibility = vis
        }
    }

    private fun resolveFallbackStatusBarHeightPx(context: Context): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
    }

    fun applyLauncherWindowPolicy(activity: Activity, hideNavBar: Boolean) {
        runCatching {
            val window = activity.window
            applyCutoutMode(activity)
            val useDarkStatusIcons = !isDarkThemeActive(activity)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            if (shouldKeepTransparentStatusBarOnLauncher(activity)) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                @Suppress("DEPRECATION")
                window.statusBarColor = Color.TRANSPARENT
                @Suppress("DEPRECATION")
                window.navigationBarColor = Color.TRANSPARENT
                controller.show(WindowInsetsCompat.Type.statusBars())
                controller.isAppearanceLightStatusBars = useDarkStatusIcons
                controller.isAppearanceLightNavigationBars = useDarkStatusIcons
                // 小米/MIUI 手机已由 force_fsg_nav_bar=1 系统级隐藏三键；在 Android 10 (MIX 2S MIUI 12) 上再调
                // hide(navigationBars()) 会注入 IMMERSIVE_STICKY 导致顶部状态栏时间与电量图标被连带隐藏
                if (hideNavBar && !(isXiaomiFamily() && Build.VERSION.SDK_INT < Build.VERSION_CODES.R)) {
                    controller.hide(WindowInsetsCompat.Type.navigationBars())
                } else if (!hideNavBar) {
                    controller.show(WindowInsetsCompat.Type.navigationBars())
                }
                ensureLegacySystemBarFlags(window, darkIcons = useDarkStatusIcons)
                applyMiuiLightStatusBarIcons(window, darkIcons = useDarkStatusIcons)
            } else {
                WindowCompat.setDecorFitsSystemWindows(window, true)
                controller.isAppearanceLightStatusBars = useDarkStatusIcons
                controller.isAppearanceLightNavigationBars = useDarkStatusIcons
                applyMiuiLightStatusBarIcons(window, darkIcons = useDarkStatusIcons)
                if (hideNavBar) {
                    controller.hide(
                        WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
                    )
                } else {
                    controller.hide(WindowInsetsCompat.Type.statusBars())
                    controller.show(WindowInsetsCompat.Type.navigationBars())
                }
            }
        }
    }

    fun applyPageWindowPolicy(activity: Activity, rootView: View, applyBottomInset: Boolean = true) {
        applyCutoutMode(activity)
        if (!isPhone(activity)) return
        runCatching {
            val window = activity.window
            val useDarkStatusIcons = !isDarkThemeActive(activity)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.show(WindowInsetsCompat.Type.statusBars())
            controller.isAppearanceLightStatusBars = useDarkStatusIcons
            controller.isAppearanceLightNavigationBars = useDarkStatusIcons
            ensureLegacySystemBarFlags(window, darkIcons = useDarkStatusIcons)
            applyMiuiLightStatusBarIcons(window, darkIcons = useDarkStatusIcons)
            applySafeAreaPadding(rootView, applyTop = true, applyBottom = applyBottomInset)
        }
    }

    fun applySafeAreaPadding(
        view: View,
        applyTop: Boolean = true,
        applyBottom: Boolean = false
    ) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val resolvedTop = if (bars.top > 0) {
                bars.top
            } else if (isPhone(v.context)) {
                resolveFallbackStatusBarHeightPx(v.context)
            } else {
                0
            }
            val topAdd = if (applyTop) resolvedTop else 0
            val bottomAdd = if (applyBottom) bars.bottom else 0
            v.setPadding(baseLeft, baseTop + topAdd, baseRight, baseBottom + bottomAdd)
            windowInsets
        }
        ViewCompat.requestApplyInsets(view)
    }

    fun isSystemAppPackage(context: Context, pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        if (clean == "android") return true
        return runCatching {
            val ai = context.packageManager.getApplicationInfo(clean, 0)
            (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        }.getOrDefault(false)
    }

    fun resolveSystemHomeComponent(context: Context): ComponentName? {
        val pm = context.packageManager
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val candidates = runCatching {
            pm.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
            .mapNotNull { it.activityInfo }
            .filter {
                it.packageName != context.packageName &&
                    it.packageName != "com.android.settings"
            }

        val systemHome = candidates.firstOrNull { ai ->
            val flags = ai.applicationInfo?.flags ?: 0
            (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        } ?: candidates.firstOrNull()

        return systemHome?.let {
            cachedSystemHomePkg = it.packageName
            ComponentName(it.packageName, it.name)
        }
    }

    fun getSystemHomePackageName(context: Context): String? {
        cachedSystemHomePkg?.let { return it }
        return resolveSystemHomeComponent(context)?.packageName
    }

    fun isSystemHomePackage(context: Context, pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val home = getSystemHomePackageName(context)
        return (pkg == home || pkg == "com.miui.home") && isSystemAppPackage(context, pkg)
    }

    /** 严格校验 FLAG_SYSTEM 的系统基础权限控制器与核心模块集合（不含输入法与拨号器） */
    fun getVerifiedEssentialSystemPackages(context: Context): Set<String> {
        cachedVerifiedEssentialSystemPkgs?.let { return it }
        val pm = context.packageManager
        val permControllerCandidates = linkedSetOf<String>()
        runCatching {
            val permIntent = Intent("android.content.pm.action.REQUEST_PERMISSIONS")
            pm.queryIntentActivities(permIntent, PackageManager.MATCH_SYSTEM_ONLY)
                .forEach { ri -> ri.activityInfo?.packageName?.let { permControllerCandidates.add(it) } }
        }
        val verified = EssentialPackagePolicy.resolveVerifiedEssentialSystemPackages(
            permissionControllerCandidates = permControllerCandidates,
            isSystemPackage = { p -> isSystemAppPackage(context, p) }
        )
        cachedVerifiedEssentialSystemPkgs = verified
        return verified
    }

    /**
     * 获取无独立桌面入口、经过 FLAG_SYSTEM 强校验的系统瞬态覆盖层包名集合
     *（如 miui.systemui.plugin、com.miui.securityinputmethod、com.miui.screenshot、权限框等），
     * 供 ForegroundPackageTracker 在 UsageEvents 与无障碍窗口采样中透明跳过，杜绝打断宿主应用计时。
     */
    fun getVerifiedTransientSystemOverlayPackages(context: Context): Set<String> {
        cachedVerifiedTransientSystemOverlayPkgs?.let { return it }
        val essentials = getVerifiedEssentialSystemPackages(context)
        val pm = context.packageManager
        val overlays = linkedSetOf("android", "com.android.systemui")
        for (pkg in essentials) {
            if (pkg == "android" || pkg == "com.android.systemui") continue
            val hasLauncher = runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            val isSys = isSystemAppPackage(context, pkg)
            if (EssentialPackagePolicy.isVerifiedTransientSystemOverlayPackage(
                    pkg = pkg,
                    ownPackage = context.packageName,
                    verifiedEssentialSystemPackages = essentials,
                    isSystemApp = isSys,
                    hasLauncherEntry = hasLauncher
                )
            ) {
                overlays.add(pkg)
            }
        }
        cachedVerifiedTransientSystemOverlayPkgs = overlays
        return overlays
    }

    fun isVerifiedTransientSystemOverlay(context: Context, pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        return clean in getVerifiedTransientSystemOverlayPackages(context)
    }

    /**
     * VULN-04：解析系统原生拨号器与 Telecom 通话组件（强制 MATCH_SYSTEM_ONLY + FLAG_SYSTEM 校验），
     * 确保整机停用态与 LockTask 下 110/120/亲情号能够正常呼出。
     */
    fun resolveSystemDialerAndTelecomPackages(context: Context): Set<String> {
        cachedVerifiedSystemDialerPkgs?.let { return it }
        val pm = context.packageManager
        val dialCandidates = linkedSetOf<String>()
        runCatching {
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:112"))
            pm.queryIntentActivities(dialIntent, PackageManager.MATCH_SYSTEM_ONLY)
                .forEach { ri -> ri.activityInfo?.packageName?.let { dialCandidates.add(it) } }
        }
        val verified = EssentialPackagePolicy.resolveVerifiedSystemDialerPackages(
            systemDialerCandidates = dialCandidates,
            isSystemPackage = { p -> isSystemAppPackage(context, p) }
        )
        cachedVerifiedSystemDialerPkgs = verified
        return verified
    }

    /** 提取当前唯一默认输入法包名 */
    fun resolveActiveDefaultImePackage(context: Context): String? {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull()
        val compPkg = runCatching {
            raw?.let { ComponentName.unflattenFromString(it)?.packageName }
        }.getOrNull() ?: EssentialPackagePolicy.extractDefaultImePackage(raw)
        return compPkg?.takeIf { it.isNotBlank() && it != context.packageName }
    }

    /** 提取系统设置中当前已启用的全部输入法包名（含默认输入法与 MIUI 密码安全键盘） */
    fun resolveEnabledImePackages(context: Context): Set<String> {
        val enabledList = runCatching {
            context.getSystemService(InputMethodManager::class.java)
                ?.enabledInputMethodList
                ?.mapNotNull { it.packageName }
                .orEmpty()
        }.getOrDefault(emptyList())
        val rawDefault = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull()
        return EssentialPackagePolicy.extractEnabledImePackages(
            enabledImeComponentsOrPackages = enabledList,
            defaultImeComponentRaw = rawDefault,
            ownPackage = context.packageName
        )
    }

    /** 查询指定包名注册的 CATEGORY_LAUNCHER 桌面入口 Activity 类名集合（用于区分输入法软键盘与独立主界面） */
    fun resolveLauncherActivityClassNames(context: Context, pkg: String): Set<String> {
        val clean = pkg.trim()
        if (clean.isEmpty()) return emptySet()
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(clean)
            context.packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
                .toSet()
        }.getOrDefault(emptySet())
    }

    /** 供 KioskController.setLockTaskPackages 使用的基础白名单（含系统核心、系统拨号与已启用输入法） */
    fun getLockTaskBaseAllowlist(context: Context): Set<String> {
        return EssentialPackagePolicy.buildLockTaskBaseAllowlist(
            ownPackage = context.packageName,
            verifiedEssentialSystemPackages = getVerifiedEssentialSystemPackages(context),
            verifiedSystemDialerPackages = resolveSystemDialerAndTelecomPackages(context),
            activeDefaultImePackage = resolveActiveDefaultImePackage(context),
            enabledImePackages = resolveEnabledImePackages(context)
        )
    }

    /**
     * 前台 Activity 豁免检查（供 UsageMonitorService 与 GuardAccessibilityService 统一调用）：
     * - 非系统应用伪造包名一律返回 false；
     * - 非系统第三方默认输入法若具备独立桌面主界面（CATEGORY_LAUNCHER）被主动打开到前台，返回 false 予以拦截。
     */
    fun isForegroundExemptEssentialPackage(context: Context, pkg: String): Boolean {
        val isSys = isSystemAppPackage(context, pkg)
        val hasLauncher = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
        return EssentialPackagePolicy.isForegroundExemptEssentialPackage(
            pkg = pkg,
            ownPackage = context.packageName,
            verifiedEssentialSystemPackages = getVerifiedEssentialSystemPackages(context),
            activeDefaultImePackage = resolveActiveDefaultImePackage(context),
            isSystemApp = isSys,
            hasLauncherEntry = hasLauncher
        )
    }

    /** 判断系统当前是否正处于活跃电话通话或紧急呼叫拨号宽限窗口期（支持锁屏紧急呼叫保护） */
    fun isInActiveSystemCallOrEmergencyGrace(context: Context, nowElapsedMs: Long): Boolean {
        val inSystemCall = runCatching {
            @Suppress("MissingPermission")
            context.getSystemService(TelecomManager::class.java)?.isInCall == true
        }.getOrDefault(false)
        if (inSystemCall) return true
        return ParentAuthSessionManager.global.isEmergencyDialGraceActive(nowElapsedMs)
    }

    /**
     * 判断当前前台是否为允许通行的系统紧急呼叫/活跃通话界面：
     * - 仅限经过 FLAG_SYSTEM 校验的系统原生拨号/通话组件；
     * - 具有桌面入口的拨号盘仅在处于通话中（TelecomManager.isInCall）或刚从紧急呼叫入口发起拨号窗口期内放行，防日常逃逸。
     */
    fun isActiveCallOrEmergencyDialAllowed(
        context: Context,
        pkg: String,
        nowElapsedMs: Long
    ): Boolean {
        val dialerPkgs = resolveSystemDialerAndTelecomPackages(context)
        if (pkg !in dialerPkgs) return false
        val isSys = isSystemAppPackage(context, pkg)
        if (!isSys) return false
        val inCallOrDialGrace = isInActiveSystemCallOrEmergencyGrace(context, nowElapsedMs)
        val hasLauncher = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
        return EssentialPackagePolicy.isForegroundAllowedSystemDialerOrCallUi(
            pkg = pkg,
            verifiedSystemDialerPackages = dialerPkgs,
            isSystemApp = isSys,
            isInCallOrEmergencyDialGrace = inCallOrDialGrace,
            hasLauncherEntry = hasLauncher
        )
    }

    fun isSensitiveSettingsOrInstaller(context: Context, pkg: String): Boolean {
        if (pkg in STATIC_SENSITIVE_SETTINGS) return true
        val settingsPkg = runCatching {
            context.packageManager.resolveActivity(
                Intent(Settings.ACTION_SETTINGS),
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        }.getOrNull()
        return settingsPkg != null && pkg == settingsPkg
    }

    val KNOWN_CLOCK_PACKAGES: List<String> = EssentialPackagePolicy.KNOWN_SYSTEM_CLOCK_PACKAGES.toList()

    /** 动态解析各品牌系统的默认时钟 App（仅限系统内置时钟，防第三方伪装） */
    fun resolveDefaultClockPackage(context: Context): String? {
        val pm = context.packageManager
        val probeActions = listOf(
            AlarmClock.ACTION_SHOW_ALARMS,
            AlarmClock.ACTION_SHOW_TIMERS,
            AlarmClock.ACTION_SET_ALARM
        )
        for (action in probeActions) {
            val resolved = runCatching {
                pm.resolveActivity(Intent(action), PackageManager.MATCH_SYSTEM_ONLY)
                    ?.activityInfo?.packageName
            }.getOrNull()
            if (!resolved.isNullOrBlank() &&
                resolved != context.packageName &&
                resolved != "android" &&
                isSystemAppPackage(context, resolved) &&
                pm.getLaunchIntentForPackage(resolved) != null
            ) {
                return resolved
            }
        }
        for (pkg in KNOWN_CLOCK_PACKAGES) {
            if (isSystemAppPackage(context, pkg) && pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg
            }
        }
        return null
    }

    fun applyXiaomiNavigationBarIfApplicable(context: Context, hideButtons: Boolean) {
        if (!isXiaomiFamily()) return
        val targetVal = if (hideButtons) 1 else 0
        val appCtx = context.applicationContext
        val applyNow = Runnable {
            runCatching {
                val cur = Settings.Global.getInt(appCtx.contentResolver, "force_fsg_nav_bar", -1)
                if (cur != targetVal) {
                    Settings.Global.putInt(appCtx.contentResolver, "force_fsg_nav_bar", targetVal)
                }
            }
        }
        applyNow.run()
        mainHandler.postDelayed(applyNow, 350L)
    }
}
