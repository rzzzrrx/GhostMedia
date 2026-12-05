package com.vertdl.downloader.engine.protocol

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import com.vertdl.downloader.data.model.ChunkSegment
import com.vertdl.downloader.data.model.StreamQualityOption
import com.vertdl.downloader.engine.FailureCategory
import com.vertdl.downloader.engine.LinkResolutionException
import com.vertdl.downloader.engine.download.DownloadProgressSnapshot
import com.vertdl.downloader.engine.download.SegmentedDownloadEngine
import com.vertdl.downloader.engine.network.BrowserHeaderInterceptor
import com.vertdl.downloader.engine.network.ProxySupport
import com.vertdl.downloader.engine.network.ProxyUriParser
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class YtDlpExecResult(
    val out: String,
    val err: String,
    val exitCode: Int
)

internal data class ParsedYtDlpProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Float,
    val speedBytesPerSec: Long
)

data class YtDlpUpdateResult(
    val updated: Boolean,
    val statusLabel: String,
    val activeVersion: String?
)

data class YtDlpDownloadResult(
    val primaryFile: File,
    val mediaFiles: List<File>,
    val subtitleFiles: List<File>
)

data class YtDlpStreamProbe(
    val totalBytes: Long,
    val supportsRange: Boolean
)

data class YtDlpRemuxResult(
    val success: Boolean,
    val errorMessage: String? = null
)

internal data class YtDlpJsonStream(
    val url: String,
    val ext: String,
    val protocol: String,
    val headers: Map<String, String>,
    val exactFilesize: Long?,
    val approxFilesize: Long?,
    val vcodec: String?,
    val acodec: String?
)

internal data class YtDlpJsonPlan(
    val title: String,
    val streams: List<YtDlpJsonStream>
)

internal sealed interface YtDlpJsonParseResult {
    data class Eligible(val plan: YtDlpJsonPlan) : YtDlpJsonParseResult
    data class Ineligible(val reason: String) : YtDlpJsonParseResult
}

enum class YtDlpQualityPreset(
    val id: String,
    val label: String,
    val formatSelector: String,
    val isAudioOnly: Boolean = false
) {
    BEST("best", "Best", "bestvideo+bestaudio/best"),
    P1080("1080p", "1080p", "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best"),
    P720("720p", "720p", "bestvideo[height<=720]+bestaudio/best[height<=720]/best"),
    P480("480p", "480p", "bestvideo[height<=480]+bestaudio/best[height<=480]/best"),
    AUDIO_ONLY("bestaudio", "Audio Only", "bestaudio/best", isAudioOnly = true);

    fun toQualityOption(): StreamQualityOption = StreamQualityOption(
        id = id,
        label = label,
        url = id,
        extension = if (isAudioOnly) "m4a" else "mp4"
    )
}

/**
 * yt-dlp extraction & download engine backed by `youtubedl-android` (`:library`, `:common`, `:ffmpeg`).
 * Uses a fast path (`--dump-single-json` -> [SegmentedDownloadEngine] + FFmpegKit `-c copy`) for
 * eligible non-playlist, non-subtitle direct HTTP/HTTPS streams and falls back cleanly to single-pass
 * native `yt-dlp` execution otherwise.
 */
