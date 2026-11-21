package com.tjz.padguard.updater

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.tjz.padguard.kiosk.KioskController
import com.tjz.padguard.policy.PolicyStore
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Device Owner 专属静默无感自更新引擎：
 * 1. 读取公网 version.json 清单（字段格式完全兼容 tce-app-shell：versionCode / versionName / apk_url / sha256 / size / notes）
 * 2. 下载 APK 并执行大小与 SHA-256 完整性校验
 * 3. 通过 PackageInstaller.Session.commit() 静默覆盖安装自身：
 *    - 已激活 Device Owner 时系统自动跳过所有确认弹窗，更新后通过 MY_PACKAGE_REPLACED 自动拉回受控桌面（体验等同热更）
 *    - 未激活 Device Owner 时自动回退为拉起系统安装确认页
 */
class SilentApkUpdater(private val ctx: Context) {

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val notes: String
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

    fun checkUpdate(manifestUrl: String): CheckResult {
        val cleanUrl = manifestUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            return CheckResult.Error("请先填写有效的 version.json 更新清单网址")
        }
        val (localCode, localName) = localVersionInfo()
        return try {
            val (ins, _) = openGet(cleanUrl, 8_000, 15_000)
            val raw = ins.use { String(it.readBytes(), Charsets.UTF_8) }
            val obj = JSONObject(raw)
            val remoteName = obj.optString("versionName", "").trim().removePrefix("v")
            val remoteCode = obj.optInt("versionCode", -1)
            val apkUrl = obj.optString("apk_url", "").trim().ifBlank {
                val apkFile = obj.optString("apk", "").trim().trimStart('/')
                if (apkFile.isNotBlank()) URL(URL(cleanUrl), apkFile).toString() else ""
            }
            if (apkUrl.isBlank()) {
                return CheckResult.Error("清单缺少 apk_url 下载地址")
            }
            val info = UpdateInfo(
                versionCode = remoteCode,
                versionName = remoteName.ifBlank { "code-$remoteCode" },
                downloadUrl = apkUrl,
                sha256 = obj.optString("sha256", "").trim(),
                sizeBytes = obj.optLong("size", -1L),
                notes = obj.optString("notes", "")
            )
            if (isRemoteNewer(remoteCode, remoteName, localCode, localName)) {
                CheckResult.HasUpdate(info)
            } else {
                CheckResult.UpToDate(localName, localCode)
            }
        } catch (e: Exception) {
            CheckResult.Error("检查更新失败：${e.message}")
        }
    }

    fun downloadAndCommitInstall(
        info: UpdateInfo,
        onStatus: (String) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit = { _, _, _ -> }
    ): Result<Unit> {
        val dir = File(ctx.filesDir, "padguard_update").apply { mkdirs() }
        val tmpFile = File(dir, "downloading.apk")
        val apkFile = File(dir, "update.apk")

        return try {
            onStatus("正在下载新版本 v${info.versionName}...")
            onProgress(0L, info.sizeBytes.coerceAtLeast(0L), 0)
            val (ins, headerLen) = openGet(info.downloadUrl, 12_000, 90_000)
            val total = if (info.sizeBytes > 0) info.sizeBytes else headerLen
            ins.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(1 shl 16)
                    var read = 0L
                    var lastEmitMs = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        read += n
                        val now = System.currentTimeMillis()
                        val pct = if (total > 0L) ((read * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (now - lastEmitMs >= 120L || (pct >= 0 && pct != lastPct)) {
                            lastEmitMs = now
                            lastPct = pct
                            onProgress(read, total.coerceAtLeast(0L), pct)
                        }
                    }
                    onProgress(read, total.coerceAtLeast(read), 100)
                    if (total > 0 && read != total) {
                        throw IOException("文件大小不完整 ($read / $total)")
                    }
                }
            }

            if (tmpFile.length() < 64 * 1024L) {
                throw IOException("下载的安装包异常过小")
            }
            if (info.sha256.isNotBlank()) {
                onStatus("正在校验 SHA-256 完整性...")
                val actualSha = sha256Of(tmpFile)
                if (!actualSha.equals(info.sha256, ignoreCase = true)) {
                    throw IOException("SHA-256 校验未通过")
                }
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                throw IOException("暂存更新包失败")
            }

            onStatus("正在自动备份当前配置到下载目录...")
            val (_, localVer) = localVersionInfo()
            runCatching { PolicyStore.get(ctx).autoBackupToDownloads(ctx, versionTag = localVer) }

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
        var curUrl = urlStr
        for (hop in 0..5) {
            val conn = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PadTimeGuard-SilentUpdater")
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("重定向缺少目标地址")
                curUrl = URL(URL(curUrl), loc).toString()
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

    private fun isRemoteNewer(remoteCode: Int, remoteName: String, localCode: Int, localName: String): Boolean {
        if (remoteCode > 0 && localCode > 0 && remoteCode != localCode) {
            return remoteCode > localCode
        }
        val pa = remoteName.trim().removePrefix("v").split('.', '-').mapNotNull { it.toIntOrNull() }
        val pb = localName.trim().removePrefix("v").split('.', '-').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va > vb
        }
        return false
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
}
