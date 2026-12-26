package com.tjz.padguard.kiosk

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.tjz.padguard.admin.GuardDeviceAdminReceiver
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.engine.CompanionDependencyPolicy
import com.tjz.padguard.engine.KioskEnforcementPolicy
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.AppRule
import com.tjz.padguard.policy.GuardMode
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.service.GuardAccessibilityService
import com.tjz.padguard.ui.KidsLauncherActivity
import java.time.LocalDate
import java.time.LocalTime

object KioskController {

    enum class ProtectionTier {
        /** 未开启使用情况权限，或既未激活企业锁定也未开启无障碍守护 */
        NOT_READY,
        /** 轻量辅助守护：使用情况权限 + 无障碍服务（免电脑，控时/拦未开放应用与设置，但不防卸载与禁下拉） */
        LIGHTWEIGHT_ACCESSIBILITY,
        /** 企业级强力锁定：Device Owner + 使用情况权限（硬件级防退、防卸载、禁下拉、系统挂起与静默升级） */
        ENTERPRISE_STRONG
    }

    fun isParentExemptNow(): Boolean =
        ParentAuthSessionManager.global.isParentExemptNow(SystemClock.elapsedRealtime())

    fun revokeParentSession() {
        ParentAuthSessionManager.global.revokeSession()
    }

    fun resolveProtectionTier(context: Context): ProtectionTier {
        val hasUsage = hasUsageStatsPermission(context)
        if (isDeviceOwner(context) && hasUsage) return ProtectionTier.ENTERPRISE_STRONG
        if (hasUsage && GuardAccessibilityService.isServiceConnected) {
            return ProtectionTier.LIGHTWEIGHT_ACCESSIBILITY
        }
        return ProtectionTier.NOT_READY
    }

