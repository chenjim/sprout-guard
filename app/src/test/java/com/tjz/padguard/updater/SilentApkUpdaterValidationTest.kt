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
    }
}
