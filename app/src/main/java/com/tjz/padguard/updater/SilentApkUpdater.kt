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

    data class PatchInfo(
        val fromVersionCode: Int,
        val fromSha256: String,
        val patchUrl: String,
        val sha256: String,
        val sizeBytes: Long
    )

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val notes: String,
        val manifestUrl: String = "",
        val patches: List<PatchInfo> = emptyList()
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
        if (!isValidUpdateUrl(cleanUrl)) {
            return CheckResult.Error("更新清单地址必须使用 https:// 或私网 IP 局域网镜像 http://")
        }
        val (localCode, localName) = localVersionInfo()
        val isLan = isPrivateLanHttpUrl(cleanUrl)
        return try {
            val (ins, _) = openGet(
                cleanUrl,
                connectTimeoutMs = if (isLan) 2_000 else 8_000,
                readTimeoutMs = if (isLan) 4_000 else 15_000
            )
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

    /**
     * 多源顺序检查：优先尝试局域网镜像源（短超时 2s），失败后自动无感回退至 GitLab 公网源。
     */
    fun checkUpdateWithFallbacks(
        candidateUrls: List<String>,
        allowSameVersion: Boolean = false
    ): CheckResult {
        val cleaned = candidateUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) {
            return CheckResult.Error("未配置可用的更新清单地址")
        }
        var lastError: CheckResult.Error? = null
        for (url in cleaned) {
            when (val res = checkUpdate(url, allowSameVersion = allowSameVersion)) {
                is CheckResult.HasUpdate, is CheckResult.UpToDate -> return res
                is CheckResult.Error -> lastError = res
            }
        }
        return lastError ?: CheckResult.Error("所有更新源均不可用")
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
        if (!isValidUpdateUrl(info.downloadUrl)) {
            return Result.failure(SecurityException("安装包下载地址必须使用 https:// 或私网 IP 局域网镜像 http://"))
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
        val patchTmpFile = File(dir, "downloading.apkpatch")
        val apkFile = File(dir, "update.apk")

        return try {
            var preparedByPatch = false
            val matchingPatch = selectMatchingPatch(info, localCode)
            if (matchingPatch != null) {
                preparedByPatch = runCatching {
                    val baseApk = File(ctx.applicationInfo.sourceDir)
                    val baseSha = ApkPatcher.sha256Hex(baseApk)
                    if (!baseSha.equals(matchingPatch.fromSha256, ignoreCase = true)) {
                        throw SecurityException("本地基准 APK 摘要未命中增量补丁")
                    }
                    if (!isTrustedUpdateManifestAndApkOrigin(effectiveManifestUrl, matchingPatch.patchUrl) ||
                        !isValidUpdateUrl(matchingPatch.patchUrl)
                    ) {
                        throw SecurityException("增量补丁下载地址不受信任")
                    }
                    val patchMb = String.format("%.2f MB", matchingPatch.sizeBytes / (1024.0 * 1024.0))
                    onStatus("正在增量下载补丁 v${info.versionName}（$patchMb）...")
                    downloadFileBounded(
                        url = matchingPatch.patchUrl,
                        targetFile = patchTmpFile,
                        expectedTotal = matchingPatch.sizeBytes,
                        onProgress = onProgress
                    )
                    onStatus("正在校验增量补丁完整性...")
                    val actualPatchSha = sha256Of(patchTmpFile)
                    if (!actualPatchSha.equals(matchingPatch.sha256, ignoreCase = true)) {
                        throw SecurityException("增量补丁 SHA-256 校验未通过")
                    }
                    onStatus("正在本地合成新版安装包 v${info.versionName}...")
                    ApkPatcher.applyPatch(
                        baseApk = baseApk,
                        patchFile = patchTmpFile,
                        outputApk = tmpFile,
                        expectedNewSha256 = info.sha256,
                        expectedNewSize = info.sizeBytes
                    )
                    true
                }.getOrElse {
                    patchTmpFile.delete()
                    tmpFile.delete()
                    onStatus("增量补丁未命中或合成失败，自动回退全量下载 v${info.versionName}...")
                    false
                }
                patchTmpFile.delete()
            }

            if (!preparedByPatch) {
                onStatus("正在下载新版本 v${info.versionName}...")
                downloadFileBounded(
                    url = info.downloadUrl,
                    targetFile = tmpFile,
                    expectedTotal = info.sizeBytes,
                    onProgress = onProgress
                )
            }

            if (tmpFile.length() != info.sizeBytes || tmpFile.length() <= MIN_APK_BYTES) {
                throw IOException("安装包大小校验异常")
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
            patchTmpFile.delete()
            tmpFile.delete()
            Result.failure(e)
        }
    }

    private fun selectMatchingPatch(info: UpdateInfo, localCode: Int): PatchInfo? {
        if (info.patches.isEmpty()) return null
        val srcPath = ctx.applicationInfo?.sourceDir ?: return null
        val baseApk = File(srcPath)
        if (!baseApk.isFile || !baseApk.canRead()) return null
        return info.patches.firstOrNull { it.fromVersionCode == localCode }
    }

    private fun downloadFileBounded(
        url: String,
        targetFile: File,
        expectedTotal: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit
    ) {
        onProgress(0L, expectedTotal, 0)
        val downloadStartedNs = System.nanoTime()
        val (ins, _) = openGet(url, 12_000, 90_000)
        ins.use { input ->
            FileOutputStream(targetFile).use { fos ->
                val buf = ByteArray(1 shl 16)
                var read = 0L
                var lastEmitMs = 0L
                var lastPct = -1
                while (true) {
                    if (isDownloadDeadlineExceeded(downloadStartedNs, System.nanoTime())) {
                        throw IOException("下载总耗时超过 5 分钟安全上限，已中止")
                    }
                    val n = input.read(buf)
                    if (n < 0) break
                    if (isDownloadDeadlineExceeded(downloadStartedNs, System.nanoTime())) {
                        throw IOException("下载总耗时超过 5 分钟安全上限，已中止")
                    }
                    read += n
                    if (read > MAX_APK_BYTES || read > expectedTotal) {
                        throw IOException("下载字节数超出预期上限 ($read > $expectedTotal)")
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
        if (!isValidUpdateUrl(curUrl)) {
            throw IOException("仅允许 HTTPS 或私网 IP 局域网镜像下载连接")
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
                val nextUrlRes = resolveSafeRedirectUrl(curUrl, loc)
                curUrl = nextUrlRes.getOrElse { err ->
                    throw IOException(err.message ?: "禁止重定向降级至不受信任地址")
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
        const val MIN_PATCH_BYTES: Long = 82L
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

        /**
         * 仅匹配 RFC1918 私网、Tailscale CGNAT (100.64.0.0/10) 与回环 IPv4 字面量，严禁放行公网 IP 或域名明文。
         */
        fun isPrivateLanHost(host: String): Boolean {
            val clean = host.trim()
            val parts = clean.split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return false
                val v = p.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            val a = octets[0]
            val b = octets[1]
            return a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                a == 127
        }

        fun isPrivateLanHttpUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true)) return false
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
            return parsed.protocol.equals("http", ignoreCase = true) && isPrivateLanHost(parsed.host)
        }

        fun isValidUpdateUrl(rawUrl: String): Boolean =
            isValidHttpsUrl(rawUrl) || isPrivateLanHttpUrl(rawUrl)

        private fun effectivePort(url: URL): Int = when {
            url.port > 0 -> url.port
            url.protocol.equals("https", ignoreCase = true) -> 443
            url.protocol.equals("http", ignoreCase = true) -> 80
            else -> -1
        }

        /**
         * 将逗号/换行分隔的局域网镜像基址（如 http://192.168.x.x）展开为对应风味的完整清单 URL 列表。
         */
        fun expandLanMirrorUrls(rawBases: String, manifestFileName: String): List<String> {
            val cleanFile = manifestFileName.trim().trimStart('/')
            if (cleanFile.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>()
            for (token in rawBases.split(',', '\n', ';')) {
                val base = token.trim().trimEnd('/')
                if (base.isEmpty()) continue
                val candidate = if (base.endsWith(".json", ignoreCase = true)) {
                    base
                } else {
                    "$base/apps/sprout-guard/$cleanFile"
                }
                if (isValidUpdateUrl(candidate)) {
                    out.add(candidate)
                }
            }
            return out.toList()
        }

        fun isTrustedUpdateManifestAndApkOrigin(manifestUrl: String, apkUrl: String): Boolean {
            if (!isValidUpdateUrl(manifestUrl) || !isValidUpdateUrl(apkUrl)) return false
            val mParsed = runCatching { URL(manifestUrl.trim()) }.getOrNull() ?: return false
            val aParsed = runCatching { URL(apkUrl.trim()) }.getOrNull() ?: return false
            val manifestHost = mParsed.host.lowercase().takeIf { it.isNotBlank() } ?: return false
            val apkHost = aParsed.host.lowercase().takeIf { it.isNotBlank() } ?: return false

            // 严禁 HTTPS 清单降级到任何 HTTP 下载地址
            if (mParsed.protocol.equals("https", ignoreCase = true)) {
                if (!aParsed.protocol.equals("https", ignoreCase = true)) return false
                return apkHost == manifestHost || apkHost in TRUSTED_OTA_HOSTS
            }
            // 私网 HTTP 清单：APK 仅允许同主机同端口 HTTP，或受信任公网 HTTPS
            return if (aParsed.protocol.equals("http", ignoreCase = true)) {
                isPrivateLanHost(apkHost) &&
                    apkHost == manifestHost &&
                    effectivePort(aParsed) == effectivePort(mParsed)
            } else {
                apkHost in TRUSTED_OTA_HOSTS
            }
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

        fun resolveSafeRedirectUrl(currentUrl: String, locationHeader: String?): Result<String> {
            if (isValidHttpsUrl(currentUrl)) {
                return resolveSafeRedirectHttpsUrl(currentUrl, locationHeader)
            }
            if (!isPrivateLanHttpUrl(currentUrl)) {
                return Result.failure(SecurityException("初始请求地址不受信任"))
            }
            val cleanLoc = locationHeader?.trim().orEmpty()
            if (cleanLoc.isEmpty()) {
                return Result.failure(IOException("重定向响应缺少 Location 地址"))
            }
            val curParsed = runCatching { URL(currentUrl.trim()) }.getOrNull()
                ?: return Result.failure(IOException("当前地址格式非法"))
            val resolved = runCatching { URL(curParsed, cleanLoc).toString() }
                .getOrElse { return Result.failure(IOException("重定向目标地址格式非法")) }
            if (isValidHttpsUrl(resolved)) {
                return Result.success(resolved)
            }
            val nextParsed = runCatching { URL(resolved) }.getOrNull()
                ?: return Result.failure(IOException("重定向目标地址格式非法"))
            if (isPrivateLanHttpUrl(resolved) &&
                nextParsed.host.equals(curParsed.host, ignoreCase = true) &&
                effectivePort(nextParsed) == effectivePort(curParsed)
            ) {
                return Result.success(resolved)
            }
            return Result.failure(SecurityException("拒绝局域网重定向至跨主机明文地址：$resolved"))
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
            if (!isValidUpdateUrl(cleanManifestUrl)) {
                return CheckResult.Error("更新清单地址必须使用 https:// 或私网 IP 局域网镜像 http://")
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
            if (apkUrl.isBlank() || !isValidUpdateUrl(apkUrl)) {
                return CheckResult.Error("更新清单缺少合法的安装包下载地址")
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
            val parsedPatches = parseValidatedPatches(
                manifestUrl = cleanManifestUrl,
                rawPatches = obj["patches"],
                fullApkSizeBytes = sizeBytes
            )
            val info = UpdateInfo(
                versionCode = remoteCode,
                versionName = remoteName.ifBlank { "code-$remoteCode" },
                downloadUrl = apkUrl,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                notes = MiniJson.optString(obj, "notes", ""),
                manifestUrl = cleanManifestUrl,
                patches = parsedPatches
            )
            return CheckResult.HasUpdate(info)
        }

        private fun parseValidatedPatches(
            manifestUrl: String,
            rawPatches: Any?,
            fullApkSizeBytes: Long
        ): List<PatchInfo> {
            val list = rawPatches as? List<*> ?: return emptyList()
            val out = ArrayList<PatchInfo>()
            for (item in list) {
                @Suppress("UNCHECKED_CAST")
                val map = item as? Map<String, Any?> ?: continue
                val fromCode = MiniJson.optInt(map, "fromVersionCode", -1)
                if (fromCode <= 0) continue
                val fromSha = MiniJson.optString(map, "fromSha256", "").trim().lowercase()
                if (!isValidSha256Hex(fromSha)) continue
                val patchSha = MiniJson.optString(map, "sha256", "").trim().lowercase()
                if (!isValidSha256Hex(patchSha)) continue
                val patchSize = MiniJson.optLong(map, "size", -1L)
                if (patchSize < MIN_PATCH_BYTES || patchSize >= fullApkSizeBytes) continue
                val rawPatchUrl = MiniJson.optString(map, "patch_url", "").trim()
                val resolvedUrl = if (rawPatchUrl.isNotEmpty()) {
                    rawPatchUrl
                } else {
                    val patchFile = MiniJson.optString(map, "patch", "").trim().trimStart('/')
                    if (patchFile.isNotEmpty()) {
                        runCatching { URL(URL(manifestUrl), patchFile).toString() }.getOrDefault("")
                    } else {
                        ""
                    }
                }
                if (resolvedUrl.isBlank() ||
                    !isValidUpdateUrl(resolvedUrl) ||
                    !isTrustedUpdateManifestAndApkOrigin(manifestUrl, resolvedUrl)
                ) {
                    continue
                }
                out.add(
                    PatchInfo(
                        fromVersionCode = fromCode,
                        fromSha256 = fromSha,
                        patchUrl = resolvedUrl,
                        sha256 = patchSha,
                        sizeBytes = patchSize
                    )
                )
            }
            return out
        }
    }
}
