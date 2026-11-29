package com.ghostmedia.downloader.engine.protocol

import android.content.Context
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.SourceType
import com.ghostmedia.downloader.data.model.StreamQualityOption
import com.ghostmedia.downloader.engine.FailureCategory
import com.ghostmedia.downloader.engine.LinkResolutionException
import com.ghostmedia.downloader.engine.download.DownloadProgressSnapshot
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.ghostmedia.downloader.engine.resolver.ResolvedMedia
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * yt-dlp powered extractor/downloader for YouTube, Bilibili, and compatible video sites.
 * Prefers feeding direct stream URLs into [SegmentedDownloadEngine] for IDM multi-thread speed
 * and uses built-in [FFmpegKit] for lossless video + audio + subtitle muxing.
 */
class YtDlpEngine(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val segmentedEngine: SegmentedDownloadEngine
) {
    private val initMutex = Mutex()
    @Volatile
    private var initialized = false

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (!initialized) {
                withContext(Dispatchers.IO) {
                    YoutubeDL.getInstance().init(context.applicationContext)
                }
                initialized = true
            }
        }
    }

    suspend fun inspect(
        url: String,
        includePlaylist: Boolean = false,
        proxyUrl: String? = null
    ): List<ResolvedMedia> = withContext(Dispatchers.IO) {
        try {
            ensureInitialized()
            val req = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                if (!includePlaylist) addOption("--no-playlist")
                if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
            }
            val info = YoutubeDL.getInstance().getInfo(req)
            val title = LinkResolver.sanitizeFileName(info.title ?: "video_${System.currentTimeMillis()}")
            val formats = info.formats.orEmpty()

            val bestAudio = formats
                .filter { !it.url.isNullOrBlank() && it.vcodec == "none" && it.acodec != "none" }
                .maxByOrNull { it.abr }

            val videoQualities = formats
                .filter { !it.url.isNullOrBlank() && it.vcodec != "none" && it.height > 0 }
                .groupBy { it.height }
                .entries
                .sortedByDescending { it.key }
                .mapNotNull { (height, candidates) ->
                    val combined = candidates.firstOrNull { it.acodec != "none" && it.ext == "mp4" }
                        ?: candidates.firstOrNull { it.acodec != "none" }
                    val bestVideoOnly = candidates.maxByOrNull { it.tbr }
                    val chosen = combined ?: bestVideoOnly ?: return@mapNotNull null
                    val needsAudioMux = chosen.acodec == "none"
                    StreamQualityOption(
                        id = chosen.formatId ?: "${height}p",
                        label = "${height}p (${chosen.ext ?: "mp4"})",
                        url = chosen.url!!,
                        audioUrl = if (needsAudioMux) bestAudio?.url else null,
                        bandwidthBps = (chosen.tbr * 1000).toLong(),
                        width = chosen.width,
                        height = height,
                        extension = "mp4"
                    )
                }

            val allQualities = buildList {
                addAll(videoQualities)
                bestAudio?.url?.let { audioUrl ->
                    add(
                        StreamQualityOption(
                            id = bestAudio.formatId ?: "bestaudio",
                            label = "Audio Only (${bestAudio.ext ?: "m4a"})",
                            url = audioUrl,
                            bandwidthBps = (bestAudio.abr * 1000).toLong(),
                            extension = bestAudio.ext ?: "m4a"
                        )
                    )
                }
            }

            val firstStream = allQualities.firstOrNull()
            val fileExt = firstStream?.extension ?: info.ext ?: "mp4"
            val fileName = "$title.$fileExt"

            listOf(
                ResolvedMedia(
                    originalUrl = url,
                    directUrl = firstStream?.url ?: url,
                    fileName = fileName,
                    totalBytes = -1L,
                    supportsRange = true,
                    mimeType = LinkResolver.guessMimeFromFileName(fileName) ?: "video/mp4",
                    headers = emptyMap(),
                    sourceType = SourceType.YTDLP,
                    availableQualities = allQualities
                )
            )
        } catch (e: Exception) {
            throw LinkResolutionException(
                category = FailureCategory.RESOLVER_FAILED,
                sourceLabel = "yt-dlp",
                message = e.message ?: "Failed to inspect YouTube/Bilibili media",
                cause = e
            )
        }
    }

    suspend fun download(
        originalUrl: String,
        outputFile: File,
        threadCount: Int,
        selectedFormatId: String?,
        downloadSubtitles: Boolean,
        downloadPlaylist: Boolean,
        speedLimitKbPerSec: Int,
        proxyUrl: String? = null,
        httpClientOverride: OkHttpClient? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        ensureInitialized()
        outputFile.parentFile?.mkdirs()

        // Try direct segmented extraction first for single videos without playlist expansion
        if (!downloadPlaylist) {
            val infoReq = YoutubeDLRequest(originalUrl).apply {
                addOption("--no-playlist")
                if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
            }
            val info = runCatching { YoutubeDL.getInstance().getInfo(infoReq) }.getOrNull()
            val formats = info?.formats.orEmpty()
            val chosen = if (!selectedFormatId.isNullOrBlank()) {
                formats.firstOrNull { it.formatId == selectedFormatId && !it.url.isNullOrBlank() }
            } else {
                formats.filter { !it.url.isNullOrBlank() && it.vcodec != "none" && it.acodec != "none" }
                    .maxByOrNull { it.height }
                    ?: formats.filter { !it.url.isNullOrBlank() && it.vcodec != "none" }
                        .maxByOrNull { it.height }
            }

            val videoUrl = chosen?.url
            val audioUrl = if (chosen != null && chosen.acodec == "none") {
                formats.filter { !it.url.isNullOrBlank() && it.vcodec == "none" && it.acodec != "none" }
                    .maxByOrNull { it.abr }?.url
            } else {
                null
            }

            if (!videoUrl.isNullOrBlank() && !videoUrl.contains(".m3u8") && !videoUrl.contains(".mpd")) {
                val headers = chosen.httpHeaders.orEmpty()
                val tempDir = File(outputFile.parentFile, ".yt_${System.currentTimeMillis()}").apply { mkdirs() }
                try {
                    val videoTarget = if (audioUrl != null) File(tempDir, "v_stream.mp4") else outputFile
                    downloadHttpWithSegmentedEngine(videoUrl, headers, videoTarget, threadCount, speedLimitKbPerSec, httpClientOverride, onProgress)

                    if (audioUrl != null) {
                        val audioTarget = File(tempDir, "a_stream.m4a")
                        downloadHttpWithSegmentedEngine(audioUrl, headers, audioTarget, threadCount, speedLimitKbPerSec, httpClientOverride) {}
                        val muxArgs = arrayOf(
                            "-y",
                            "-i", videoTarget.absolutePath,
                            "-i", audioTarget.absolutePath,
                            "-c", "copy",
                            outputFile.absolutePath
                        )
                        val session = FFmpegKit.executeWithArguments(muxArgs)
                        if (!ReturnCode.isSuccess(session.returnCode) || !outputFile.exists()) {
                            throw IOException("FFmpeg mux failed for YouTube/Bilibili streams")
                        }
                    }

                    if (downloadSubtitles) {
                        runCatching {
                            val subDir = outputFile.parentFile ?: tempDir
                            val subReq = YoutubeDLRequest(originalUrl).apply {
                                addOption("--skip-download")
                                addOption("--write-subs")
                                addOption("--write-auto-subs")
                                addOption("--sub-format", "srt/vtt/best")
                                addOption("--no-playlist")
                                if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
                                addOption("-o", File(subDir, "${outputFile.nameWithoutExtension}.%(ext)s").absolutePath)
                            }
                            YoutubeDL.getInstance().execute(subReq, null)
                        }
                    }
                    val size = outputFile.length()
                    onProgress(
                        DownloadProgressSnapshot(
                            downloadedBytes = size,
                            totalBytes = size,
                            speedBytesPerSec = 0L,
                            chunks = listOf(ChunkSegment(0, 0L, (size - 1L).coerceAtLeast(0L), size, active = false))
                        )
                    )
                    return@withContext
                } finally {
                    tempDir.deleteRecursively()
                }
            }
        }

        // Fallback to direct yt-dlp execution (handles playlists, live/manifest formats, etc.)
        val outTemplate = if (downloadPlaylist) {
            File(outputFile.parentFile, "%(playlist_index)02d - %(title)s.%(ext)s").absolutePath
        } else {
            outputFile.absolutePath
        }
        val dlReq = YoutubeDLRequest(originalUrl).apply {
            if (!selectedFormatId.isNullOrBlank()) {
                addOption("-f", selectedFormatId)
            } else {
                addOption("-f", "best[ext=mp4]/best")
            }
            if (downloadPlaylist) addOption("--yes-playlist") else addOption("--no-playlist")
            if (downloadSubtitles) {
                addOption("--write-subs")
                addOption("--write-auto-subs")
            }
            if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
            addOption("-o", outTemplate)
        }
        YoutubeDL.getInstance().execute(dlReq, null) { progress, _, _ ->
            val pct = progress.coerceIn(0f, 100f).toLong()
            // Emit synthetic percentage snapshot during yt-dlp native fallback
            runBlocking {
                onProgress(
                    DownloadProgressSnapshot(
                        downloadedBytes = pct,
                        totalBytes = 100L,
                        speedBytesPerSec = 0L,
                        chunks = listOf(ChunkSegment(0, 0L, 99L, pct, active = pct < 100L))
                    )
                )
            }
        }
    }

    private suspend fun downloadHttpWithSegmentedEngine(
        url: String,
        headers: Map<String, String>,
        target: File,
        threadCount: Int,
        speedLimitKbPerSec: Int,
        httpClientOverride: OkHttpClient?,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) {
        val activeClient = httpClientOverride ?: httpClient
        var totalBytes = -1L
        var supportsRange = false
        val probeReq = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            header("Range", "bytes=0-0")
        }.build()
        activeClient.newCall(probeReq).execute().use { resp ->
            if (resp.code == 206) {
                supportsRange = true
                totalBytes = resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            } else if (resp.isSuccessful) {
                totalBytes = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            }
        }
        segmentedEngine.download(
            directUrl = url,
            headers = headers,
            outputFile = target,
            totalBytes = totalBytes,
            supportsRange = supportsRange,
            threadCount = threadCount,
            existingChunks = emptyList(),
            speedLimitKbPerSec = speedLimitKbPerSec,
            httpClientOverride = activeClient,
            onProgress = onProgress
        )
    }
}
