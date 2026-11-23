package com.tjz.padguard.updater

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.util.MiniJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Device Owner 专属静默无感自更新引擎（VULN-13 深度加固版）：
 * 1. 全跳强制 HTTPS（严禁 http:// 或重定向降级至 http://）；
 * 2. 更新清单读取硬上限 64 KB，强制要求合法 64 位十六进制 SHA-256 与合法包体积边界（64KB ~ 150MB）；
 * 3. 严格要求 remoteCode > localCode（移除 versionName 字符串回退，杜绝同版本或降级重装）；
 * 4. 下载完成后、提交安装会话前，预校验 APK 包名、版本号与签名证书 SHA-256 严格一致；
 * 5. 升级前自动配置备份迁入应用私有目录 filesDir/auto_backups（不再写入公共 Download）。
 */
class SilentApkUpdater(private val ctx: Context) {

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val notes: String,
        val manifestUrl: String = ""
    )

    sealed class CheckResult {
        data class HasUpdate(val info: UpdateInfo) : CheckResult()
        data class UpToDate(val currentVersion: String, val currentCode: Int) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun localVersionInfo(): Pair<Int, String> {
        return try {
            @Suppress("DEPRECATION")
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode
            }
            code to (pi.versionName ?: "1.0.0")
        } catch (_: Exception) {
            100 to "1.0.0"
        }
    }

    fun checkUpdate(manifestUrl: String, allowSameVersion: Boolean = false): CheckResult {
        val cleanUrl = manifestUrl.trim()
        if (!isValidHttpsUrl(cleanUrl)) {
            return CheckResult.Error("更新清单地址必须使用 https:// 安全协议")
        }
        val (localCode, localName) = localVersionInfo()
        return try {
            val (ins, _) = openGet(cleanUrl, 8_000, 15_000)
            val raw = ins.use { readBoundedUtf8(it, MAX_MANIFEST_BYTES) }
            validateAndParseManifest(
                manifestUrl = cleanUrl,
                rawManifestJson = raw,
                localCode = localCode,
                localName = localName,
                allowSameVersion = allowSameVersion
            )
        } catch (e: Exception) {
            CheckResult.Error("检查更新失败：${e.message}")
        }
    }

    fun downloadAndCommitInstall(
        info: UpdateInfo,
        allowSameVersion: Boolean = false,
        onStatus: (String) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> }
    ): Result<Unit> {
        val (localCode, localVer) = localVersionInfo()
        val effectiveManifestUrl = info.manifestUrl.ifBlank { PolicyStore.get(ctx).updateManifestUrl }
        if (!isTrustedUpdateManifestAndApkOrigin(effectiveManifestUrl, info.downloadUrl)) {
            return Result.failure(SecurityException("安装包下载地址域名不受信任或与更新清单来源不一致"))
        }
        if (!isValidHttpsUrl(info.downloadUrl)) {
            return Result.failure(SecurityException("安装包下载地址必须使用 https:// 安全协议"))
        }
        if (!isValidSha256Hex(info.sha256)) {
            return Result.failure(SecurityException("缺少合法的 64 位 SHA-256 完整性摘要"))
        }
        if (info.sizeBytes <= MIN_APK_BYTES || info.sizeBytes > MAX_APK_BYTES) {
            return Result.failure(SecurityException("清单声明的安装包体积超出安全边界"))
        }
        if (!isAllowedVersionCode(info.versionCode, localCode, allowSameVersion)) {
            return Result.failure(SecurityException("目标版本 (${info.versionCode}) 未高于当前版本 ($localCode)"))
        }

        val dir = File(ctx.filesDir, "padguard_update").apply { mkdirs() }
        val tmpFile = File(dir, "downloading.apk")
        val apkFile = File(dir, "update.apk")

        return try {
            onStatus("正在下载新版本 v${info.versionName}...")
            onProgress(0L, info.sizeBytes, 0)
            val downloadStartedNs = System.nanoTime()
            val (ins, _) = openGet(info.downloadUrl, 12_000, 90_000)
            val expectedTotal = info.sizeBytes
            ins.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(1 shl 16)
                    var read = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1
                    while (true) {
                        if (isDownloadDeadlineExceeded(downloadStartedNs, System.nanoTime())) {
                            throw IOException("安装包下载总耗时超过 5 分钟安全上限，已中止")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (isDownloadDeadlineExceeded(downloadStartedNs, System.nanoTime())) {
                            throw IOException("安装包下载总耗时超过 5 分钟安全上限，已中止")
                        }
                        read += n
                        if (read > MAX_APK_BYTES || read > expectedTotal) {
                            throw IOException("安装包下载字节数超出预期上限 ($read > $expectedTotal)")
                        }
                        fos.write(buf, 0, n)
                        val now = System.currentTimeMillis()
                        val pct = ((read * 100L) / expectedTotal).toInt().coerceIn(0, 100)
                        if (now - lastEmitMs >= 120L || pct != lastPct) {
                            lastEmitMs = now
                            lastPct = pct
                            onProgress(read, expectedTotal, pct)
                        }
                    }
                    if (read != expectedTotal) {
                        throw IOException("文件大小不完整 ($read / $expectedTotal)")
                    }
                    onProgress(read, expectedTotal, 100)
                }
            }

            if (tmpFile.length() != expectedTotal || tmpFile.length() <= MIN_APK_BYTES) {
                throw IOException("下载的安装包大小校验异常")
            }

            onStatus("正在校验 SHA-256 完整性...")
            val actualSha = sha256Of(tmpFile)
            if (!actualSha.equals(info.sha256, ignoreCase = true)) {
                throw SecurityException("SHA-256 校验未通过")
            }

            onStatus("正在校验安装包签名与版本...")
            verifyDownloadedApkArchive(tmpFile, localCode, info.versionCode, allowSameVersion)

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                throw IOException("暂存更新包失败")
            }

            onStatus("正在自动备份当前配置到私有安全目录...")
            runCatching { PolicyStore.get(ctx).autoBackupToPrivateDir(ctx, versionTag = localVer) }

            onStatus("正在静默安装更新（无需手动确认）...")
            if (PolicyStore.get(ctx).isKioskLockedMode) {
                KioskController.syncEnforcementPolicies(ctx)
            }
            commitPackageInstallerSession(apkFile)
            Result.success(Unit)
        } catch (e: Exception) {
            tmpFile.delete()
            Result.failure(e)
        }
    }

    private fun verifyDownloadedApkArchive(
        apkFile: File,
        localCode: Int,
        manifestVersionCode: Int,
        allowSameVersion: Boolean = false
    ) {
        val pm = ctx.packageManager
        val archiveInfo: PackageInfo = getPackageArchiveInfoWithCerts(pm, apkFile.absolutePath)
            ?: throw SecurityException("无法解析下载的 APK 安装包结构")

        val installedInfo: PackageInfo = getInstalledPackageInfoWithCerts(pm, ctx.packageName)
            ?: throw SecurityException("无法读取当前应用签名信息")

        val archiveVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }
        val installedCertDigests = extractSigningCertSha256Set(installedInfo)
        val archiveCertDigests = extractSigningCertSha256Set(archiveInfo)

        validateDownloadedApkMetadata(
            expectedPackage = ctx.packageName,
            archivePackage = archiveInfo.packageName.orEmpty(),
            localVersionCode = localCode,
            manifestVersionCode = manifestVersionCode,
            archiveVersionCode = archiveVersionCode,
            installedCertDigests = installedCertDigests,
            archiveCertDigests = archiveCertDigests,
            allowSameVersion = allowSameVersion
        ).getOrThrow()
    }

    private fun getPackageArchiveInfoWithCerts(pm: PackageManager, archivePath: String): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                archivePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }

    private fun getInstalledPackageInfoWithCerts(pm: PackageManager, pkg: String): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                pkg,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }

    private fun extractSigningCertSha256Set(pkgInfo: PackageInfo): Set<String> {
        val signingInfo = pkgInfo.signingInfo ?: return emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        } ?: return emptySet()
        val result = LinkedHashSet<String>()
        for (sig in sigs) {
            val bytes = sig?.toByteArray() ?: continue
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            result.add(digest.joinToString("") { "%02x".format(it) })
        }
        return result
    }

    private fun commitPackageInstallerSession(apkFile: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            FileInputStream(apkFile).use { fis ->
                session.openWrite("pad_time_guard_base", 0, apkFile.length()).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = fis.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    session.fsync(out)
                }
            }

            val callbackIntent = Intent(ctx, SilentInstallResultReceiver::class.java)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(ctx, sessionId, callbackIntent, flags)
            session.commit(pi.intentSender)
        } catch (e: Exception) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }

    private fun openGet(urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<InputStream, Long> {
        var curUrl = urlStr.trim()
        if (!isValidHttpsUrl(curUrl)) {
            throw IOException("仅允许 HTTPS 安全下载连接")
        }
        for (hop in 0..5) {
            val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "PadTimeGuard-SilentUpdater")
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                val nextUrlRes = resolveSafeRedirectHttpsUrl(curUrl, loc)
                curUrl = nextUrlRes.getOrElse { err ->
                    throw IOException(err.message ?: "禁止重定向降级至非 HTTPS 地址")
                }
                continue
            }
            if (code != 200) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn.inputStream to conn.contentLengthLong
        }
        throw IOException("重定向次数过多")
    }

    private fun sha256Of(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { fis ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val LITE_EDITION_MANIFEST_URL: String =
            "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json"
        const val FACE_EDITION_MANIFEST_URL: String =
            "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version-face.json"
        const val MAX_MANIFEST_BYTES: Int = 64 * 1024
        const val MIN_APK_BYTES: Long = 64 * 1024L
        const val MAX_APK_BYTES: Long = 150L * 1024L * 1024L
        const val MAX_DOWNLOAD_DURATION_MS: Long = 5 * 60 * 1000L
        val TRUSTED_OTA_HOSTS: Set<String> = setOf(
            "gitlab.com",
            "altjz.gitlab.io",
            "sprout.cqw.dpdns.org"
        )
        private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

        fun isValidHttpsUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) return false
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
            return parsed.protocol.equals("https", ignoreCase = true) && parsed.host.isNotBlank()
        }

        fun isTrustedUpdateManifestAndApkOrigin(manifestUrl: String, apkUrl: String): Boolean {
            if (!isValidHttpsUrl(manifestUrl) || !isValidHttpsUrl(apkUrl)) return false
            val manifestHost = runCatching { URL(manifestUrl.trim()).host.lowercase() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return false
            val apkHost = runCatching { URL(apkUrl.trim()).host.lowercase() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return false
            return apkHost == manifestHost || apkHost in TRUSTED_OTA_HOSTS
        }

        fun isDownloadDeadlineExceeded(
            startedNs: Long,
            nowNs: Long,
            maxDurationMs: Long = MAX_DOWNLOAD_DURATION_MS
        ): Boolean {
            val elapsedNs = nowNs - startedNs
            return elapsedNs >= maxDurationMs * 1_000_000L
        }

        fun validateDownloadedApkMetadata(
            expectedPackage: String,
            archivePackage: String,
            localVersionCode: Int,
            manifestVersionCode: Int,
            archiveVersionCode: Long,
            installedCertDigests: Set<String>,
            archiveCertDigests: Set<String>,
            allowSameVersion: Boolean = false
        ): Result<Unit> {
            if (archivePackage.isBlank() || archivePackage != expectedPackage) {
                return Result.failure(SecurityException("APK 包名不匹配：$archivePackage"))
            }
            val versionOk = if (allowSameVersion) {
                archiveVersionCode >= localVersionCode.toLong()
            } else {
                archiveVersionCode > localVersionCode.toLong()
            }
            if (!versionOk) {
                return Result.failure(
                    SecurityException("APK 实际版本号 ($archiveVersionCode) 未高于当前已安装版本 ($localVersionCode)")
                )
            }
            if (manifestVersionCode <= 0 || archiveVersionCode != manifestVersionCode.toLong()) {
                return Result.failure(
                    SecurityException("APK 实际版本号 ($archiveVersionCode) 与更新清单声明版本 ($manifestVersionCode) 不一致")
                )
            }
            if (installedCertDigests.isEmpty() || archiveCertDigests.isEmpty() ||
                installedCertDigests != archiveCertDigests
            ) {
                return Result.failure(SecurityException("APK 签名证书校验未通过，拒绝覆盖安装"))
            }
            return Result.success(Unit)
        }

        fun resolveSafeRedirectHttpsUrl(currentUrl: String, locationHeader: String?): Result<String> {
            if (!isValidHttpsUrl(currentUrl)) {
                return Result.failure(SecurityException("初始请求地址非 HTTPS"))
            }
            val cleanLoc = locationHeader?.trim().orEmpty()
            if (cleanLoc.isEmpty()) {
                return Result.failure(IOException("重定向响应缺少 Location 地址"))
            }
            val resolved = runCatching { URL(URL(currentUrl.trim()), cleanLoc).toString() }
                .getOrElse { return Result.failure(IOException("重定向目标地址格式非法")) }
            if (!isValidHttpsUrl(resolved)) {
                return Result.failure(SecurityException("拒绝不安全的重定向降级地址：$resolved"))
            }
            return Result.success(resolved)
        }

        fun isValidSha256Hex(raw: String): Boolean = SHA256_HEX_REGEX.matches(raw.trim())

        fun isStrictUpgradeCode(remoteCode: Int, localCode: Int): Boolean =
            remoteCode > 0 && localCode > 0 && remoteCode > localCode

        fun isAllowedVersionCode(remoteCode: Int, localCode: Int, allowSameVersion: Boolean): Boolean =
            remoteCode > 0 && localCode > 0 && (if (allowSameVersion) remoteCode >= localCode else remoteCode > localCode)

        fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_MANIFEST_BYTES): String {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("更新清单体积超过 ${maxBytes / 1024}KB 安全上限")
                }
                baos.write(buf, 0, n)
            }
            return String(baos.toByteArray(), Charsets.UTF_8)
        }

        fun validateAndParseManifest(
            manifestUrl: String,
            rawManifestJson: String,
            localCode: Int,
            localName: String,
            allowSameVersion: Boolean = false
        ): CheckResult {
            val cleanManifestUrl = manifestUrl.trim()
            if (!isValidHttpsUrl(cleanManifestUrl)) {
                return CheckResult.Error("更新清单地址必须使用 https:// 安全协议")
            }
            val rawBytesLen = rawManifestJson.toByteArray(Charsets.UTF_8).size
            if (rawBytesLen > MAX_MANIFEST_BYTES) {
                return CheckResult.Error("更新清单体积超出 64KB 安全上限")
            }
            val obj = MiniJson.parseObject(rawManifestJson)
                ?: return CheckResult.Error("更新清单 JSON 格式非法")
            val remoteCode = MiniJson.optInt(obj, "versionCode", -1)
            if (remoteCode <= 0) {
                return CheckResult.Error("更新清单缺少有效的 versionCode")
            }
            val remoteName = MiniJson.optString(obj, "versionName", "").trim().removePrefix("v")
            val rawApkUrl = MiniJson.optString(obj, "apk_url", "").trim()
            val apkUrl = if (rawApkUrl.isNotEmpty()) {
                rawApkUrl
            } else {
                val apkFile = MiniJson.optString(obj, "apk", "").trim().trimStart('/')
                if (apkFile.isNotEmpty()) {
                    runCatching { URL(URL(cleanManifestUrl), apkFile).toString() }.getOrDefault("")
                } else {
                    ""
                }
            }
            if (apkUrl.isBlank() || !isValidHttpsUrl(apkUrl)) {
                return CheckResult.Error("更新清单缺少合法的 https:// 安装包下载地址")
            }
            if (!isTrustedUpdateManifestAndApkOrigin(cleanManifestUrl, apkUrl)) {
                return CheckResult.Error("安装包下载地址域名与更新清单不同源且不在受信任 OTA 主机列表中")
            }
            val sha256 = MiniJson.optString(obj, "sha256", "").trim().lowercase()
            if (!isValidSha256Hex(sha256)) {
                return CheckResult.Error("更新清单缺少合法的 64 位 SHA-256 校验值")
            }
            val sizeBytes = MiniJson.optLong(obj, "size", -1L)
            if (sizeBytes <= MIN_APK_BYTES || sizeBytes > MAX_APK_BYTES) {
                return CheckResult.Error("更新清单安装包大小异常（须大于 64KB 且不超过 150MB）")
            }

            if (!isAllowedVersionCode(remoteCode, localCode, allowSameVersion)) {
                return CheckResult.UpToDate(localName, localCode)
            }
            val info = UpdateInfo(
                versionCode = remoteCode,
                versionName = remoteName.ifBlank { "code-$remoteCode" },
                downloadUrl = apkUrl,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                notes = MiniJson.optString(obj, "notes", ""),
                manifestUrl = cleanManifestUrl
            )
            return CheckResult.HasUpdate(info)
        }
    }
}
