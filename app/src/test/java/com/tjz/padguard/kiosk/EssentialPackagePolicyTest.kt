package com.tjz.padguard.kiosk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EssentialPackagePolicyTest {

    private val ownPkg = "com.tjz.padguard"
    private val realSystemApps = setOf(
        "android",
        "com.android.systemui",
        "com.google.android.permissioncontroller",
        "com.android.server.telecom",
        "com.android.incallui",
        "com.android.contacts",
        "com.android.deskclock"
    )

    private val verifiedEssentials = EssentialPackagePolicy.resolveVerifiedEssentialSystemPackages(
        permissionControllerCandidates = listOf(
            "com.google.android.permissioncontroller",
            "com.fake.permissioncontroller" // 非系统伪造包
        ),
        isSystemPackage = { it in realSystemApps }
    )

    private val verifiedDialers = EssentialPackagePolicy.resolveVerifiedSystemDialerPackages(
        systemDialerCandidates = listOf(
            "com.android.contacts",
            "com.fake.contacts.dialer" // 非系统伪造拨号包
        ),
        isSystemPackage = { it in realSystemApps }
    )

    @Test
    fun rejectsAllSubstringSpoofedThirdPartyPackages() {
        val spoofedPackages = listOf(
            "com.fake.inputmethod.game",
            "com.fake.permissioncontroller",
            "com.fake.contacts.dialer",
            "com.evil.printspooler.helper",
            "com.thirdparty.unused.ime"
        )

        for (spoofPkg in spoofedPackages) {
            assertFalse(
                "Expected $spoofPkg NOT in verifiedEssentials",
                spoofPkg in verifiedEssentials
            )
            assertFalse(
                "Expected $spoofPkg NOT in verifiedDialers",
                spoofPkg in verifiedDialers
            )
            assertFalse(
                "Expected $spoofPkg rejected by isForegroundExemptEssentialPackage",
                EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                    pkg = spoofPkg,
                    ownPackage = ownPkg,
                    verifiedEssentialSystemPackages = verifiedEssentials,
                    activeDefaultImePackage = "com.miui.CleanSystemIme",
                    isSystemApp = false,
                    hasLauncherEntry = true
                )
            )
            assertFalse(
                "Expected $spoofPkg rejected by isForegroundAllowedSystemDialerOrCallUi",
                EssentialPackagePolicy.isForegroundAllowedSystemDialerOrCallUi(
                    pkg = spoofPkg,
                    verifiedSystemDialerPackages = verifiedDialers,
                    isSystemApp = false,
                    isInCallOrEmergencyDialGrace = true,
                    hasLauncherEntry = true
                )
            )
        }
    }

    @Test
    fun blocksStandaloneLauncherActivityOfNonSystemDefaultIme() {
        val defaultImePkg = EssentialPackagePolicy.extractDefaultImePackage(
            "com.thirdparty.fancyime/.ImeService"
        )
        // LockTask 底层允许该默认输入法进程弹出软键盘打字
        val lockTaskAllow = EssentialPackagePolicy.buildLockTaskBaseAllowlist(
            ownPackage = ownPkg,
            verifiedEssentialSystemPackages = verifiedEssentials,
            verifiedSystemDialerPackages = verifiedDialers,
            activeDefaultImePackage = defaultImePkg
        )
        assertTrue("com.thirdparty.fancyime" in lockTaskAllow)

        // 但如果该非系统输入法带有 CATEGORY_LAUNCHER 独立主界面被切到前台（如内嵌皮肤商店/浏览器），必须拦截！
        assertFalse(
            EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                pkg = "com.thirdparty.fancyime",
                ownPackage = ownPkg,
                verifiedEssentialSystemPackages = verifiedEssentials,
                activeDefaultImePackage = defaultImePkg,
                isSystemApp = false,
                hasLauncherEntry = true
            )
        )
    }

    @Test
    fun allowsVerifiedSystemDialerOnlyDuringCallOrEmergencyGraceAndRejectsFakeImportedClock() {
        // 平时未通话、未点紧急呼叫时，有桌面入口的系统拨号盘不无条件放行
        assertFalse(
            EssentialPackagePolicy.isForegroundAllowedSystemDialerOrCallUi(
                pkg = "com.android.contacts",
                verifiedSystemDialerPackages = verifiedDialers,
                isSystemApp = true,
                isInCallOrEmergencyDialGrace = false,
                hasLauncherEntry = true
            )
        )
        // 发起紧急呼叫窗口期或通话中放行真实系统拨号器
        assertTrue(
            EssentialPackagePolicy.isForegroundAllowedSystemDialerOrCallUi(
                pkg = "com.android.contacts",
                verifiedSystemDialerPackages = verifiedDialers,
                isSystemApp = true,
                isInCallOrEmergencyDialGrace = true,
                hasLauncherEntry = true
            )
        )

        // 配置备份导入的第三方假时钟应用一律拒绝
        assertFalse(EssentialPackagePolicy.isSafeImportedClockPackage("com.fake.clock.game", isSystemApp = false))
        assertTrue(EssentialPackagePolicy.isSafeImportedClockPackage("com.android.deskclock", isSystemApp = true))
    }

    @Test
    fun allowsVerifiedMiuiVolumeSystemUiPluginOnlyForSystemApps() {
        val miuiSystemApps = realSystemApps + setOf(
            "miui.systemui.plugin",
            "com.miui.misound",
            "com.miui.securityinputmethod",
            "com.miui.screenshot"
        )
        val essentials = EssentialPackagePolicy.resolveVerifiedEssentialSystemPackages(
            permissionControllerCandidates = emptyList(),
            isSystemPackage = { it in miuiSystemApps }
        )
        assertTrue("miui.systemui.plugin" in essentials)
        assertTrue("com.miui.misound" in essentials)
        assertTrue("com.miui.securityinputmethod" in essentials)
        assertTrue("com.miui.screenshot" in essentials)
        assertTrue(
            EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                pkg = "miui.systemui.plugin",
                ownPackage = ownPkg,
                verifiedEssentialSystemPackages = essentials,
                activeDefaultImePackage = null,
                isSystemApp = true,
                hasLauncherEntry = false
            )
        )
        assertTrue(
            EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                pkg = "com.miui.securityinputmethod",
                ownPackage = ownPkg,
                verifiedEssentialSystemPackages = essentials,
                activeDefaultImePackage = null,
                isSystemApp = true,
                hasLauncherEntry = false
            )
        )
        assertTrue(
            EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                pkg = "com.miui.screenshot",
                ownPackage = ownPkg,
                verifiedEssentialSystemPackages = essentials,
                activeDefaultImePackage = null,
                isSystemApp = true,
                hasLauncherEntry = false
            )
        )
        assertFalse(
            EssentialPackagePolicy.isForegroundExemptEssentialPackage(
                pkg = "com.miui.securityinputmethod",
                ownPackage = ownPkg,
                verifiedEssentialSystemPackages = essentials,
                activeDefaultImePackage = null,
                isSystemApp = false,
                hasLauncherEntry = false
            )
        )
    }
}
