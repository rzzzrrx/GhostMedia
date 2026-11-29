package com.ghostmedia.downloader.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ghostmedia.downloader.data.model.AudioFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "ghost_media_settings")

data class AppSettings(
    val defaultThreads: Int = 8,
    val maxConcurrentDownloads: Int = 3,
    val defaultAutoConvert: Boolean = true,
    val defaultAudioFormat: AudioFormat = AudioFormat.COPY,
    val defaultAudioBitrateKbps: Int = 192,
    val deleteVideoAfterConvert: Boolean = false,
    val speedLimitKbPerSec: Int = 0, // 0 = unlimited
    val userAgent: String = DEFAULT_USER_AGENT
) {
    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEFAULT_THREADS = intPreferencesKey("default_threads")
        val MAX_CONCURRENT = intPreferencesKey("max_concurrent_downloads")
        val AUTO_CONVERT = booleanPreferencesKey("default_auto_convert")
        val AUDIO_FORMAT = stringPreferencesKey("default_audio_format")
        val AUDIO_BITRATE = intPreferencesKey("default_audio_bitrate")
        val DELETE_AFTER_CONVERT = booleanPreferencesKey("delete_video_after_convert")
        val SPEED_LIMIT_KB = intPreferencesKey("speed_limit_kb")
        val USER_AGENT = stringPreferencesKey("user_agent")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val formatName = prefs[Keys.AUDIO_FORMAT] ?: AudioFormat.COPY.name
        val format = runCatching { AudioFormat.valueOf(formatName) }.getOrDefault(AudioFormat.COPY)
        AppSettings(
            defaultThreads = (prefs[Keys.DEFAULT_THREADS] ?: 8).coerceIn(1, 16),
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT] ?: 3).coerceIn(1, 6),
            defaultAutoConvert = prefs[Keys.AUTO_CONVERT] ?: true,
            defaultAudioFormat = format,
            defaultAudioBitrateKbps = prefs[Keys.AUDIO_BITRATE] ?: 192,
            deleteVideoAfterConvert = prefs[Keys.DELETE_AFTER_CONVERT] ?: false,
            speedLimitKbPerSec = (prefs[Keys.SPEED_LIMIT_KB] ?: 0).coerceAtLeast(0),
            userAgent = prefs[Keys.USER_AGENT] ?: AppSettings.DEFAULT_USER_AGENT
        )
    }

    suspend fun updateThreads(threads: Int) {
        context.dataStore.edit { it[Keys.DEFAULT_THREADS] = threads.coerceIn(1, 16) }
    }

    suspend fun updateMaxConcurrent(count: Int) {
        context.dataStore.edit { it[Keys.MAX_CONCURRENT] = count.coerceIn(1, 6) }
    }

    suspend fun updateAutoConvert(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_CONVERT] = enabled }
    }

    suspend fun updateAudioFormat(format: AudioFormat) {
        context.dataStore.edit { it[Keys.AUDIO_FORMAT] = format.name }
    }

    suspend fun updateAudioBitrate(kbps: Int) {
        context.dataStore.edit { it[Keys.AUDIO_BITRATE] = kbps }
    }

    suspend fun updateDeleteAfterConvert(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DELETE_AFTER_CONVERT] = enabled }
    }

    suspend fun updateSpeedLimitKb(limitKb: Int) {
        context.dataStore.edit { it[Keys.SPEED_LIMIT_KB] = limitKb.coerceAtLeast(0) }
    }
}
