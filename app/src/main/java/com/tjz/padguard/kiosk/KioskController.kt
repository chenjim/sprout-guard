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
                dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CREATE_WINDOWS)
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
            }
            return
        }

        val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val launcherComp = ComponentName(context, KidsLauncherActivity::class.java)
        runCatching {
            dpm.addPersistentPreferredActivity(admin, homeFilter, launcherComp)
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

    /**
     * 家长验证密码后临时返回小米原桌面：
     * - durationMinutes > 0：到达指定分钟数或息屏时（先到为准）自动拉回受控桌面
     * - durationMinutes == null：自由使用，按息屏自动重锁开关决定何时恢复
     */
    fun switchToParentFreeDesktop(activity: Activity, durationMinutes: Int? = null) {
        val store = PolicyStore.get(activity)
        store.isGuardActive = false
        store.parentFreeUntilEpochSec = if (durationMinutes != null && durationMinutes > 0) {
            (System.currentTimeMillis() / 1000L) + durationMinutes * 60L
        } else {
            0L
        }
        syncEnforcementPolicies(activity)
        runCatching {
            if (isInLockTaskMode(activity)) {
                activity.stopLockTask()
            }
        }
        val miuiHome = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            setPackage("com.miui.home")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (miuiHome.resolveActivity(activity.packageManager) != null) {
            activity.startActivity(miuiHome)
        } else {
            val genericHome = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { activity.startActivity(genericHome) }
                .onFailure { activity.startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
        }
    }

    fun activateChildGuardNow(context: Context) {
        val store = PolicyStore.get(context)
        store.parentFreeUntilEpochSec = 0L
        store.isGuardActive = true
        syncEnforcementPolicies(context)
        val homeIntent = Intent(context, KidsLauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        context.startActivity(homeIntent)
    }

    fun releaseDeviceOwnerForUninstall(activity: Activity): Boolean {
        val store = PolicyStore.get(activity)
        store.parentFreeUntilEpochSec = 0L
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
}