    fun isDeviceOwner(context: Context): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    fun hasUsageStatsPermission(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun isDefaultHomeApp(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolveInfo = context.packageManager.resolveActivity(
            intent,
            PackageManager.MATCH_DEFAULT_ONLY
        )
        return resolveInfo?.activityInfo?.packageName == context.packageName
    }

    fun isInLockTaskMode(context: Context): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    fun syncEnforcementPolicies(context: Context) {
        val store = PolicyStore.get(context)
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        val admin = GuardDeviceAdminReceiver.getComponentName(context)
        val rules = store.getAllRules()
        val states = store.getAllStates()
        val mode = store.guardMode

        if (mode == GuardMode.TEMP_DESKTOP_UNLOCKED || mode == GuardMode.PERMANENT_UNLOCKED) {
            val allManaged = rules.keys.toTypedArray()
            if (allManaged.isNotEmpty()) {
                runCatching { dpm.setPackagesSuspended(admin, allManaged, false) }
            }
            runCatching {
                if (isDefaultHomeApp(context)) {
                    restoreSystemHomeRole(context, dpm, admin)
                }
                applyWindowAndKeyguardPolicy(dpm, admin, mode)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA)
            }
            GuardAccessibilityService.refreshOverlayState()
            restoreFullScreenGestureIfNeeded(context)
            return
        }

        // LOCKED：管控规则与桌面锁定生效
        val launcherComp = ComponentName(context, KidsLauncherActivity::class.java)
        runCatching {
            if (!isDefaultHomeApp(context)) {
                resolveSystemHomeComponent(context)?.let {
                    dpm.clearPackagePersistentPreferredActivities(admin, it.packageName)
                }
                dpm.addPersistentPreferredActivity(admin, homeIntentFilter(), launcherComp)
            }
            applyWindowAndKeyguardPolicy(dpm, admin, mode)
            dpm.setUninstallBlocked(admin, context.packageName, true)
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                android.Manifest.permission.CAMERA,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                dpm.setPermissionGrantState(
                    admin,
                    context.packageName,
                    android.Manifest.permission.NEARBY_WIFI_DEVICES,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                dpm.setPermissionGrantState(
                    admin,
                    context.packageName,
                    android.Manifest.permission.BLUETOOTH_CONNECT,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
                dpm.setPermissionGrantState(
                    admin,
                    context.packageName,
                    android.Manifest.permission.BLUETOOTH_SCAN,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADJUST_VOLUME)
            runCatching { dpm.setMasterVolumeMuted(admin, false) }
            runCatching { dpm.setScreenCaptureDisabled(admin, false) }
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            if (store.strictAntiBypassEnabled && mode == GuardMode.LOCKED) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
                dpm.addUserRestriction(admin, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA)
            } else {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA)
            }
        }
        syncNavigationMode(context)

        val nowEpoch = System.currentTimeMillis() / 1000L
        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute
        val categoryMap = store.getCategoryMap()

        val allowedPackagesForLockTask = mutableSetOf<String>()
        allowedPackagesForLockTask.addAll(OemCompatibility.getLockTaskBaseAllowlist(context))

        val toSuspend = mutableListOf<String>()
        val toUnsuspend = mutableListOf<String>()
        val dialerPkgs = OemCompatibility.resolveSystemDialerAndTelecomPackages(context)
        dialerPkgs.filter { it != context.packageName }.forEach { toUnsuspend.add(it) }

        // 首页时钟联动 App：仅在非整机停用态下纳入白名单与解挂列表
        val frozenNow = store.isDeviceFrozenEffective(nowEpoch)
        val clockPkg = if (!frozenNow) store.resolveEffectiveClockPackage(context) else null
        if (!clockPkg.isNullOrBlank() && clockPkg != context.packageName) {
            allowedPackagesForLockTask.add(clockPkg)
            toUnsuspend.add(clockPkg)
        }

        val singleFocus = store.getSingleAppFocus()
        val currentlyAllowedParents = mutableSetOf<String>()

        for ((pkg, rule) in rules) {
            if (pkg == context.packageName) continue
            if (rule.isCompanionDependency) continue
            val (_, eval) = store.evaluateApp(
                rule = rule,
                category = categoryMap[rule.categoryId],
                states = states,
                nowEpochSec = nowEpoch,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
            if (eval.isAllowedNow && (rule.allowedInLauncher || (singleFocus.active && pkg == singleFocus.packageName))) {
                allowedPackagesForLockTask.add(pkg)
                currentlyAllowedParents.add(pkg)
                toUnsuspend.add(pkg)
            } else if (rule.allowedInLauncher && !eval.isAllowedNow) {
                if (rule.allowBackgroundAudio) {
                    // 音乐听书软拦截：超时仅拦截前台界面，不冻结进程以保持后台播歌不断线
                    toUnsuspend.add(pkg)
                } else {
                    toSuspend.add(pkg)
                }
            } else {
                toUnsuspend.add(pkg)
            }
        }

        // 若单应用专注目标未事先加入 rules，同样将其加入 LockTask 白名单并解挂
        if (singleFocus.active && singleFocus.packageName.isNotBlank() && !rules.containsKey(singleFocus.packageName)) {
            val syntheticRule = AppRule(
                packageName = singleFocus.packageName,
                appLabel = singleFocus.appLabel,
                allowedInLauncher = true
            )
            val (_, eval) = store.evaluateApp(
                rule = syntheticRule,
                category = null,
                states = states,
                nowEpochSec = nowEpoch,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
            if (eval.isAllowedNow) {
                allowedPackagesForLockTask.add(singleFocus.packageName)
                currentlyAllowedParents.add(singleFocus.packageName)
                toUnsuspend.add(singleFocus.packageName)
            } else {
                toSuspend.add(singleFocus.packageName)
            }
        }

        // 伴生依赖：仅当所属主应用当前处于放行态时纳入 LockTask 并解挂，否则同步挂起
        val (allowedCompanions, suspendedCompanions) = CompanionDependencyPolicy.partitionCompanionPackages(
            rules = rules,
            allowedParentPackages = currentlyAllowedParents
        )
        allowedPackagesForLockTask.addAll(allowedCompanions)
        toUnsuspend.addAll(allowedCompanions)
        toSuspend.addAll(suspendedCompanions)

        runCatching {
            dpm.setLockTaskPackages(admin, allowedPackagesForLockTask.toTypedArray())
            dpm.setLockTaskFeatures(
                admin,
                DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or
                    DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                    DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                    DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
            )
            if (toSuspend.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, toSuspend.toTypedArray(), true)
            }
            if (toUnsuspend.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, toUnsuspend.toTypedArray(), false)
            }
        }
    }

