package com.tjz.padguard.kiosk

import android.app.Activity
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.tjz.padguard.admin.GuardDeviceAdminReceiver
import com.tjz.padguard.engine.SessionStateMachine
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.ui.KidsLauncherActivity
import java.time.LocalDate
import java.time.LocalTime

object KioskController {

    private val ESSENTIAL_SYSTEM_ALLOWLIST = setOf(
        "com.android.systemui",
        "com.miui.securitycenter",
        "com.google.android.inputmethod.latin",
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.baidu.input_mi",
        "com.iflytek.inputmethod.miui"
    )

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

        if (!store.isGuardActive) {
            val allManaged = rules.keys.toTypedArray()
            if (allManaged.isNotEmpty()) {
                runCatching { dpm.setPackagesSuspended(admin, allManaged, false) }
            }
            runCatching {
                restoreSystemHomeRole(context, dpm, admin)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            }
            return
        }

        val launcherComp = ComponentName(context, KidsLauncherActivity::class.java)
        runCatching {
            resolveSystemHomeComponent(context)?.let {
                dpm.clearPackagePersistentPreferredActivities(admin, it.packageName)
            }
            dpm.addPersistentPreferredActivity(admin, homeIntentFilter(), launcherComp)
            dpm.setUninstallBlocked(admin, context.packageName, true)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        }

        val nowEpoch = System.currentTimeMillis() / 1000L
        val today = LocalDate.now()
        val nowTime = LocalTime.now()
        val minuteOfDay = nowTime.hour * 60 + nowTime.minute

        val allowedPackagesForLockTask = mutableSetOf<String>()
        allowedPackagesForLockTask.add(context.packageName)
        allowedPackagesForLockTask.addAll(ESSENTIAL_SYSTEM_ALLOWLIST)

        val toSuspend = mutableListOf<String>()
        val toUnsuspend = mutableListOf<String>()

        for ((pkg, rule) in rules) {
            if (pkg == context.packageName) continue
            val st = states[pkg] ?: com.tjz.padguard.policy.AppRuntimeState(pkg, today.toString())
            val eval = SessionStateMachine.evaluateAndStep(
                rule = rule,
                rawState = st,
                nowEpochSec = nowEpoch,
                today = today,
                minuteOfDay = minuteOfDay,
                isForegroundTick = false,
                deltaSec = 0
            )
            if (rule.allowedInLauncher && eval.isAllowedNow) {
                allowedPackagesForLockTask.add(pkg)
                toUnsuspend.add(pkg)
            } else if (rule.allowedInLauncher && !eval.isAllowedNow) {
                toSuspend.add(pkg)
            } else {
                toUnsuspend.add(pkg)
            }
        }

        runCatching {
            dpm.setLockTaskPackages(admin, allowedPackagesForLockTask.toTypedArray())
            dpm.setLockTaskFeatures(
                admin,
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME or
                    DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or
                    DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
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
        if (!store.isGuardActive) return
        val dpm = activity.getSystemService(DevicePolicyManager::class.java) ?: return
        if (dpm.isDeviceOwnerApp(activity.packageName) && dpm.isLockTaskPermitted(activity.packageName)) {
            if (!isInLockTaskMode(activity)) {
                runCatching { activity.startLockTask() }
            }
        }
    }

    @Volatile
    private var lastExitToDesktopMs: Long = 0L

    fun shouldAutoRelockOnLauncherResume(context: Context): Boolean {
        val store = PolicyStore.get(context)
        if (store.isGuardActive || store.permanentFreeDesktopEnabled) return false
        return (SystemClock.elapsedRealtime() - lastExitToDesktopMs) > 800L
    }

    /**
     * 方式 1：一次性临时返回小米原桌面。
     * 只要重新打开本软件或按电源键息屏，就会立刻自动恢复硬件级受控锁定。
     */
    fun switchToParentFreeDesktopOneTime(activity: Activity) {
        val store = PolicyStore.get(activity)
        lastExitToDesktopMs = SystemClock.elapsedRealtime()
        store.permanentFreeDesktopEnabled = false
        store.isGuardActive = false
        releaseLockAndOpenSystemHome(activity)
    }

    /**
     * 方式 2：永久自由返回原桌面开关（可随时重复开启或关闭）。
     * - enabled = true：暂停管控并切回小米原桌面，息屏或返回本软件均不自动重锁
     * - enabled = false：立即恢复硬件级受控锁定并回到受控桌面
     */
    fun setPermanentFreeDesktop(activity: Activity, enabled: Boolean, launchHomeIfEnabled: Boolean = true) {
        val store = PolicyStore.get(activity)
        if (enabled) {
            lastExitToDesktopMs = SystemClock.elapsedRealtime()
            store.permanentFreeDesktopEnabled = true
            store.isGuardActive = false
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
            activateChildGuardNow(activity)
        }
    }

    private fun releaseLockAndOpenSystemHome(activity: Activity) {
        syncEnforcementPolicies(activity)
        runCatching {
            if (isInLockTaskMode(activity)) {
                activity.stopLockTask()
            }
        }
        val systemHome = resolveSystemHomeComponent(activity)
        val targetHome = if (systemHome != null) {
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                component = systemHome
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        } else {
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching { activity.startActivity(targetHome) }
            .onFailure { activity.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
    }

    fun activateChildGuardNow(context: Context) {
        val store = PolicyStore.get(context)
        store.permanentFreeDesktopEnabled = false
        store.isGuardActive = true
        syncEnforcementPolicies(context)
        val homeIntent = Intent(context, KidsLauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        context.startActivity(homeIntent)
    }

    fun releaseDeviceOwnerForUninstall(activity: Activity): Boolean {
        val store = PolicyStore.get(activity)
        store.permanentFreeDesktopEnabled = false
        store.isGuardActive = false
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
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            @Suppress("DEPRECATION")
            dpm.clearDeviceOwnerApp(activity.packageName)
            true
        }.getOrDefault(false)
    }

    private fun homeIntentFilter(): IntentFilter = IntentFilter(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_HOME)
        addCategory(Intent.CATEGORY_DEFAULT)
    }

    private fun resolveSystemHomeComponent(context: Context): ComponentName? {
        val pm = context.packageManager
        val miuiIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            setPackage("com.miui.home")
        }
        pm.queryIntentActivities(miuiIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .firstOrNull()?.activityInfo?.let {
                return ComponentName(it.packageName, it.name)
            }

        val anyHomeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return pm.queryIntentActivities(anyHomeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo }
            .firstOrNull {
                it.packageName != context.packageName &&
                    it.packageName != "com.android.settings"
            }
            ?.let { ComponentName(it.packageName, it.name) }
    }

    private fun restoreSystemHomeRole(context: Context, dpm: DevicePolicyManager, admin: ComponentName) {
        dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
        val systemHome = resolveSystemHomeComponent(context)
        if (systemHome != null) {
            dpm.addPersistentPreferredActivity(admin, homeIntentFilter(), systemHome)
        }
    }
}
