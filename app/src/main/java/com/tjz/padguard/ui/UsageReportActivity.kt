package com.tjz.padguard.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEvent
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.DailyUsageReport
import com.tjz.padguard.audit.LogExportScope
import com.tjz.padguard.audit.LogExporter
import com.tjz.padguard.audit.PreparedLogExport
import com.tjz.padguard.security.ChildFaceStore
import com.tjz.padguard.kiosk.OemCompatibility
import com.tjz.padguard.policy.PolicyStore
import com.tjz.padguard.security.ParentAuthSessionManager
import com.tjz.padguard.security.ParentSessionGuard
import java.time.LocalDate

class UsageReportActivity : AppCompatActivity() {

    private lateinit var auditStore: AuditLogStore
    private lateinit var sessionGuard: ParentSessionGuard
    private lateinit var btnPickDate: Button
    private var hsvChildFilterBar: View? = null
    private var llChildFilterChips: LinearLayout? = null
    private lateinit var tvSummaryMetrics: TextView
    private lateinit var llCategoryBreakdown: LinearLayout
    private lateinit var llAppBreakdown: LinearLayout
    private lateinit var llSessionTimeline: LinearLayout
    private lateinit var tvLogSectionTitle: TextView
    private lateinit var llLogFilterChips: LinearLayout
    private lateinit var tvEmptyLogs: TextView
    private lateinit var rvAuditEvents: RecyclerView
    private lateinit var eventAdapter: AuditEventAdapter

    private var currentDate: LocalDate = LocalDate.now()
    private var selectedChildId: String = "ALL"
    private var selectedFilterGroup: String = "ALL"
    private var allDayEvents: List<AuditEvent> = emptyList()
    private var pendingLogExport: PreparedLogExport? = null

    private val exportLogFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val pending = pendingLogExport
        pendingLogExport = null
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        if (uri == null || pending == null) return@registerForActivityResult
        LogExporter.writeTextToUri(this, uri, pending.content)
            .onSuccess {
                val displayName = LogExporter.resolveDisplayName(this, uri) ?: pending.fileName
                auditStore.logEvent(
                    AuditEventType.POLICY_CHANGE,
                    "导出日志文件",
                    "${pending.summaryLabel} → $displayName"
                )
                Toast.makeText(this, "日志已保存：$displayName", Toast.LENGTH_LONG).show()
            }
            .onFailure { e ->
                Toast.makeText(this, "保存日志失败：${e.message}", Toast.LENGTH_LONG).show()
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_usage_report)

        findViewById<View?>(R.id.llUsageReportRoot)?.let { root ->
            OemCompatibility.applyPageWindowPolicy(this, root, applyBottomInset = true)
        }

