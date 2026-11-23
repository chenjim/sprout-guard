package com.tjz.padguard.updater

import com.tjz.padguard.updater.SilentApkUpdater.CheckResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class SilentApkUpdaterValidationTest {

    private val validSha = "8813d6cac38b80ef359b1a69c3300256410cbf45bced2d922d67b28016eef171"

    @Test
    fun rejectsCleartextHttpManifestAndHttpRedirectDowngrade() {
        val manifestJson = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
              "sha256": "$validSha",
              "size": 12582912
            }
        """.trimIndent()

        // 1. 清单 URL 为 http:// -> 拒绝
        val httpManifestRes = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = "http://gitlab.com/altjz/apk-dist/version.json",
            rawManifestJson = manifestJson,
            localCode = 248,
            localName = "3.26.1"
        )
        assertTrue(httpManifestRes is CheckResult.Error)

        // 2. 重定向目标降级为 http:// -> 拒绝
        val downgradeRedirect = SilentApkUpdater.resolveSafeRedirectHttpsUrl(
            currentUrl = "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
            locationHeader = "http://cdn.evil.example/pad-time-guard.apk"
        )
        assertTrue(downgradeRedirect.isFailure)

        // 合法 HTTPS 重定向允许通过
        val validHttpsRedirect = SilentApkUpdater.resolveSafeRedirectHttpsUrl(
            currentUrl = "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
            locationHeader = "https://cdn.gitlab-content.example/pad-time-guard.apk"
        )
        assertTrue(validHttpsRedirect.isSuccess)
    }

    @Test
    fun rejectsEmptyOrInvalidSha256AndCleartextApkUrl() {
        val emptyShaManifest = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
              "sha256": "",
              "size": 12582912
            }
        """.trimIndent()
        assertTrue(
            SilentApkUpdater.validateAndParseManifest(
                "https://gitlab.com/altjz/apk-dist/version.json",
                emptyShaManifest,
                248,
                "3.26.1"
            ) is CheckResult.Error
        )

        val malformedShaManifest = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
              "sha256": "not_a_64_char_hex_digest",
              "size": 12582912
            }
        """.trimIndent()
        assertTrue(
            SilentApkUpdater.validateAndParseManifest(
                "https://gitlab.com/altjz/apk-dist/version.json",
                malformedShaManifest,
                248,
                "3.26.1"
            ) is CheckResult.Error
        )

        val httpApkManifest = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "http://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
              "sha256": "$validSha",
              "size": 12582912
            }
        """.trimIndent()
        assertTrue(
            SilentApkUpdater.validateAndParseManifest(
                "https://gitlab.com/altjz/apk-dist/version.json",
                httpApkManifest,
                248,
                "3.26.1"
            ) is CheckResult.Error
        )
    }

    @Test
    fun rejectsSameOrLowerVersionCodeEvenWhenVersionNameIsHigherAndEnforcesManifestSizeCap() {
        // remoteCode <= localCode 但 versionName = "9.9.9" 更大 -> 严禁通过 versionName 回退触发更新！
        val sameCodeHigherName = """
            {
              "versionCode": 248,
              "versionName": "9.9.9",
              "apk_url": "https://gitlab.com/altjz/apk-dist/pad-time-guard.apk",
              "sha256": "$validSha",
              "size": 12582912
            }
        """.trimIndent()
        val sameRes = SilentApkUpdater.validateAndParseManifest(
            "https://gitlab.com/altjz/apk-dist/version.json",
            sameCodeHigherName,
            localCode = 248,
            localName = "3.26.1"
        )
        assertFalse(sameRes is CheckResult.HasUpdate)
        assertTrue(sameRes is CheckResult.UpToDate)

        val downgradeCode = sameCodeHigherName.replace("248", "240")
        val downRes = SilentApkUpdater.validateAndParseManifest(
            "https://gitlab.com/altjz/apk-dist/version.json",
            downgradeCode,
            localCode = 248,
            localName = "3.26.1"
        )
        assertFalse(downRes is CheckResult.HasUpdate)

        // 超出 64KB 的超大清单流必须被 readBoundedUtf8 立即阻断
        val oversized = ByteArray(SilentApkUpdater.MAX_MANIFEST_BYTES + 128) { 'a'.code.toByte() }
        var threw = false
        try {
            SilentApkUpdater.readBoundedUtf8(ByteArrayInputStream(oversized))
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)

        // 合法严格递增版本正常通过
        val validUpgrade = sameCodeHigherName.replace("248", "249")
        val okRes = SilentApkUpdater.validateAndParseManifest(
            "https://gitlab.com/altjz/apk-dist/version.json",
            validUpgrade,
            localCode = 248,
            localName = "3.26.1"
        )
        assertTrue(okRes is CheckResult.HasUpdate)
        assertEquals(249, (okRes as CheckResult.HasUpdate).info.versionCode)

        // 跨风味（lite -> face）显式开启 allowSameVersion 时允许同版本号覆盖，但仍严格拒绝降级
        val sameEditionSwitchRes = SilentApkUpdater.validateAndParseManifest(
            SilentApkUpdater.FACE_EDITION_MANIFEST_URL,
            sameCodeHigherName,
            localCode = 248,
            localName = "3.26.1",
            allowSameVersion = true
        )
        assertTrue(sameEditionSwitchRes is CheckResult.HasUpdate)
        assertEquals(248, (sameEditionSwitchRes as CheckResult.HasUpdate).info.versionCode)

        val downgradeEditionSwitchRes = SilentApkUpdater.validateAndParseManifest(
            SilentApkUpdater.FACE_EDITION_MANIFEST_URL,
            downgradeCode,
            localCode = 248,
            localName = "3.26.1",
            allowSameVersion = true
        )
        assertFalse(downgradeEditionSwitchRes is CheckResult.HasUpdate)
    }

    @Test
    fun rejectsUntrustedApkOriginAndAllowsSameHostOrTrustedOtaHosts() {
        val evilApkManifest = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "https://evil.attacker.example/pad-time-guard.apk",
              "sha256": "$validSha",
              "size": 12582912
            }
        """.trimIndent()
        val evilRes = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json",
            rawManifestJson = evilApkManifest,
            localCode = 248,
            localName = "3.26.1"
        )
        assertTrue(evilRes is CheckResult.Error)

        // 同源自定义 HTTPS 清单与安装包允许通过
        val customSelfHostManifest = """
            {
              "versionCode": 250,
              "versionName": "3.27.0",
              "apk_url": "https://mirror.example.org/releases/pad-time-guard.apk",
              "sha256": "$validSha",
              "size": 12582912
            }
        """.trimIndent()
        val selfHostRes = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = "https://mirror.example.org/ota/version.json",
            rawManifestJson = customSelfHostManifest,
            localCode = 248,
            localName = "3.26.1"
        )
        assertTrue(selfHostRes is CheckResult.HasUpdate)

        // 官网页面 manifest 指向受信任 gitlab.com / altjz.gitlab.io / sprout.cqw.dpdns.org 允许通过
        assertTrue(
            SilentApkUpdater.isTrustedUpdateManifestAndApkOrigin(
                "https://sprout.cqw.dpdns.org/version.json",
                "https://gitlab.com/api/v4/projects/88703576/packages/generic/pad-time-guard/v3.26.2/pad.apk"
            )
        )
        assertTrue(
            SilentApkUpdater.isTrustedUpdateManifestAndApkOrigin(
                "https://gitlab.com/version.json",
                "https://ALTJZ.GITLAB.IO/pad.apk"
            )
        )
        assertFalse(
            SilentApkUpdater.isTrustedUpdateManifestAndApkOrigin(
                "https://gitlab.com/version.json",
                "https://gitlab.com.evil.example/pad.apk"
            )
        )
    }

    @Test
    fun enforcesFiveMinuteTotalDownloadDeadline() {
        val startNs = 1_000_000_000L
        assertFalse(
            SilentApkUpdater.isDownloadDeadlineExceeded(
                startedNs = startNs,
                nowNs = startNs + (SilentApkUpdater.MAX_DOWNLOAD_DURATION_MS - 1L) * 1_000_000L
            )
        )
        assertTrue(
            SilentApkUpdater.isDownloadDeadlineExceeded(
                startedNs = startNs,
                nowNs = startNs + SilentApkUpdater.MAX_DOWNLOAD_DURATION_MS * 1_000_000L
            )
        )
    }

    @Test
    fun validatesDownloadedApkMetadataPackageVersionConsistencyAndCerts() {
        val certA = setOf("aabbccdd")
        val certB = setOf("11223344")

        // 正常升级：包名一致、archiveVersionCode == manifestVersionCode > localVersionCode 且证书匹配
        assertTrue(
            SilentApkUpdater.validateDownloadedApkMetadata(
                expectedPackage = "com.tjz.padguard",
                archivePackage = "com.tjz.padguard",
                localVersionCode = 248,
                manifestVersionCode = 249,
                archiveVersionCode = 249L,
                installedCertDigests = certA,
                archiveCertDigests = certA
            ).isSuccess
        )

        // APK 实际 versionCode 与清单声明不一致（即使仍大于 localCode）-> 拒绝
        assertTrue(
            SilentApkUpdater.validateDownloadedApkMetadata(
                expectedPackage = "com.tjz.padguard",
                archivePackage = "com.tjz.padguard",
                localVersionCode = 248,
                manifestVersionCode = 250,
                archiveVersionCode = 249L,
                installedCertDigests = certA,
                archiveCertDigests = certA
            ).isFailure
        )

        // 未高于本地版本 -> 拒绝
        assertTrue(
            SilentApkUpdater.validateDownloadedApkMetadata(
                expectedPackage = "com.tjz.padguard",
                archivePackage = "com.tjz.padguard",
                localVersionCode = 248,
                manifestVersionCode = 248,
                archiveVersionCode = 248L,
                installedCertDigests = certA,
                archiveCertDigests = certA
            ).isFailure
        )

        // 包名不匹配或证书不匹配 -> 拒绝
        assertTrue(
            SilentApkUpdater.validateDownloadedApkMetadata(
                expectedPackage = "com.tjz.padguard",
                archivePackage = "com.evil.fake",
                localVersionCode = 248,
                manifestVersionCode = 249,
                archiveVersionCode = 249L,
                installedCertDigests = certA,
                archiveCertDigests = certA
            ).isFailure
        )
        assertTrue(
            SilentApkUpdater.validateDownloadedApkMetadata(
                expectedPackage = "com.tjz.padguard",
                archivePackage = "com.tjz.padguard",
                localVersionCode = 248,
                manifestVersionCode = 249,
                archiveVersionCode = 249L,
                installedCertDigests = certA,
                archiveCertDigests = certB
            ).isFailure
        )
    }

    @Test
    fun allowsPrivateLanMirrorHttpWhileBlockingPublicHttpAndDowngrades() {
        val lanManifestJson = """
            {
              "versionCode": 266,
              "versionName": "3.31.4",
              "apk": "pad-time-guard-v3.31.4-lite.apk",
              "sha256": "$validSha",
              "size": 3145728
            }
        """.trimIndent()

        // 1. 私网 IP 局域网镜像 + 相对文件名解析 -> 通过，且解析为同源私网地址
        val lanOk = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = "http://192.168.1.10/apps/sprout-guard/version.json",
            rawManifestJson = lanManifestJson,
            localCode = 265,
            localName = "3.31.3"
        )
        assertTrue(lanOk is CheckResult.HasUpdate)
        assertEquals(
            "http://192.168.1.10/apps/sprout-guard/pad-time-guard-v3.31.4-lite.apk",
            (lanOk as CheckResult.HasUpdate).info.downloadUrl
        )

        // 2. Tailscale CGNAT 私网 IP (100.64.0.0/10) 同样允许
        assertTrue(SilentApkUpdater.isPrivateLanHost("100.88.1.2"))
        assertFalse(SilentApkUpdater.isPrivateLanHost("8.8.8.8"))
        assertFalse(SilentApkUpdater.isPrivateLanHost("gitlab.com"))

        // 3. 公网 IP 明文 HTTP -> 严格拒绝
        val publicIpHttp = SilentApkUpdater.validateAndParseManifest(
            manifestUrl = "http://8.8.8.8/apps/sprout-guard/version.json",
            rawManifestJson = lanManifestJson,
            localCode = 265,
            localName = "3.31.3"
        )
        assertTrue(publicIpHttp is CheckResult.Error)

        // 4. 严禁 HTTPS 清单降级到私网 HTTP APK
        assertFalse(
            SilentApkUpdater.isTrustedUpdateManifestAndApkOrigin(
                manifestUrl = "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json",
                apkUrl = "http://192.168.1.10/apps/sprout-guard/pad-time-guard-v3.31.4-lite.apk"
            )
        )

        // 5. 严禁私网 HTTP 清单跨主机指向另一台 HTTP 主机
        assertFalse(
            SilentApkUpdater.isTrustedUpdateManifestAndApkOrigin(
                manifestUrl = "http://192.168.1.10/apps/sprout-guard/version.json",
                apkUrl = "http://192.168.1.99/apps/sprout-guard/pad-time-guard-v3.31.4-lite.apk"
            )
        )

        // 6. expandLanMirrorUrls 正确展开并自动过滤非法公网 HTTP
        val expanded = SilentApkUpdater.expandLanMirrorUrls(
            rawBases = "http://192.168.1.10, http://8.8.8.8, http://100.88.1.2:8898",
            manifestFileName = "version-face.json"
        )
        assertEquals(
            listOf(
                "http://192.168.1.10/apps/sprout-guard/version-face.json",
                "http://100.88.1.2:8898/apps/sprout-guard/version-face.json"
            ),
            expanded
        )
    }
}
