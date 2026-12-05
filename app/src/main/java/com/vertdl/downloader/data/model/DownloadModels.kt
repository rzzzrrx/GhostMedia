package com.vertdl.downloader.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class SourceType {
    DIRECT,
    GOFILE,
    MEGA,
    HLS,
    DASH,
    FTP,
    YTDLP
}

@Serializable
data class StreamQualityOption(
    val id: String,
    val label: String,
    val url: String,
    val audioUrl: String? = null,
    val bandwidthBps: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val extension: String = "mp4",
    val estimatedSizeBytes: Long = -1L
)

@Serializable
enum class ProxyType(val label: String) {
    NONE("None"),
    AUTO("Auto-Detect"),
    HTTP("HTTP"),
    HTTPS("HTTPS"),
    SOCKS5("SOCKS5")
}

@Serializable
enum class TaskProxyMode(val label: String) {
    USE_GLOBAL("Global"),
    DIRECT("Direct"),
    CUSTOM("Custom")
}

@Serializable
data class ProxyConfig(
    val type: ProxyType = ProxyType.NONE,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = ""
) {
    val isExplicitProxy: Boolean
        get() = (type == ProxyType.HTTP || type == ProxyType.HTTPS || type == ProxyType.SOCKS5) &&
            host.isNotBlank() && port in 1..65535

    val isEnabled: Boolean
        get() = type == ProxyType.AUTO || isExplicitProxy

    fun toProxyUrl(): String? {
        if (!isExplicitProxy) return null
        val scheme = when (type) {
            ProxyType.HTTP -> "http"
            ProxyType.HTTPS -> "https"
            ProxyType.SOCKS5 -> "socks5"
            ProxyType.NONE, ProxyType.AUTO -> return null
        }
        val auth = if (username.isNotBlank()) {
            val encUser = java.net.URLEncoder.encode(username, "UTF-8")
            val encPass = java.net.URLEncoder.encode(password, "UTF-8")
            "$encUser:$encPass@"
        } else {
            ""
        }
        val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "$scheme://$auth$formattedHost:$port"
    }

    fun toDisplayLabel(): String = when (type) {
        ProxyType.NONE -> "Direct"
        ProxyType.AUTO -> "Auto-Detect"
        ProxyType.HTTP, ProxyType.HTTPS, ProxyType.SOCKS5 ->
            if (isExplicitProxy) "${type.label} $host:$port" else "${type.label} (incomplete)"
    }
}

@Serializable
data class ProtocolDownloadConfig(
    val selectedQualityId: String? = null,
    val selectedQualityLabel: String? = null,
    val selectedAudioUrl: String? = null,
    val downloadSubtitles: Boolean = false,
    val downloadPlaylist: Boolean = false,
    val isLiveStream: Boolean = false,
    val liveDurationLimitSec: Long = 0L,
    val expectedHash: String? = null,
    val expectedHashAlgorithm: String? = null,
    val proxyMode: TaskProxyMode = TaskProxyMode.USE_GLOBAL,
    val customProxy: ProxyConfig? = null,
    val customFolderUri: String? = null
)

enum class DownloadCategory(val folderName: String) {
    VIDEOS("Videos"),
    MUSICS("Musics"),
    COMPRESSED("Compressed"),
    OTHERS("Others")
}

@Serializable
enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    DAY("Day"),
    NIGHT("Night")
}

@Serializable
enum class DownloadStatus {
    QUEUED,
    RESOLVING,
    DOWNLOADING,
    PAUSED,
    CONVERTING,
    COMPLETED,
    FAILED,
    CANCELED
}

@Serializable
enum class AudioFormat(
    val extension: String,
    val label: String,
    val mimeType: String,
    val supportsBitrate: Boolean
) {
    M4A("m4a", "M4A (AAC)", "audio/mp4", true),
    MP3("mp3", "MP3 (LAME)", "audio/mpeg", true),
    OPUS("opus", "OPUS", "audio/opus", true),
    FLAC("flac", "FLAC (Lossless)", "audio/flac", false),
    WAV("wav", "WAV (PCM 16-bit)", "audio/wav", false)
}

@Serializable
data class ChunkSegment(
    val id: Int,
    val startByte: Long,
    val endByte: Long,
    val currentOffset: Long = startByte,
    val active: Boolean = false
) {
    val totalLength: Long
        get() = (endByte - startByte + 1).coerceAtLeast(0L)

    val downloadedBytes: Long
        get() = (currentOffset - startByte).coerceIn(0L, totalLength)

    val remainingBytes: Long
        get() = (endByte - currentOffset + 1).coerceAtLeast(0L)

    val isComplete: Boolean
        get() = currentOffset > endByte
}

data class AudioConversionRequest(
    val inputPath: String,
    val outputDir: String,
    val outputBaseName: String,
    val format: AudioFormat,
    val bitrateKbps: Int = 192,
    val deleteOriginalVideo: Boolean = false,
    val knownProbeInfo: MediaProbeInfo? = null
)

data class MediaProbeInfo(
    val durationMs: Long,
    val videoCodec: String?,
    val audioCodec: String?,
    val audioSampleRate: Int?,
    val audioChannels: Int?,
    val bitrateBps: Long?
)