        selectedChildId = intent.getStringExtra(EXTRA_INITIAL_CHILD_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "ALL"

        // 手机端 iOS 分段控制器（使用统计 | 安全审计日志）；平板端无此控件，保持双栏并排
        val segBar = findViewById<View?>(R.id.llReportSegmentBar)
        val tvSegStats = findViewById<TextView?>(R.id.tvSegStats)
        val tvSegLogs = findViewById<TextView?>(R.id.tvSegLogs)
        val svStatsPane = findViewById<View?>(R.id.svReportStatsPane)
        val llLogsPane = findViewById<View?>(R.id.llReportLogsPane)
        if (segBar != null && tvSegStats != null && tvSegLogs != null && svStatsPane != null && llLogsPane != null) {
            val density = resources.displayMetrics.density
            fun selectSegment(showStats: Boolean) {
                svStatsPane.visibility = if (showStats) View.VISIBLE else View.GONE
                llLogsPane.visibility = if (showStats) View.GONE else View.VISIBLE
                fun styleTab(tv: TextView, active: Boolean) {
                    tv.setTextColor(if (active) Color.parseColor("#1C1C1E") else Color.parseColor("#6E6E73"))
                    tv.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    tv.background = if (active) {
                        GradientDrawable().apply {
                            cornerRadius = 9f * density
                            setColor(Color.WHITE)
                        }
                    } else null
                }
                styleTab(tvSegStats, showStats)
                styleTab(tvSegLogs, !showStats)
            }
            tvSegStats.setOnClickListener { selectSegment(true) }
            tvSegLogs.setOnClickListener { selectSegment(false) }
            selectSegment(true)
        }

        auditStore = AuditLogStore.get(this)
        sessionGuard = ParentSessionGuard(this).also { it.onCreate() }

        btnPickDate = findViewById(R.id.btnPickDate)
        hsvChildFilterBar = findViewById(R.id.hsvChildFilterBar)
        llChildFilterChips = findViewById(R.id.llChildFilterChips)
        tvSummaryMetrics = findViewById(R.id.tvSummaryMetrics)
        llCategoryBreakdown = findViewById(R.id.llCategoryBreakdown)
        llAppBreakdown = findViewById(R.id.llAppBreakdown)
        llSessionTimeline = findViewById(R.id.llSessionTimeline)
        tvLogSectionTitle = findViewById(R.id.tvLogSectionTitle)
        llLogFilterChips = findViewById(R.id.llLogFilterChips)
        tvEmptyLogs = findViewById(R.id.tvEmptyLogs)
        rvAuditEvents = findViewById(R.id.rvAuditEvents)

        rvAuditEvents.layoutManager = LinearLayoutManager(this)
        eventAdapter = AuditEventAdapter()
        rvAuditEvents.adapter = eventAdapter

        findViewById<Button>(R.id.btnReportBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnPrevDate).setOnClickListener {
            currentDate = currentDate.minusDays(1)
            loadDate(currentDate)
        }

        findViewById<Button>(R.id.btnNextDate).setOnClickListener {
            if (currentDate.isBefore(LocalDate.now())) {
                currentDate = currentDate.plusDays(1)
                loadDate(currentDate)
            } else {
                Toast.makeText(this, "已经是今天了", Toast.LENGTH_SHORT).show()
            }
        }

        btnPickDate.setOnClickListener { showDatePickerList() }

        findViewById<Button>(R.id.btnExportReport).setOnClickListener {
            showLogExportDialog()
        }

        rebuildFilterChips()
        loadDate(currentDate)
    }

    override fun onResume() {
        super.onResume()
        if (sessionGuard.onResume()) return
    }