class YtDlpEngine(
    private val context: Context,
    private val readyInitializer: suspend () -> Unit = {},
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val resolutionTimeoutMs: Long = DEFAULT_RESOLUTION_TIMEOUT_MS,
    private val logger: (isError: Boolean, message: String) -> Unit = { isError, message ->
        runCatching {
            if (isError) Log.e(LOG_TAG, message) else Log.d(LOG_TAG, message)
        }
    },
    private val requestExecutor: ((
        request: YoutubeDLRequest,
        processId: String,
        callback: (Float, Long, String) -> Unit
    ) -> YtDlpExecResult)? = null,
    private val processDestroyer: (String) -> Boolean = { pid ->
        runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }.getOrDefault(false)
    },
    private val versionProvider: (Context) -> String? = { ctx ->
        runCatching { YoutubeDL.getInstance().version(ctx.applicationContext) }.getOrNull()
    },
    private val httpClient: OkHttpClient? = null,
    private val shortUrlResolver: (suspend (url: String, proxyUrl: String?) -> String?)? = null,
    private val segmentedEngine: SegmentedDownloadEngine? = null,
    private val ffmpegRemuxer: (suspend (args: List<String>) -> YtDlpRemuxResult)? = null,
    private val streamProbe: (suspend (url: String, headers: Map<String, String>, client: OkHttpClient) -> YtDlpStreamProbe)? = null,
    private val cookieProvider: ((String) -> String?)? = null
) {
    private val execScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeProcesses = ConcurrentHashMap<String, String>()
    private val activeFfmpegSessions = ConcurrentHashMap<String, FFmpegSession>()
    private val readyMutex = Mutex()
    @Volatile
    private var isReady = false

    suspend fun ensureReady() {
        if (isReady) return
        readyMutex.withLock {
            if (isReady) return
            readyInitializer()
            isReady = true
        }
    }

    fun getActiveVersion(): String? = versionProvider(context.applicationContext)

    suspend fun updateToNightly(): Result<YtDlpUpdateResult> = withContext(Dispatchers.IO) {
        runCatching {
            ensureReady()
            val appCtx = context.applicationContext
            val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, YoutubeDL.UpdateChannel.NIGHTLY)
            val version = getActiveVersion()
            val updated = status == YoutubeDL.UpdateStatus.DONE
            val label = when (status) {
                YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp to ${version ?: "latest Nightly"}"
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Already up to date (${version ?: "bundled"})"
                else -> "Update check finished (${version ?: "bundled"})"
            }
            logger(false, "Nightly update status=$status version=$version")
            YtDlpUpdateResult(
                updated = updated,
                statusLabel = label,
                activeVersion = version
            )
        }.onFailure { err ->
            logger(true, "Nightly update failed: ${err.message}")
        }
    }

    fun destroyTaskProcess(taskId: String): Boolean {
        var destroyed = false
        activeProcesses[taskId]?.let { processId ->
            logger(false, "Destroying yt-dlp processId=$processId for taskId=$taskId")
            destroyed = processDestroyer(processId) || destroyed
        }
        activeFfmpegSessions[taskId]?.let { session ->
            logger(false, "Cancelling FFmpeg remux session for taskId=$taskId")
            runCatching { session.cancel() }
            destroyed = true
        }
        return destroyed
    }

    suspend fun download(
        taskId: String,
        originalUrl: String,
        stagingDir: File,
        customFileName: String? = null,
        threadCount: Int = 0,
        selectedQualityId: String? = null,
        downloadSubtitles: Boolean = false,
        downloadPlaylist: Boolean = false,
        speedLimitKbPerSec: Int = 0,
        proxyUrl: String? = null,
        knownTotalBytes: Long = -1L,
        httpClientOverride: OkHttpClient? = null,
        customHeaders: Map<String, String> = emptyMap(),
        onTitleDiscovered: suspend (String) -> Unit = {},
        onDownloadStarted: suspend () -> Unit = {},
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ): YtDlpDownloadResult = withContext(Dispatchers.IO) {
        val normalizedUrl = resolveAndNormalizeUrl(
            rawUrl = originalUrl,
            proxyUrl = proxyUrl,
            httpClientOverride = httpClientOverride
        )
        val effectiveUrl = if (downloadPlaylist) {
            normalizedUrl
        } else {
            stripPlaylistParamsForSingleVideo(normalizedUrl)
        }

        ensureReady()
        stagingDir.mkdirs()

        val cookieHeader = customHeaders.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: cookieProvider?.let { provider ->
                runCatching {
                    provider(effectiveUrl)?.takeIf { it.isNotBlank() }
                        ?: provider(originalUrl)?.takeIf { it.isNotBlank() }
                }.getOrNull()
            }
        val cookieFile = cookieHeader?.let { headerVal ->
            writeNetscapeCookieFile(stagingDir, effectiveUrl, headerVal)
        }

        try {
            if (segmentedEngine != null && !downloadPlaylist && !downloadSubtitles) {
                val fastPathResult = trySegmentedFastPath(
                    taskId = taskId,
                    effectiveUrl = effectiveUrl,
                    stagingDir = stagingDir,
                    customFileName = customFileName,
                    threadCount = threadCount,
                    selectedQualityId = selectedQualityId,
                    speedLimitKbPerSec = speedLimitKbPerSec,
                    proxyUrl = proxyUrl,
                    httpClientOverride = httpClientOverride,
                    cookiesFilePath = cookieFile?.absolutePath,
                    onTitleDiscovered = onTitleDiscovered,
                    onDownloadStarted = onDownloadStarted,
                    onProgress = onProgress
                )
                if (fastPathResult != null) {
                    return@withContext fastPathResult
                }
                // Clear any leftover staging files before falling back to native yt-dlp
                // so stale fast-path artifacts can never be exported alongside the final file.
                runCatching {
                    stagingDir.listFiles()?.forEach { child ->
                        if (child.absolutePath != cookieFile?.absolutePath) {
                            child.deleteRecursively()
                        }
                    }
                }
            }

            runNativeYtDlp(
                taskId = taskId,
                effectiveUrl = effectiveUrl,
                stagingDir = stagingDir,
                customFileName = customFileName,
                threadCount = threadCount,
                selectedQualityId = selectedQualityId,
                downloadSubtitles = downloadSubtitles,
                downloadPlaylist = downloadPlaylist,
                speedLimitKbPerSec = speedLimitKbPerSec,
                proxyUrl = proxyUrl,
                knownTotalBytes = knownTotalBytes,
                cookiesFilePath = cookieFile?.absolutePath,
                onTitleDiscovered = onTitleDiscovered,
                onDownloadStarted = onDownloadStarted,
                onProgress = onProgress
            )
        } finally {
            runCatching { cookieFile?.delete() }
        }
    }

    private suspend fun trySegmentedFastPath(
        taskId: String,
        effectiveUrl: String,
        stagingDir: File,
        customFileName: String?,
        threadCount: Int,
        selectedQualityId: String?,
        speedLimitKbPerSec: Int,
        proxyUrl: String?,
        httpClientOverride: OkHttpClient?,
        cookiesFilePath: String? = null,
        onTitleDiscovered: suspend (String) -> Unit,
        onDownloadStarted: suspend () -> Unit,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ): YtDlpDownloadResult? {
        val engine = segmentedEngine ?: return null
        val tempFiles = mutableListOf<File>()
        val jsonProcessId = "yt_${taskId}_json_${UUID.randomUUID().toString().take(8)}"
        val capturedLines = Collections.synchronizedList(mutableListOf<String>())
        val timedOut = AtomicBoolean(false)

        try {
            val jsonReq = buildJsonDumpRequest(
                effectiveUrl = effectiveUrl,
                selectedQualityId = selectedQualityId,
                proxyUrl = proxyUrl,
                cookiesFilePath = cookiesFilePath
            )
            val maskedProxyLabel = if (proxyUrl.isNullOrBlank()) {
                "DIRECT"
            } else {
                maskProxyUrlCredentials(proxyUrl)
            }
            logger(
                false,
                "Attempting fast-path --dump-single-json taskId=$taskId processId=$jsonProcessId url=$effectiveUrl proxy=$maskedProxyLabel"
            )
            logger(
                false,
                "[$jsonProcessId] buildCommand=${sanitizeCommandForLog(jsonReq.buildCommand())}"
            )

            val lastOutputAtMs = AtomicLong(clockMs())
            activeProcesses[taskId] = jsonProcessId
            val watchdogJob = execScope.launch {
                val pollIntervalMs = minOf(1000L, (resolutionTimeoutMs / 4L).coerceAtLeast(25L))
                while (isActive) {
                    delay(pollIntervalMs)
                    if ((clockMs() - lastOutputAtMs.get()) >= resolutionTimeoutMs) {
                        timedOut.set(true)
                        logger(
                            true,
                            "[$jsonProcessId] JSON extraction timed out after ${resolutionTimeoutMs}ms; destroying process"
                        )
                        processDestroyer(jsonProcessId)
                        break
                    }
                }
            }

            val execResult = try {
                executeCancellable(jsonReq, jsonProcessId) { _, _, line ->
                    lastOutputAtMs.set(clockMs())
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        synchronized(capturedLines) {
                            capturedLines.add(trimmed)
                            if (capturedLines.size > MAX_CAPTURED_LOG_LINES) {
                                capturedLines.removeAt(0)
                            }
                        }
                    }
                }
            } finally {
                watchdogJob.cancel()
                activeProcesses.remove(taskId, jsonProcessId)
            }

            if (timedOut.get()) {
                logger(
                    false,
                    "WARNING: [$jsonProcessId] --dump-single-json timed out after ${resolutionTimeoutMs}ms; falling back to native yt-dlp"
                )
                return null
            }

            if (execResult.exitCode != 0) {
                logger(
                    false,
                    "WARNING: [$jsonProcessId] --dump-single-json exited with code ${execResult.exitCode}; falling back to native yt-dlp"
                )
                return null
            }

            val parseResult = parseFastPathJson(execResult.out, sourceUrl = effectiveUrl)
            val plan = when (parseResult) {
                is YtDlpJsonParseResult.Ineligible -> {
                    logger(
                        false,
                        "WARNING: [$jsonProcessId] Fast path ineligible (${parseResult.reason}); falling back to native yt-dlp"
                    )
                    return null
                }
                is YtDlpJsonParseResult.Eligible -> parseResult.plan
            }

            val baseName = resolveFastPathBaseName(customFileName, plan.title)
            val targetExt = resolveFinalExtension(plan.streams, selectedQualityId)
            if (customFileName.isNullOrBlank()) {
                onTitleDiscovered("$baseName.$targetExt")
            }

            // Use an IPv4-first OkHttpClient without BrowserHeaderInterceptor so Bilibili's IPv4-bound
            // signed CDN URLs (uipk=5&oi=<ipv4>) and yt-dlp's exact http_headers never trigger 403.
            val fastPathClient = buildFastPathHttpClient(
                proxyUrl = proxyUrl,
                httpClientOverride = httpClientOverride
            )
            val probeFn = streamProbe ?: { url, hdrs, client -> probeHttpStream(url, hdrs, client) }

            val probes = plan.streams.map { stream ->
                val probed = probeFn(stream.url, stream.headers, fastPathClient)
                val downloadTotal = when {
                    probed.totalBytes > 0L -> probed.totalBytes
                    stream.exactFilesize != null && stream.exactFilesize > 0L -> stream.exactFilesize
                    else -> -1L
                }
                val supportsRange = probed.supportsRange && downloadTotal > 0L
                val progressHintTotal = downloadTotal.takeIf { it > 0L }
                    ?: stream.approxFilesize?.takeIf { it > 0L }
                    ?: 0L
                Triple(downloadTotal, supportsRange, progressHintTotal)
            }

            onDownloadStarted()

            val isBilibiliSource = LinkResolver.isBilibiliUrl(effectiveUrl) ||
                plan.streams.any { isBilibiliCdnUrl(it.url) }
            val isSocialCdnSource = LinkResolver.isTikTokUrl(effectiveUrl) ||
                LinkResolver.isInstagramUrl(effectiveUrl) ||
                LinkResolver.isFacebookUrl(effectiveUrl) ||
                plan.streams.any { isTikTokCdnUrl(it.url) || isInstagramCdnUrl(it.url) || isFacebookCdnUrl(it.url) }
            val effectiveThreads = if (threadCount <= 0) {
                if (isBilibiliSource || isSocialCdnSource) DEFAULT_BILIBILI_FAST_PATH_THREADS else DEFAULT_FAST_PATH_THREADS
            } else {
                threadCount.coerceIn(1, 16)
            }
            val progressLock = Any()
            val streamDownloaded = LongArray(plan.streams.size)
            val streamTotals = LongArray(plan.streams.size) { i -> probes[i].third }
            var lastEmittedDownloaded = 0L
            var lastEmittedTotal = streamTotals.sum().coerceAtLeast(0L)

            val streamFiles = mutableListOf<File>()
            for (idx in plan.streams.indices) {
                currentCoroutineContext().ensureActive()
                val stream = plan.streams[idx]
                val streamExt = stream.ext.ifBlank {
                    if (isAudioOnlyStream(stream, selectedQualityId)) "m4a" else "mp4"
                }
                val streamFile = File(stagingDir, "stream_${idx}.$streamExt")
                tempFiles.add(streamFile)

                val (downloadTotal, supportsRange, _) = probes[idx]
                engine.download(
                    directUrl = stream.url,
                    headers = stream.headers,
                    outputFile = streamFile,
                    totalBytes = downloadTotal,
                    supportsRange = supportsRange,
                    threadCount = effectiveThreads,
                    existingChunks = emptyList(),
                    speedLimitKbPerSec = speedLimitKbPerSec,
                    httpClientOverride = fastPathClient
                ) { snap ->
                    val snapshotToEmit = synchronized(progressLock) {
                        streamDownloaded[idx] = maxOf(streamDownloaded[idx], snap.downloadedBytes)
                        if (snap.totalBytes > 0L && streamTotals[idx] <= 0L) {
                            streamTotals[idx] = snap.totalBytes
                        }
                        val rawTotal = streamTotals.sum().coerceAtLeast(0L)
                        val rawDownloaded = streamDownloaded.sum()
                        val candidateTotal = maxOf(rawTotal, rawDownloaded, lastEmittedTotal)
                        val candidateDownloaded = if (idx < plan.streams.lastIndex && candidateTotal > 0L) {
                            rawDownloaded.coerceAtMost(candidateTotal - 1L)
                        } else {
                            rawDownloaded
                        }
                        val prevRatio = if (lastEmittedTotal > 0L) {
                            lastEmittedDownloaded.toDouble() / lastEmittedTotal.toDouble()
                        } else {
                            0.0
                        }
                        val newRatio = if (candidateTotal > 0L) {
                            candidateDownloaded.toDouble() / candidateTotal.toDouble()
                        } else {
                            0.0
                        }
                        val isMonotonic = candidateDownloaded >= lastEmittedDownloaded &&
                            (candidateTotal <= 0L || lastEmittedTotal <= 0L || newRatio >= prevRatio)
                        if (isMonotonic && (candidateDownloaded > 0L || candidateTotal > 0L)) {
                            lastEmittedDownloaded = candidateDownloaded
                            lastEmittedTotal = candidateTotal
                            val chunkEnd = (candidateTotal - 1L).coerceAtLeast(0L)
                            DownloadProgressSnapshot(
                                downloadedBytes = candidateDownloaded,
                                totalBytes = candidateTotal,
                                speedBytesPerSec = snap.speedBytesPerSec,
                                chunks = if (candidateTotal > 0L) {
                                    listOf(
                                        ChunkSegment(
                                            id = 0,
                                            startByte = 0L,
                                            endByte = chunkEnd,
                                            currentOffset = candidateDownloaded,
                                            active = true
                                        )
                                    )
                                } else {
                                    emptyList()
                                }
                            )
                        } else {
                            null
                        }
                    }
                    if (snapshotToEmit != null) {
                        onProgress(snapshotToEmit)
                    }
                }

                if (!streamFile.exists() || streamFile.length() <= 0L) {
                    throw IOException("Segmented download for stream $idx produced empty file")
                }
                synchronized(progressLock) {
                    val actualLen = streamFile.length()
                    streamDownloaded[idx] = actualLen
                    streamTotals[idx] = actualLen
                }
                streamFiles.add(streamFile)
            }

            val finalFile = finalizeFastPathOutput(
                taskId = taskId,
                stagingDir = stagingDir,
                baseName = baseName,
                targetExt = targetExt,
                streams = plan.streams,
                streamFiles = streamFiles,
                tempFiles = tempFiles
            )
            // Keep finalFile out of temp cleanup once remux/rename succeeded
            tempFiles.remove(finalFile)
            cleanupTempFiles(tempFiles, stagingDir, keepFile = finalFile)

            val finalSize = finalFile.length()
            onProgress(
                DownloadProgressSnapshot(
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = 0L,
                    chunks = listOf(
                        ChunkSegment(
                            id = 0,
                            startByte = 0L,
                            endByte = (finalSize - 1L).coerceAtLeast(0L),
                            currentOffset = finalSize,
                            active = false
                        )
                    )
                )
            )

            logger(false, "Fast-path segmented yt-dlp download completed: ${finalFile.name} ($finalSize bytes)")
            return YtDlpDownloadResult(
                primaryFile = finalFile,
                mediaFiles = listOf(finalFile),
                subtitleFiles = emptyList()
            )
        } catch (ce: CancellationException) {
            cleanupTempFiles(tempFiles, stagingDir)
            if (timedOut.get()) {
                logger(
                    false,
                    "WARNING: [$jsonProcessId] Fast path timed out; falling back to native yt-dlp"
                )
                return null
            }
            logger(false, "[$jsonProcessId] Fast path cancelled by user/task")
            throw ce
        } catch (lre: LinkResolutionException) {
            cleanupTempFiles(tempFiles, stagingDir)
            logger(
                false,
                "WARNING: [$jsonProcessId] Fast path failed (${lre.message}); falling back to native yt-dlp"
            )
            return null
        } catch (t: Throwable) {
            cleanupTempFiles(tempFiles, stagingDir)
            logger(
                false,
                "WARNING: [$jsonProcessId] Fast path failed (${t.message ?: t::class.java.simpleName}); falling back to native yt-dlp"
            )
            return null
        } finally {
            activeProcesses.remove(taskId, jsonProcessId)
        }
    }

    private suspend fun finalizeFastPathOutput(
        taskId: String,
        stagingDir: File,
        baseName: String,
        targetExt: String,
        streams: List<YtDlpJsonStream>,
        streamFiles: List<File>,
        tempFiles: MutableList<File>
    ): File {
        val finalFile = uniqueStagingFile(stagingDir, baseName, targetExt)
        if (streams.size == 1) {
            val streamFile = streamFiles[0]
            if (streams[0].ext.equals("m4s", ignoreCase = true)) {
                tempFiles.add(finalFile)
                val args = listOf(
                    "-y",
                    "-i", streamFile.absolutePath,
                    "-c", "copy",
                    "-movflags", "+faststart",
                    finalFile.absolutePath
                )
                val remux = runRemux(taskId, args)
                if (!remux.success || !finalFile.exists() || finalFile.length() <= 0L) {
                    throw IOException(remux.errorMessage ?: "FFmpeg remux failed for .m4s stream")
                }
            } else {
                if (streamFile.absolutePath != finalFile.absolutePath) {
                    if (!streamFile.renameTo(finalFile)) {
                        streamFile.copyTo(finalFile, overwrite = true)
                        streamFile.delete()
                    }
                }
            }
            return finalFile
        }

        val (videoFile, audioFile) = orderVideoAndAudioFiles(streams, streamFiles)
        tempFiles.add(finalFile)
        val args = buildList {
            add("-y")
            add("-i")
            add(videoFile.absolutePath)
            add("-i")
            add(audioFile.absolutePath)
            add("-c")
            add("copy")
            if (targetExt.equals("mp4", ignoreCase = true)) {
                add("-movflags")
                add("+faststart")
            }
            add(finalFile.absolutePath)
        }
        val remux = runRemux(taskId, args)
        if (!remux.success || !finalFile.exists() || finalFile.length() <= 0L) {
            throw IOException(remux.errorMessage ?: "FFmpeg remux failed while merging streams")
        }
        return finalFile
    }

    private suspend fun runRemux(taskId: String, args: List<String>): YtDlpRemuxResult {
        ffmpegRemuxer?.let { custom ->
            return custom(args)
        }
        return executeFfmpegKitRemux(taskId, args)
    }

    private suspend fun executeFfmpegKitRemux(
        taskId: String,
        args: List<String>
    ): YtDlpRemuxResult = withContext(Dispatchers.IO) {
        val session: FFmpegSession = suspendCancellableCoroutine { cont ->
            val runningSession = FFmpegKit.executeWithArgumentsAsync(
                args.toTypedArray(),
                { completedSession ->
                    if (cont.isActive) {
                        cont.resume(completedSession)
                    }
                },
                { /* quiet log callback; full logs available via session.allLogsAsString */ },
                { /* stream copy remux completes rapidly */ }
            )
            activeFfmpegSessions[taskId] = runningSession
            cont.invokeOnCancellation {
                activeFfmpegSessions.remove(taskId, runningSession)
                runningSession.cancel()
            }
        }
        activeFfmpegSessions.remove(taskId, session)
        val returnCode = session.returnCode
        if (ReturnCode.isSuccess(returnCode)) {
            YtDlpRemuxResult(success = true)
        } else {
            val tailLog = session.allLogsAsString
                ?.lineSequence()
                ?.filter { it.isNotBlank() }
                ?.toList()
                ?.takeLast(4)
                ?.joinToString(" | ")
                ?: "FFmpeg remux failed (code=${returnCode?.value})"
            YtDlpRemuxResult(success = false, errorMessage = tailLog)
        }
    }

    private suspend fun probeHttpStream(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient
    ): YtDlpStreamProbe = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=0-0")
            .get()
            .build()
        val call = client.newCall(req)
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { resp ->
                if (resp.code == 206) {
                    val total = resp.header("Content-Range")
                        ?.substringAfterLast('/')
                        ?.trim()
                        ?.toLongOrNull()
                        ?: -1L
                    YtDlpStreamProbe(totalBytes = total, supportsRange = total > 0L)
                } else if (resp.isSuccessful) {
                    val total = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    YtDlpStreamProbe(totalBytes = total, supportsRange = false)
                } else {
                    throw IOException("HTTP ${resp.code} probing stream URL")
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } finally {
            cancelHook?.dispose()
        }
    }

    internal fun buildFastPathHttpClient(
        proxyUrl: String?,
        httpClientOverride: OkHttpClient?
    ): OkHttpClient {
        if (!proxyUrl.isNullOrBlank()) {
            val proxyConfig = ProxyUriParser.parseProxyString(proxyUrl)
            if (proxyConfig != null && proxyConfig.isExplicitProxy) {
                val builder = defaultFastPathHttpClient.newBuilder()
                ProxySupport.applyProxyToOkHttpBuilder(builder, proxyConfig)
                return builder.build()
            }
        }
        if (httpClientOverride != null) {
            val hasBrowserInterceptor = httpClientOverride.interceptors.any { it is BrowserHeaderInterceptor }
            val needsIpv4Dns = httpClientOverride.dns == Dns.SYSTEM
            if (!hasBrowserInterceptor && !needsIpv4Dns) {
                return httpClientOverride
            }
            return httpClientOverride.newBuilder().apply {
                if (hasBrowserInterceptor) {
                    interceptors().removeAll { it is BrowserHeaderInterceptor }
                }
                if (needsIpv4Dns) {
                    dns(ipv4FirstDns)
                }
            }.build()
        }
        return defaultFastPathHttpClient
    }

    private suspend fun runNativeYtDlp(
        taskId: String,
        effectiveUrl: String,
        stagingDir: File,
        customFileName: String?,
        threadCount: Int,
        selectedQualityId: String?,
        downloadSubtitles: Boolean,
        downloadPlaylist: Boolean,
        speedLimitKbPerSec: Int,
        proxyUrl: String?,
        knownTotalBytes: Long,
        cookiesFilePath: String? = null,
        onTitleDiscovered: suspend (String) -> Unit,
        onDownloadStarted: suspend () -> Unit,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ): YtDlpDownloadResult {
        val processId = "yt_${taskId}_${UUID.randomUUID().toString().take(8)}"
        val capturedLines = Collections.synchronizedList(mutableListOf<String>())
        val timedOut = AtomicBoolean(false)

        try {
            val outputTemplate = buildOutputTemplate(
                stagingDir = stagingDir,
                customFileName = customFileName,
                downloadPlaylist = downloadPlaylist
            )
            val dlReq = buildDownloadRequest(
                effectiveUrl = effectiveUrl,
                outputTemplate = outputTemplate,
                threadCount = threadCount,
                selectedQualityId = selectedQualityId,
                downloadSubtitles = downloadSubtitles,
                downloadPlaylist = downloadPlaylist,
                speedLimitKbPerSec = speedLimitKbPerSec,
                proxyUrl = proxyUrl,
                cookiesFilePath = cookiesFilePath
            )

            val maskedProxyLabel = if (proxyUrl.isNullOrBlank()) {
                "DIRECT"
            } else {
                maskProxyUrlCredentials(proxyUrl)
            }
            val commandForLog = sanitizeCommandForLog(dlReq.buildCommand())

            logger(
                false,
                "Starting single-pass yt-dlp taskId=$taskId processId=$processId url=$effectiveUrl playlist=$downloadPlaylist proxy=$maskedProxyLabel"
            )
            logger(
                false,
                "[$processId] buildCommand=$commandForLog"
            )

            val lastOutputAtMs = AtomicLong(clockMs())
            val enteredDownloadPhase = AtomicBoolean(false)
            val notifiedDownloadStart = AtomicBoolean(false)
            var lastDiscoveredName: String? = null
            var lastSampleTimeMs = clockMs()
            var lastSampleBytes = 0L
            var lastKnownSpeed = 0L

            activeProcesses[taskId] = processId
            val watchdogJob = execScope.launch {
                val pollIntervalMs = minOf(1000L, (resolutionTimeoutMs / 4L).coerceAtLeast(25L))
                while (isActive && !enteredDownloadPhase.get()) {
                    delay(pollIntervalMs)
                    if (!enteredDownloadPhase.get() && (clockMs() - lastOutputAtMs.get()) >= resolutionTimeoutMs) {
                        timedOut.set(true)
                        logger(
                            true,
                            "[$processId] Resolution timed out after ${resolutionTimeoutMs}ms; destroying process"
                        )
                        processDestroyer(processId)
                        break
                    }
                }
            }

            val execResult = try {
                executeCancellable(dlReq, processId) { progress, _, line ->
                    lastOutputAtMs.set(clockMs())
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        val isErrorLine = trimmed.startsWith("ERROR:", ignoreCase = true)
                        logger(isErrorLine, "[$processId] $trimmed")
                        synchronized(capturedLines) {
                            capturedLines.add(trimmed)
                            if (capturedLines.size > MAX_CAPTURED_LOG_LINES) {
                                capturedLines.removeAt(0)
                            }
                        }

                        extractDestinationFileName(trimmed)?.let { discoveredName ->
                            if (discoveredName != lastDiscoveredName && customFileName.isNullOrBlank()) {
                                lastDiscoveredName = discoveredName
                                runBlocking { onTitleDiscovered(discoveredName) }
                            }
                        }
                    }

                    val parsedLine = parseYtDlpProgressLine(trimmed)
                    val hasDownloadLine = trimmed.startsWith("[download]", ignoreCase = true) ||
                        trimmed.startsWith("[Merger]", ignoreCase = true) ||
                        trimmed.startsWith("[ExtractAudio]", ignoreCase = true) ||
                        parsedLine != null ||
                        progress > 0f
                    if (hasDownloadLine) {
                        enteredDownloadPhase.set(true)
                        if (notifiedDownloadStart.compareAndSet(false, true)) {
                            runBlocking { onDownloadStarted() }
                        }
                    }

                    val effectivePercent = parsedLine?.percent ?: progress.coerceIn(0f, 100f)
                    val pctFraction = effectivePercent / 100.0
                    val total = parsedLine?.totalBytes?.takeIf { it > 0L } ?: knownTotalBytes
                    val downloaded = when {
                        parsedLine != null && parsedLine.downloadedBytes > 0L -> parsedLine.downloadedBytes
                        total > 0L && effectivePercent > 0f -> (total * pctFraction).toLong()
                        else -> 0L
                    }
                    val speed = parsedLine?.speedBytesPerSec?.takeIf { it > 0L } ?: run {
                        val now = clockMs()
                        val elapsedMs = now - lastSampleTimeMs
                        val delta = (downloaded - lastSampleBytes).coerceAtLeast(0L)
                        if (elapsedMs >= 300L && delta > 0L) {
                            lastSampleTimeMs = now
                            lastSampleBytes = downloaded
                            (delta * 1000L) / elapsedMs
                        } else {
                            lastKnownSpeed
                        }
                    }
                    lastKnownSpeed = speed

                    if (downloaded > 0L || total > 0L) {
                        runBlocking {
                            onProgress(
                                DownloadProgressSnapshot(
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                    speedBytesPerSec = speed,
                                    chunks = if (total > 0L) {
                                        listOf(
                                            ChunkSegment(
                                                id = 0,
                                                startByte = 0L,
                                                endByte = (total - 1L).coerceAtLeast(0L),
                                                currentOffset = downloaded,
                                                active = effectivePercent < 100f
                                            )
                                        )
                                    } else {
                                        emptyList()
                                    }
                                )
                            )
                        }
                    }
                }
            } finally {
                watchdogJob.cancel()
            }

            if (timedOut.get()) {
                val msg = buildFailureMessage(
                    fallback = "Timed out while resolving stream (${resolutionTimeoutMs / 1000L}s)",
                    stderr = execResult.err,
                    capturedLines = capturedLines,
                    ytdlpVersion = getActiveVersion()
                )
                throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg)
            }

            if (execResult.exitCode != 0) {
                val msg = buildFailureMessage(
                    fallback = "yt-dlp exited with code ${execResult.exitCode}",
                    stderr = execResult.err,
                    capturedLines = capturedLines,
                    ytdlpVersion = getActiveVersion()
                )
                logger(true, "[$processId] Failed exitCode=${execResult.exitCode}: $msg")
                throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg)
            }

            val allFiles = stagingDir.listFiles()
                ?.filter { it.isFile && it.length() > 0L && !it.name.startsWith(".") && it.name != COOKIE_FILE_NAME }
                .orEmpty()
            val subtitleFiles = allFiles
                .filter { it.extension.lowercase() in SUBTITLE_EXTENSIONS }
                .sortedBy { it.name }
            val candidateMediaFiles = allFiles
                .filter { file ->
                    val ext = file.extension.lowercase()
                    ext !in TEMP_EXTENSIONS && ext !in SUBTITLE_EXTENSIONS
                }
                .sortedBy { it.name }
            val mergedMediaFiles = candidateMediaFiles.filterNot { file ->
                val ext = file.extension.lowercase()
                ext == "m4s" || INTERMEDIATE_FORMAT_SUFFIX.containsMatchIn(file.name)
            }
            val filteredMediaFiles = mergedMediaFiles.ifEmpty { candidateMediaFiles }

            val primaryFile = filteredMediaFiles.maxByOrNull { it.length() }
            if (primaryFile == null) {
                val msg = buildFailureMessage(
                    fallback = "yt-dlp finished without producing an output file",
                    stderr = execResult.err,
                    capturedLines = capturedLines,
                    ytdlpVersion = getActiveVersion()
                )
                logger(true, "[$processId] Missing output file: $msg")
                throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg)
            }
            // Single-video downloads must export strictly the single finalized primary file
            // (never stray intermediate streams left in stagingDir).
            val mediaFiles = if (downloadPlaylist) filteredMediaFiles else listOf(primaryFile)

            val finalSize = primaryFile.length()
            onProgress(
                DownloadProgressSnapshot(
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = 0L,
                    chunks = listOf(
                        ChunkSegment(
                            id = 0,
                            startByte = 0L,
                            endByte = (finalSize - 1L).coerceAtLeast(0L),
                            currentOffset = finalSize,
                            active = false
                        )
                    )
                )
            )

            return YtDlpDownloadResult(
                primaryFile = primaryFile,
                mediaFiles = mediaFiles,
                subtitleFiles = subtitleFiles
            )
        } catch (ce: CancellationException) {
            if (timedOut.get()) {
                val msg = buildFailureMessage(
                    fallback = "Timed out while resolving stream (${resolutionTimeoutMs / 1000L}s)",
                    stderr = "",
                    capturedLines = capturedLines,
                    ytdlpVersion = getActiveVersion()
                )
                throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg, ce)
            }
            logger(false, "[$processId] Cancelled by user/task")
            processDestroyer(processId)
            throw ce
        } catch (lre: LinkResolutionException) {
            throw lre
        } catch (t: Throwable) {
            if (timedOut.get()) {
                val msg = buildFailureMessage(
                    fallback = "Timed out while resolving stream (${resolutionTimeoutMs / 1000L}s)",
                    stderr = t.message.orEmpty(),
                    capturedLines = capturedLines,
                    ytdlpVersion = getActiveVersion()
                )
                throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg, t)
            }
            val msg = buildFailureMessage(
                fallback = null,
                stderr = t.message.orEmpty(),
                capturedLines = capturedLines,
                ytdlpVersion = getActiveVersion(),
                throwable = t
            )
            logger(true, "[$processId] Exception: $msg")
            throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "yt-dlp", msg, t)
        } finally {
            activeProcesses.remove(taskId, processId)
        }
    }

    internal suspend fun resolveAndNormalizeUrl(
        rawUrl: String,
        proxyUrl: String? = null,
        httpClientOverride: OkHttpClient? = null
    ): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return trimmed

        val expanded = if (isExpandableShortUrl(trimmed)) {
            val resolver = shortUrlResolver
            val customResolved = resolver?.let { nonNullResolver ->
                runCatching { nonNullResolver.invoke(trimmed, proxyUrl) }.getOrNull()
            }
            when {
                !customResolved.isNullOrBlank() -> customResolved.trim()
                resolver != null -> trimmed
                else -> {
                    val client = httpClientOverride ?: httpClient ?: defaultRedirectHttpClient
                    expandShortUrl(trimmed, client)
                }
            }
        } else {
            trimmed
        }

        val canonical = normalizeYtDlpUrl(expanded)
        if (canonical != trimmed) {
            logger(false, "Canonicalized yt-dlp URL: $trimmed -> $canonical")
        }
        return canonical
    }

    private suspend fun executeCancellable(
        request: YoutubeDLRequest,
        processId: String,
        onLine: (Float, Long, String) -> Unit
    ): YtDlpExecResult = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            logger(false, "[$processId] Coroutine cancelled; calling destroyProcessById")
            processDestroyer(processId)
        }
        execScope.launch {
            try {
                val result = if (requestExecutor != null) {
                    requestExecutor.invoke(request, processId, onLine)
                } else {
                    val response = YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                        onLine(progress, eta, line)
                    }
                    YtDlpExecResult(
                        out = response.out.orEmpty(),
                        err = response.err.orEmpty(),
                        exitCode = response.exitCode
                    )
                }
                if (cont.isActive) {
                    cont.resume(result)
                }
            } catch (t: Throwable) {
                if (cont.isActive) {
                    cont.resumeWithException(t)
                }
            }
        }
    }

    companion object {
        const val LOG_TAG = "YT_RESOLVE"
        internal const val DEFAULT_CONCURRENT_FRAGMENTS = 4
        internal const val DEFAULT_FAST_PATH_THREADS = 8
        internal const val DEFAULT_BILIBILI_FAST_PATH_THREADS = 4
        internal const val DEFAULT_RESOLUTION_TIMEOUT_MS = 60_000L
        private const val MAX_CAPTURED_LOG_LINES = 80
        private const val MAX_SHORT_LINK_HOPS = 4
        private const val SHORT_LINK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val BILIBILI_DEFAULT_REFERER = "https://www.bilibili.com/"
        private const val BILIBILI_DEFAULT_ORIGIN = "https://www.bilibili.com"
        private const val TIKTOK_DEFAULT_REFERER = "https://www.tiktok.com/"
        private const val INSTAGRAM_DEFAULT_REFERER = "https://www.instagram.com/"
        private const val FACEBOOK_DEFAULT_REFERER = "https://www.facebook.com/"
        internal const val COOKIE_FILE_NAME = ".ytdlp_cookies.txt"

        private val fastPathJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        private val DIRECT_HTTP_PROTOCOLS = setOf("http", "https")
        private val MP4_COMPATIBLE_EXTENSIONS = setOf("mp4", "m4s", "m4a", "m4v", "mov")
        private val NON_MP4_EXTENSIONS = setOf("webm", "mkv", "ogg", "opus", "flac", "avi", "flv")
        private val MP4_COMPATIBLE_CODEC_PREFIXES = listOf(
            "avc", "h264", "hevc", "hvc1", "hev1", "h265", "bytevc", "av01", "av1", "mp4a", "aac", "mp3"
        )
        private val MEDIA_EXTENSION_REGEX = Regex(
            """\.(mp4|mkv|webm|mov|flv|m4a|mp3|opus|flac|wav|m4s|bin)$""",
            RegexOption.IGNORE_CASE
        )

        private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "lrc", "ttml")
        private val TEMP_EXTENSIONS = setOf("part", "ytdl", "tmp", "txt")
        private val BILIBILI_CANONICAL_HOSTS = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com")
        private val BILIBILI_SHORT_HOSTS = setOf("bili2233.cn", "b23.tv")
        private val TIKTOK_SHORT_HOSTS = setOf("vm.tiktok.com", "vt.tiktok.com")
        private val TIKTOK_CANONICAL_HOSTS = setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com")
        private val INSTAGRAM_CANONICAL_HOSTS = setOf("instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am", "www.instagr.am")
        private val FACEBOOK_SHORT_HOSTS = setOf("fb.watch", "fb.com")
        private val FACEBOOK_CANONICAL_HOSTS = setOf(
            "facebook.com", "www.facebook.com", "m.facebook.com",
            "mbasic.facebook.com", "touch.facebook.com", "web.facebook.com"
        )
        private val YOUTUBE_SHORTS_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com")
        private val BILIBILI_LANG_VIDEO_PREFIX_REGEX = Regex(
            """^/[A-Za-z]{1,4}(?:-[A-Za-z0-9]{2,8})*(?=/video(?:/|$))""",
            RegexOption.IGNORE_CASE
        )
        private val BILIBILI_HTML_REDIRECT_REGEX = Regex(
            """https?://(?:www\.|m\.)?(?:bilibili\.com|bilibili\.tv|biliintl\.com)/[^\s"'<>\\]+""",
            RegexOption.IGNORE_CASE
        )
        private val BILIBILI_TRACKING_PARAMS = setOf(
            "buvid", "buvid3", "share_source", "share_medium", "share_plat",
            "share_session_id", "share_tag", "share_times", "share_from",
            "spm_id_from", "from_spmid", "bbid", "vd_source", "plat_id",
            "unique_k", "is_story_h5", "timestamp", "ts", "mid", "up_id",
            "refer_from", "launch_id", "csource", "seid", "from", "trackid",
            "jump_opus"
        )
        private val TIKTOK_TRACKING_PARAMS = setOf(
            "_t", "_r", "is_from_webapp", "sender_device", "is_copy_url",
            "sender_web_id", "u_code", "share_item_id", "share_app_id",
            "share_link_id", "social_sharing", "checksum", "sec_uid",
            "sec_user_id", "tt_from", "enable_checksum", "enter_from",
            "enter_method", "fbclid", "igsh"
        )
        private val INSTAGRAM_TRACKING_PARAMS = setOf(
            "igsh", "igshid", "fbclid", "s", "r"
        )
        private val FACEBOOK_TRACKING_PARAMS = setOf(
            "mibextid", "rdid", "share_url", "sfnsn", "ref", "refsrc",
            "fs", "extid", "fbclid", "__tn__"
        )
        private val LOGIN_REDIRECT_PATH_MARKERS = listOf(
            "/login", "/accounts/login", "/checkpoint", "/unsupportedbrowser", "/challenge/"
        )
        private val ipv4FirstDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                return addresses.filterIsInstance<Inet4Address>().ifEmpty { addresses }
            }
        }
        private val defaultRedirectHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(ipv4FirstDns)
                .build()
        }
        internal val defaultFastPathHttpClient: OkHttpClient by lazy {
            val dispatcher = Dispatcher().apply {
                maxRequests = 128
                maxRequestsPerHost = 32
            }
            OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .dns(ipv4FirstDns)
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
                .build()
        }
        private val BARE_CLASS_NAME_REGEX = Regex("""^[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)+$""")
        private val DESTINATION_PREFIX_REGEX = Regex(
            """^\[(?:download|ExtractAudio)]\s+Destination:\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )
        private val MERGER_REGEX = Regex(
            """^\[Merger]\s+Merging formats into\s+"?(.+?)"?\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val INTERMEDIATE_FORMAT_SUFFIX = Regex("""\.f\d+(\.[^.]+)$""")

        private val PROXY_AUTH_REGEX = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)?([^/\s]+)@([^@\s]+)$""")

        fun defaultQualityPresets(): List<StreamQualityOption> =
            YtDlpQualityPreset.entries.map { it.toQualityOption() }

        fun resolveFormatSelector(selectedQualityId: String?): String {
            val trimmed = selectedQualityId?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                return YtDlpQualityPreset.BEST.formatSelector
            }
            return YtDlpQualityPreset.entries
                .firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
                ?.formatSelector
                ?: trimmed
        }

        fun isAudioOnlySelection(selectedQualityId: String?): Boolean =
            selectedQualityId?.trim().equals(YtDlpQualityPreset.AUDIO_ONLY.id, ignoreCase = true)

        fun placeholderTitleForUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val host = runCatching { URI(trimmed).host?.lowercase().orEmpty() }
                .getOrDefault("")
                .ifBlank { LinkResolver.extractNormalizedHost(trimmed).orEmpty() }
            val path = (runCatching { URI(trimmed).rawPath }.getOrNull()
                ?: trimmed.toHttpUrlOrNull()?.encodedPath
                ?: "").lowercase()
            return when {
                host.contains("bilibili") || host.contains("biliintl") || host.contains("b23.tv") || host.contains("bili2233.cn") -> "Bilibili Video"
                LinkResolver.isYouTubeShortsUrl(trimmed) -> "YouTube Short"
                host.contains("youtube") || host.contains("youtu.be") -> "YouTube Video"
                LinkResolver.isTikTokUrl(trimmed) -> "TikTok Video"
                LinkResolver.isInstagramUrl(trimmed) -> if (path.startsWith("/reel") || path.startsWith("/share/reel")) "Instagram Reel" else "Instagram Video"
                LinkResolver.isFacebookUrl(trimmed) -> if (path.startsWith("/reel") || path.startsWith("/share/r/")) "Facebook Reel" else "Facebook Video"
                else -> "Video Download"
            }
        }

        internal fun buildOutputTemplate(
            stagingDir: File,
            customFileName: String?,
            downloadPlaylist: Boolean
        ): String {
            if (!customFileName.isNullOrBlank()) {
                val sanitized = LinkResolver.sanitizeFileName(customFileName)
                val baseName = sanitized
                    .replace(MEDIA_EXTENSION_REGEX, "")
                    .ifBlank { "video" }
                return File(stagingDir, "$baseName.%(ext)s").absolutePath
            }
            val pattern = if (downloadPlaylist) {
                "%(playlist_index)02d - %(title).180B.%(ext)s"
            } else {
                "%(title).180B.%(ext)s"
            }
            return File(stagingDir, pattern).absolutePath
        }

        internal fun buildJsonDumpOptionPairs(
            selectedQualityId: String?,
            proxyUrl: String?,
            cookiesFilePath: String? = null
        ): List<Pair<String, String?>> = buildList {
            add("--dump-single-json" to null)
            add("--no-warnings" to null)
            add("--ignore-config" to null)
            add("--no-playlist" to null)
            add("--force-ipv4" to null)
            add("--socket-timeout" to "20")
            add("--extractor-retries" to "3")

            val trimmedProxy = proxyUrl?.trim().orEmpty()
            if (trimmedProxy.isNotEmpty()) {
                add("--proxy" to trimmedProxy)
            } else {
                add("--proxy=" to null)
            }

            if (!cookiesFilePath.isNullOrBlank()) {
                add("--cookies" to cookiesFilePath)
            }

            add("-f" to resolveFormatSelector(selectedQualityId))
        }

        internal fun buildJsonDumpRequest(
            effectiveUrl: String,
            selectedQualityId: String?,
            proxyUrl: String?,
            cookiesFilePath: String? = null
        ): YoutubeDLRequest = buildYtDlpRequest(
            effectiveUrl = effectiveUrl,
            optionPairs = buildJsonDumpOptionPairs(
                selectedQualityId = selectedQualityId,
                proxyUrl = proxyUrl,
                cookiesFilePath = cookiesFilePath
            )
        )

        internal fun buildDownloadOptionPairs(
            outputTemplate: String,
            threadCount: Int,
            selectedQualityId: String?,
            downloadSubtitles: Boolean,
            downloadPlaylist: Boolean,
            speedLimitKbPerSec: Int,
            proxyUrl: String?,
            cookiesFilePath: String? = null
        ): List<Pair<String, String?>> = buildList {
            add("--ignore-config" to null)
            add("--newline" to null)
            add("--force-ipv4" to null)
            add("--socket-timeout" to "20")
            add("--retries" to "3")
            add("--fragment-retries" to "3")
            add("--extractor-retries" to "3")

            val concurrentFragments = if (threadCount <= 0) {
                DEFAULT_CONCURRENT_FRAGMENTS
            } else {
                threadCount.coerceIn(1, 16)
            }
            add("--concurrent-fragments" to concurrentFragments.toString())

            if (downloadPlaylist) {
                add("--yes-playlist" to null)
            } else {
                add("--no-playlist" to null)
            }

            val trimmedProxy = proxyUrl?.trim().orEmpty()
            if (trimmedProxy.isNotEmpty()) {
                add("--proxy" to trimmedProxy)
            } else {
                add("--proxy=" to null)
            }

            if (!cookiesFilePath.isNullOrBlank()) {
                add("--cookies" to cookiesFilePath)
            }

            add("-f" to resolveFormatSelector(selectedQualityId))
            if (!isAudioOnlySelection(selectedQualityId)) {
                add("--merge-output-format" to "mp4")
            }

            if (speedLimitKbPerSec > 0) {
                add("--limit-rate" to "${speedLimitKbPerSec}K")
            }

            if (downloadSubtitles) {
                add("--write-subs" to null)
                add("--write-auto-subs" to null)
                add("--sub-format" to "srt/vtt/best")
            }

            add("-o" to outputTemplate)
        }

        internal fun maskProxyUrlCredentials(proxyUrl: String): String {
            val trimmed = proxyUrl.trim()
            if (trimmed.isEmpty()) return ""
            val uri = runCatching { URI(trimmed) }.getOrNull()
            val rawUserInfo = uri?.rawUserInfo
            if (!rawUserInfo.isNullOrEmpty()) {
                val maskedAuth = if (rawUserInfo.contains(':')) "***:***" else "***"
                return trimmed.replaceFirst("$rawUserInfo@", "$maskedAuth@")
            }
            val match = PROXY_AUTH_REGEX.matchEntire(trimmed) ?: return trimmed
            val scheme = match.groupValues[1]
            val userInfo = match.groupValues[2]
            val hostAndRest = match.groupValues[3]
            val maskedAuth = if (userInfo.contains(':')) "***:***" else "***"
            return "$scheme$maskedAuth@$hostAndRest"
        }

        internal fun sanitizeCommandForLog(command: List<String>): List<String> {
            if (command.isEmpty()) return emptyList()
            val sanitized = ArrayList<String>(command.size)
            var maskNextProxyValue = false
            for (token in command) {
                when {
                    maskNextProxyValue -> {
                        sanitized.add(maskProxyUrlCredentials(token))
                        maskNextProxyValue = false
                    }
                    token == "--proxy" -> {
                        sanitized.add(token)
                        maskNextProxyValue = true
                    }
                    token.startsWith("--proxy=") -> {
                        sanitized.add("--proxy=${maskProxyUrlCredentials(token.removePrefix("--proxy="))}")
                    }
                    else -> sanitized.add(token)
                }
            }
            return sanitized
        }

        internal fun buildDownloadRequest(
            effectiveUrl: String,
            outputTemplate: String,
            threadCount: Int,
            selectedQualityId: String?,
            downloadSubtitles: Boolean,
            downloadPlaylist: Boolean,
            speedLimitKbPerSec: Int,
            proxyUrl: String?,
            cookiesFilePath: String? = null
        ): YoutubeDLRequest = buildYtDlpRequest(
            effectiveUrl = effectiveUrl,
            optionPairs = buildDownloadOptionPairs(
                outputTemplate = outputTemplate,
                threadCount = threadCount,
                selectedQualityId = selectedQualityId,
                downloadSubtitles = downloadSubtitles,
                downloadPlaylist = downloadPlaylist,
                speedLimitKbPerSec = speedLimitKbPerSec,
                proxyUrl = proxyUrl,
                cookiesFilePath = cookiesFilePath
            )
        )

        private fun buildYtDlpRequest(
            effectiveUrl: String,
            optionPairs: List<Pair<String, String?>>
        ): YoutubeDLRequest = YoutubeDLRequest(effectiveUrl).apply {
            optionPairs.forEach { (flag, value) ->
                if (value == null) {
                    addOption(flag)
                } else {
                    require(value.isNotBlank()) {
                        "Option '$flag' must not pass a blank value to YoutubeDLRequest.addOption"
                    }
                    addOption(flag, value)
                }
            }
        }

        internal fun isBilibiliCdnUrl(url: String): Boolean {
            val host = LinkResolver.extractNormalizedHost(url) ?: return false
            return host.endsWith("bilivideo.com") ||
                host.endsWith("bilivideo.cn") ||
                host.endsWith("hdslb.com") ||
                host.endsWith("biliapi.net") ||
                (host.endsWith("akamaized.net") && url.contains("/upgcxcode/", ignoreCase = true))
        }

        internal fun isTikTokCdnUrl(url: String): Boolean {
            val host = LinkResolver.extractNormalizedHost(url) ?: return false
            return host.endsWith("tiktokcdn.com") ||
                host.endsWith("tiktokcdn-us.com") ||
                host.endsWith("tiktokcdn-eu.com") ||
                host.endsWith("byteoversea.com") ||
                host.endsWith("ibytedtos.com") ||
                host.endsWith("muscdn.com") ||
                host.endsWith("tiktokv.com")
        }

        internal fun isInstagramCdnUrl(url: String): Boolean {
            val host = LinkResolver.extractNormalizedHost(url) ?: return false
            return host.endsWith("cdninstagram.com")
        }

        internal fun isFacebookCdnUrl(url: String): Boolean {
            val host = LinkResolver.extractNormalizedHost(url) ?: return false
            return host.endsWith("fbcdn.net") || host.endsWith("fbsbx.com")
        }

        internal fun cookieDomainForUrl(url: String): String? {
            return when {
                LinkResolver.isFacebookUrl(url) -> ".facebook.com"
                LinkResolver.isInstagramUrl(url) -> ".instagram.com"
                LinkResolver.isTikTokUrl(url) -> ".tiktok.com"
                LinkResolver.isYouTubeUrl(url) -> ".youtube.com"
                LinkResolver.isBilibiliUrl(url) -> {
                    val host = LinkResolver.extractNormalizedHost(url).orEmpty()
                    when {
                        host.endsWith("bilibili.tv") -> ".bilibili.tv"
                        host.endsWith("biliintl.com") -> ".biliintl.com"
                        else -> ".bilibili.com"
                    }
                }
                else -> LinkResolver.extractNormalizedHost(url)?.let { ".$it" }
            }
        }

        internal fun formatNetscapeCookies(url: String, rawCookieHeader: String): String? {
            val domain = cookieDomainForUrl(url) ?: return null
            val pairs = rawCookieHeader.split(';')
                .mapNotNull { segment ->
                    val trimmed = segment.trim()
                    val eqIdx = trimmed.indexOf('=')
                    if (eqIdx <= 0) return@mapNotNull null
                    val name = trimmed.substring(0, eqIdx).trim()
                    val value = trimmed.substring(eqIdx + 1).trim()
                        .replace("\r", "")
                        .replace("\n", "")
                        .replace("\t", "")
                    if (name.isEmpty() || name.any { it == '\t' || it == '\r' || it == '\n' }) {
                        null
                    } else {
                        name to value
                    }
                }
            if (pairs.isEmpty()) return null
            return buildString {
                append("# Netscape HTTP Cookie File\n")
                pairs.forEach { (name, value) ->
                    append(domain).append("\tTRUE\t/\tTRUE\t0\t")
                        .append(name).append('\t').append(value).append('\n')
                }
            }
        }

        internal fun writeNetscapeCookieFile(
            stagingDir: File,
            url: String,
            rawCookieHeader: String
        ): File? {
            val content = formatNetscapeCookies(url, rawCookieHeader) ?: return null
            return runCatching {
                stagingDir.mkdirs()
                File(stagingDir, COOKIE_FILE_NAME).apply {
                    writeText(content, Charsets.UTF_8)
                }
            }.getOrNull()
        }

        fun collectWebViewCookiesForUrl(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.isBlank()) return null
            return runCatching {
                val cm = CookieManager.getInstance()
                val candidates = buildList {
                    add(trimmed)
                    when {
                        LinkResolver.isInstagramUrl(trimmed) -> add("https://www.instagram.com/")
                        LinkResolver.isFacebookUrl(trimmed) -> add("https://www.facebook.com/")
                        LinkResolver.isTikTokUrl(trimmed) -> add("https://www.tiktok.com/")
                        LinkResolver.isYouTubeUrl(trimmed) -> add("https://www.youtube.com/")
                        LinkResolver.isBilibiliUrl(trimmed) -> add("https://www.bilibili.com/")
                    }
                }.distinct()
                val merged = LinkedHashMap<String, String>()
                candidates.forEach { candidateUrl ->
                    val raw = cm.getCookie(candidateUrl).orEmpty()
                    raw.split(';').forEach { part ->
                        val eq = part.indexOf('=')
                        if (eq > 0) {
                            val key = part.substring(0, eq).trim()
                            val value = part.substring(eq + 1).trim()
                            if (key.isNotEmpty() && !merged.containsKey(key)) {
                                merged[key] = value
                            }
                        }
                    }
                }
                if (merged.isEmpty()) null else merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
            }.getOrNull()
        }

        internal fun parseFastPathJson(rawJson: String, sourceUrl: String? = null): YtDlpJsonParseResult {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) {
                return YtDlpJsonParseResult.Ineligible("Empty JSON output")
            }

            val root = runCatching {
                fastPathJson.parseToJsonElement(trimmed).jsonObject
            }.getOrNull() ?: run {
                val jsonLine = trimmed.lineSequence()
                    .map { it.trim() }
                    .lastOrNull { it.startsWith("{") && it.endsWith("}") }
                if (jsonLine != null) {
                    runCatching { fastPathJson.parseToJsonElement(jsonLine).jsonObject }.getOrNull()
                } else {
                    null
                }
            } ?: return YtDlpJsonParseResult.Ineligible("Invalid JSON payload")

            val entriesEl = root["entries"]
            if (entriesEl != null && entriesEl !is JsonNull) {
                return YtDlpJsonParseResult.Ineligible("Playlist entries present")
            }
            val typeStr = root["_type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            if (typeStr == "playlist" || typeStr == "multi_video") {
                return YtDlpJsonParseResult.Ineligible("Playlist type=$typeStr")
            }

            val isLive = root["is_live"]?.jsonPrimitive?.booleanOrNull == true ||
                root["live_status"]?.jsonPrimitive?.contentOrNull?.equals("is_live", ignoreCase = true) == true
            if (isLive) {
                return YtDlpJsonParseResult.Ineligible("Live stream")
            }

            val requestedFormatsEl = root["requested_formats"]
            val streamObjects: List<JsonObject> = if (requestedFormatsEl != null && requestedFormatsEl !is JsonNull) {
                val arr = requestedFormatsEl as? JsonArray
                    ?: return YtDlpJsonParseResult.Ineligible("Invalid requested_formats type")
                if (arr.isEmpty()) {
                    listOf(root)
                } else {
                    if (arr.size !in 1..2) {
                        return YtDlpJsonParseResult.Ineligible("Unsupported stream count: ${arr.size}")
                    }
                    arr.mapNotNull { it as? JsonObject }.also { mapped ->
                        if (mapped.size != arr.size) {
                            return YtDlpJsonParseResult.Ineligible("Non-object entry in requested_formats")
                        }
                    }
                }
            } else {
                listOf(root)
            }

            val rootHeaders = extractJsonHeaders(root["http_headers"])
            val rootCookies = root["cookies"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val fallbackExt = root["ext"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()

            val parsedStreams = ArrayList<YtDlpJsonStream>(streamObjects.size)
            for (streamObj in streamObjects) {
                val protocol = streamObj["protocol"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                if (protocol !in DIRECT_HTTP_PROTOCOLS) {
                    return YtDlpJsonParseResult.Ineligible("Ineligible protocol: ${protocol.ifEmpty { "none" }}")
                }

                val url = streamObj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (url.isBlank()) {
                    return YtDlpJsonParseResult.Ineligible("Missing stream URL")
                }

                val fragmentsEl = streamObj["fragments"]
                if (fragmentsEl != null && fragmentsEl !is JsonNull) {
                    val fragArr = fragmentsEl as? JsonArray
                    if (fragArr == null || fragArr.isNotEmpty()) {
                        return YtDlpJsonParseResult.Ineligible("Fragmented stream")
                    }
                }

                val streamHeaders = extractJsonHeaders(streamObj["http_headers"])
                val streamCookies = streamObj["cookies"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: rootCookies
                val webpageUrl = root["webpage_url"]?.jsonPrimitive?.contentOrNull?.trim()
                val isBilibiliStream = isBilibiliCdnUrl(url) ||
                    (!sourceUrl.isNullOrBlank() && LinkResolver.isBilibiliUrl(sourceUrl)) ||
                    (!webpageUrl.isNullOrBlank() && LinkResolver.isBilibiliUrl(webpageUrl))
                val isTikTokStream = isTikTokCdnUrl(url) ||
                    (!sourceUrl.isNullOrBlank() && LinkResolver.isTikTokUrl(sourceUrl)) ||
                    (!webpageUrl.isNullOrBlank() && LinkResolver.isTikTokUrl(webpageUrl))
                val isInstagramStream = isInstagramCdnUrl(url) ||
                    (!sourceUrl.isNullOrBlank() && LinkResolver.isInstagramUrl(sourceUrl)) ||
                    (!webpageUrl.isNullOrBlank() && LinkResolver.isInstagramUrl(webpageUrl))
                val isFacebookStream = isFacebookCdnUrl(url) ||
                    (!sourceUrl.isNullOrBlank() && LinkResolver.isFacebookUrl(sourceUrl)) ||
                    (!webpageUrl.isNullOrBlank() && LinkResolver.isFacebookUrl(webpageUrl))
                val mergedHeaders = LinkedHashMap<String, String>(rootHeaders.size + streamHeaders.size + 3).apply {
                    putAll(rootHeaders)
                    putAll(streamHeaders)
                    if (!streamCookies.isNullOrBlank() && keys.none { it.equals("Cookie", ignoreCase = true) }) {
                        put("Cookie", streamCookies)
                    }
                    when {
                        isBilibiliStream -> {
                            if (keys.none { it.equals("Referer", ignoreCase = true) }) {
                                put("Referer", BILIBILI_DEFAULT_REFERER)
                            }
                            if (keys.none { it.equals("Origin", ignoreCase = true) }) {
                                put("Origin", BILIBILI_DEFAULT_ORIGIN)
                            }
                            if (keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                                put("User-Agent", SHORT_LINK_USER_AGENT)
                            }
                        }
                        isTikTokStream -> {
                            if (keys.none { it.equals("Referer", ignoreCase = true) }) {
                                put("Referer", TIKTOK_DEFAULT_REFERER)
                            }
                            if (keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                                put("User-Agent", SHORT_LINK_USER_AGENT)
                            }
                        }
                        isInstagramStream -> {
                            if (keys.none { it.equals("Referer", ignoreCase = true) }) {
                                put("Referer", INSTAGRAM_DEFAULT_REFERER)
                            }
                        }
                        isFacebookStream -> {
                            if (keys.none { it.equals("Referer", ignoreCase = true) }) {
                                put("Referer", FACEBOOK_DEFAULT_REFERER)
                            }
                        }
                    }
                }

                val ext = streamObj["ext"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                    ?.takeIf { it.isNotEmpty() }
                    ?: fallbackExt
                val exactSize = streamObj["filesize"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
                val approxSize = streamObj["filesize_approx"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
                val vcodec = streamObj["vcodec"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val acodec = streamObj["acodec"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

                parsedStreams.add(
                    YtDlpJsonStream(
                        url = url,
                        ext = ext,
                        protocol = protocol,
                        headers = mergedHeaders,
                        exactFilesize = exactSize,
                        approxFilesize = approxSize,
                        vcodec = vcodec,
                        acodec = acodec
                    )
                )
            }

            val title = root["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: root["fulltitle"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: root["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: "video"

            return YtDlpJsonParseResult.Eligible(
                YtDlpJsonPlan(
                    title = title,
                    streams = parsedStreams
                )
            )
        }

        private fun extractJsonHeaders(element: JsonElement?): Map<String, String> {
            val obj = element as? JsonObject ?: return emptyMap()
            return buildMap {
                obj.forEach { (key, value) ->
                    val strVal = (value as? JsonPrimitive)?.contentOrNull
                    if (key.isNotBlank() && !strVal.isNullOrBlank()) {
                        put(key, strVal)
                    }
                }
            }
        }

        internal fun resolveFastPathBaseName(customFileName: String?, jsonTitle: String): String {
            if (!customFileName.isNullOrBlank()) {
                val sanitized = LinkResolver.sanitizeFileName(customFileName)
                return sanitized.replace(MEDIA_EXTENSION_REGEX, "").trim('.').ifBlank { "video" }
            }
            val cleanedTitle = jsonTitle.replace(Regex("""[\r\n\t]+"""), " ").trim()
            val sanitized = LinkResolver.sanitizeFileName(cleanedTitle.ifBlank { "video" })
            return sanitized.trim('.').take(180).trim().ifBlank { "video" }
        }

        internal fun uniqueStagingFile(stagingDir: File, baseName: String, ext: String): File {
            val safeBase = baseName.ifBlank { "video" }
            val safeExt = ext.trim('.').ifBlank { "mp4" }
            var candidate = File(stagingDir, "$safeBase.$safeExt")
            var index = 1
            while (candidate.exists()) {
                candidate = File(stagingDir, "${safeBase}_$index.$safeExt")
                index++
            }
            return candidate
        }

        internal fun isAudioOnlyStream(stream: YtDlpJsonStream, selectedQualityId: String? = null): Boolean {
            val noVideo = stream.vcodec.isNullOrBlank() || stream.vcodec.equals("none", ignoreCase = true)
            val hasAudio = !stream.acodec.isNullOrBlank() && !stream.acodec.equals("none", ignoreCase = true)
            return (noVideo && hasAudio) || (noVideo && isAudioOnlySelection(selectedQualityId))
        }

        internal fun resolveFinalExtension(streams: List<YtDlpJsonStream>, selectedQualityId: String? = null): String {
            if (streams.size == 1) {
                val s = streams[0]
                return if (s.ext.equals("m4s", ignoreCase = true)) {
                    if (isAudioOnlyStream(s, selectedQualityId)) "m4a" else "mp4"
                } else {
                    s.ext.ifBlank { if (isAudioOnlyStream(s, selectedQualityId)) "m4a" else "mp4" }
                }
            }
            return if (areStreamsMp4Compatible(streams[0], streams[1])) "mp4" else "mkv"
        }

        internal fun areStreamsMp4Compatible(first: YtDlpJsonStream, second: YtDlpJsonStream): Boolean =
            isStreamMp4Compatible(first) && isStreamMp4Compatible(second)

        internal fun isStreamMp4Compatible(stream: YtDlpJsonStream): Boolean {
            val ext = stream.ext.trim().lowercase()
            if (ext in NON_MP4_EXTENSIONS) return false
            val vcodec = stream.vcodec?.trim()?.lowercase().orEmpty()
            val acodec = stream.acodec?.trim()?.lowercase().orEmpty()
            if (vcodec.isNotEmpty() && vcodec != "none" && !isMp4CompatibleCodec(vcodec)) return false
            if (acodec.isNotEmpty() && acodec != "none" && !isMp4CompatibleCodec(acodec)) return false
            if (ext in MP4_COMPATIBLE_EXTENSIONS) return true
            return (vcodec.isNotEmpty() && vcodec != "none" && isMp4CompatibleCodec(vcodec)) ||
                (acodec.isNotEmpty() && acodec != "none" && isMp4CompatibleCodec(acodec))
        }

        private fun isMp4CompatibleCodec(codec: String): Boolean =
            MP4_COMPATIBLE_CODEC_PREFIXES.any { prefix -> codec == prefix || codec.startsWith(prefix) }

        internal fun orderVideoAndAudioFiles(
            streams: List<YtDlpJsonStream>,
            files: List<File>
        ): Pair<File, File> {
            val s0IsAudioOnly = isAudioOnlyStream(streams[0])
            val s1HasVideo = !streams[1].vcodec.isNullOrBlank() && !streams[1].vcodec.equals("none", ignoreCase = true)
            return if (s0IsAudioOnly && s1HasVideo) {
                files[1] to files[0]
            } else {
                files[0] to files[1]
            }
        }

        private fun cleanupTempFiles(
            tempFiles: List<File>,
            stagingDir: File,
            keepFile: File? = null
        ) {
            val keepPath = keepFile?.absolutePath
            tempFiles.forEach { f ->
                if (f.absolutePath != keepPath) {
                    runCatching { if (f.exists()) f.delete() }
                }
            }
            runCatching {
                stagingDir.listFiles()?.forEach { child ->
                    if (child.isFile && child.name.startsWith("stream_") && child.absolutePath != keepPath) {
                        child.delete()
                    }
                }
            }
        }

        internal fun extractDestinationFileName(line: String): String? {
            val rawPath = MERGER_REGEX.find(line)?.groupValues?.getOrNull(1)
                ?: DESTINATION_PREFIX_REGEX.find(line)?.groupValues?.getOrNull(1)
                ?: return null
            val cleanPath = rawPath.trim().trim('"')
            val name = File(cleanPath).name.trim()
            if (name.isBlank()) return null
            val normalized = INTERMEDIATE_FORMAT_SUFFIX.replace(name, "$1")
            return LinkResolver.sanitizeFileName(normalized)
        }

        internal fun isYouTubeHost(rawUrl: String): Boolean {
            val host = runCatching { URI(rawUrl.trim()).host?.lowercase()?.removePrefix("www.") }.getOrNull() ?: return false
            return host == "youtube.com" ||
                host == "m.youtube.com" ||
                host == "music.youtube.com" ||
                host == "youtu.be" ||
                host == "youtube-nocookie.com"
        }

        /**
         * Strips playlist-only query parameters (`list`, `index`, `start_radio`, `pp`) when resolving
         * a single YouTube watch or Shorts video so yt-dlp skips playlist extraction unless requested.
         */
        internal fun stripPlaylistParamsForSingleVideo(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return trimmed
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
            if (!isYouTubeHost(trimmed)) return trimmed
            val rawQuery = uri.rawQuery ?: return trimmed
            val params = rawQuery.split('&').filter { it.isNotBlank() }
            val pathSegments = uri.rawPath.orEmpty().trim('/').split('/').filter { it.isNotBlank() }
            val isShortsPath = pathSegments.size >= 2 &&
                (pathSegments[0].equals("shorts", ignoreCase = true) ||
                    pathSegments[0].equals("reel", ignoreCase = true) ||
                    pathSegments[0].equals("reels", ignoreCase = true))
            val hasVideoId = isShortsPath || params.any { it.startsWith("v=", ignoreCase = true) && it.length > 2 }
            if (!hasVideoId) return trimmed

            val filtered = params.filterNot { param ->
                param.startsWith("list=", ignoreCase = true) ||
                    param.startsWith("index=", ignoreCase = true) ||
                    param.startsWith("start_radio=", ignoreCase = true) ||
                    param.startsWith("pp=", ignoreCase = true)
            }
            if (filtered.size == params.size) return trimmed
            val queryStr = if (filtered.isNotEmpty()) "?${filtered.joinToString("&")}" else ""
            val fragment = uri.rawFragment?.takeIf { it.isNotBlank() }?.let { "#$it" }.orEmpty()
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            return "${uri.scheme ?: "https"}://${uri.host}$portPart${uri.rawPath.orEmpty()}$queryStr$fragment"
        }

        /**
         * Normalizes `youtu.be/<videoId>` short links to canonical `https://www.youtube.com/watch?v=<videoId>`
         * URLs while preserving query parameters (e.g. `t`, `list`, `index`, `si`) and fragments.
         */
        fun normalizeYouTubeUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return trimmed
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return trimmed
            if (host != "youtu.be") return trimmed

            val segments = uri.rawPath.orEmpty()
                .trim('/')
                .split('/')
                .filter { it.isNotBlank() }
            if (segments.isEmpty()) return trimmed

            val videoId = if (segments.size >= 2 && segments[0].equals("shorts", ignoreCase = true)) {
                segments[1]
            } else {
                segments[0]
            }
            if (videoId.isBlank()) return trimmed

            val extraParams = uri.rawQuery.orEmpty()
                .split('&')
                .filter { param ->
                    param.isNotBlank() &&
                        !param.startsWith("v=", ignoreCase = true) &&
                        !param.startsWith("feature=", ignoreCase = true)
                }

            val query = buildString {
                append("v=").append(videoId)
                if (extraParams.isNotEmpty()) {
                    append('&').append(extraParams.joinToString("&"))
                }
            }
            val fragment = uri.rawFragment?.takeIf { it.isNotBlank() }?.let { "#$it" }.orEmpty()
            return "https://www.youtube.com/watch?$query$fragment"
        }

        /**
         * Canonicalizes yt-dlp URLs (extending [normalizeYouTubeUrl]):
         * - `youtu.be/<id>` -> `https://www.youtube.com/watch?v=<id>`
         * - YouTube Shorts/Reels (`m.youtube.com/shorts/<id>`, `/reel/<id>`) -> `https://www.youtube.com/shorts/<id>`
         * - TikTok (`m.tiktok.com` / `tiktok.com` video/photo paths) -> `https://www.tiktok.com/...` without tracking params
         * - Instagram (`m.instagram.com` / `instagr.am`, `/reels/<id>`) -> `https://www.instagram.com/reel/<id>` without tracking params
         * - Facebook (`m.` / `mbasic.` / `web.` / `touch.facebook.com`, `/reels/<id>`) -> `https://www.facebook.com/...` without tracking params
         * - Bilibili (`bilibili.com`, `www.bilibili.com`, `m.bilibili.com`) -> `www.bilibili.com` without tracking params (`bilibili.tv` untouched)
         */
        fun normalizeYtDlpUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return trimmed

            val ytNormalized = normalizeYouTubeUrl(trimmed)
            if (ytNormalized != trimmed) return ytNormalized

            val parsedUri = runCatching { URI(trimmed) }.getOrNull()
            val fallbackHttpUrl = if (parsedUri == null) trimmed.toHttpUrlOrNull() else null
            val rawHost = parsedUri?.host?.lowercase()
                ?: fallbackHttpUrl?.host?.lowercase()
                ?: return trimmed
            val rawPath = parsedUri?.rawPath
                ?: fallbackHttpUrl?.encodedPath
                ?: ""
            val rawQuery = parsedUri?.rawQuery
                ?: fallbackHttpUrl?.encodedQuery
                ?: ""
            val fragment = (parsedUri?.rawFragment ?: fallbackHttpUrl?.encodedFragment)
                ?.takeIf { it.isNotBlank() }
                ?.let { "#$it" }
                .orEmpty()
            val explicitPort = parsedUri?.port ?: fallbackHttpUrl?.port?.takeIf {
                (fallbackHttpUrl.scheme == "https" && it != 443) || (fallbackHttpUrl.scheme == "http" && it != 80)
            } ?: -1
            val portPart = if (explicitPort > 0) ":$explicitPort" else ""

            if (rawHost in YOUTUBE_SHORTS_HOSTS) {
                val segments = rawPath.trim('/').split('/').filter { it.isNotBlank() }
                if (segments.size >= 2 &&
                    (segments[0].equals("shorts", ignoreCase = true) ||
                        segments[0].equals("reel", ignoreCase = true) ||
                        segments[0].equals("reels", ignoreCase = true))
                ) {
                    val keptParams = rawQuery.split('&').filter { param ->
                        if (param.isBlank()) return@filter false
                        val key = param.substringBefore('=').lowercase()
                        key != "si" && key != "feature"
                    }
                    val queryStr = if (keptParams.isNotEmpty()) "?${keptParams.joinToString("&")}" else ""
                    return "https://www.youtube.com$portPart/shorts/${segments[1]}$queryStr$fragment"
                }
                return trimmed
            }

            if (rawHost in TIKTOK_CANONICAL_HOSTS) {
                val segments = rawPath.trim('/').split('/').filter { it.isNotBlank() }
                val isContentPath = segments.size >= 3 &&
                    (segments[1].equals("video", ignoreCase = true) || segments[1].equals("photo", ignoreCase = true)) ||
                    (segments.size >= 2 && segments[0].equals("v", ignoreCase = true))
                if (!isContentPath) return trimmed
                val keptParams = rawQuery.split('&').filter { param ->
                    if (param.isBlank()) return@filter false
                    val key = param.substringBefore('=').lowercase()
                    key !in TIKTOK_TRACKING_PARAMS && !key.startsWith("utm_") && !key.startsWith("share_")
                }
                val cleanPath = "/" + segments.joinToString("/")
                val queryStr = if (keptParams.isNotEmpty()) "?${keptParams.joinToString("&")}" else ""
                return "https://www.tiktok.com$portPart$cleanPath$queryStr$fragment"
            }

            if (rawHost in INSTAGRAM_CANONICAL_HOSTS) {
                val segments = rawPath.trim('/').split('/').filter { it.isNotBlank() }
                val normalizedPath = when {
                    segments.size >= 2 && segments[0].equals("reels", ignoreCase = true) ->
                        "/reel/${segments.drop(1).joinToString("/")}/"
                    rawPath.isNotEmpty() -> rawPath
                    else -> "/"
                }
                val keptParams = rawQuery.split('&').filter { param ->
                    if (param.isBlank()) return@filter false
                    val key = param.substringBefore('=').lowercase()
                    key !in INSTAGRAM_TRACKING_PARAMS && !key.startsWith("utm_")
                }
                val queryStr = if (keptParams.isNotEmpty()) "?${keptParams.joinToString("&")}" else ""
                return "https://www.instagram.com$portPart$normalizedPath$queryStr$fragment"
            }

            if (rawHost in FACEBOOK_CANONICAL_HOSTS) {
                val segments = rawPath.trim('/').split('/').filter { it.isNotBlank() }
                val normalizedPath = when {
                    segments.size >= 2 && segments[0].equals("reels", ignoreCase = true) ->
                        "/reel/${segments.drop(1).joinToString("/")}"
                    rawPath.isNotEmpty() -> rawPath
                    else -> "/"
                }
                val keptParams = rawQuery.split('&').filter { param ->
                    if (param.isBlank()) return@filter false
                    val key = param.substringBefore('=').lowercase()
                    key !in FACEBOOK_TRACKING_PARAMS &&
                        !key.startsWith("utm_") &&
                        !key.startsWith("__cft__")
                }
                val queryStr = if (keptParams.isNotEmpty()) "?${keptParams.joinToString("&")}" else ""
                return "https://www.facebook.com$portPart$normalizedPath$queryStr$fragment"
            }

            if (rawHost !in BILIBILI_CANONICAL_HOSTS) return trimmed

            val strippedLangPath = BILIBILI_LANG_VIDEO_PREFIX_REGEX.replaceFirst(rawPath, "")
            val isVideoPath = strippedLangPath.startsWith("/video/", ignoreCase = true) ||
                strippedLangPath.equals("/video", ignoreCase = true)
            val normalizedPath = if (isVideoPath) {
                strippedLangPath.trimEnd('/')
            } else {
                strippedLangPath
            }

            val keptParams = if (rawQuery.isBlank()) {
                emptyList()
            } else {
                val params = rawQuery.split('&').filter { it.isNotBlank() }
                if (isVideoPath) {
                    params.filter { param ->
                        val key = param.substringBefore('=')
                        val value = param.substringAfter('=', "")
                        key == "p" && value.isNotBlank()
                    }
                } else {
                    params.filterNot { param ->
                        val key = param.substringBefore('=').lowercase()
                        key in BILIBILI_TRACKING_PARAMS ||
                            key.startsWith("share_") ||
                            key.startsWith("utm_")
                    }
                }
            }

            val queryStr = if (keptParams.isNotEmpty()) "?${keptParams.joinToString("&")}" else ""
            return "https://www.bilibili.com$portPart$normalizedPath$queryStr$fragment"
        }

        internal fun isBilibiliShortHost(rawUrl: String): Boolean {
            val host = runCatching { URI(rawUrl.trim()).host?.lowercase()?.removePrefix("www.") }
                .getOrNull()
                ?: return false
            return host in BILIBILI_SHORT_HOSTS
        }

        internal fun isExpandableShortUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return false
            val uri = runCatching { URI(trimmed) }.getOrNull()
            val httpUrl = if (uri == null) trimmed.toHttpUrlOrNull() else null
            val host = (uri?.host ?: httpUrl?.host)?.lowercase()?.removePrefix("www.") ?: return false
            val path = (uri?.rawPath ?: httpUrl?.encodedPath).orEmpty().lowercase()
            return when {
                host in BILIBILI_SHORT_HOSTS -> true
                host in TIKTOK_SHORT_HOSTS -> true
                host == "tiktok.com" && path.startsWith("/t/") -> true
                host == "tiktokv.com" && path.startsWith("/share/") -> true
                host in FACEBOOK_SHORT_HOSTS -> true
                host.endsWith("facebook.com") && path.startsWith("/share/") -> true
                host == "instagr.am" -> true
                host.endsWith("instagram.com") && path.startsWith("/share/") -> true
                else -> false
            }
        }

        internal fun isLoginOrBlockedRedirect(url: String): Boolean {
            val trimmed = url.trim()
            val path = (runCatching { URI(trimmed).rawPath }.getOrNull()
                ?: trimmed.toHttpUrlOrNull()?.encodedPath
                ?: "").lowercase()
            return LOGIN_REDIRECT_PATH_MARKERS.any { marker -> path.contains(marker) }
        }

        /**
         * Expands short/share links (`bili2233.cn`, `b23.tv`, `vt.tiktok.com`, `vm.tiktok.com`,
         * `tiktok.com/t/...`, `fb.watch`, `fb.com`, `facebook.com/share/...`, `instagr.am`,
         * `instagram.com/share/...`) up to [maxHops] redirects without following into login walls.
         * Falls back cleanly to [rawUrl] if expansion fails.
         */
        internal fun expandShortUrl(
            rawUrl: String,
            httpClient: OkHttpClient,
            maxHops: Int = MAX_SHORT_LINK_HOPS
        ): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank() || !isExpandableShortUrl(trimmed)) return trimmed

            val noFollowClient = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()

            return runCatching {
                var current = trimmed
                for (hop in 0 until maxHops) {
                    if (!isExpandableShortUrl(current)) break

                    var location: String? = null
                    var baseHttpUrl: HttpUrl? = null

                    val headReq = Request.Builder()
                        .url(current)
                        .header("User-Agent", SHORT_LINK_USER_AGENT)
                        .head()
                        .build()
                    noFollowClient.newCall(headReq).execute().use { resp ->
                        baseHttpUrl = resp.request.url
                        if (resp.code in 300..399) {
                            location = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                        }
                    }

                    if (location == null) {
                        val getReq = Request.Builder()
                            .url(current)
                            .header("User-Agent", SHORT_LINK_USER_AGENT)
                            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                            .get()
                            .build()
                        noFollowClient.newCall(getReq).execute().use { resp ->
                            baseHttpUrl = resp.request.url
                            if (resp.code in 300..399) {
                                location = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            } else if (resp.isSuccessful && isBilibiliShortHost(current)) {
                                val snippet = runCatching {
                                    resp.body?.source()?.let { src ->
                                        src.request(16_384L)
                                        src.buffer.clone().readUtf8(minOf(src.buffer.size, 16_384L))
                                    }
                                }.getOrNull()
                                if (!snippet.isNullOrBlank()) {
                                    location = BILIBILI_HTML_REDIRECT_REGEX.find(snippet)?.value
                                }
                            }
                        }
                    }

                    val rawLoc = location ?: break
                    val nextUrl = baseHttpUrl?.resolve(rawLoc)?.toString()
                        ?: runCatching { URI(current).resolve(rawLoc).toString() }.getOrNull()
                    if (nextUrl.isNullOrBlank() || nextUrl == current || isLoginOrBlockedRedirect(nextUrl)) break
                    current = nextUrl
                }
                current
            }.getOrElse { trimmed }
        }

        /**
         * Expands `bili2233.cn` / `b23.tv` short links up to [maxHops] redirects.
         * Falls back cleanly to [rawUrl] if expansion fails.
         */
        internal fun expandBilibiliShortUrl(
            rawUrl: String,
            httpClient: OkHttpClient,
            maxHops: Int = MAX_SHORT_LINK_HOPS
        ): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank() || !isBilibiliShortHost(trimmed)) return trimmed
            return expandShortUrl(trimmed, httpClient, maxHops)
        }

        internal fun buildFailureMessage(
            fallback: String?,
            stderr: String,
            capturedLines: List<String>,
            ytdlpVersion: String?,
            throwable: Throwable? = null
        ): String {
            val versionTag = ytdlpVersion?.takeIf { it.isNotBlank() } ?: "bundled"
            val combinedLog = synchronized(capturedLines) {
                (listOf(stderr) + capturedLines).filter { it.isNotBlank() }.joinToString("\n")
            }
            val extracted = extractMeaningfulErrorText(combinedLog)
            if (extracted.isNotBlank() && !isBareClassName(extracted)) {
                return "yt-dlp ($versionTag): $extracted"
            }
            if (throwable != null) {
                return formatYtDlpError(throwable, ytdlpVersion)
            }
            return "yt-dlp ($versionTag): ${fallback ?: "Extraction failed"}"
        }

        /**
         * Produces a human-readable, diagnosable error string from yt-dlp failures by walking
         * the cause chain, extracting `ERROR:` lines from stderr, and never collapsing to a
         * bare obfuscated class name (like `G3.e`) or blank string.
         */
        fun formatYtDlpError(throwable: Throwable, ytdlpVersion: String? = null): String {
            val versionTag = ytdlpVersion?.takeIf { it.isNotBlank() } ?: "bundled"
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            val messages = mutableListOf<String>()
            var leaf: Throwable = throwable
            var cur: Throwable? = throwable
            var depth = 0
            while (cur != null && depth < 8 && visited.add(cur)) {
                leaf = cur
                val rawMsg = cur.message?.trim().orEmpty()
                val extracted = extractMeaningfulErrorText(rawMsg)
                if (extracted.isNotBlank() && !isBareClassName(extracted)) {
                    if (messages.none { it == extracted || it.contains(extracted) }) {
                        messages.add(extracted)
                    }
                }
                cur = cur.cause
                depth++
            }

            val body = if (messages.isNotEmpty()) {
                messages.joinToString(" -> ")
            } else {
                val frame = leaf.stackTrace.firstOrNull()?.let {
                    " at ${it.className}.${it.methodName}:${it.lineNumber}"
                }.orEmpty()
                "${leaf::class.java.name}${leaf.message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}$frame"
            }
            return "yt-dlp ($versionTag): $body"
        }

        internal fun extractMeaningfulErrorText(raw: String): String {
            if (raw.isBlank()) return ""
            val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.isEmpty()) return ""
            val errorLines = lines.filter { it.startsWith("ERROR:", ignoreCase = true) }
            val chosen = when {
                errorLines.isNotEmpty() -> errorLines
                else -> lines.filterNot { it.startsWith("WARNING:", ignoreCase = true) }.ifEmpty { lines }
            }
            return chosen.takeLast(3).joinToString(" | ").take(600)
        }

        internal fun isBareClassName(text: String): Boolean {
            val trimmed = text.trim()
            return trimmed.isNotEmpty() && !trimmed.contains(' ') && BARE_CLASS_NAME_REGEX.matches(trimmed)
        }

        private val YTDLP_PROGRESS_REGEX = Regex(
            """(\d+(?:\.\d+)?)%\s+of\s+~?\s*([0-9.]+)\s*([KMGT]?i?B)(?:.*?\bat\s+([0-9.]+)\s*([KMGT]?i?B)/s)?""",
            RegexOption.IGNORE_CASE
        )

        internal fun parseYtDlpProgressLine(line: String?): ParsedYtDlpProgress? {
            if (line.isNullOrBlank()) return null
            val match = YTDLP_PROGRESS_REGEX.find(line) ?: return null
            val pct = match.groupValues[1].toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: return null
            val totalVal = match.groupValues[2].toDoubleOrNull() ?: return null
            val totalUnit = match.groupValues[3]
            val totalBytes = parseHumanSizeBytes(totalVal, totalUnit)
            if (totalBytes <= 0L) return null
            val downloadedBytes = ((totalBytes * pct) / 100.0).toLong().coerceIn(0L, totalBytes)
            val speedVal = match.groupValues[4].toDoubleOrNull()
            val speedUnit = match.groupValues[5]
            val speedBytesPerSec = if (speedVal != null && speedUnit.isNotBlank()) {
                parseHumanSizeBytes(speedVal, speedUnit)
            } else {
                0L
            }
            return ParsedYtDlpProgress(
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                percent = pct.toFloat(),
                speedBytesPerSec = speedBytesPerSec
            )
        }

        private fun parseHumanSizeBytes(value: Double, unit: String): Long {
            val multiplier = when (unit.uppercase()) {
                "B" -> 1.0
                "KIB" -> 1024.0
                "MIB" -> 1024.0 * 1024.0
                "GIB" -> 1024.0 * 1024.0 * 1024.0
                "TIB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
                "KB" -> 1000.0
                "MB" -> 1000.0 * 1000.0
                "GB" -> 1000.0 * 1000.0 * 1000.0
                "TB" -> 1000.0 * 1000.0 * 1000.0 * 1000.0
                else -> 1.0
            }
            return (value * multiplier).toLong().coerceAtLeast(0L)
        }
    }
}
