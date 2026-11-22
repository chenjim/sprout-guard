package com.tjz.padguard.policy

import androidx.appcompat.app.AppCompatDelegate

enum class AppThemeMode(val label: String, val nightMode: Int) {
    SYSTEM("跟随系统", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT("浅色", AppCompatDelegate.MODE_NIGHT_NO),
    DARK("深色", AppCompatDelegate.MODE_NIGHT_YES);

    fun applyToApp() {
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    companion object {
        fun fromName(raw: String?): AppThemeMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}
