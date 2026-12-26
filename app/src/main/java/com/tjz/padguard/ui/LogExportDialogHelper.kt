package com.tjz.padguard.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tjz.padguard.R
import com.tjz.padguard.audit.AuditEventType
import com.tjz.padguard.audit.AuditLogStore
import com.tjz.padguard.audit.CrashLogStore
import com.tjz.padguard.audit.LogExportScope
import com.tjz.padguard.audit.LogExportTarget
import com.tjz.padguard.audit.LogExporter
import com.tjz.padguard.audit.PreparedLogExport

/**
 * 统一「导出日志」弹窗：
 * - 可选导出范围（全部日志 / 全部历史审计日志 / 当前日期审计日志 / 崩溃诊断日志）；
 * - 可选保存位置（默认保存到下载目录 Download/SproutGuard/、或打开系统文件选择器自选位置并默认定位下载目录、或复制到剪贴板）。
 */
object LogExportDialogHelper {

    fun show(
        activity: AppCompatActivity,
        currentDateKey: String? = null,
        filterChildId: String = "ALL",
        filterChildLabel: String? = null,
        defaultScope: LogExportScope = LogExportScope.ALL_LOGS,
        onRequestCustomLocation: (PreparedLogExport) -> Unit
    ) {
        val auditStore = AuditLogStore.get(activity)
        val crashCount = CrashLogStore.get(activity).getRecords().size
        val dayCount = auditStore.getAvailableDateKeys().size
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val inkPrimary = ContextCompat.getColor(activity, R.color.ink_primary)
        val inkMuted = ContextCompat.getColor(activity, R.color.ink_muted)

        val scopeOptions = mutableListOf<Pair<LogExportScope, String>>()
        scopeOptions.add(
            LogExportScope.ALL_LOGS to "全部日志（历史审计共 $dayCount 天 + 崩溃日志共 $crashCount 条）"
        )
        scopeOptions.add(
            LogExportScope.ALL_AUDIT_LOGS to "全部历史审计日志（所有保留日期，共 $dayCount 天）"
        )
        if (!currentDateKey.isNullOrBlank()) {
            val childTag = if (!filterChildLabel.isNullOrBlank()) " · $filterChildLabel" else ""
            scopeOptions.add(
                LogExportScope.CURRENT_DATE_AUDIT to "仅当前日期审计日志（$currentDateKey$childTag）"
            )
        }
        scopeOptions.add(
            LogExportScope.CRASH_LOGS to "仅崩溃与异常诊断日志（共 $crashCount 条）"
        )

        val targetOptions = listOf(
            LogExportTarget.DEFAULT_DOWNLOADS to "直接保存到下载目录（默认：Download/SproutGuard/）",
            LogExportTarget.CUSTOM_LOCATION to "选择保存位置（打开文件管理器，默认定位下载目录）",
            LogExportTarget.CLIPBOARD to "仅复制到剪贴板"
        )

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
        }

        root.addView(TextView(activity).apply {
            text = "1. 选择要导出的日志"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        })

        val scopeGroup = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        var checkedScopeId = View.NO_ID
        val scopeIdMap = LinkedHashMap<Int, LogExportScope>()
        scopeOptions.forEach { (scope, label) ->
            val rbId = View.generateViewId()
            scopeIdMap[rbId] = scope
            if (scope == defaultScope || checkedScopeId == View.NO_ID) {
                if (scope == defaultScope) checkedScopeId = rbId
            }
            val rb = RadioButton(activity).apply {
                id = rbId
                text = label
                textSize = 13.5f
                setTextColor(inkPrimary)
                setPadding(dp(6), dp(6), dp(4), dp(6))
            }
            scopeGroup.addView(rb)
        }
        if (checkedScopeId == View.NO_ID && scopeIdMap.isNotEmpty()) {
            checkedScopeId = scopeIdMap.keys.first()
        }
        if (checkedScopeId != View.NO_ID) {
            scopeGroup.check(checkedScopeId)
        }
        root.addView(scopeGroup)

        root.addView(TextView(activity).apply {
            text = "2. 选择保存位置"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        })

        val targetGroup = RadioGroup(activity).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val targetIdMap = LinkedHashMap<Int, LogExportTarget>()
        var defaultTargetId = View.NO_ID
        targetOptions.forEach { (target, label) ->
            val rbId = View.generateViewId()
            targetIdMap[rbId] = target
            if (target == LogExportTarget.DEFAULT_DOWNLOADS) {
                defaultTargetId = rbId
            }
            val rb = RadioButton(activity).apply {
                id = rbId
                text = label
                textSize = 13.5f
                setTextColor(inkPrimary)
                setPadding(dp(6), dp(6), dp(4), dp(6))
            }
            targetGroup.addView(rb)
        }
        if (defaultTargetId != View.NO_ID) {
            targetGroup.check(defaultTargetId)
        }
        root.addView(targetGroup)

        root.addView(TextView(activity).apply {
            text = "导出文件为 UTF-8 纯文本（.txt），可直接发送排查或留档查看。"
            textSize = 12f
            setTextColor(inkMuted)
            setPadding(0, dp(2), 0, dp(4))
        })

        val scroll = ScrollView(activity).apply {
            addView(root)
        }

        AlertDialog.Builder(activity)
            .setTitle("导出日志")
            .setView(scroll)
            .setPositiveButton("立即导出") { _, _ ->
                val selectedScope = scopeIdMap[scopeGroup.checkedRadioButtonId] ?: defaultScope
                val selectedTarget = targetIdMap[targetGroup.checkedRadioButtonId]
                    ?: LogExportTarget.DEFAULT_DOWNLOADS
                val prepared = LogExporter.prepareExport(
                    context = activity,
                    scope = selectedScope,
                    currentDateKey = currentDateKey,
                    filterChildId = filterChildId
                )
                when (selectedTarget) {
                    LogExportTarget.DEFAULT_DOWNLOADS -> {
                        LogExporter.saveToDownloadsDirectory(activity, prepared.fileName, prepared.content)
                            .onSuccess { savedPath ->
                                AuditLogStore.get(activity).logEvent(
                                    AuditEventType.POLICY_CHANGE,
                                    "导出日志文件",
                                    "${prepared.summaryLabel} → $savedPath"
                                )
                                Toast.makeText(activity, "日志已导出至：$savedPath", Toast.LENGTH_LONG).show()
                            }
                            .onFailure { e ->
                                Toast.makeText(activity, "导出日志失败：${e.message}", Toast.LENGTH_LONG).show()
                            }
                    }
                    LogExportTarget.CUSTOM_LOCATION -> {
                        onRequestCustomLocation(prepared)
                    }
                    LogExportTarget.CLIPBOARD -> {
                        val cm = activity.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText(prepared.fileName, prepared.content))
                        AuditLogStore.get(activity).logEvent(
                            AuditEventType.POLICY_CHANGE,
                            "复制日志到剪贴板",
                            "${prepared.summaryLabel}（${prepared.content.length} 字符）"
                        )
                        Toast.makeText(activity, "${prepared.summaryLabel}已复制到剪贴板", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