    override fun onPause() {
        sessionGuard.onPause()
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::sessionGuard.isInitialized) sessionGuard.onUserInteraction()
    }

    override fun onDestroy() {
        if (::sessionGuard.isInitialized) sessionGuard.onDestroy()
        super.onDestroy()
    }

    private fun showDatePickerList() {
        val dates = auditStore.getAvailableDateKeys()
        val todayStr = LocalDate.now().toString()
        val labels = dates.map { if (it == todayStr) "$it（今天）" else it }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择查看日期（自动保留最近 60 天）")
            .setItems(labels) { _, which ->
                runCatching { LocalDate.parse(dates[which]) }.getOrNull()?.let {
                    currentDate = it
                    loadDate(currentDate)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun resolveChildOptions(fullReport: DailyUsageReport): List<Pair<String, String>> {
        val ordered = LinkedHashMap<String, String>()
        ChildFaceStore.get(this).getProfiles().forEach { p ->
            ordered[p.id] = p.name
        }
        fullReport.childNames.forEach { (cid, cname) ->
            if (cid.isNotBlank() && cname.isNotBlank() && !ordered.containsKey(cid)) {
                ordered[cid] = cname
            }
        }
        fullReport.childApps.keys.forEach { cid ->
            if (cid.isNotBlank() && !ordered.containsKey(cid)) {
                ordered[cid] = cid
            }
        }
        return ordered.entries.map { it.key to it.value }
    }

    private fun rebuildChildFilterBar(fullReport: DailyUsageReport, childOptions: List<Pair<String, String>>) {
        val bar = hsvChildFilterBar ?: return
        val container = llChildFilterChips ?: return
        val showBar = (PolicyStore.get(this).isMultiChildEffective() || fullReport.hasMultiChildData()) &&
            childOptions.isNotEmpty()
        if (!showBar) {
            bar.visibility = View.GONE
            selectedChildId = "ALL"
            return
        }
        if (selectedChildId != "ALL" && childOptions.none { it.first == selectedChildId }) {
            selectedChildId = "ALL"
        }
        bar.visibility = View.VISIBLE
        container.removeAllViews()

        val allPills = buildList {
            add("ALL" to "全部汇总")
            childOptions.forEach { (cid, cname) -> add(cid to "🧒 $cname") }
        }
        allPills.forEach { (cid, label) ->
            val active = selectedChildId == cid
            val pill = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setPadding(28, 12, 28, 12)
                setTextColor(if (active) Color.WHITE else Color.parseColor("#334155"))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (active) Color.parseColor("#007AFF") else Color.parseColor("#E2E8F0"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 10 }
                setOnClickListener {
                    if (selectedChildId != cid) {
                        selectedChildId = cid
                        loadDate(currentDate)
                    }
                }
            }
            container.addView(pill)
        }
    }

    private fun rebuildFilterChips() {
        llLogFilterChips.removeAllViews()
        val filters = listOf(
            "ALL" to "全部日志",
            "APP" to "启动/退出",
            "BLOCK" to "拦截/提醒",
            "AUTH" to "密码/口令",
            "SYSTEM" to "解锁/权限/变更"
        )
        filters.forEach { (key, label) ->
            val active = selectedFilterGroup == key
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(24, 10, 24, 10)
                setTextColor(if (active) Color.parseColor("#1D4ED8") else Color.parseColor("#475569"))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(if (active) Color.parseColor("#DBEAFE") else Color.parseColor("#F1F5F9"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                setOnClickListener {
                    selectedFilterGroup = key
                    rebuildFilterChips()
                    applyLogFilter()
                }
            }
            llLogFilterChips.addView(chip)
        }
    }

    private fun loadDate(date: LocalDate) {
        val dateKey = date.toString()
        val todayStr = LocalDate.now().toString()
        btnPickDate.text = if (dateKey == todayStr) "$dateKey（今天）" else dateKey

        val fullReport = auditStore.getDailyReport(dateKey)
        val childOptions = resolveChildOptions(fullReport)
        rebuildChildFilterBar(fullReport, childOptions)

        val report = if (selectedChildId == "ALL") fullReport else fullReport.filterByChild(selectedChildId)
        allDayEvents = auditStore.getEventsForDate(dateKey).reversed()

        val pinFails = allDayEvents.count { it.type == AuditEventType.PIN_FAIL }
        val totpFails = allDayEvents.count { it.type == AuditEventType.TOTP_FAIL }
        val totpOk = allDayEvents.count { it.type == AuditEventType.TOTP_SUCCESS }
        val unlocks = allDayEvents.count { it.type == AuditEventType.UNLOCK_MODE }

        tvSummaryMetrics.text = if (selectedChildId == "ALL") {
            val perChild = if (PolicyStore.get(this).isMultiChildEffective() || fullReport.hasMultiChildData()) {
                fullReport.perChildTotals(childOptions)
            } else emptyList()
            buildString {
                append("• 总计使用时长：").append(auditStore.formatDurationDetail(report.totalUsageSec)).append("\n")
                if (perChild.isNotEmpty()) {
                    append("• 各孩子独立用时：")
                        .append(perChild.joinToString("    |    ") { "${it.childName} ${auditStore.formatDurationDetail(it.totalUsageSec)}" })
                        .append("\n")
                }
                append("• 应用启动次数：").append(report.totalLaunches).append(" 次    |    拦截/休息：").append(report.totalBlocks).append(" 次\n")
                append("• 密码输错：").append(pinFails).append(" 次    |    口令失败：").append(totpFails).append(" 次    |    口令通过：").append(totpOk).append(" 次\n")
                append("• 桌面解锁/重锁操作：").append(unlocks).append(" 次    |    当日日志总计：").append(allDayEvents.size).append(" 条")
            }
        } else {
            val childName = childOptions.firstOrNull { it.first == selectedChildId }?.second ?: "该孩子"
            val childEventsCount = allDayEvents.count { it.childId == selectedChildId }
            buildString {
                append("• 当前筛选孩子：").append(childName).append("（独立账本统计）\n")
                append("• 今日独立用时：").append(auditStore.formatDurationDetail(report.totalUsageSec)).append("\n")
                append("• 应用启动次数：").append(report.totalLaunches).append(" 次    |    拦截/休息：").append(report.totalBlocks).append(" 次\n")
                append("• 该孩子关联日志：").append(childEventsCount).append(" 条")
            }
        }

        // 分类占比分布
        llCategoryBreakdown.removeAllViews()
        val cats = report.categoryBreakdown()
        if (cats.isEmpty()) {
            llCategoryBreakdown.addView(emptyLine("当日暂无分类时长记录"))
        } else {
            val total = report.totalUsageSec.coerceAtLeast(1)
            cats.forEach { (catName, sec) ->
                val pct = (sec * 100) / total
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, 6, 0, 8)
                }
                row.addView(TextView(this).apply {
                    text = "$catName：${auditStore.formatDurationDetail(sec)}（$pct%）"
                    textSize = 13.5f
                    setTextColor(Color.parseColor("#1E293B"))
                })
                row.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = pct.coerceIn(1, 100)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        18
                    ).apply { topMargin = 4 }
                })
                llCategoryBreakdown.addView(row)
            }
        }

        // 各应用明细排行
        llAppBreakdown.removeAllViews()
        val sortedApps = report.apps.values.sortedByDescending { it.totalSec }
        if (sortedApps.isEmpty()) {
            llAppBreakdown.addView(emptyLine("当日暂无应用使用明细"))
        } else {
            sortedApps.forEachIndexed { idx, app ->
                val tv = TextView(this).apply {
                    text = "${idx + 1}. ${app.appLabel} [${app.categoryName}] — ${auditStore.formatDurationDetail(app.totalSec)}（启动 ${app.launchCount} 次 · 拦截 ${app.blockCount} 次）"
                    textSize = 13f
                    setTextColor(Color.parseColor("#334155"))
                    setPadding(0, 5, 0, 5)
                }
                llAppBreakdown.addView(tv)
            }
        }

        // 当日会话时间轴（最新在上）
        llSessionTimeline.removeAllViews()
        val sessions = report.sessions.reversed()
        if (sessions.isEmpty()) {
            llSessionTimeline.addView(emptyLine("当日暂无完整时段记录"))
        } else {
            sessions.take(100).forEach { s ->
                val startStr = auditStore.formatClock(s.startEpochSec)
                val endStr = auditStore.formatClock(s.endEpochSec)
                val childTag = if (selectedChildId == "ALL" && s.childName.isNotBlank()) "[${s.childName}] " else ""
                val tv = TextView(this).apply {
                    text = "$startStr - $endStr   $childTag${s.appLabel}（${auditStore.formatDurationDetail(s.durationSec)}）"
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#475569"))
                    setPadding(0, 3, 0, 3)
                }
                llSessionTimeline.addView(tv)
            }
        }

        applyLogFilter()
    }

    private fun applyLogFilter() {
        val byChild = if (selectedChildId == "ALL") {
            allDayEvents
        } else {
            allDayEvents.filter { ev ->
                ev.childId == selectedChildId ||
                    (selectedFilterGroup in setOf("AUTH", "SYSTEM") && ev.childId.isEmpty())
            }
        }
        val filtered = if (selectedFilterGroup == "ALL") {
            byChild
        } else {
            byChild.filter { it.type.filterGroup == selectedFilterGroup }
        }
        tvLogSectionTitle.text = "完整操作与安全审计日志（共 ${filtered.size} 条）"
        eventAdapter.submitList(filtered)
        tvEmptyLogs.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        rvAuditEvents.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showLogExportDialog() {
        val dateKey = currentDate.toString()
        val childLabel = if (selectedChildId != "ALL") {
            ChildFaceStore.get(this).getProfiles().firstOrNull { it.id == selectedChildId }?.name
                ?: selectedChildId
        } else {
            null
        }
        LogExportDialogHelper.show(
            activity = this,
            currentDateKey = dateKey,
            filterChildId = selectedChildId,
            filterChildLabel = childLabel,
            defaultScope = LogExportScope.ALL_LOGS
        ) { prepared ->
            pendingLogExport = prepared
            ParentAuthSessionManager.global.grantExternalSettingsGrace(SystemClock.elapsedRealtime())
            runCatching {
                exportLogFileLauncher.launch(LogExporter.createSaveDocumentIntent(prepared.fileName))
            }.onFailure {
                pendingLogExport = null
                LogExporter.saveToDownloadsDirectory(this, prepared.fileName, prepared.content)
                    .onSuccess { savedPath ->
                        auditStore.logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "导出日志文件",
                            "${prepared.summaryLabel} → $savedPath（文件选择器不可用，已回退下载目录）"
                        )
                        Toast.makeText(this, "系统文件选择器不可用，已自动保存至：$savedPath", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { e ->
                        Toast.makeText(this, "导出日志失败：${e.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun emptyLine(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(0, 4, 0, 4)
    }

    private class AuditEventAdapter : RecyclerView.Adapter<AuditEventAdapter.VH>() {

        private val items = mutableListOf<AuditEvent>()

        fun submitList(list: List<AuditEvent>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_audit_event_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            holder.tvEventTime.text = e.timeText
            holder.tvEventTitle.text = e.title
            holder.tvEventDetail.text = e.detail
            holder.tvEventDetail.visibility = if (e.detail.isBlank()) View.GONE else View.VISIBLE

            val (badgeBg, badgeFg, rowBg) = when (e.type) {
                AuditEventType.PIN_FAIL, AuditEventType.TOTP_FAIL ->
                    Triple("#FEE2E2", "#B91C1C", "#FEF2F2")
                AuditEventType.APP_BLOCKED ->
                    Triple("#FEF3C7", "#B45309", "#FFFBEB")
                AuditEventType.UNLOCK_MODE ->
                    Triple("#EDE9FE", "#6D28D9", "#F5F3FF")
                AuditEventType.PIN_SUCCESS, AuditEventType.TOTP_SUCCESS ->
                    Triple("#DCFCE7", "#15803D", "#F8FAFC")
                AuditEventType.PERM_ACTION, AuditEventType.POLICY_CHANGE ->
                    Triple("#DBEAFE", "#1D4ED8", "#F8FAFC")
                else ->
                    Triple("#E2E8F0", "#334155", "#F8FAFC")
            }

            holder.rowRoot.background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor(rowBg))
            }
            holder.tvEventTypeBadge.text = e.type.label
            holder.tvEventTypeBadge.setTextColor(Color.parseColor(badgeFg))
            holder.tvEventTypeBadge.background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.parseColor(badgeBg))
            }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val rowRoot: View = v.findViewById(R.id.auditRowRoot)
            val tvEventTime: TextView = v.findViewById(R.id.tvEventTime)
            val tvEventTypeBadge: TextView = v.findViewById(R.id.tvEventTypeBadge)
            val tvEventTitle: TextView = v.findViewById(R.id.tvEventTitle)
            val tvEventDetail: TextView = v.findViewById(R.id.tvEventDetail)
        }
    }

    companion object {
        const val EXTRA_INITIAL_CHILD_ID = "extra_initial_child_id"
    }
}
