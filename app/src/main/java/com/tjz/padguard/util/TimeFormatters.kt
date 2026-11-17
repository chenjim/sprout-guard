package com.tjz.padguard.util

object TimeFormatters {

    fun formatRemainShort(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        val hours = safe / 3600
        val mins = (safe % 3600) / 60
        val secs = safe % 60
        return when {
            hours > 0 -> "%d小时%02d分".format(hours, mins)
            mins > 0 -> "%d分%02d秒".format(mins, secs)
            else -> "%d秒".format(secs)
        }
    }

    fun formatMinutesSummary(totalSec: Int): String {
        if (totalSec <= 0) return "不限"
        val mins = totalSec / 60
        return if (mins >= 60 && mins % 60 == 0) {
            "${mins / 60}小时"
        } else {
            "${mins}分钟"
        }
    }
}
