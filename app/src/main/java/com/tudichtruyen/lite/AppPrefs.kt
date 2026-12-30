package com.tudichtruyen.lite

import android.content.Context

object AppPrefs {
    private const val PREF_NAME = "tu_dich_truyen_prefs"
    private const val KEY_DEBOUNCE_MS = "debounce_ms"
    private const val KEY_CAPTURE_WIDTH = "capture_width"
    private const val KEY_IGNORE_BARS = "ignore_bars"

    const val DEFAULT_DEBOUNCE_MS = 750L
    const val DEFAULT_CAPTURE_WIDTH = 720
    const val HIGH_CAPTURE_WIDTH = 900
    const val DEFAULT_IGNORE_BARS = true

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getDebounceMs(context: Context): Long =
        prefs(context).getLong(KEY_DEBOUNCE_MS, DEFAULT_DEBOUNCE_MS)

    fun setDebounceMs(context: Context, value: Long) {
        prefs(context).edit().putLong(KEY_DEBOUNCE_MS, value).apply()
    }

    fun getCaptureWidth(context: Context): Int =
        prefs(context).getInt(KEY_CAPTURE_WIDTH, DEFAULT_CAPTURE_WIDTH)

    fun setCaptureWidth(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_CAPTURE_WIDTH, value).apply()
    }

    fun isIgnoreBars(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IGNORE_BARS, DEFAULT_IGNORE_BARS)

    fun setIgnoreBars(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_IGNORE_BARS, value).apply()
    }
}
