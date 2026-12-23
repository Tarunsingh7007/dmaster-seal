package com.dmaster.mobile.data

import android.content.Context
import com.dmaster.mobile.model.AppSettings
import com.dmaster.mobile.model.FilenameTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _flow = MutableStateFlow(load())
    val settingsFlow: StateFlow<AppSettings> = _flow.asStateFlow()

    val current: AppSettings
        get() = _flow.value

    private fun load(): AppSettings = AppSettings(
        oneTapHighestQuality = prefs.getBoolean(KEY_ONE_TAP, false),
        autoShowOverInstagramOnly = prefs.getBoolean(KEY_IG_ONLY, true),
        subfolder = prefs.getString(KEY_SUBFOLDER, "Dmaster")?.ifBlank { "Dmaster" } ?: "Dmaster",
        preferredQuality = prefs.getString(KEY_PREF_QUALITY, "Highest")?.ifBlank { "Highest" } ?: "Highest",
        filenameTemplate = runCatching {
            FilenameTemplate.valueOf(prefs.getString(KEY_TEMPLATE, FilenameTemplate.TITLE_QUALITY.name)!!)
        }.getOrDefault(FilenameTemplate.TITLE_QUALITY),
        saveThumbnail = prefs.getBoolean(KEY_SAVE_THUMB, false),
        downloadSubtitles = prefs.getBoolean(KEY_DL_SUBS, false),
        parallelConnections = prefs.getInt(KEY_PARALLEL, 4).coerceIn(1, 8),
        hlsConcurrency = prefs.getInt(KEY_CONCURRENCY, 4).coerceIn(2, 8),
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
        sendReferer = prefs.getBoolean(KEY_REFERER, true),
        dynamicColor = prefs.getBoolean(KEY_DYNAMIC_COLOR, false),
        darkTheme = prefs.getBoolean(KEY_DARK, false)
    )

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_flow.value)
        prefs.edit()
            .putBoolean(KEY_ONE_TAP, next.oneTapHighestQuality)
            .putBoolean(KEY_IG_ONLY, next.autoShowOverInstagramOnly)
            .putString(KEY_SUBFOLDER, next.subfolder.trim().ifBlank { "Dmaster" })
            .putString(KEY_PREF_QUALITY, next.preferredQuality.ifBlank { "Highest" })
            .putString(KEY_TEMPLATE, next.filenameTemplate.name)
            .putBoolean(KEY_SAVE_THUMB, next.saveThumbnail)
            .putBoolean(KEY_DL_SUBS, next.downloadSubtitles)
            .putInt(KEY_PARALLEL, next.parallelConnections.coerceIn(1, 8))
            .putInt(KEY_CONCURRENCY, next.hlsConcurrency.coerceIn(2, 8))
            .putBoolean(KEY_WIFI_ONLY, next.wifiOnly)
            .putBoolean(KEY_REFERER, next.sendReferer)
            .putBoolean(KEY_DYNAMIC_COLOR, next.dynamicColor)
            .putBoolean(KEY_DARK, next.darkTheme)
            .apply()
        _flow.value = next
    }

    var bubbleX: Int
        get() = prefs.getInt(KEY_BUBBLE_X, -1)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_X, value).apply()

    var bubbleY: Int
        get() = prefs.getInt(KEY_BUBBLE_Y, 320)
        set(value) = prefs.edit().putInt(KEY_BUBBLE_Y, value).apply()

    companion object {
        private const val PREFS_NAME = "dmaster_settings"
        private const val KEY_ONE_TAP = "one_tap_highest_quality"
        private const val KEY_IG_ONLY = "auto_show_instagram_only"
        private const val KEY_SUBFOLDER = "subfolder"
        private const val KEY_PREF_QUALITY = "preferred_quality"
        private const val KEY_TEMPLATE = "filename_template"
        private const val KEY_SAVE_THUMB = "save_thumbnail"
        private const val KEY_DL_SUBS = "download_subtitles"
        private const val KEY_PARALLEL = "parallel_connections"
        private const val KEY_CONCURRENCY = "hls_concurrency"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_REFERER = "send_referer"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_DARK = "dark_theme"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
    }
}
