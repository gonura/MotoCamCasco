package com.gonura.motocamcasco.sync

import android.content.Context

data class CloudSyncConfig(
    val primaryUrl: String = "",
    val fallbackUrl: String = "",
    val apiKey: String = "",
    val autoSyncOnWifi: Boolean = true,
    val wifiOnly: Boolean = true,
    val deleteAfterSync: Boolean = false
) {
    val hasServerConfigured: Boolean
        get() = primaryUrl.isNotBlank() || fallbackUrl.isNotBlank()

    companion object {
        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }
    }
}

class CloudSyncPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadConfig(): CloudSyncConfig = CloudSyncConfig(
        primaryUrl = prefs.getString(KEY_PRIMARY_URL, "") ?: "",
        fallbackUrl = prefs.getString(KEY_FALLBACK_URL, "") ?: "",
        apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
        autoSyncOnWifi = prefs.getBoolean(KEY_AUTO_SYNC, true),
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
        deleteAfterSync = prefs.getBoolean(KEY_DELETE_AFTER, false)
    )

    fun saveConfig(config: CloudSyncConfig) {
        prefs.edit()
            .putString(KEY_PRIMARY_URL, CloudSyncConfig.normalizeUrl(config.primaryUrl))
            .putString(KEY_FALLBACK_URL, CloudSyncConfig.normalizeUrl(config.fallbackUrl))
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putBoolean(KEY_AUTO_SYNC, config.autoSyncOnWifi)
            .putBoolean(KEY_WIFI_ONLY, config.wifiOnly)
            .putBoolean(KEY_DELETE_AFTER, config.deleteAfterSync)
            .apply()
    }

    fun getSyncedFiles(): Set<String> =
        prefs.getStringSet(KEY_SYNCED_FILES, emptySet())?.toSet() ?: emptySet()

    fun markFileSynced(fileName: String) {
        val updated = getSyncedFiles().toMutableSet()
        if (updated.add(fileName)) {
            prefs.edit().putStringSet(KEY_SYNCED_FILES, updated).apply()
        }
    }

    fun getLastSyncSummary(): String =
        prefs.getString(KEY_LAST_SUMMARY, "Sin sincronizar aún") ?: "Sin sincronizar aún"

    fun saveLastSyncSummary(summary: String) {
        prefs.edit().putString(KEY_LAST_SUMMARY, summary).apply()
    }

    fun getLastTailscalePromptMs(): Long = prefs.getLong(KEY_LAST_TS_PROMPT, 0L)

    fun setLastTailscalePromptMs(ts: Long) {
        prefs.edit().putLong(KEY_LAST_TS_PROMPT, ts).apply()
    }

    companion object {
        private const val PREFS_NAME = "motocamcasco_cloud_sync"
        private const val KEY_PRIMARY_URL = "primary_url"
        private const val KEY_FALLBACK_URL = "fallback_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_AUTO_SYNC = "auto_sync_wifi"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_DELETE_AFTER = "delete_after_sync"
        private const val KEY_SYNCED_FILES = "synced_files"
        private const val KEY_LAST_SUMMARY = "last_summary"
        private const val KEY_LAST_TS_PROMPT = "last_ts_prompt_ms"
    }
}