    fun ensureActivityLockedIfGuardActive(activity: Activity) {
        val store = PolicyStore.get(activity)
        if (!store.isKioskLockedMode) return
        val dpm = activity.getSystemService(DevicePolicyManager::class.java) ?: return
        if (dpm.isDeviceOwnerApp(activity.packageName) && dpm.isLockTaskPermitted(activity.packageName)) {
            if (!isInLockTaskMode(activity)) {
                runCatching { activity.startLockTask() }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastExitToDesktopMs: Long = 0L

    fun shouldAutoRelockOnLauncherResume(context: Context): Boolean {
        val mode = PolicyStore.get(context).guardMode
        if (mode != GuardMode.TEMP_DESKTOP_UNLOCKED) {
            return false
        }
        return (SystemClock.elapsedRealtime() - lastExitToDesktopMs) > 3000L
    }

    fun isRecentlyExitedToDesktop(): Boolean {
        return lastExitToDesktopMs > 0L && (SystemClock.elapsedRealtime() - lastExitToDesktopMs) <= 3000L
    }

    /**
     * 临时回桌面（一次性解锁，息屏或下次进入 App 均自动重新打开管控）。
     * 临时解除锁定与挂起、暂停拦截；息屏或下次点开本软件立刻自动恢复受控锁定。
     */
    fun switchToDesktopUnlockOnce(activity: Activity) {
        val store = PolicyStore.get(activity)
        lastExitToDesktopMs = SystemClock.elapsedRealtime()
        store.guardMode = GuardMode.TEMP_DESKTOP_UNLOCKED
        AuditLogStore.get(activity).logEvent(
            AuditEventType.UNLOCK_MODE,
            "临时回桌面（一次性解锁）",
            "已临时解除锁定与拦截，锁屏或下次进入本软件自动恢复受控锁定"
        )
        releaseLockAndOpenSystemHome(activity)
    }

    /**
     * 锁屏自动恢复受控锁定：防止家长临时回系统桌面后忘记切回青芽导致免密锁屏漏洞。
     * 仅对 TEMP_DESKTOP_UNLOCKED 生效，不影响 PERMANENT_UNLOCKED。
     */
    fun relockFromTemporaryDesktopOnScreenOff(context: Context): Boolean {
        val appCtx = context.applicationContext
        val store = PolicyStore.get(appCtx)
        if (store.guardMode != GuardMode.TEMP_DESKTOP_UNLOCKED) return false
        lastExitToDesktopMs = 0L
        revokeParentSession()
        store.guardMode = GuardMode.LOCKED
        AuditLogStore.get(appCtx).logEvent(
            AuditEventType.UNLOCK_MODE,
            "锁屏自动恢复管控",
            "临时解锁回桌面后息屏，已自动恢复受控锁定并返回青芽桌面"
        )
        syncEnforcementPolicies(appCtx)
        launchKidsLauncherFromBackground(appCtx)
        return true
    }

    /**
     * 方式 3：永久解开（带可反复切换的开关）。
     * - enabled = true：永久暂停管控，息屏或下次进入 App 均保持解开
     * - enabled = false：立即恢复硬件级受控锁定并回到受控桌面
     */
    fun setPermanentUnlocked(activity: Activity, enabled: Boolean, launchHomeIfEnabled: Boolean = true) {
        val store = PolicyStore.get(activity)
        if (enabled) {
            lastExitToDesktopMs = SystemClock.elapsedRealtime()
            store.guardMode = GuardMode.PERMANENT_UNLOCKED
            AuditLogStore.get(activity).logEvent(
                AuditEventType.UNLOCK_MODE,
                "开启永久解开（暂停管控）",
                "已交还默认桌面并暂停所有控时与拦截规则"
            )
            if (launchHomeIfEnabled) {
                releaseLockAndOpenSystemHome(activity)
            } else {
                syncEnforcementPolicies(activity)
                runCatching {
                    if (isInLockTaskMode(activity)) {
                        activity.stopLockTask()
                    }
                }
            }
        } else {
            AuditLogStore.get(activity).logEvent(
                AuditEventType.UNLOCK_MODE,
                "手动恢复受控锁定",
                "家长关闭永久解开开关，重新激活硬件级桌面锁定"
            )
            activateChildGuardNow(activity)
        }
    }

    private fun releaseLockAndOpenSystemHome(activity: Activity) {
        val isDo = isDeviceOwner(activity)
        syncEnforcementPolicies(activity)
        if (isDo) {
            val dpm = activity.getSystemService(DevicePolicyManager::class.java)
            val admin = GuardDeviceAdminReceiver.getComponentName(activity)
            runCatching {
                dpm?.clearPackagePersistentPreferredActivities(admin, activity.packageName)
            }
        }
        runCatching {
            if (isInLockTaskMode(activity)) {
                activity.stopLockTask()
            }
        }
        restoreFullScreenGestureIfNeeded(activity)

        val systemHome = resolveSystemHomeComponent(activity)
        val nonDoStillDefaultHome = !isDo && isDefaultHomeApp(activity)

        val launched = launchSystemHomeWithFallbacks(activity, systemHome)
        if (!launched || nonDoStillDefaultHome) {
            if (nonDoStillDefaultHome) {
                android.widget.Toast.makeText(
                    activity,
                    "青芽当前被设为默认桌面，若仍弹回请在系统「默认主屏幕应用」中切回系统桌面",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            if (!launched) {
                runCatching { activity.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
            }
        }

        // 彻底把青芽任务栈压入后台并结束自身，防止小米 MIX 2S / MIUI 12 退出后立刻弹回本 App
        mainHandler.postDelayed({
            runCatching { activity.moveTaskToBack(true) }
            runCatching { activity.finishAffinity() }
        }, 120L)
    }

    private fun launchSystemHomeWithFallbacks(activity: Activity, systemHome: ComponentName?): Boolean {
        val pkg = systemHome?.packageName
        if (!pkg.isNullOrBlank()) {
            val pkgHome = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (runCatching { activity.startActivity(pkgHome); true }.getOrDefault(false)) {
                return true
            }
        }
        if (systemHome != null) {
            val compHome = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                component = systemHome
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (runCatching { activity.startActivity(compHome); true }.getOrDefault(false)) {
                return true
            }
        }
        if (!pkg.isNullOrBlank()) {
            val launch = activity.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (launch != null && runCatching { activity.startActivity(launch); true }.getOrDefault(false)) {
                return true
            }
        }
        if (!isDefaultHomeApp(activity)) {
            val genericHome = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { activity.startActivity(genericHome); true }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    fun activateChildGuardNow(context: Context) {
        lastExitToDesktopMs = 0L
        revokeParentSession()
        val store = PolicyStore.get(context)
        store.guardMode = GuardMode.LOCKED
        syncEnforcementPolicies(context)
        launchKidsLauncherFromBackground(context)
    }

    /**
     * 专治 Android 12–14 / HyperOS 静默自更新或开机后后台拉起受控桌面被 BAL 拦截：
     * 1. 构造带 setLockTaskEnabled(true) 与 API 34 BAL 白名单选项的 ActivityOptions；
     * 2. 优先通过 PendingIntent.getActivity().send() 拉起（适配后台广播/前台服务）；
     * 3. 若未拉起则依次兜底直接 startActivity 与发送系统 HOME Intent。
     */
    fun launchKidsLauncherFromBackground(context: Context) {
        val appCtx = context.applicationContext
        GuardAccessibilityService.requestGoHome()
        val homeIntent = Intent(appCtx, KidsLauncherActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_HOME)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
        }

        val opts = ActivityOptions.makeBasic().apply {
            if (isDeviceOwner(appCtx) && PolicyStore.get(appCtx).isKioskLockedMode) {
                setLockTaskEnabled(true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }
        }
        val optsBundle = opts.toBundle()

        val launchedViaPi = runCatching {
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getActivity(appCtx, 9001, homeIntent, piFlags, optsBundle)
            pi.send()
            true
        }.getOrDefault(false)

        if (!launchedViaPi) {
            runCatching { appCtx.startActivity(homeIntent, optsBundle) }
                .onFailure {
                    runCatching { appCtx.startActivity(homeIntent) }
                }
        }
    }

    /**
     * 统一应用 DISALLOW_CREATE_WINDOWS 与锁屏通知禁用策略（单一真源）：
     * - 全模式清除 DISALLOW_CREATE_WINDOWS，保护网课连麦浮窗/画中画及到期前 Toast 提醒；
     * - LOCKED 模式下通过 setKeyguardDisabledFeatures 禁用锁屏通知，防止锁屏界面直接点推送绕过桌面拉起应用。
     */
    fun applyWindowAndKeyguardPolicy(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        mode: GuardMode
    ) {
        val policy = KioskEnforcementPolicy.resolveForMode(mode)
        if (policy.disallowCreateWindows) {
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
        } else {
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
        }
        var keyguardFlags = DevicePolicyManager.KEYGUARD_DISABLE_FEATURES_NONE
        if (policy.disableKeyguardSecureNotifications) {
            keyguardFlags = keyguardFlags or DevicePolicyManager.KEYGUARD_DISABLE_SECURE_NOTIFICATIONS
        }
        if (policy.disableKeyguardUnredactedNotifications) {
            keyguardFlags = keyguardFlags or DevicePolicyManager.KEYGUARD_DISABLE_UNREDACTED_NOTIFICATIONS
        }
        runCatching {
            dpm.setKeyguardDisabledFeatures(admin, keyguardFlags)
        }
    }

    /**
     * BAL 安全后台拉起受控桌面并弹出到期/拦截遮罩（适配 Android 12–14 / HyperOS）：
     * - 使用 PendingIntent + MODE_BACKGROUND_ACTIVITY_START_ALLOWED + setLockTaskEnabled(true)，
     *   防止后台服务直接 startActivity 被系统 BAL 静默吞掉导致超时应用停留在前台不退出。
     */
    fun launchKidsLauncherMaskFromBackground(
        context: Context,
        pkg: String,
        appLabel: String,
        reasonText: String,
        sourcePkg: String = "",
        sourceLabel: String = ""
    ) {
        val appCtx = context.applicationContext
        GuardAccessibilityService.requestGoHome()
        val maskIntent = Intent(appCtx, KidsLauncherActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )
            putExtra(KidsLauncherActivity.EXTRA_MASK_PACKAGE, pkg)
            putExtra(KidsLauncherActivity.EXTRA_MASK_LABEL, appLabel)
            putExtra(KidsLauncherActivity.EXTRA_MASK_REASON, reasonText)
            if (sourcePkg.isNotBlank()) {
                putExtra(KidsLauncherActivity.EXTRA_MASK_SOURCE_PACKAGE, sourcePkg)
                putExtra(KidsLauncherActivity.EXTRA_MASK_SOURCE_LABEL, sourceLabel)
            }
        }

        val opts = ActivityOptions.makeBasic().apply {
            if (isDeviceOwner(appCtx) && PolicyStore.get(appCtx).isKioskLockedMode) {
                setLockTaskEnabled(true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }
        }
        val optsBundle = opts.toBundle()

        val launchedViaPi = runCatching {
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getActivity(appCtx, 9002, maskIntent, piFlags, optsBundle)
            pi.send()
            true
        }.getOrDefault(false)

        if (!launchedViaPi) {
            runCatching { appCtx.startActivity(maskIntent, optsBundle) }
                .onFailure {
                    runCatching { appCtx.startActivity(maskIntent) }
                }
        }
    }

    /** 紧急逃生专用：绕开后台限制拉起零依赖急救恢复页 */
    fun launchEmergencyRecovery(context: Context, reason: String) {
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, com.tjz.padguard.ui.EmergencyRecoveryActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(com.tjz.padguard.ui.EmergencyRecoveryActivity.EXTRA_REASON, reason)
        }
        val opts = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }
        }
        val bundle = opts.toBundle()
        val ok = runCatching {
            val pi = PendingIntent.getActivity(
                appCtx,
                9098,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                bundle
            )
            pi.send()
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { appCtx.startActivity(intent, bundle) }
                .onFailure { runCatching { appCtx.startActivity(intent) } }
        }
    }

    fun releaseDeviceOwnerForUninstall(activity: Activity): Boolean {
        val store = PolicyStore.get(activity)
        store.guardMode = GuardMode.PERMANENT_UNLOCKED
        val dpm = activity.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!dpm.isDeviceOwnerApp(activity.packageName)) return false

        val admin = GuardDeviceAdminReceiver.getComponentName(activity)
        return runCatching {
            if (isInLockTaskMode(activity)) {
                activity.stopLockTask()
            }
            val allManaged = store.getAllRules().keys.toTypedArray()
            if (allManaged.isNotEmpty()) {
                dpm.setPackagesSuspended(admin, allManaged, false)
            }
            dpm.setLockTaskPackages(admin, emptyArray())
            restoreSystemHomeRole(activity, dpm, admin)
            dpm.clearPackagePersistentPreferredActivities(admin, activity.packageName)
            dpm.setUninstallBlocked(admin, activity.packageName, false)
            applyWindowAndKeyguardPolicy(dpm, admin, GuardMode.PERMANENT_UNLOCKED)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA)
            restoreFullScreenGestureIfNeeded(activity)
            AuditLogStore.get(activity).logEvent(
                AuditEventType.PERM_ACTION,
                "解除 Device Owner 最高权限",
                "家长主动释放 Device Owner 管控权限并允许卸载本软件"
            )
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(activity.packageName)
            true
        }.getOrDefault(false)
    }

    /**
     * 统一同步导航模式与内置边缘手势（既要 LockTask 绝对锁死又要全面屏手势 + 防卡死自动兜底）：
     * - 受控锁定 (LOCKED) 且内置无障碍边缘手势已就绪：隐藏底部导航栏 (force_fsg_nav_bar=1) 并挂载左右/底部边缘手势条；
     * - 受控锁定 (LOCKED) 但无障碍未开启或重启掉线：立刻自动切回底部导航键 (force_fsg_nav_bar=0)，LockTask 下露出「返回+主页」安全两键，绝不卡死；
     * - 非锁定模式（交还小米原桌面）：卸载边缘手势条并恢复小米原生全面屏手势 (force_fsg_nav_bar=1)。
     */
    fun syncNavigationMode(context: Context) {
        val mode = PolicyStore.get(context).guardMode
        GuardAccessibilityService.refreshOverlayState()
        if (mode == GuardMode.LOCKED) {
            if (GuardAccessibilityService.isEdgeGestureReady(context)) {
                hideNavigationBarForEdgeGesture(context)
            } else {
                ensureNavigationButtonsForThirdPartyLauncher(context)
            }
        } else {
            restoreFullScreenGestureIfNeeded(context)
        }
    }

    /**
     * 仅在内置边缘手势服务已连接且启用时隐藏底部导航键，确保手势完全接管。
     */
    private fun hideNavigationBarForEdgeGesture(context: Context) {
        if (PolicyStore.get(context).guardMode == GuardMode.LOCKED &&
            GuardAccessibilityService.isEdgeGestureReady(context)
        ) {
            OemCompatibility.applyXiaomiNavigationBarIfApplicable(context, hideButtons = true)
        }
    }

    /**
     * 受控第三方桌面 (LOCKED) 兜底：确保显示底部导航键（force_fsg_nav_bar = 0）。
     * 原因：澎湃 OS 将全面屏手势硬绑定在 com.miui.home，第三方桌面无边缘手势接管时强写 1 会导致“无手势 + 无返回键”卡死在子应用内。
     * 启用三键后，LockTaskMode 会自动只保留「返回」与「主页（回受控桌面）」两枚安全按键，隐藏多任务键。
     */
    fun ensureNavigationButtonsForThirdPartyLauncher(context: Context) {
        OemCompatibility.applyXiaomiNavigationBarIfApplicable(context, hideButtons = false)
    }

    /**
     * 仅在默认桌面交还给小米系统桌面 (com.miui.home) 后，自动补回原生全面屏手势 (force_fsg_nav_bar = 1)。
     */
    fun restoreFullScreenGestureIfNeeded(context: Context) {
        val appCtx = context.applicationContext
        if (!PolicyStore.get(appCtx).preserveFullScreenGesture) return
        OemCompatibility.applyXiaomiNavigationBarIfApplicable(appCtx, hideButtons = true)
    }

    fun getSystemHomePackageName(context: Context): String? =
        OemCompatibility.getSystemHomePackageName(context)

    fun getScreenBrightness(context: Context): Int {
        return runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        }.getOrDefault(128).coerceIn(10, 255)
    }

    fun isAutoBrightnessEnabled(context: Context): Boolean {
        return runCatching {
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        }.getOrDefault(false)
    }

    /**
     * 通过 Device Owner 原生 API 修改系统自动亮度开关，无需开放系统控制中心下拉栏。
     */
    fun setAutoBrightnessEnabled(context: Context, enabled: Boolean): Boolean {
        val modeVal = if (enabled) {
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } else {
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        }
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm != null && dpm.isDeviceOwnerApp(context.packageName)) {
            val admin = GuardDeviceAdminReceiver.getComponentName(context)
            return runCatching {
                dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS_MODE, modeVal.toString())
                true
            }.getOrDefault(false)
        }
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, modeVal)
        }.getOrDefault(false)
    }

    /**
     * 通过 Device Owner 原生 API 调节屏幕亮度（10..255，保留最低可读亮度防止误拖黑屏）。
     */
    fun setScreenBrightness(context: Context, brightness: Int): Boolean {
        val clamped = brightness.coerceIn(10, 255)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        if (dpm != null && dpm.isDeviceOwnerApp(context.packageName)) {
            val admin = GuardDeviceAdminReceiver.getComponentName(context)
            return runCatching {
                dpm.setSystemSetting(
                    admin,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL.toString()
                )
                dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS, clamped.toString())
                true
            }.getOrDefault(false)
        }
        return runCatching {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, clamped)
        }.getOrDefault(false)
    }

    /**
     * 强制结束卡死应用进程（等效系统「强行停止」），不丢失应用数据且绝不误杀青芽自身或系统核心组件：
     * - Device Owner 下通过 setPackagesSuspended(true) 触发系统 forceStopPackage，260ms 后同步策略按需恢复；
     * - 轻量辅助模式降级为 ActivityManager.killBackgroundProcesses。
     */
    fun forceStopApp(context: Context, targetPkg: String): Boolean {
        val appCtx = context.applicationContext
        val cleanPkg = targetPkg.trim()
        val protectedPkgs = OemCompatibility.getLockTaskBaseAllowlist(appCtx)
        if (!CompanionDependencyPolicy.isSafeToForceStop(cleanPkg, appCtx.packageName, protectedPkgs)) {
            return false
        }
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java)
        if (dpm != null && dpm.isDeviceOwnerApp(appCtx.packageName)) {
            val admin = GuardDeviceAdminReceiver.getComponentName(appCtx)
            val suspended = runCatching {
                dpm.setPackagesSuspended(admin, arrayOf(cleanPkg), true)
                true
            }.getOrDefault(false)
            if (suspended) {
                mainHandler.postDelayed({
                    runCatching { syncEnforcementPolicies(appCtx) }
                }, 260L)
                return true
            }
        }
        val am = appCtx.getSystemService(ActivityManager::class.java) ?: return false
        return runCatching {
            am.killBackgroundProcesses(cleanPkg)
            true
        }.getOrDefault(false)
    }

    private fun homeIntentFilter(): IntentFilter = IntentFilter(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    private fun resolveSystemHomeComponent(context: Context): ComponentName? =
        OemCompatibility.resolveSystemHomeComponent(context)

    private fun restoreSystemHomeRole(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
        val systemHome = resolveSystemHomeComponent(context)
        if (systemHome != null) {
            dpm.addPersistentPreferredActivity(admin, homeIntentFilter(), systemHome)
        }
    }
}
