package com.vertdl.downloader.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.ProxyConfig
import com.vertdl.downloader.data.model.ProxyType
import com.vertdl.downloader.data.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "vert_dl_settings")

data class AppSettings(
    val defaultThreads: Int = AUTO_THREADS,
    val maxConcurrentDownloads: Int = 3,
    val defaultAutoConvert: Boolean = false,
    val defaultAudioFormat: AudioFormat = AudioFormat.M4A,
    val defaultAudioBitrateKbps: Int = 192,
    val deleteVideoAfterConvert: Boolean = false,
    val speedLimitKbPerSec: Int = 0, // 0 = unlimited
    val userAgent: String = DEFAULT_USER_AGENT,
    val globalProxy: ProxyConfig = ProxyConfig(),
    val clipboardDetectionEnabled: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val lastVideoFolderUri: String? = null,
    val lastMusicFolderUri: String? = null,
    val lastCompressedFolderUri: String? = null,
    val lastOtherFolderUri: String? = null
) {
    fun lastFolderFor(category: DownloadCategory): String? = when (category) {
        DownloadCategory.VIDEOS -> lastVideoFolderUri
        DownloadCategory.MUSICS -> lastMusicFolderUri
        DownloadCategory.COMPRESSED -> lastCompressedFolderUri
        DownloadCategory.OTHERS -> lastOtherFolderUri
    }

    companion object {
        const val AUTO_THREADS = 0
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
        val PROXY_TYPE = stringPreferencesKey("proxy_type")
        val PROXY_HOST = stringPreferencesKey("proxy_host")
        val PROXY_PORT = intPreferencesKey("proxy_port")
        val PROXY_USERNAME = stringPreferencesKey("proxy_username")
        val PROXY_PASSWORD = stringPreferencesKey("proxy_password")
        val CLIPBOARD_DETECTION = booleanPreferencesKey("clipboard_detection_enabled")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val LAST_VIDEO_FOLDER_URI = stringPreferencesKey("last_video_folder_uri")
        val LAST_MUSIC_FOLDER_URI = stringPreferencesKey("last_music_folder_uri")
        val LAST_COMPRESSED_FOLDER_URI = stringPreferencesKey("last_compressed_folder_uri")
        val LAST_OTHER_FOLDER_URI = stringPreferencesKey("last_other_folder_uri")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        val formatName = prefs[Keys.AUDIO_FORMAT] ?: AudioFormat.M4A.name
        val format = runCatching { AudioFormat.valueOf(formatName) }.getOrDefault(AudioFormat.M4A)
        val proxyTypeName = prefs[Keys.PROXY_TYPE] ?: ProxyType.NONE.name
        val proxyType = runCatching { ProxyType.valueOf(proxyTypeName) }.getOrDefault(ProxyType.NONE)
        val themeModeName = prefs[Keys.THEME_MODE] ?: ThemeMode.SYSTEM.name
        val themeMode = runCatching { ThemeMode.valueOf(themeModeName) }.getOrDefault(ThemeMode.SYSTEM)
        AppSettings(
            defaultThreads = (prefs[Keys.DEFAULT_THREADS] ?: AppSettings.AUTO_THREADS).coerceIn(0, 16),
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT] ?: 3).coerceIn(1, 6),
            defaultAutoConvert = prefs[Keys.AUTO_CONVERT] ?: false,
            defaultAudioFormat = format,
            defaultAudioBitrateKbps = prefs[Keys.AUDIO_BITRATE] ?: 192,
            deleteVideoAfterConvert = prefs[Keys.DELETE_AFTER_CONVERT] ?: false,
            speedLimitKbPerSec = (prefs[Keys.SPEED_LIMIT_KB] ?: 0).coerceAtLeast(0),
            userAgent = prefs[Keys.USER_AGENT] ?: AppSettings.DEFAULT_USER_AGENT,
            globalProxy = ProxyConfig(
                type = proxyType,
                host = prefs[Keys.PROXY_HOST] ?: "",
                port = (prefs[Keys.PROXY_PORT] ?: 0).coerceIn(0, 65535),
                username = prefs[Keys.PROXY_USERNAME] ?: "",
                password = prefs[Keys.PROXY_PASSWORD] ?: ""
            ),
            clipboardDetectionEnabled = prefs[Keys.CLIPBOARD_DETECTION] ?: true,
            themeMode = themeMode,
            lastVideoFolderUri = prefs[Keys.LAST_VIDEO_FOLDER_URI]?.takeIf { it.isNotBlank() },
            lastMusicFolderUri = prefs[Keys.LAST_MUSIC_FOLDER_URI]?.takeIf { it.isNotBlank() },
            lastCompressedFolderUri = prefs[Keys.LAST_COMPRESSED_FOLDER_URI]?.takeIf { it.isNotBlank() },
            lastOtherFolderUri = prefs[Keys.LAST_OTHER_FOLDER_URI]?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun updateThreads(threads: Int) {
        context.dataStore.edit { it[Keys.DEFAULT_THREADS] = threads.coerceIn(0, 16) }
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

    suspend fun updateGlobalProxy(proxy: ProxyConfig) {
        context.dataStore.edit {
            it[Keys.PROXY_TYPE] = proxy.type.name
            it[Keys.PROXY_HOST] = proxy.host.trim()
            it[Keys.PROXY_PORT] = proxy.port.coerceIn(0, 65535)
            it[Keys.PROXY_USERNAME] = proxy.username
            it[Keys.PROXY_PASSWORD] = proxy.password
        }
    }

    suspend fun updateClipboardDetection(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CLIPBOARD_DETECTION] = enabled }
    }

    suspend fun updateThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun updateLastFolder(category: DownloadCategory, folderUri: String?) {
        val key = when (category) {
            DownloadCategory.VIDEOS -> Keys.LAST_VIDEO_FOLDER_URI
            DownloadCategory.MUSICS -> Keys.LAST_MUSIC_FOLDER_URI
            DownloadCategory.COMPRESSED -> Keys.LAST_COMPRESSED_FOLDER_URI
            DownloadCategory.OTHERS -> Keys.LAST_OTHER_FOLDER_URI
        }
        context.dataStore.edit { prefs ->
            if (folderUri.isNullOrBlank()) {
                prefs.remove(key)
            } else {
                prefs[key] = folderUri
            }
        }
    }
}
