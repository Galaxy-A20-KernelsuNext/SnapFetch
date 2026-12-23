package com.snapfetch.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AppThemeMode(val label: String) {
    SYSTEM("System Default (Auto)"),
    LIGHT("Light Mode"),
    DARK_AMOLED("AMOLED Dark")
}

object SettingsStore {
    private const val PREF = "snapfetch_prefs"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_CONCURRENT = "concurrent_limit"

    private val _themeMode = MutableStateFlow(AppThemeMode.SYSTEM)
    val themeMode = _themeMode.asStateFlow()

    private val _concurrentLimit = MutableStateFlow(1)
    val concurrentLimit = _concurrentLimit.asStateFlow()

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val savedTheme = prefs.getString(KEY_THEME, AppThemeMode.SYSTEM.name)
        _themeMode.value = runCatching { AppThemeMode.valueOf(savedTheme!!) }.getOrDefault(AppThemeMode.SYSTEM)
        _concurrentLimit.value = prefs.getInt(KEY_CONCURRENT, 1).coerceIn(1, 3)
    }

    fun setThemeMode(context: Context, mode: AppThemeMode) {
        _themeMode.value = mode
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME, mode.name).apply()
    }

    fun setConcurrentLimit(context: Context, limit: Int) {
        val safe = limit.coerceIn(1, 3)
        _concurrentLimit.value = safe
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putInt(KEY_CONCURRENT, safe).apply()
    }
}
