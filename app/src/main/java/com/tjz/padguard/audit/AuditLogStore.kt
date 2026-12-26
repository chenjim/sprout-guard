package com.tjz.padguard.audit

import android.content.Context
import com.tjz.padguard.util.MiniJson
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
    val packageName: String = "",
    val childId: String = "",
    val childName: String = ""
) {
    fun toJsonString(): String = buildString {
        append('{')
        append("\"ts\":").append(timestampEpochSec).append(',')
        append("\"timeText\":").append(MiniJson.quote(timeText)).append(',')
        append("\"type\":").append(MiniJson.quote(type.name)).append(',')
        append("\"title\":").append(MiniJson.quote(title)).append(',')
        append("\"detail\":").append(MiniJson.quote(detail))
        if (packageName.isNotBlank()) {
            append(",\"pkg\":").append(MiniJson.quote(packageName))
        }
        if (childId.isNotBlank()) {
            append(",\"cid\":").append(MiniJson.quote(childId))
        }
        if (childName.isNotBlank()) {
            append(",\"cname\":").append(MiniJson.quote(childName))
        }
        append('}')
    }

    companion object {
        fun fromJsonString(raw: String): AuditEvent? {
            val obj = MiniJson.parseObject(raw) ?: return null
            return AuditEvent(
                timestampEpochSec = MiniJson.optLong(obj, "ts", 0L),
                timeText = MiniJson.optString(obj, "timeText", "--:--:--"),
                type = AuditEventType.fromName(MiniJson.optString(obj, "type", "")),
                title = MiniJson.optString(obj, "title", ""),
                detail = MiniJson.optString(obj, "detail", ""),
                packageName = MiniJson.optString(obj, "pkg", ""),
                childId = MiniJson.optString(obj, "cid", ""),
                childName = MiniJson.optString(obj, "cname", "")
            )
        }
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
    fun toJsonString(): String = buildString {
        append('{')
        append("\"pkg\":").append(MiniJson.quote(packageName)).append(',')
        append("\"label\":").append(MiniJson.quote(appLabel)).append(',')
        append("\"catId\":").append(MiniJson.quote(categoryId)).append(',')
        append("\"catName\":").append(MiniJson.quote(categoryName)).append(',')
        append("\"totalSec\":").append(totalSec.coerceAtLeast(0)).append(',')
        append("\"launches\":").append(launchCount.coerceAtLeast(0)).append(',')
        append("\"blocks\":").append(blockCount.coerceAtLeast(0))
        append('}')
    }

    companion object {
        fun fromMap(obj: Map<String, Any?>): AppUsageSummary? {
            val pkg = MiniJson.optString(obj, "pkg", "").trim()
            if (pkg.isEmpty()) return null
            return AppUsageSummary(
                packageName = pkg,
                appLabel = MiniJson.optString(obj, "label", pkg).ifBlank { pkg },
                categoryId = MiniJson.optString(obj, "catId", ""),
                categoryName = MiniJson.optString(obj, "catName", "未分类").ifBlank { "未分类" },
                totalSec = MiniJson.optInt(obj, "totalSec", 0).coerceAtLeast(0),
                launchCount = MiniJson.optInt(obj, "launches", 0).coerceAtLeast(0),
                blockCount = MiniJson.optInt(obj, "blocks", 0).coerceAtLeast(0)
            )
        }
    }
}

data class UsageSessionRecord(
    val packageName: String,
    val appLabel: String,
    val categoryName: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val durationSec: Int,
    val categoryId: String = "",
    val childId: String = "",
    val childName: String = ""
) {
    fun toJsonString(): String = buildString {
        append('{')
        append("\"pkg\":").append(MiniJson.quote(packageName)).append(',')
        append("\"label\":").append(MiniJson.quote(appLabel)).append(',')
        if (categoryId.isNotBlank()) {
            append("\"catId\":").append(MiniJson.quote(categoryId)).append(',')
        }
        append("\"catName\":").append(MiniJson.quote(categoryName)).append(',')
        append("\"start\":").append(startEpochSec).append(',')
        append("\"end\":").append(endEpochSec).append(',')
        append("\"dur\":").append(durationSec.coerceAtLeast(0))
        if (childId.isNotBlank()) {
            append(",\"cid\":").append(MiniJson.quote(childId))
        }
        if (childName.isNotBlank()) {
            append(",\"cname\":").append(MiniJson.quote(childName))
        }
        append('}')
    }

    companion object {
        fun fromMap(obj: Map<String, Any?>): UsageSessionRecord = UsageSessionRecord(
            packageName = MiniJson.optString(obj, "pkg", ""),
            appLabel = MiniJson.optString(obj, "label", ""),
            categoryId = MiniJson.optString(obj, "catId", ""),
            categoryName = MiniJson.optString(obj, "catName", "未分类").ifBlank { "未分类" },
            startEpochSec = MiniJson.optLong(obj, "start", 0L),
            endEpochSec = MiniJson.optLong(obj, "end", 0L),
            durationSec = MiniJson.optInt(obj, "dur", 0).coerceAtLeast(0),
            childId = MiniJson.optString(obj, "cid", ""),
            childName = MiniJson.optString(obj, "cname", "")
        )
    }
}

data class ChildDailySummary(
    val childId: String,
    val childName: String,
    val totalUsageSec: Int,
    val totalLaunches: Int,
    val totalBlocks: Int,
    val topApps: List<AppUsageSummary>
)

data class DailyUsageReport(
    val dateKey: String,
    val apps: Map<String, AppUsageSummary> = emptyMap(),
    val sessions: List<UsageSessionRecord> = emptyList(),
    val childNames: Map<String, String> = emptyMap(),
    val childApps: Map<String, Map<String, AppUsageSummary>> = emptyMap()
) {
    val totalUsageSec: Int
        get() = apps.values.sumOf { it.totalSec }

    val totalLaunches: Int
        get() = apps.values.sumOf { it.launchCount }

    val totalBlocks: Int
        get() = apps.values.sumOf { it.blockCount }

    fun hasMultiChildData(): Boolean = childApps.isNotEmpty() || sessions.any { it.childId.isNotBlank() }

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

    fun filterByChild(targetChildId: String?): DailyUsageReport {
        val cid = targetChildId?.trim().orEmpty()
        if (cid.isEmpty() || cid == "ALL") return this
        val filteredSessions = sessions.filter { it.childId == cid }
        val resolvedApps: Map<String, AppUsageSummary> = childApps[cid] ?: run {
            val fallback = linkedMapOf<String, AppUsageSummary>()
            filteredSessions.forEach { s ->
                val prev = fallback[s.packageName]
                fallback[s.packageName] = AppUsageSummary(
                    packageName = s.packageName,
                    appLabel = s.appLabel.ifBlank { s.packageName },
                    categoryId = s.categoryId,
                    categoryName = s.categoryName,
                    totalSec = (prev?.totalSec ?: 0) + s.durationSec,
                    launchCount = (prev?.launchCount ?: 0) + 1,
                    blockCount = prev?.blockCount ?: 0
                )
            }
            fallback
        }
        return DailyUsageReport(
            dateKey = dateKey,
            apps = resolvedApps,
            sessions = filteredSessions,
            childNames = childNames,
            childApps = childApps
        )
    }

    fun perChildTotals(enrolledProfiles: List<Pair<String, String>> = emptyList()): List<ChildDailySummary> {
        val orderedNames = LinkedHashMap<String, String>()
        for ((id, name) in enrolledProfiles) {
            val cleanId = id.trim()
            if (cleanId.isNotEmpty()) {
                orderedNames[cleanId] = name.trim().ifBlank { "小朋友" }
            }
        }
        for ((id, name) in childNames) {
            val cleanId = id.trim()
            if (cleanId.isNotEmpty() && !orderedNames.containsKey(cleanId)) {
                orderedNames[cleanId] = name.trim().ifBlank { "小朋友" }
            }
        }
        for (id in childApps.keys) {
            val cleanId = id.trim()
            if (cleanId.isNotEmpty() && !orderedNames.containsKey(cleanId)) {
                orderedNames[cleanId] = "小朋友"
            }
        }
        if (orderedNames.isEmpty()) return emptyList()
        return orderedNames.map { (cid, cname) ->
            val sub = filterByChild(cid)
            val top = sub.apps.values
                .filter { it.totalSec > 0 }
                .sortedByDescending { it.totalSec }
                .take(3)
            ChildDailySummary(
                childId = cid,
                childName = cname,
                totalUsageSec = sub.totalUsageSec,
                totalLaunches = sub.totalLaunches,
                totalBlocks = sub.totalBlocks,
                topApps = top
            )
        }
    }

    fun formatWeChatReportDetail(
        multiChildEffective: Boolean,
        enrolledProfiles: List<Pair<String, String>> = emptyList()
    ): String {
        val totalText = AuditLogStore.formatDurationStatic(totalUsageSec)
        if (!multiChildEffective && !hasMultiChildData()) {
            val topSummary = apps.values
                .filter { it.totalSec > 0 }
                .sortedByDescending { it.totalSec }
                .take(3)
                .joinToString(" / ") { "${it.appLabel} ${AuditLogStore.formatDurationStatic(it.totalSec)}" }
                .ifBlank { "当日无使用记录" }
            return "总计 $totalText（启动 $totalLaunches 次、拦截 $totalBlocks 次）｜Top：$topSummary"
        }
        val childSummaries = perChildTotals(enrolledProfiles)
        if (childSummaries.isEmpty()) {
            return "总计 $totalText（启动 $totalLaunches 次、拦截 $totalBlocks 次）"
        }
        val perChildText = childSummaries.joinToString("；") { c ->
            if (c.totalUsageSec <= 0 && c.totalBlocks <= 0) {
                "${c.childName} 今日未用"
            } else {
                val top2 = c.topApps.take(2).joinToString("/") {
                    "${it.appLabel}${(it.totalSec + 59) / 60}分"
                }
                val extra = if (top2.isNotEmpty()) {
                    "（$top2，拦${c.totalBlocks}次）"
                } else {
                    "（拦${c.totalBlocks}次）"
                }
                "${c.childName} ${AuditLogStore.formatDurationStatic(c.totalUsageSec)}$extra"
            }
        }
        return "合计 $totalText｜$perChildText"
    }

    fun recordLaunch(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        childId: String = "",
        childName: String = ""
    ): DailyUsageReport {
        val nextApps = apps.toMutableMap()
        val prev = nextApps[packageName]
        nextApps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = prev?.totalSec ?: 0,
            launchCount = (prev?.launchCount ?: 0) + 1,
            blockCount = prev?.blockCount ?: 0
        )
        val cid = childId.trim()
        if (cid.isEmpty()) return copy(apps = nextApps)
        val nextNames = childNames.toMutableMap()
        if (childName.isNotBlank()) nextNames[cid] = childName.trim()
        val nextChildApps = childApps.mapValues { it.value.toMutableMap() }.toMutableMap()
        val bucket = nextChildApps.getOrPut(cid) { linkedMapOf() }
        val cPrev = bucket[packageName]
        bucket[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = cPrev?.totalSec ?: 0,
            launchCount = (cPrev?.launchCount ?: 0) + 1,
            blockCount = cPrev?.blockCount ?: 0
        )
        return copy(apps = nextApps, childNames = nextNames, childApps = nextChildApps)
    }

    /**
     * 幂等增量更新活跃或刚结束的应用会话进度：
     * - 仅将本轮新增秒数（durationSec - previouslyPersistedSec）累加至 apps / childApps 的 totalSec；
     * - 在 sessions 时间轴中按 (packageName, startEpochSec, childId) 原地更新同一条会话记录，绝不拆碎时间轴段数。
     */
    fun upsertSessionProgress(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        startEpochSec: Long,
        endEpochSec: Long,
        durationSec: Int,
        previouslyPersistedSec: Int = 0,
        childId: String = "",
        childName: String = ""
    ): DailyUsageReport {
        if (durationSec <= 0) return this
        val safePrevSec = previouslyPersistedSec.coerceIn(0, durationSec)
        val deltaSec = (durationSec - safePrevSec).coerceAtLeast(0)
        val cid = childId.trim()
        val cname = childName.trim()

        val nextSessions = sessions.toMutableList()
        val existingIdx = nextSessions.indexOfLast { s ->
            s.packageName == packageName &&
                s.startEpochSec == startEpochSec &&
                s.childId == cid
        }
        if (deltaSec <= 0 && existingIdx >= 0) {
            val cur = nextSessions[existingIdx]
            val resolvedEnd = maxOf(cur.endEpochSec, endEpochSec, startEpochSec + durationSec)
            if (resolvedEnd == cur.endEpochSec && cur.durationSec == durationSec) {
                return this
            }
            nextSessions[existingIdx] = cur.copy(
                appLabel = appLabel.ifBlank { cur.appLabel },
                categoryId = categoryId.ifBlank { cur.categoryId },
                categoryName = categoryName.ifBlank { cur.categoryName },
                endEpochSec = resolvedEnd,
                durationSec = durationSec,
                childName = cname.ifBlank { cur.childName }
            )
            return copy(sessions = nextSessions)
        }

        val nextApps = apps.toMutableMap()
        val prev = nextApps[packageName]
        nextApps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = (prev?.totalSec ?: 0) + deltaSec,
            launchCount = (prev?.launchCount ?: 0).coerceAtLeast(1),
            blockCount = prev?.blockCount ?: 0
        )

        val updatedRecord = UsageSessionRecord(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            startEpochSec = startEpochSec,
            endEpochSec = maxOf(endEpochSec, startEpochSec + durationSec),
            durationSec = durationSec,
            childId = cid,
            childName = cname
        )
        if (existingIdx >= 0) {
            nextSessions[existingIdx] = updatedRecord
        } else {
            nextSessions.add(updatedRecord)
        }
        val trimmedSessions = if (nextSessions.size > 500) nextSessions.takeLast(500) else nextSessions
        if (cid.isEmpty()) {
            return copy(apps = nextApps, sessions = trimmedSessions)
        }
        val nextNames = childNames.toMutableMap()
        if (cname.isNotEmpty()) nextNames[cid] = cname
        val nextChildApps = childApps.mapValues { it.value.toMutableMap() }.toMutableMap()
        val bucket = nextChildApps.getOrPut(cid) { linkedMapOf() }
        val cPrev = bucket[packageName]
        bucket[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = (cPrev?.totalSec ?: 0) + deltaSec,
            launchCount = (cPrev?.launchCount ?: 0).coerceAtLeast(1),
            blockCount = cPrev?.blockCount ?: 0
        )
        return copy(
            apps = nextApps,
            sessions = trimmedSessions,
            childNames = nextNames,
            childApps = nextChildApps
        )
    }

    fun recordSessionEnd(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        startEpochSec: Long,
        endEpochSec: Long,
        durationSec: Int,
        childId: String = "",
        childName: String = ""
    ): DailyUsageReport = upsertSessionProgress(
        packageName = packageName,
        appLabel = appLabel,
        categoryId = categoryId,
        categoryName = categoryName,
        startEpochSec = startEpochSec,
        endEpochSec = endEpochSec,
        durationSec = durationSec,
        previouslyPersistedSec = 0,
        childId = childId,
        childName = childName
    )

    fun recordBlocked(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        childId: String = "",
        childName: String = ""
    ): DailyUsageReport {
        val nextApps = apps.toMutableMap()
        val prev = nextApps[packageName]
        nextApps[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = prev?.totalSec ?: 0,
            launchCount = prev?.launchCount ?: 0,
            blockCount = (prev?.blockCount ?: 0) + 1
        )
        val cid = childId.trim()
        if (cid.isEmpty()) return copy(apps = nextApps)
        val nextNames = childNames.toMutableMap()
        if (childName.isNotBlank()) nextNames[cid] = childName.trim()
        val nextChildApps = childApps.mapValues { it.value.toMutableMap() }.toMutableMap()
        val bucket = nextChildApps.getOrPut(cid) { linkedMapOf() }
        val cPrev = bucket[packageName]
        bucket[packageName] = AppUsageSummary(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            totalSec = cPrev?.totalSec ?: 0,
            launchCount = cPrev?.launchCount ?: 0,
            blockCount = (cPrev?.blockCount ?: 0) + 1
        )
        return copy(apps = nextApps, childNames = nextNames, childApps = nextChildApps)
    }

    fun toJsonString(): String = buildString {
        append('{')
        append("\"dateKey\":").append(MiniJson.quote(dateKey)).append(',')
        append("\"apps\":[")
        var firstApp = true
        for (app in apps.values) {
            if (!firstApp) append(',')
            firstApp = false
            append(app.toJsonString())
        }
        append("],\"sessions\":[")
        var firstSess = true
        for (sess in sessions) {
            if (!firstSess) append(',')
            firstSess = false
            append(sess.toJsonString())
        }
        append(']')
        if (childNames.isNotEmpty()) {
            append(",\"childNames\":{")
            var firstName = true
            for ((cid, cname) in childNames) {
                if (cid.isBlank()) continue
                if (!firstName) append(',')
                firstName = false
                append(MiniJson.quote(cid)).append(':').append(MiniJson.quote(cname))
            }
            append('}')
        }
        if (childApps.isNotEmpty()) {
            append(",\"childApps\":{")
            var firstChild = true
            for ((cid, map) in childApps) {
                if (cid.isBlank()) continue
                if (!firstChild) append(',')
                firstChild = false
                append(MiniJson.quote(cid)).append(":[")
                var firstItem = true
                for (a in map.values) {
                    if (!firstItem) append(',')
                    firstItem = false
                    append(a.toJsonString())
                }
                append(']')
            }
            append('}')
        }
        append('}')
    }

    companion object {
        fun fromJsonString(raw: String): DailyUsageReport? {
            val obj = MiniJson.parseObject(raw) ?: return null
            val dateKey = MiniJson.optString(obj, "dateKey", "")
            val appMap = linkedMapOf<String, AppUsageSummary>()
            val appArr = obj["apps"] as? List<*>
            if (appArr != null) {
                for (item in appArr) {
                    @Suppress("UNCHECKED_CAST")
                    val m = item as? Map<String, Any?> ?: continue
                    val parsed = AppUsageSummary.fromMap(m) ?: continue
                    appMap[parsed.packageName] = parsed
                }
            }
            val sessList = mutableListOf<UsageSessionRecord>()
            val sessArr = obj["sessions"] as? List<*>
            if (sessArr != null) {
                for (item in sessArr) {
                    @Suppress("UNCHECKED_CAST")
                    val m = item as? Map<String, Any?> ?: continue
                    sessList.add(UsageSessionRecord.fromMap(m))
                }
            }
            val parsedNames = linkedMapOf<String, String>()
            @Suppress("UNCHECKED_CAST")
            val rawNames = obj["childNames"] as? Map<String, Any?>
            if (rawNames != null) {
                for ((k, v) in rawNames) {
                    val ck = k.trim()
                    val cv = (v as? String)?.trim().orEmpty()
                    if (ck.isNotEmpty() && cv.isNotEmpty()) parsedNames[ck] = cv
                }
            }
            val parsedChildApps = linkedMapOf<String, Map<String, AppUsageSummary>>()
            @Suppress("UNCHECKED_CAST")
            val rawChildApps = obj["childApps"] as? Map<String, Any?>
            if (rawChildApps != null) {
                for ((cid, arrVal) in rawChildApps) {
                    val cleanId = cid.trim()
                    if (cleanId.isEmpty()) continue
                    val arr = arrVal as? List<*> ?: continue
                    val sub = linkedMapOf<String, AppUsageSummary>()
                    for (item in arr) {
                        @Suppress("UNCHECKED_CAST")
                        val m = item as? Map<String, Any?> ?: continue
                        val a = AppUsageSummary.fromMap(m) ?: continue
                        sub[a.packageName] = a
                    }
                    if (sub.isNotEmpty()) parsedChildApps[cleanId] = sub
                }
            }
            return DailyUsageReport(
                dateKey = dateKey,
                apps = appMap,
                sessions = sessList,
                childNames = parsedNames,
                childApps = parsedChildApps
            )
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
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        childId: String = "",
        childName: String = ""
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
            packageName = packageName,
            childId = childId.trim(),
            childName = childName.trim()
        )
        runCatching {
            val f = eventFile(dateKey)
            f.appendText(event.toJsonString() + "\n", Charsets.UTF_8)
        }
    }

    fun recordAppLaunch(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        childId: String = "",
        childName: String = ""
    ) = synchronized(lock) {
        val dateKey = dateKeyOf(nowEpochSec)
        val report = loadDailyReportLocked(dateKey).recordLaunch(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            childId = childId,
            childName = childName
        )
        saveDailyReportLocked(report)
        val childPrefix = if (childName.isNotBlank()) "[${childName.trim()}] " else ""
        logEvent(
            type = AuditEventType.APP_START,
            title = "${childPrefix}启动「$appLabel」",
            detail = "分类：$categoryName（包名：$packageName）",
            packageName = packageName,
            nowEpochSec = nowEpochSec,
            childId = childId,
            childName = childName
        )
    }

    /**
     * 长会话运行期间每 60 秒增量落盘检查点（不写 APP_STOP 退出日志，仅原地刷新当日报表明细与当前时段记录），
     * 防止平板意外断电、重启或静默 OTA 强杀丢失长时段使用报表。
     */
    fun checkpointAppSession(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        startEpochSec: Long,
        nowEpochSec: Long,
        durationSec: Int,
        previouslyPersistedSec: Int,
        childId: String = "",
        childName: String = ""
    ) = synchronized(lock) {
        if (durationSec <= 0 || durationSec <= previouslyPersistedSec) return@synchronized
        val dateKey = if (startEpochSec > 0L) dateKeyOf(startEpochSec) else dateKeyOf(nowEpochSec)
        val report = loadDailyReportLocked(dateKey).upsertSessionProgress(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            startEpochSec = startEpochSec,
            endEpochSec = maxOf(nowEpochSec, startEpochSec + durationSec),
            durationSec = durationSec,
            previouslyPersistedSec = previouslyPersistedSec,
            childId = childId,
            childName = childName
        )
        saveDailyReportLocked(report)
    }

    fun recordAppSessionEnd(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        startEpochSec: Long,
        endEpochSec: Long,
        durationSec: Int,
        childId: String = "",
        childName: String = "",
        previouslyPersistedSec: Int = 0
    ) = synchronized(lock) {
        if (durationSec <= 0) return@synchronized
        val dateKey = if (startEpochSec > 0L) dateKeyOf(startEpochSec) else dateKeyOf(endEpochSec)
        val report = loadDailyReportLocked(dateKey).upsertSessionProgress(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            startEpochSec = startEpochSec,
            endEpochSec = endEpochSec,
            durationSec = durationSec,
            previouslyPersistedSec = previouslyPersistedSec,
            childId = childId,
            childName = childName
        )
        saveDailyReportLocked(report)

        val durDesc = formatDurationDetail(durationSec)
        val childPrefix = if (childName.isNotBlank()) "[${childName.trim()}] " else ""
        logEvent(
            type = AuditEventType.APP_STOP,
            title = "${childPrefix}离开「$appLabel」（本次 $durDesc）",
            detail = "时段：${formatClock(startEpochSec)} - ${formatClock(endEpochSec)} · 分类：$categoryName",
            packageName = packageName,
            nowEpochSec = endEpochSec,
            childId = childId,
            childName = childName
        )
    }

    fun recordAppBlocked(
        packageName: String,
        appLabel: String,
        categoryId: String,
        categoryName: String,
        reasonDesc: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        childId: String = "",
        childName: String = ""
    ) = synchronized(lock) {
        val dateKey = dateKeyOf(nowEpochSec)
        val report = loadDailyReportLocked(dateKey).recordBlocked(
            packageName = packageName,
            appLabel = appLabel,
            categoryId = categoryId,
            categoryName = categoryName,
            childId = childId,
            childName = childName
        )
        saveDailyReportLocked(report)
        val childPrefix = if (childName.isNotBlank()) "[${childName.trim()}] " else ""
        logEvent(
            type = AuditEventType.APP_BLOCKED,
            title = "${childPrefix}拦截「$appLabel」",
            detail = reasonDesc,
            packageName = packageName,
            nowEpochSec = nowEpochSec,
            childId = childId,
            childName = childName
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
                .mapNotNull { line -> AuditEvent.fromJsonString(line) }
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

    fun buildPlainTextExport(
        dateKey: String,
        filterChildId: String = "",
        enrolledProfiles: List<Pair<String, String>> = emptyList()
    ): String {
        val fullReport = getDailyReport(dateKey)
        val cleanFilter = filterChildId.trim().takeIf { it.isNotEmpty() && it != "ALL" }
        val report = if (cleanFilter != null) fullReport.filterByChild(cleanFilter) else fullReport
        val allEvents = getEventsForDate(dateKey)
        val events = if (cleanFilter != null) {
            allEvents.filter { it.childId.isEmpty() || it.childId == cleanFilter }
        } else {
            allEvents
        }
        val authFails = allEvents.count { it.type == AuditEventType.PIN_FAIL || it.type == AuditEventType.TOTP_FAIL }
        val scopeLabel = if (cleanFilter != null) {
            val cname = enrolledProfiles.firstOrNull { it.first == cleanFilter }?.second
                ?: fullReport.childNames[cleanFilter]
                ?: cleanFilter
            " · 专属筛选：$cname"
        } else ""

        return buildString {
            append("=== 青芽守护 · 每日详尽报表 ($dateKey$scopeLabel) ===\n")
            append("总计使用时长：").append(formatDurationDetail(report.totalUsageSec)).append("\n")
            append("应用启动次数：").append(report.totalLaunches).append(" 次\n")
            append("触发拦截/休息：").append(report.totalBlocks).append(" 次\n")
            append("密码/口令失败：").append(authFails).append(" 次\n\n")

            if (cleanFilter == null && (fullReport.hasMultiChildData() || enrolledProfiles.isNotEmpty())) {
                val perChild = fullReport.perChildTotals(enrolledProfiles)
                if (perChild.isNotEmpty()) {
                    append("--- 各孩子独立用机汇总 ---\n")
                    perChild.forEach { c ->
                        append("• ").append(c.childName).append("：")
                            .append(formatDurationDetail(c.totalUsageSec))
                            .append("（启动 ").append(c.totalLaunches)
                            .append(" 次，拦截 ").append(c.totalBlocks).append(" 次）\n")
                    }
                    append("\n")
                }
            }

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
                val childTag = if (s.childName.isNotBlank()) "[${s.childName}] " else ""
                append("• ").append(formatClock(s.startEpochSec)).append(" - ").append(formatClock(s.endEpochSec))
                    .append("  ").append(childTag).append(s.appLabel)
                    .append("（").append(formatDurationDetail(s.durationSec)).append("）\n")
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
            DailyUsageReport.fromJsonString(f.readText(Charsets.UTF_8)) ?: DailyUsageReport(dateKey = dateKey)
        }.getOrDefault(DailyUsageReport(dateKey = dateKey))
    }

    private fun saveDailyReportLocked(report: DailyUsageReport) {
        runCatching {
            dailyFile(report.dateKey).writeText(report.toJsonString(), Charsets.UTF_8)
        }
    }

    private fun dateKeyOf(epochSec: Long): String =
        Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    fun formatClock(epochSec: Long): String =
        Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalTime().format(timeFmt)

    fun formatDurationDetail(totalSec: Int): String = formatDurationStatic(totalSec)

    companion object {
        @Volatile
        private var instance: AuditLogStore? = null

        fun formatDurationStatic(totalSec: Int): String {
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

        fun get(context: Context): AuditLogStore {
            return instance ?: synchronized(this) {
                instance ?: AuditLogStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
