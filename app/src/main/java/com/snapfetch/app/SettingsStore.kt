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
    private const val KEY_VIDEO_TPL = "video_filename_tpl"
    private const val KEY_AUDIO_TPL = "audio_filename_tpl"
    private const val KEY_TRIM = "trim_filenames"
    private const val KEY_RESTRICT = "restrict_filenames"
    private const val KEY_SUBDIR = "save_to_subdir"
    private const val KEY_QUICK_DL = "quick_download_mode"
    private const val KEY_QUICK_VIDEO_H = "quick_video_height"
    private const val KEY_INCOGNITO = "incognito_mode"
    private const val KEY_SPONSORBLOCK = "sponsorblock_skip"
    private const val KEY_SUBTITLES = "embed_subtitles"
    private const val KEY_AUTO_UPDATE_YTDLP = "auto_update_ytdlp"
    private const val KEY_LAST_YTDLP_UPDATE = "last_ytdlp_update_ms"
    private const val KEY_LAST_APP_CHECK = "last_app_check_ms"
    private const val KEY_PREFER_YTDLP = "prefer_ytdlp_engine"
    private const val KEY_HISTORY = "downloaded_history"

    const val DEFAULT_TEMPLATE = "%(uploader).30B - %(title).100B"

    private val _themeMode = MutableStateFlow(AppThemeMode.SYSTEM)
    val themeMode = _themeMode.asStateFlow()

    private val _concurrentLimit = MutableStateFlow(1)
    val concurrentLimit = _concurrentLimit.asStateFlow()

    private val _videoTemplate = MutableStateFlow(DEFAULT_TEMPLATE)
    val videoTemplate = _videoTemplate.asStateFlow()

    private val _audioTemplate = MutableStateFlow(DEFAULT_TEMPLATE)
    val audioTemplate = _audioTemplate.asStateFlow()

    private val _trimFilenames = MutableStateFlow(true)
    val trimFilenames = _trimFilenames.asStateFlow()

    private val _restrictFilenames = MutableStateFlow(true)
    val restrictFilenames = _restrictFilenames.asStateFlow()

    private val _saveToSubdir = MutableStateFlow(false)
    val saveToSubdir = _saveToSubdir.asStateFlow()

    private val _quickDownloadMode = MutableStateFlow(false)
    val quickDownloadMode = _quickDownloadMode.asStateFlow()

    private val _quickVideoHeight = MutableStateFlow(720)
    val quickVideoHeight = _quickVideoHeight.asStateFlow()

    private val _incognitoMode = MutableStateFlow(false)
    val incognitoMode = _incognitoMode.asStateFlow()

    private val _sponsorBlock = MutableStateFlow(false)
    val sponsorBlock = _sponsorBlock.asStateFlow()

    private val _embedSubtitles = MutableStateFlow(false)
    val embedSubtitles = _embedSubtitles.asStateFlow()

    private val _autoUpdateYtDlp = MutableStateFlow(true)
    val autoUpdateYtDlp = _autoUpdateYtDlp.asStateFlow()

    private val _preferYtDlpEngine = MutableStateFlow(false)
    val preferYtDlpEngine = _preferYtDlpEngine.asStateFlow()

    private val historyKeys = linkedSetOf<String>()

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        _themeMode.value = runCatching {
            AppThemeMode.valueOf(p.getString(KEY_THEME, AppThemeMode.SYSTEM.name)!!)
        }.getOrDefault(AppThemeMode.SYSTEM)
        _concurrentLimit.value = p.getInt(KEY_CONCURRENT, 1).coerceIn(1, 3)
        _videoTemplate.value = p.getString(KEY_VIDEO_TPL, DEFAULT_TEMPLATE) ?: DEFAULT_TEMPLATE
        _audioTemplate.value = p.getString(KEY_AUDIO_TPL, DEFAULT_TEMPLATE) ?: DEFAULT_TEMPLATE
        _trimFilenames.value = p.getBoolean(KEY_TRIM, true)
        _restrictFilenames.value = p.getBoolean(KEY_RESTRICT, true)
        _saveToSubdir.value = p.getBoolean(KEY_SUBDIR, false)
        _quickDownloadMode.value = p.getBoolean(KEY_QUICK_DL, false)
        _quickVideoHeight.value = p.getInt(KEY_QUICK_VIDEO_H, 720)
        _incognitoMode.value = p.getBoolean(KEY_INCOGNITO, false)
        _sponsorBlock.value = p.getBoolean(KEY_SPONSORBLOCK, false)
        _embedSubtitles.value = p.getBoolean(KEY_SUBTITLES, false)
        _autoUpdateYtDlp.value = p.getBoolean(KEY_AUTO_UPDATE_YTDLP, true)
        _preferYtDlpEngine.value = p.getBoolean(KEY_PREFER_YTDLP, false)

        val savedHistory = p.getStringSet(KEY_HISTORY, emptySet()).orEmpty()
        historyKeys.clear()
        historyKeys.addAll(savedHistory)
    }

    fun setThemeMode(context: Context, mode: AppThemeMode) {
        _themeMode.value = mode
        edit(context) { putString(KEY_THEME, mode.name) }
    }

    fun setConcurrentLimit(context: Context, limit: Int) {
        val safe = limit.coerceIn(1, 3)
        _concurrentLimit.value = safe
        edit(context) { putInt(KEY_CONCURRENT, safe) }
    }

    fun setVideoTemplate(context: Context, tpl: String) {
        val clean = tpl.ifBlank { DEFAULT_TEMPLATE }
        _videoTemplate.value = clean
        edit(context) { putString(KEY_VIDEO_TPL, clean) }
    }

    fun setAudioTemplate(context: Context, tpl: String) {
        val clean = tpl.ifBlank { DEFAULT_TEMPLATE }
        _audioTemplate.value = clean
        edit(context) { putString(KEY_AUDIO_TPL, clean) }
    }

    fun setTrimFilenames(context: Context, enabled: Boolean) {
        _trimFilenames.value = enabled
        edit(context) { putBoolean(KEY_TRIM, enabled) }
    }

    fun setRestrictFilenames(context: Context, enabled: Boolean) {
        _restrictFilenames.value = enabled
        edit(context) { putBoolean(KEY_RESTRICT, enabled) }
    }

    fun setSaveToSubdir(context: Context, enabled: Boolean) {
        _saveToSubdir.value = enabled
        edit(context) { putBoolean(KEY_SUBDIR, enabled) }
    }

    fun setQuickDownloadMode(context: Context, enabled: Boolean) {
        _quickDownloadMode.value = enabled
        edit(context) { putBoolean(KEY_QUICK_DL, enabled) }
    }

    fun setQuickVideoHeight(context: Context, height: Int) {
        _quickVideoHeight.value = height
        edit(context) { putInt(KEY_QUICK_VIDEO_H, height) }
    }

    fun setIncognitoMode(context: Context, enabled: Boolean) {
        _incognitoMode.value = enabled
        edit(context) { putBoolean(KEY_INCOGNITO, enabled) }
    }

    fun setSponsorBlock(context: Context, enabled: Boolean) {
        _sponsorBlock.value = enabled
        edit(context) { putBoolean(KEY_SPONSORBLOCK, enabled) }
    }

    fun setEmbedSubtitles(context: Context, enabled: Boolean) {
        _embedSubtitles.value = enabled
        edit(context) { putBoolean(KEY_SUBTITLES, enabled) }
    }

    fun setAutoUpdateYtDlp(context: Context, enabled: Boolean) {
        _autoUpdateYtDlp.value = enabled
        edit(context) { putBoolean(KEY_AUTO_UPDATE_YTDLP, enabled) }
    }

    fun setPreferYtDlpEngine(context: Context, enabled: Boolean) {
        _preferYtDlpEngine.value = enabled
        edit(context) { putBoolean(KEY_PREFER_YTDLP, enabled) }
    }

    fun shouldAutoUpdateYtDlp(context: Context): Boolean {
        if (!_autoUpdateYtDlp.value) return false
        val last = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_YTDLP_UPDATE, 0L)
        return (System.currentTimeMillis() - last) > 3L * 24 * 60 * 60 * 1000
    }

    fun markYtDlpUpdated(context: Context) {
        edit(context) { putLong(KEY_LAST_YTDLP_UPDATE, System.currentTimeMillis()) }
    }

    fun shouldAutoCheckAppUpdate(context: Context): Boolean {
        val last = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_APP_CHECK, 0L)
        return (System.currentTimeMillis() - last) > 24L * 60 * 60 * 1000
    }

    fun markAppUpdateChecked(context: Context) {
        edit(context) { putLong(KEY_LAST_APP_CHECK, System.currentTimeMillis()) }
    }

    fun resetFolderAndFilenamePrefs(context: Context) {
        StorageHelper.resetFolderUris(context)
        setVideoTemplate(context, DEFAULT_TEMPLATE)
        setAudioTemplate(context, DEFAULT_TEMPLATE)
        setTrimFilenames(context, true)
        setRestrictFilenames(context, true)
        setSaveToSubdir(context, false)
    }

    fun canonicalUrlKey(url: String): String {
        val ytMatch = Regex("(?:v=|youtu\\.be/|shorts/)([A-Za-z0-9_-]{11})").find(url)
        return ytMatch?.groupValues?.get(1) ?: url.substringBefore("?si=").trim()
    }

    fun isDuplicateUrl(url: String): Boolean {
        if (_incognitoMode.value) return false
        return historyKeys.contains(canonicalUrlKey(url))
    }

    fun recordDownloadedUrl(context: Context, url: String) {
        if (_incognitoMode.value) return
        val key = canonicalUrlKey(url)
        historyKeys.add(key)
        if (historyKeys.size > 200) {
            historyKeys.remove(historyKeys.first())
        }
        edit(context) { putStringSet(KEY_HISTORY, historyKeys.toSet()) }
    }

    private inline fun edit(context: Context, block: android.content.SharedPreferences.Editor.() -> Unit) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().apply(block).apply()
    }
}
