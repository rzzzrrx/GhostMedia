package com.ghostmedia.downloader.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.DownloadStatus
import com.ghostmedia.downloader.data.model.SourceType

@Entity(tableName = "downloads")
data class DownloadTaskEntity(
    @PrimaryKey val id: String,
    val originalUrl: String,
    val resolvedUrl: String? = null,
    val headersJson: String = "{}",
    val fileName: String,
    val mimeType: String? = null,
    val sourceType: SourceType = SourceType.DIRECT,
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val supportsRange: Boolean = false,
    val threadCount: Int = 0,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val errorMessage: String? = null,
    val outputFilePath: String = "",
    val chunksJson: String = "[]",
    val megaKeyHex: String? = null,
    val megaNonceHex: String? = null,
    val autoConvertToAudio: Boolean = false,
    val audioFormat: AudioFormat = AudioFormat.COPY,
    val audioBitrateKbps: Int = 192,
    val deleteVideoAfterConvert: Boolean = false,
    val convertedAudioPath: String? = null,
    val conversionProgress: Float = 0f,
    val conversionMessage: String? = null,
    val protocolMetadataJson: String = "{}",
    val exportedUrisJson: String = "[]",
    val additionalOutputPathsJson: String = "[]",
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null
)
