package com.tjz.padguard.audit

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.tjz.padguard.BuildConfig
import com.tjz.padguard.security.ChildFaceStore
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class LogExportScope(val label: String) {
    ALL_LOGS("全部日志（历史审计 + 崩溃诊断）"),
    ALL_AUDIT_LOGS("全部历史审计日志"),
    CURRENT_DATE_AUDIT("当前日期审计日志"),
    CRASH_LOGS("崩溃与异常诊断日志")
}

enum class LogExportTarget {
    DEFAULT_DOWNLOADS,
    CUSTOM_LOCATION,
    CLIPBOARD
}

data class PreparedLogExport(
    val scope: LogExportScope,
    val fileName: String,
    val content: String,
    val summaryLabel: String
)

/**
 * 统一日志导出工具：
 * - 支持导出当前日期审计日志、全部历史审计日志、崩溃诊断日志，或一键打包全部日志；
 * - 支持直接写入公共下载目录（Download/SproutGuard/，Android 10+ 零权限 MediaStore），
 *   或调起系统文件选择器（SAF ACTION_CREATE_DOCUMENT，默认定位至下载目录）由家长自选位置。
 */
object LogExporter {

    private const val DOWNLOAD_SUBDIR = "SproutGuard"
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val DOWNLOAD_DOCUMENT_ID = "primary:Download"

    private val fileTsFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private val displayTsFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun sanitizeFileToken(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.trim('_').ifBlank { "log" }
    }

    fun buildDefaultFileName(
        scope: LogExportScope,
        currentDateKey: String? = null,
        filterChildId: String = "ALL",
        timestampSuffix: String = LocalDateTime.now().format(fileTsFmt)
    ): String {
        val safeTs = sanitizeFileToken(timestampSuffix)
        return when (scope) {
            LogExportScope.ALL_LOGS -> "SproutGuard_AllLogs_${safeTs}.txt"
            LogExportScope.ALL_AUDIT_LOGS -> "SproutGuard_AuditLogs_All_${safeTs}.txt"
            LogExportScope.CURRENT_DATE_AUDIT -> {
                val safeDate = sanitizeFileToken(currentDateKey?.takeIf { it.isNotBlank() } ?: safeTs)
                val cleanChild = filterChildId.trim()
                val childPart = if (cleanChild.isNotEmpty() && cleanChild != "ALL") {
                    "_${sanitizeFileToken(cleanChild)}"
                } else {
                    ""
                }
                "SproutGuard_AuditLog_${safeDate}${childPart}.txt"
            }
            LogExportScope.CRASH_LOGS -> "SproutGuard_CrashLogs_${safeTs}.txt"
        }
    }

    fun buildCombinedExportText(
        scope: LogExportScope,
        dateKeys: List<String>,
        auditDayProvider: (String) -> String,
        crashLogsText: String,
        crashRecordCount: Int,
        currentDateKey: String? = null,
        filterChildLabel: String? = null,
        generatedAtText: String = "",
        appVersion: String = ""
    ): String {
        val normalizedDates = dateKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return when (scope) {
            LogExportScope.CURRENT_DATE_AUDIT -> {
                val targetDate = currentDateKey?.trim().takeIf { !it.isNullOrEmpty() }
                    ?: normalizedDates.firstOrNull()
                    ?: ""
                if (targetDate.isEmpty()) {
                    "当前无可供导出的审计日志。"
                } else {
                    auditDayProvider(targetDate)
                }
            }
            LogExportScope.CRASH_LOGS -> crashLogsText
            LogExportScope.ALL_AUDIT_LOGS -> buildMultiDayExportText(
                title = "青芽守护 (SproutGuard) · 全部历史审计日志",
                dateKeys = normalizedDates,
                auditDayProvider = auditDayProvider,
                includeCrashSection = false,
                crashLogsText = crashLogsText,
                crashRecordCount = crashRecordCount,
                generatedAtText = generatedAtText,
                appVersion = appVersion
            )
            LogExportScope.ALL_LOGS -> buildMultiDayExportText(
                title = "青芽守护 (SproutGuard) · 全部日志汇总（审计 + 崩溃诊断）",
                dateKeys = normalizedDates,
                auditDayProvider = auditDayProvider,
                includeCrashSection = true,
                crashLogsText = crashLogsText,
                crashRecordCount = crashRecordCount,
                generatedAtText = generatedAtText,
                appVersion = appVersion
            )
        }
    }

    private fun buildMultiDayExportText(
        title: String,
        dateKeys: List<String>,
        auditDayProvider: (String) -> String,
        includeCrashSection: Boolean,
        crashLogsText: String,
        crashRecordCount: Int,
        generatedAtText: String,
        appVersion: String
    ): String {
        return buildString {
            append("==================================================\n")
            append(title).append("\n")
            if (generatedAtText.isNotBlank()) {
                append("导出时间：").append(generatedAtText).append("\n")
            }
            if (appVersion.isNotBlank()) {
                append("应用版本：").append(appVersion).append("\n")
            }
            val dateRange = when {
                dateKeys.isEmpty() -> "无记录"
                dateKeys.size == 1 -> dateKeys.first()
                else -> "${dateKeys.last()} 至 ${dateKeys.first()}"
            }
            append("审计日志范围：共 ").append(dateKeys.size).append(" 天（").append(dateRange).append("）\n")
            if (includeCrashSection) {
                append("崩溃与异常日志：共 ").append(crashRecordCount).append(" 条\n")
            }
            append("==================================================\n\n")

            if (dateKeys.isEmpty()) {
                append("（暂无历史审计日志记录）\n\n")
            } else {
                for (dateKey in dateKeys) {
                    append("-------------------- [").append(dateKey).append("] --------------------\n")
                    append(auditDayProvider(dateKey).trimEnd()).append("\n\n")
                }
            }

            if (includeCrashSection) {
                append("==================================================\n")
                append("【崩溃与异常诊断日志】\n")
                append("==================================================\n")
                append(crashLogsText.trimEnd()).append("\n")
            }
        }
    }

