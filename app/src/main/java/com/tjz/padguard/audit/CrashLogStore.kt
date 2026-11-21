package com.tjz.padguard.audit

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class CrashLogRecord(
    val timestamp: String,
    val level: String, // "FATAL" or "CAUGHT"
    val appVersion: String,
    val deviceInfo: String,
    val threadName: String,
    val summary: String,
    val stackTrace: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("level", level)
        put("appVersion", appVersion)
        put("deviceInfo", deviceInfo)
        put("threadName", threadName)
        put("summary", summary)
        put("stackTrace", stackTrace)
    }

    companion object {
        fun fromJson(obj: JSONObject): CrashLogRecord = CrashLogRecord(
            timestamp = obj.optString("timestamp", ""),
            level = obj.optString("level", "FATAL"),
            appVersion = obj.optString("appVersion", ""),
            deviceInfo = obj.optString("deviceInfo", ""),
            threadName = obj.optString("threadName", ""),
            summary = obj.optString("summary", ""),
            stackTrace = obj.optString("stackTrace", "")
        )
    }
}

/**
 * 持久化崩溃与异常日志仓库（存于 DeviceProtectedStorage，支持 Direct Boot 写入）：
 * - 环形缓冲最多保留最近 30 条记录，单条堆栈上限 4000 字符防止撑爆存储
 * - 支持家长端查看摘要、一键复制导出全部崩溃日志、清空日志
 */
class CrashLogStore private constructor(appContext: Context) {

    private val storageContext: Context = appContext.createDeviceProtectedStorageContext()
    private val prefs = storageContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun recordException(
        context: Context,
        level: String,
        threadName: String,
        throwable: Throwable,
        synchronous: Boolean = false
    ) = synchronized(lock) {
        val ver = runCatching {
            @Suppress("DEPRECATION")
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
            "v${pi.versionName} ($code)"
        }.getOrDefault("unknown")

        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rawStack = sw.toString()
        val record = CrashLogRecord(
            timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
            level = level,
            appVersion = ver,
            deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})",
            threadName = threadName,
            summary = "${throwable.javaClass.simpleName}: ${throwable.message ?: "(no message)"}",
            stackTrace = truncateStackTrace(rawStack)
        )
        val current = getRecordsLocked().toMutableList()
        current.add(0, record)
        val trimmed = trimRecords(current, MAX_RECORDS)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        val editor = prefs.edit().putString(KEY_LOGS_JSON, arr.toString())
        if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    fun getRecords(): List<CrashLogRecord> = synchronized(lock) {
        getRecordsLocked()
    }

    private fun getRecordsLocked(): List<CrashLogRecord> {
        val raw = prefs.getString(KEY_LOGS_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(CrashLogRecord.fromJson(it)) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun clearAll() = synchronized(lock) {
        prefs.edit().remove(KEY_LOGS_JSON).apply()
    }

    fun exportAllAsText(): String = formatRecordsForExport(getRecords())

    /** 记录本次致命崩溃时间戳并返回最近 30 秒内的连续崩溃次数（用于防崩溃重启死循环） */
    fun markFatalCrashAndCountRecent(nowMs: Long): Int = synchronized(lock) {
        val raw = prefs.getString(KEY_RECENT_FATAL_TS, "") ?: ""
        val recent = raw.split(",")
            .mapNotNull { it.toLongOrNull() }
            .filter { nowMs - it in 0L..30_000L }
            .toMutableList()
        recent.add(nowMs)
        prefs.edit().putString(KEY_RECENT_FATAL_TS, recent.joinToString(",")).commit()
        recent.size
    }

    companion object {
        private const val PREF_NAME = "pad_time_guard_crash_logs"
        private const val KEY_LOGS_JSON = "crash_records_json"
        private const val KEY_RECENT_FATAL_TS = "recent_fatal_timestamps"
        const val MAX_RECORDS = 30
        const val MAX_STACK_CHARS = 4000

        @Volatile
        private var instance: CrashLogStore? = null

        fun get(context: Context): CrashLogStore {
            return instance ?: synchronized(this) {
                instance ?: CrashLogStore(context.applicationContext).also { instance = it }
            }
        }

        fun truncateStackTrace(raw: String, maxChars: Int = MAX_STACK_CHARS): String {
            if (raw.length <= maxChars) return raw
            return raw.substring(0, maxChars) + "\n... [truncated ${raw.length - maxChars} chars]"
        }

        fun trimRecords(records: List<CrashLogRecord>, maxCount: Int = MAX_RECORDS): List<CrashLogRecord> {
            return if (records.size <= maxCount) records else records.subList(0, maxCount)
        }

        fun formatRecordsForExport(records: List<CrashLogRecord>): String {
            if (records.isEmpty()) return "当前无崩溃或异常日志记录。"
            return buildString {
                append("=== 平板专注守护 崩溃与异常诊断日志（共 ${records.size} 条）===\n\n")
                records.forEachIndexed { idx, r ->
                    append("#${idx + 1} [${r.level}] ${r.timestamp} · ${r.appVersion}\n")
                    append("设备：${r.deviceInfo} · 线程：${r.threadName}\n")
                    append("摘要：${r.summary}\n")
                    append(r.stackTrace).append("\n\n")
                }
            }
        }
    }
}
