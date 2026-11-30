package com.ghostmedia.downloader.engine.protocol

import android.content.Context
import android.util.Log
import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.StreamQualityOption
import com.ghostmedia.downloader.engine.FailureCategory
import com.ghostmedia.downloader.engine.LinkResolutionException
import com.ghostmedia.downloader.engine.download.DownloadProgressSnapshot
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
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
 * Pure single-pass yt-dlp engine backed by `youtubedl-android` (`:library`, `:common`, `:ffmpeg`).
 * Resolves metadata, downloads media/fragments with `--concurrent-fragments`, and merges streams
 * in a single `YoutubeDL.execute(...)` invocation.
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
    private val aria2cAvailabilityProvider: () -> Boolean = { false }
) {
    private val execScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeProcesses = ConcurrentHashMap<String, String>()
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
        val processId = activeProcesses[taskId] ?: return false
        logger(false, "Destroying yt-dlp processId=$processId for taskId=$taskId")
        return processDestroyer(processId)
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
        val processId = "yt_${taskId}_${UUID.randomUUID().toString().take(8)}"
        val capturedLines = Collections.synchronizedList(mutableListOf<String>())
        val timedOut = AtomicBoolean(false)

        try {
            ensureReady()
            stagingDir.mkdirs()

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
                aria2cAvailable = aria2cAvailabilityProvider()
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

            val allFiles = stagingDir.listFiles()?.filter { it.isFile && it.length() > 0L }.orEmpty()
            val subtitleFiles = allFiles
                .filter { it.extension.lowercase() in SUBTITLE_EXTENSIONS }
                .sortedBy { it.name }
            val mediaFiles = allFiles
                .filter { file ->
                    val ext = file.extension.lowercase()
                    ext !in TEMP_EXTENSIONS && ext !in SUBTITLE_EXTENSIONS
                }
                .sortedBy { it.name }

            val primaryFile = mediaFiles.maxByOrNull { it.length() }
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

            YtDlpDownloadResult(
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

        val expanded = if (isBilibiliShortHost(trimmed)) {
            val resolver = shortUrlResolver
            val customResolved = resolver?.let { nonNullResolver ->
                runCatching { nonNullResolver.invoke(trimmed, proxyUrl) }.getOrNull()
            }
            when {
                !customResolved.isNullOrBlank() -> customResolved.trim()
                resolver != null -> trimmed
                else -> {
                    val client = httpClientOverride ?: httpClient ?: defaultRedirectHttpClient
                    expandBilibiliShortUrl(trimmed, client)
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
        internal const val DEFAULT_RESOLUTION_TIMEOUT_MS = 60_000L
        private const val MAX_CAPTURED_LOG_LINES = 80
        private const val MAX_SHORT_LINK_HOPS = 3
        private const val SHORT_LINK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "lrc", "ttml")
        private val TEMP_EXTENSIONS = setOf("part", "ytdl", "tmp")
        private val BILIBILI_CANONICAL_HOSTS = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com")
        private val BILIBILI_SHORT_HOSTS = setOf("bili2233.cn", "b23.tv")
        private val BILIBILI_LANG_VIDEO_PREFIX_REGEX = Regex(
            """^/[A-Za-z]{2,4}(?:-[A-Za-z0-9]{2,8})*(?=/video(?:/|$))""",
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
        private val defaultRedirectHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = Dns.SYSTEM.lookup(hostname)
                        return addresses.filterIsInstance<Inet4Address>().ifEmpty { addresses }
                    }
                })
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
            val host = runCatching { URI(rawUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
            return when {
                host.contains("bilibili") || host.contains("b23.tv") || host.contains("bili2233.cn") -> "Bilibili Video"
                host.contains("youtube") || host.contains("youtu.be") -> "YouTube Video"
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
                    .replace(Regex("""\.(mp4|mkv|webm|mov|flv|m4a|mp3|opus|flac|wav|bin)$""", RegexOption.IGNORE_CASE), "")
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

        internal fun shouldUseAria2c(aria2cAvailable: Boolean, proxyUrl: String?): Boolean {
            if (!aria2cAvailable) return false
            val trimmedProxy = proxyUrl?.trim().orEmpty()
            return !trimmedProxy.startsWith("socks", ignoreCase = true)
        }

        internal fun buildDownloadOptionPairs(
            outputTemplate: String,
            threadCount: Int,
            selectedQualityId: String?,
            downloadSubtitles: Boolean,
            downloadPlaylist: Boolean,
            speedLimitKbPerSec: Int,
            proxyUrl: String?,
            aria2cAvailable: Boolean = false
        ): List<Pair<String, String?>> = buildList {
            add("--ignore-config" to null)
            add("--newline" to null)
            add("--force-ipv4" to null)
            add("--socket-timeout" to "10")
            add("--retries" to "2")
            add("--extractor-retries" to "1")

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

            if (shouldUseAria2c(aria2cAvailable, proxyUrl)) {
                add("--downloader" to "http,https:libaria2c.so")
                val aria2cArgs = buildString {
                    append("aria2c:-x 8 -s 8 -k 1M --file-allocation=none --summary-interval=1")
                    if (speedLimitKbPerSec > 0) {
                        append(" --max-overall-download-limit=${speedLimitKbPerSec}K")
                    }
                }
                add("--downloader-args" to aria2cArgs)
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
            aria2cAvailable: Boolean = false
        ): YoutubeDLRequest = YoutubeDLRequest(effectiveUrl).apply {
            buildDownloadOptionPairs(
                outputTemplate = outputTemplate,
                threadCount = threadCount,
                selectedQualityId = selectedQualityId,
                downloadSubtitles = downloadSubtitles,
                downloadPlaylist = downloadPlaylist,
                speedLimitKbPerSec = speedLimitKbPerSec,
                proxyUrl = proxyUrl,
                aria2cAvailable = aria2cAvailable
            ).forEach { (flag, value) ->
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
         * a single YouTube watch video so yt-dlp skips playlist extraction unless requested.
         */
        internal fun stripPlaylistParamsForSingleVideo(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return trimmed
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
            if (!isYouTubeHost(trimmed)) return trimmed
            val rawQuery = uri.rawQuery ?: return trimmed
            val params = rawQuery.split('&').filter { it.isNotBlank() }
            val hasVideoId = params.any { it.startsWith("v=", ignoreCase = true) && it.length > 2 }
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
         * - `bilibili.com`, `www.bilibili.com`, `m.bilibili.com` -> `www.bilibili.com`,
         *   strips single language prefix before `/video/` (e.g. `/en/video/BV...` -> `/video/BV...`),
         *   and drops tracking query parameters while preserving `p=` if present.
         * - Leaves `bilibili.tv` URLs untouched.
         */
        fun normalizeYtDlpUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return trimmed

            val ytNormalized = normalizeYouTubeUrl(trimmed)
            if (ytNormalized != trimmed) return ytNormalized

            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
            val rawHost = uri.host?.lowercase() ?: return trimmed
            if (rawHost !in BILIBILI_CANONICAL_HOSTS) return trimmed

            val rawPath = uri.rawPath.orEmpty()
            val strippedLangPath = BILIBILI_LANG_VIDEO_PREFIX_REGEX.replaceFirst(rawPath, "")
            val isVideoPath = strippedLangPath.startsWith("/video/", ignoreCase = true) ||
                strippedLangPath.equals("/video", ignoreCase = true)
            val normalizedPath = if (isVideoPath) {
                strippedLangPath.trimEnd('/')
            } else {
                strippedLangPath
            }

            val rawQuery = uri.rawQuery.orEmpty()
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
            val fragment = uri.rawFragment?.takeIf { it.isNotBlank() }?.let { "#$it" }.orEmpty()
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            return "https://www.bilibili.com$portPart$normalizedPath$queryStr$fragment"
        }

        internal fun isBilibiliShortHost(rawUrl: String): Boolean {
            val host = runCatching { URI(rawUrl.trim()).host?.lowercase()?.removePrefix("www.") }
                .getOrNull()
                ?: return false
            return host in BILIBILI_SHORT_HOSTS
        }

        /**
         * Expands `bili2233.cn` / `b23.tv` short links up to [maxHops] redirects using non-following
         * HEAD requests (falling back to GET without reading the body when HEAD does not return 3xx).
         * Falls back cleanly to [rawUrl] if expansion fails.
         */
        internal fun expandBilibiliShortUrl(
            rawUrl: String,
            httpClient: OkHttpClient,
            maxHops: Int = MAX_SHORT_LINK_HOPS
        ): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank() || !isBilibiliShortHost(trimmed)) return trimmed

            val noFollowClient = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()

            return runCatching {
                var current = trimmed
                for (hop in 0 until maxHops) {
                    if (!isBilibiliShortHost(current)) break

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
                            .get()
                            .build()
                        noFollowClient.newCall(getReq).execute().use { resp ->
                            baseHttpUrl = resp.request.url
                            if (resp.code in 300..399) {
                                location = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            }
                        }
                    }

                    val rawLoc = location ?: break
                    val nextUrl = baseHttpUrl?.resolve(rawLoc)?.toString()
                        ?: runCatching { URI(current).resolve(rawLoc).toString() }.getOrNull()
                    if (nextUrl.isNullOrBlank() || nextUrl == current) break
                    current = nextUrl
                }
                current
            }.getOrElse { trimmed }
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

        private val ARIA2C_PROGRESS_REGEX = Regex(
            """\[#[0-9a-f]+\s+([0-9.]+)\s*([KMGT]?i?B)/([0-9.]+)\s*([KMGT]?i?B)\((\d+(?:\.\d+)?)%\)(?:.*?\bDL:\s*([0-9.]+)\s*([KMGT]?i?B)(?:/s)?)?""",
            RegexOption.IGNORE_CASE
        )

        internal fun parseYtDlpProgressLine(line: String?): ParsedYtDlpProgress? {
            if (line.isNullOrBlank()) return null
            YTDLP_PROGRESS_REGEX.find(line)?.let { match ->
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
            return parseAria2cProgressLine(line)
        }

        private fun parseAria2cProgressLine(line: String): ParsedYtDlpProgress? {
            val match = ARIA2C_PROGRESS_REGEX.find(line) ?: return null
            val dlVal = match.groupValues[1].toDoubleOrNull() ?: return null
            val dlUnit = match.groupValues[2]
            val totalVal = match.groupValues[3].toDoubleOrNull() ?: return null
            val totalUnit = match.groupValues[4]
            val totalBytes = parseHumanSizeBytes(totalVal, totalUnit)
            if (totalBytes <= 0L) return null
            val downloadedBytes = parseHumanSizeBytes(dlVal, dlUnit).coerceIn(0L, totalBytes)
            val pct = match.groupValues[5].toFloatOrNull()?.coerceIn(0f, 100f)
                ?: ((downloadedBytes.toFloat() / totalBytes.toFloat()) * 100f).coerceIn(0f, 100f)
            val speedVal = match.groupValues[6].toDoubleOrNull()
            val speedUnit = match.groupValues[7]
            val speedBytesPerSec = if (speedVal != null && speedUnit.isNotBlank()) {
                parseHumanSizeBytes(speedVal, speedUnit)
            } else {
                0L
            }
            return ParsedYtDlpProgress(
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                percent = pct,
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
