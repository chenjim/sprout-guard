package com.tjz.padguard.audit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class AuditEventType(val label: String, val filterGroup: String, val isAlert: Boolean = false) {
    APP_START("启动应用", "APP"),
    APP_STOP("退出应用", "APP"),
    APP_BLOCKED("拦截/休息", "BLOCK", isAlert = true),
    WARNING_SHOWN("到期提醒", "BLOCK"),
    PIN_SUCCESS("密码通过", "AUTH"),
    PIN_FAIL("密码错误", "AUTH", isAlert = true),
    TOTP_SUCCESS("口令通过", "AUTH"),
    TOTP_FAIL("口令失败", "AUTH", isAlert = true),
    UNLOCK_MODE("桌面/解锁", "SYSTEM", isAlert = true),
    PERM_ACTION("权限操作", "SYSTEM"),
    POLICY_CHANGE("策略变更", "SYSTEM");

    companion object {
        fun fromName(raw: String?): AuditEventType =
            entries.firstOrNull { it.name == raw } ?: POLICY_CHANGE
    }
}

data class AuditEvent(
    val timestampEpochSec: Long,
    val timeText: String,
    val type: AuditEventType,
    val title: String,
    val detail: String,
    val packageName: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampEpochSec)
        put("timeText", timeText)
        put("type", type.name)
        put("title", title)
        put("detail", detail)
        if (packageName.isNotBlank()) put("pkg", packageName)
    }

    companion object {
        fun fromJson(obj: JSONObject): AuditEvent = AuditEvent(
            timestampEpochSec = obj.optLong("ts", 0L),
            timeText = obj.optString("timeText", "--:--:--"),
            type = AuditEventType.fromName(obj.optString("type")),
            title = obj.optString("title", ""),
            detail = obj.optString("detail", ""),
            packageName = obj.optString("pkg", "")
        )
    }
}

data class AppUsageSummary(
    val packageName: String,
    val appLabel: String,
    val categoryId: String,
    val categoryName: String,
    val totalSec: Int,
    val launchCount: Int,
    val blockCount: Int
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pkg", packageName)
        put("label", appLabel)
        put("catId", categoryId)
        put("catName", categoryName)
        put("totalSec", totalSec)
        put("launches", launchCount)
        put("blocks", blockCount)
    }

    companion object {
        fun fromJson(obj: JSONObject): AppUsageSummary = AppUsageSummary(
            packageName = obj.getString("pkg"),
            appLabel = obj.optString("label", obj.getString("pkg")),
            categoryId = obj.optString("catId", ""),
            categoryName = obj.optString("catName", "未分类"),
            totalSec = obj.optInt("totalSec", 0).coerceAtLeast(0),
            launchCount = obj.optInt("launches", 0).coerceAtLeast(0),
            blockCount = obj.optInt("blocks", 0).coerceAtLeast(0)
        )
    }
}

data class UsageSessionRecord(
    val packageName: String,
    val appLabel: String,
    val categoryName: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val durationSec: Int
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pkg", packageName)
        put("label", appLabel)
        put("catName", categoryName)
        put("start", startEpochSec)
        put("end", endEpochSec)
        put("dur", durationSec)
    }

    companion object {
        fun fromJson(obj: JSONObject): UsageSessionRecord = UsageSessionRecord(
            packageName = obj.optString("pkg", ""),
            appLabel = obj.optString("label", ""),
            categoryName = obj.optString("catName", "未分类"),
            startEpochSec = obj.optLong("start", 0L),
            endEpochSec = obj.optLong("end", 0L),
            durationSec = obj.optInt("dur", 0).coerceAtLeast(0)
        )
    }
}

data class DailyUsageReport(
    val dateKey: String,
    val apps: Map<String, AppUsageSummary> = emptyMap(),
    val sessions: List<UsageSessionRecord> = emptyList()
) {
    val totalUsageSec: Int
        get() = apps.values.sumOf { it.totalSec }

    val totalLaunches: Int
        get() = apps.values.sumOf { it.launchCount }

    val totalBlocks: Int
        get() = apps.values.sumOf { it.blockCount }

    fun categoryBreakdown(): List<Pair<String, Int>> {
        val grouped = linkedMapOf<String, Int>()
        apps.values.forEach { app ->
            if (app.totalSec > 0) {
                grouped[app.categoryName] = (grouped[app.categoryName] ?: 0) + app.totalSec
            }
        }
        return grouped.entries
            .map { it.key to it.value }
            .sortedByDescending { it.second }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("dateKey", dateKey)
        val appArr = JSONArray()
        apps.values.forEach { appArr.put(it.toJson()) }
        put("apps", appArr)
        val sessArr = JSONArray()
        sessions.forEach { sessArr.put(it.toJson()) }
        put("sessions", sessArr)
    }

    companion object {
        fun fromJson(obj: JSONObject): DailyUsageReport {
            val dateKey = obj.optString("dateKey", "")
            val appMap = linkedMapOf<String, AppUsageSummary>()
            val appArr = obj.optJSONArray("apps") ?: JSONArray()
            for (i in 0 until appArr.length()) {
                appArr.optJSONObject(i)?.let {
                    val a = AppUsageSummary.fromJson(it)
                    appMap[a.packageName] = a
                }
            }
            val sessList = mutableListOf<UsageSessionRecord>()
            val sessArr = obj.optJSONArray("sessions") ?: JSONArray()
            for (i in 0 until sessArr.length()) {
                sessArr.optJSONObject(i)?.let { sessList.add(UsageSessionRecord.fromJson(it)) }
            }
            return DailyUsageReport(dateKey = dateKey, apps = appMap, sessions = sessList)
        }
    }
}

