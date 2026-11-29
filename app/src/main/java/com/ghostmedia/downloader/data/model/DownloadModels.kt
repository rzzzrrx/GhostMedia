package com.ghostmedia.downloader.data.model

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
    val extension: String = "mp4"
)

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
    val expectedHashAlgorithm: String? = null
)

enum class DownloadCategory(val folderName: String) {
    VIDEOS("Videos"),
    MUSICS("Musics"),
    OTHERS("Others")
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
    MP3("mp3", "MP3 (LAME)", "audio/mpeg", true),
    M4A("m4a", "M4A (AAC)", "audio/mp4", true),
    OPUS("opus", "OPUS", "audio/opus", true),
    FLAC("flac", "FLAC (Lossless)", "audio/flac", false),
    WAV("wav", "WAV (PCM 16-bit)", "audio/wav", false),
    COPY("mka", "Copy Audio Stream", "audio/x-matroska", false)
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
