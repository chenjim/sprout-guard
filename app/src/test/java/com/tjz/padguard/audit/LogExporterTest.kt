package com.tjz.padguard.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExporterTest {

    @Test
    fun buildDefaultFileName_generatesExpectedNamesAndSanitizes() {
        assertEquals(
            "SproutGuard_AllLogs_20261226_120000.txt",
            LogExporter.buildDefaultFileName(
                scope = LogExportScope.ALL_LOGS,
                timestampSuffix = "20261226_120000"
            )
        )
        assertEquals(
            "SproutGuard_AuditLogs_All_20261226_120000.txt",
            LogExporter.buildDefaultFileName(
                scope = LogExportScope.ALL_AUDIT_LOGS,
                timestampSuffix = "20261226_120000"
            )
        )
        assertEquals(
            "SproutGuard_AuditLog_2026-12-26_child_1.txt",
            LogExporter.buildDefaultFileName(
                scope = LogExportScope.CURRENT_DATE_AUDIT,
                currentDateKey = "2026-12-26",
                filterChildId = "child/1",
                timestampSuffix = "20261226_120000"
            )
        )
        assertEquals(
            "SproutGuard_CrashLogs_20261226_120000.txt",
            LogExporter.buildDefaultFileName(
                scope = LogExportScope.CRASH_LOGS,
                timestampSuffix = "20261226_120000"
            )
        )
    }

    @Test
    fun buildCombinedExportText_allLogsIncludesAllDatesAndCrashLogs() {
        val text = LogExporter.buildCombinedExportText(
            scope = LogExportScope.ALL_LOGS,
            dateKeys = listOf("2026-12-26", "2026-12-25"),
            auditDayProvider = { dk -> "DAY_REPORT_$dk" },
            crashLogsText = "CRASH_TRACE_SAMPLE",
            crashRecordCount = 2,
            generatedAtText = "2026-12-26 12:00:00",
            appVersion = "v3.37.0 (279, lite)"
        )

        assertTrue(text.contains("全部日志汇总"))
        assertTrue(text.contains("共 2 天（2026-12-25 至 2026-12-26）"))
        assertTrue(text.contains("崩溃与异常日志：共 2 条"))
        assertTrue(text.contains("DAY_REPORT_2026-12-26"))
        assertTrue(text.contains("DAY_REPORT_2026-12-25"))
        assertTrue(text.contains("CRASH_TRACE_SAMPLE"))
    }

    @Test
    fun buildCombinedExportText_allAuditLogsExcludesCrashSection() {
        val text = LogExporter.buildCombinedExportText(
            scope = LogExportScope.ALL_AUDIT_LOGS,
            dateKeys = listOf("2026-12-26", "2026-12-24"),
            auditDayProvider = { dk -> "AUDIT_$dk" },
            crashLogsText = "CRASH_SHOULD_NOT_APPEAR",
            crashRecordCount = 1
        )

        assertTrue(text.contains("AUDIT_2026-12-26"))
        assertTrue(text.contains("AUDIT_2026-12-24"))
        assertFalse(text.contains("CRASH_SHOULD_NOT_APPEAR"))
    }

    @Test
    fun buildCombinedExportText_currentDateAndCrashOnlyScopesWork() {
        val dayText = LogExporter.buildCombinedExportText(
            scope = LogExportScope.CURRENT_DATE_AUDIT,
            dateKeys = listOf("2026-12-26", "2026-12-25"),
            auditDayProvider = { dk -> "SINGLE_$dk" },
            crashLogsText = "CRASH_TEXT",
            crashRecordCount = 1,
            currentDateKey = "2026-12-25"
        )
        assertEquals("SINGLE_2026-12-25", dayText)

        val crashText = LogExporter.buildCombinedExportText(
            scope = LogExportScope.CRASH_LOGS,
            dateKeys = listOf("2026-12-26"),
            auditDayProvider = { dk -> "SINGLE_$dk" },
            crashLogsText = "CRASH_TEXT",
            crashRecordCount = 1
        )
        assertEquals("CRASH_TEXT", crashText)
    }
}