class AuditLogStore private constructor(appContext: Context) {

    private val storageContext: Context = appContext.createDeviceProtectedStorageContext()
    private val logDir: File = File(storageContext.filesDir, "audit_logs").apply { mkdirs() }
    private val lock = Any()
    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun logEvent(
        type: AuditEventType,
        title: String,
        detail: String,
        packageName: String = "",
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ) = synchronized(lock) {
        val zone = ZoneId.systemDefault()
        val zdt = Instant.ofEpochSecond(nowEpochSec).atZone(zone)
        val dateKey = zdt.toLocalDate().toString()
        val timeText = zdt.toLocalTime().format(timeFmt)

        val event = AuditEvent(
            timestampEpochSec = nowEpochSec,
            timeText = timeText,
            type = type,
            title = title,
            detail = detail,
            packageName = packageName
        )
        runCatching {
            val f = eventFile(dateKey)
            f.appendText(event.toJson().toString() + "\n", Charsets.UTF_8)
        }
    }

    fun recordAppLaunch(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ) = synchronized(lock) {
        val dateKey = dateKeyOf(nowEpochSec)
        val report = loadDailyReportLocked(dateKey)
        val apps = report.apps.toMutableMap()
        val prev = apps[packageName]
        apps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = prev?.totalSec ?: 0,
            launchCount = (prev?.launchCount ?: 0) + 1,
            blockCount = prev?.blockCount ?: 0
        )
        saveDailyReportLocked(report.copy(apps = apps))
        logEvent(
            type = AuditEventType.APP_START,
            title = "启动「$appLabel」",
            detail = "分类：$categoryName（包名：$packageName）",
            packageName = packageName,
            nowEpochSec = nowEpochSec
        )
    }

    fun recordAppSessionEnd(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        startEpochSec: Long,
        endEpochSec: Long,
        durationSec: Int
    ) = synchronized(lock) {
        if (durationSec <= 0) return@synchronized
        val dateKey = dateKeyOf(endEpochSec)
        val report = loadDailyReportLocked(dateKey)
        val apps = report.apps.toMutableMap()
        val prev = apps[packageName]
        apps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = (prev?.totalSec ?: 0) + durationSec,
            launchCount = (prev?.launchCount ?: 0).coerceAtLeast(1),
            blockCount = prev?.blockCount ?: 0
        )
        val sessions = report.sessions.toMutableList()
        sessions.add(
            UsageSessionRecord(
                packageName = packageName,
                appLabel = appLabel,
                categoryName = categoryName,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                durationSec = durationSec
            )
        )
        // 单日最多保留 500 条会话记录防止文件无限膨胀
        val trimmedSessions = if (sessions.size > 500) sessions.takeLast(500) else sessions
        saveDailyReportLocked(report.copy(apps = apps, sessions = trimmedSessions))

        val durDesc = formatDurationDetail(durationSec)
        logEvent(
            type = AuditEventType.APP_STOP,
            title = "离开「$appLabel」（本次 $durDesc）",
            detail = "时段：${formatClock(startEpochSec)} - ${formatClock(endEpochSec)} · 分类：$categoryName",
            packageName = packageName,
            nowEpochSec = endEpochSec
        )
    }

    fun recordAppBlocked(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        reasonDesc: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ) = synchronized(lock) {
        val dateKey = dateKeyOf(nowEpochSec)
        val report = loadDailyReportLocked(dateKey)
        val apps = report.apps.toMutableMap()
        val prev = apps[packageName]
        apps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = prev?.totalSec ?: 0,
            launchCount = prev?.launchCount ?: 0,
            blockCount = (prev?.blockCount ?: 0) + 1
        )
        saveDailyReportLocked(report.copy(apps = apps))
        logEvent(
            type = AuditEventType.APP_BLOCKED,
            title = "拦截「$appLabel」",
            detail = reasonDesc,
            packageName = packageName,
            nowEpochSec = nowEpochSec
        )
    }

    fun getDailyReport(dateKey: String): DailyUsageReport = synchronized(lock) {
        loadDailyReportLocked(dateKey)
    }

    fun getEventsForDate(dateKey: String): List<AuditEvent> = synchronized(lock) {
        val f = eventFile(dateKey)
        if (!f.exists()) return emptyList()
        runCatching {
            f.readLines(Charsets.UTF_8)
                .filter { it.isNotBlank() }
                .mapNotNull { line -> runCatching { AuditEvent.fromJson(JSONObject(line)) }.getOrNull() }
        }.getOrDefault(emptyList())
    }

    fun getAvailableDateKeys(): List<String> = synchronized(lock) {
        val keys = linkedSetOf<String>()
        logDir.listFiles()?.forEach { f ->
            val n = f.name
            if (n.startsWith("daily_") && n.endsWith(".json")) {
                keys.add(n.removePrefix("daily_").removeSuffix(".json"))
            } else if (n.startsWith("events_") && n.endsWith(".jsonl")) {
                keys.add(n.removePrefix("events_").removeSuffix(".jsonl"))
            }
        }
        keys.add(LocalDate.now().toString())
        keys.sortedDescending()
    }

    fun pruneOldLogs(keepDays: Long = 60L) = synchronized(lock) {
        val cutoff = LocalDate.now().minusDays(keepDays)
        logDir.listFiles()?.forEach { f ->
            val rawDate = when {
                f.name.startsWith("daily_") && f.name.endsWith(".json") ->
                    f.name.removePrefix("daily_").removeSuffix(".json")
                f.name.startsWith("events_") && f.name.endsWith(".jsonl") ->
                    f.name.removePrefix("events_").removeSuffix(".jsonl")
                else -> null
            }
            val parsed = rawDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (parsed != null && parsed.isBefore(cutoff)) {
                f.delete()
            }
        }
    }

    fun buildPlainTextExport(dateKey: String): String {
        val report = getDailyReport(dateKey)
        val events = getEventsForDate(dateKey)
        val authFails = events.count { it.type == AuditEventType.PIN_FAIL || it.type == AuditEventType.TOTP_FAIL }

        return buildString {
            append("=== 平板专注守护 · 每日详尽报表 ($dateKey) ===\n")
            append("总计使用时长：").append(formatDurationDetail(report.totalUsageSec)).append("\n")
            append("应用启动次数：").append(report.totalLaunches).append(" 次\n")
            append("触发拦截/休息：").append(report.totalBlocks).append(" 次\n")
            append("密码/口令失败：").append(authFails).append(" 次\n\n")

            append("--- 分类时长分布 ---\n")
            val cats = report.categoryBreakdown()
            if (cats.isEmpty()) {
                append("（当日无使用记录）\n")
            } else {
                val total = report.totalUsageSec.coerceAtLeast(1)
                cats.forEach { (catName, sec) ->
                    val pct = (sec * 100) / total
                    append("• ").append(catName).append("：")
                        .append(formatDurationDetail(sec)).append(" (").append(pct).append("%)\n")
                }
            }

            append("\n--- 各应用使用明细 ---\n")
            val sortedApps = report.apps.values.sortedByDescending { it.totalSec }
            if (sortedApps.isEmpty()) {
                append("（当日无应用明细）\n")
            } else {
                sortedApps.forEach { a ->
                    append("• ").append(a.appLabel).append(" [").append(a.categoryName).append("]：")
                        .append(formatDurationDetail(a.totalSec))
                        .append("（启动 ").append(a.launchCount).append(" 次，拦截 ").append(a.blockCount).append(" 次）\n")
                }
            }

            append("\n--- 使用时段明细（共 ").append(report.sessions.size).append(" 段）---\n")
            report.sessions.forEach { s ->
                append("• ").append(formatClock(s.startEpochSec)).append(" - ").append(formatClock(s.endEpochSec))
                    .append("  ").append(s.appLabel).append("（").append(formatDurationDetail(s.durationSec)).append("）\n")
            }

            append("\n--- 完整事件审计日志（共 ").append(events.size).append(" 条）---\n")
            events.forEach { e ->
                append("[").append(e.timeText).append("] [").append(e.type.label).append("] ")
                    .append(e.title)
                if (e.detail.isNotBlank()) append(" — ").append(e.detail)
                append("\n")
            }
        }
    }

    private fun dailyFile(dateKey: String) = File(logDir, "daily_$dateKey.json")
    private fun eventFile(dateKey: String) = File(logDir, "events_$dateKey.jsonl")

    private fun loadDailyReportLocked(dateKey: String): DailyUsageReport {
        val f = dailyFile(dateKey)
        if (!f.exists()) return DailyUsageReport(dateKey = dateKey)
        return runCatching {
            DailyUsageReport.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrDefault(DailyUsageReport(dateKey = dateKey))
    }

    private fun saveDailyReportLocked(report: DailyUsageReport) {
        runCatching {
            dailyFile(report.dateKey).writeText(report.toJson().toString(), Charsets.UTF_8)
        }
    }

    private fun dateKeyOf(epochSec: Long): String =
        Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    fun formatClock(epochSec: Long): String =
        Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalTime().format(timeFmt)

    fun formatDurationDetail(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return when {
            h > 0 -> "${h}小时${m}分${s}秒"
            m > 0 -> "${m}分${s}秒"
            else -> "${s}秒"
        }
    }

    companion object {
        @Volatile
        private var instance: AuditLogStore? = null

        fun get(context: Context): AuditLogStore {
            return instance ?: synchronized(this) {
                instance ?: AuditLogStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
