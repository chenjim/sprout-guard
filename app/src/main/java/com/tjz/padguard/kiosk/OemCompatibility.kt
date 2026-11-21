package com.tjz.padguard.kiosk

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 全品牌 Android 厂商兼容适配层（OEM Adapter）：
 * - 动态解析当前设备的系统桌面、权限控制器、输入法与设置包名，彻底解耦对小米 MIUI/HyperOS 的硬编码依赖；
 * - 仅在小米/红米/POCO 设备上写入私有导航键值 force_fsg_nav_bar，不影响联想 ZUI、三星 One UI、OPPO ColorOS、vivo OriginOS 及原生 Android。
 */
object OemCompatibility {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedEssentialPackages: Set<String>? = null

    @Volatile
    private var cachedSystemHomePkg: String? = null

    private val STATIC_ESSENTIAL_FALLBACKS = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.documentsui",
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

    /**
     * 挖孔屏 / 刘海屏与状态栏兼容策略（方案 A）：
     * - 手机端（< sw600dp）：启用 SHORT_EDGES + Edge-to-Edge 透明状态栏（深色图标），
     *   彻底消除小米 HyperOS / MIUI 等挖孔屏手机在全屏模式下的顶部纯黑边；锁定态下配合 Device Owner 禁拉状态栏防破解。
     * - 平板端（>= sw600dp）：完整保留原有全屏隐藏状态栏行为，不影响 iPad 风格平板排版。
     */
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

    /** 统一处理儿童桌面窗口显示策略（手机端透明状态栏 + 挖孔融合；平板端保持原有沉浸隐藏） */
    fun applyLauncherWindowPolicy(activity: Activity, hideNavBar: Boolean) {
        runCatching {
            val window = activity.window
            applyCutoutMode(activity)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

            if (shouldKeepTransparentStatusBarOnLauncher(activity)) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                @Suppress("DEPRECATION")
                window.statusBarColor = Color.TRANSPARENT
                @Suppress("DEPRECATION")
                window.navigationBarColor = Color.TRANSPARENT
                controller.isAppearanceLightStatusBars = true
                controller.isAppearanceLightNavigationBars = true
                controller.show(WindowInsetsCompat.Type.statusBars())
                if (hideNavBar) {
                    controller.hide(WindowInsetsCompat.Type.navigationBars())
                } else {
                    controller.show(WindowInsetsCompat.Type.navigationBars())
                }
            } else {
                WindowCompat.setDecorFitsSystemWindows(window, true)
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

    /** 统一处理手机端各子页面（家长设置 / 使用报告 / 拦截 / 刷脸 / 急救页）的 Edge-to-Edge 与挖孔安全区 */
    fun applyPageWindowPolicy(activity: Activity, rootView: View, applyBottomInset: Boolean = true) {
        applyCutoutMode(activity)
        if (!isPhone(activity)) return
        runCatching {
            val window = activity.window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightStatusBars = true
            controller.isAppearanceLightNavigationBars = true
            applySafeAreaPadding(rootView, applyTop = true, applyBottom = applyBottomInset)
        }
    }

    /** 动态为视图叠加系统状态栏/挖孔区与底部手势条安全内边距（自动记录初始 padding，防重复叠加） */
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
            val topAdd = if (applyTop) bars.top else 0
            val bottomAdd = if (applyBottom) bars.bottom else 0
            v.setPadding(baseLeft, baseTop + topAdd, baseRight, baseBottom + bottomAdd)
            windowInsets
        }
        ViewCompat.requestApplyInsets(view)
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
            (flags and ApplicationInfo.FLAG_SYSTEM) != 0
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
        return pkg == home || pkg == "com.miui.home"
    }

    fun getEssentialSystemPackages(context: Context): Set<String> {
        cachedEssentialPackages?.let { return it }

        val result = linkedSetOf<String>()
        result.addAll(STATIC_ESSENTIAL_FALLBACKS)

        val pm = context.packageManager
        runCatching {
            val permIntent = Intent("android.content.pm.action.REQUEST_PERMISSIONS")
            pm.queryIntentActivities(permIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .forEach { it.activityInfo?.packageName?.let { p -> result.add(p) } }
        }

        runCatching {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.enabledInputMethodList?.forEach { result.add(it.packageName) }
            imm?.inputMethodList?.forEach { result.add(it.packageName) }
        }

        cachedEssentialPackages = result
        return result
    }

    fun isEssentialSystemPackage(context: Context, pkg: String): Boolean {
        if (pkg in getEssentialSystemPackages(context)) return true
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") ||
            lower.contains("permissioncontroller") ||
            lower.contains("printspooler")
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

    private val KNOWN_CLOCK_PACKAGES = listOf(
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

    /** 动态解析各品牌系统的默认时钟 App（小米/谷歌/三星/OPPO/华为/vivo/联想等通用） */
    fun resolveDefaultClockPackage(context: Context): String? {
        val pm = context.packageManager
        val probeActions = listOf(
            AlarmClock.ACTION_SHOW_ALARMS,
            AlarmClock.ACTION_SHOW_TIMERS,
            AlarmClock.ACTION_SET_ALARM
        )
        for (action in probeActions) {
            val resolved = runCatching {
                pm.resolveActivity(Intent(action), PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName
            }.getOrNull()
            if (!resolved.isNullOrBlank() &&
                resolved != context.packageName &&
                resolved != "android" &&
                pm.getLaunchIntentForPackage(resolved) != null
            ) {
                return resolved
            }
        }
        for (pkg in KNOWN_CLOCK_PACKAGES) {
            if (pm.getLaunchIntentForPackage(pkg) != null) {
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
