package ru.ymd.downloader

import android.content.Context

class Settings(context: Context) {

    private val prefs = context.getSharedPreferences("ymd", Context.MODE_PRIVATE)

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) = prefs.edit().putString("token", value).apply()

    var quality: Quality
        get() {
            val saved = prefs.getString("quality", Quality.MP3_320.name) ?: Quality.MP3_320.name
            return try {
                Quality.valueOf(saved)
            } catch (_: Exception) {
                Quality.MP3_320
            }
        }
        set(value) = prefs.edit().putString("quality", value.name).apply()

    var nativeFlac: Boolean
        get() = prefs.getBoolean("nativeFlac", true)
        set(value) = prefs.edit().putBoolean("nativeFlac", value).apply()

    var lyrics: Boolean
        get() = prefs.getBoolean("lyrics", false)
        set(value) = prefs.edit().putBoolean("lyrics", value).apply()

    var fastSkip: Boolean
        get() = prefs.getBoolean("fastSkip", true)
        set(value) = prefs.edit().putBoolean("fastSkip", value).apply()

    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", false)
        set(value) = prefs.edit().putBoolean("wifiOnly", value).apply()

    var createM3u: Boolean
        get() = prefs.getBoolean("createM3u", true)
        set(value) = prefs.edit().putBoolean("createM3u", value).apply()

    var vibrateOnFinish: Boolean
        get() = prefs.getBoolean("vibrateOnFinish", true)
        set(value) = prefs.edit().putBoolean("vibrateOnFinish", value).apply()

    var historyFileUri: String
        get() = prefs.getString("historyFileUri", "") ?: ""
        set(value) = prefs.edit().putString("historyFileUri", value).apply()

    var voiceControlEnabled: Boolean
        get() = prefs.getBoolean("voiceControlEnabled", false)
        set(value) = prefs.edit().putBoolean("voiceControlEnabled", value).apply()

    companion object {
        fun extractToken(raw: String): String {
            val trimmed = raw.trim()
            val match = Regex("access_token=([^&\\s]+)").find(trimmed)
            return match?.groupValues?.getOrNull(1) ?: trimmed
        }
    }
}