    fun prepareExport(
        context: Context,
        scope: LogExportScope,
        currentDateKey: String? = null,
        filterChildId: String = "ALL"
    ): PreparedLogExport {
        val auditStore = AuditLogStore.get(context)
        val crashStore = CrashLogStore.get(context)
        val enrolled = ChildFaceStore.get(context).getProfiles().map { it.id to it.name }
        val dateKeys = auditStore.getAvailableDateKeys()
        val crashRecords = crashStore.getRecords()
        val crashText = CrashLogStore.formatRecordsForExport(crashRecords)
        val now = LocalDateTime.now()
        val generatedAt = now.format(displayTsFmt)
        val tsSuffix = now.format(fileTsFmt)
        val appVersion = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.EDITION_NAME})"

        val effectiveChildId = if (scope == LogExportScope.CURRENT_DATE_AUDIT) filterChildId else "ALL"
        val filterChildLabel = if (effectiveChildId != "ALL") {
            enrolled.firstOrNull { it.first == effectiveChildId }?.second ?: effectiveChildId
        } else {
            null
        }

        val content = buildCombinedExportText(
            scope = scope,
            dateKeys = dateKeys,
            auditDayProvider = { dk ->
                auditStore.buildPlainTextExport(
                    dateKey = dk,
                    filterChildId = effectiveChildId,
                    enrolledProfiles = enrolled
                )
            },
            crashLogsText = crashText,
            crashRecordCount = crashRecords.size,
            currentDateKey = currentDateKey,
            filterChildLabel = filterChildLabel,
            generatedAtText = generatedAt,
            appVersion = appVersion
        )
        val fileName = buildDefaultFileName(
            scope = scope,
            currentDateKey = currentDateKey,
            filterChildId = effectiveChildId,
            timestampSuffix = tsSuffix
        )
        val summaryLabel = when (scope) {
            LogExportScope.ALL_LOGS -> "全部日志（${dateKeys.size} 天审计 + ${crashRecords.size} 条崩溃）"
            LogExportScope.ALL_AUDIT_LOGS -> "全部历史审计日志（${dateKeys.size} 天）"
            LogExportScope.CURRENT_DATE_AUDIT -> "当日审计日志（${currentDateKey ?: dateKeys.firstOrNull().orEmpty()}）"
            LogExportScope.CRASH_LOGS -> "崩溃诊断日志（${crashRecords.size} 条）"
        }
        return PreparedLogExport(
            scope = scope,
            fileName = fileName,
            content = content,
            summaryLabel = summaryLabel
        )
    }

    /** 构造指向系统公共 Download 目录的 SAF 初始位置 URI（minSdk = 28，直接支持 EXTRA_INITIAL_URI） */
    fun buildDefaultDownloadsInitialUri(): Uri {
        return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, DOWNLOAD_DOCUMENT_ID)
    }

    /** 创建系统文件保存选择器 Intent（默认打开下载目录，用户可自由切换任意目录） */
    fun createSaveDocumentIntent(suggestedFileName: String): Intent {
        return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, suggestedFileName)
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, buildDefaultDownloadsInitialUri())
        }
    }

    /**
     * 直接保存到系统公共下载目录（Download/SproutGuard/）：
     * - Android 10+ (API 29+) 通过 MediaStore.Downloads 写入，无需存储权限；
     * - Android 9 (API 28) 优先写入公共 Download/SproutGuard，若无写权限则自动回退到应用外部 Download 目录。
     */
    fun saveToDownloadsDirectory(
        context: Context,
        fileName: String,
        content: String
    ): Result<String> = runCatching {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOAD_SUBDIR"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法在下载目录创建日志文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("无法打开下载目录文件写入流")
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            "Download/$DOWNLOAD_SUBDIR/$fileName"
        } else {
            @Suppress("DEPRECATION")
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DOWNLOAD_SUBDIR
            )
            val targetDir = if ((publicDir.exists() || publicDir.mkdirs()) && publicDir.canWrite()) {
                publicDir
            } else {
                val appDl = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                File(appDl, DOWNLOAD_SUBDIR).apply { mkdirs() }
            }
            val outFile = File(targetDir, fileName)
            outFile.writeBytes(bytes)
            outFile.absolutePath
        }
    }

    fun writeTextToUri(context: Context, uri: Uri, content: String): Result<Unit> = runCatching {
        val out = context.contentResolver.openOutputStream(uri, "wt")
            ?: context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法打开目标文件写入流")
        out.use { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
            stream.flush()
        }
    }

    fun resolveDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()
}
