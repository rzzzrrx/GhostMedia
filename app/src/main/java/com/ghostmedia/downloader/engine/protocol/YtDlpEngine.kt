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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

internal data class ParsedYtFormat(
    val formatId: String?,
    val url: String?,
    val ext: String?,
    val vcodec: String?,
    val acodec: String?,
    val protocol: String?,
    val width: Int,
    val height: Int,
    val tbrKbps: Double,
    val abrKbps: Double,
    val fileSizeBytes: Long,
    val httpHeaders: Map<String, String>
) {
    val isDirectHttpStream: Boolean
        get() {
            val streamUrl = url ?: return false
            val proto = protocol?.lowercase().orEmpty()
            return !streamUrl.contains(".m3u8", ignoreCase = true) &&
                !streamUrl.contains(".mpd", ignoreCase = true) &&
                proto != "m3u8_native" &&
                proto != "http_dash_segments"
        }

    val hasVideo: Boolean
        get() = !vcodec.isNullOrBlank() && !vcodec.equals("none", ignoreCase = true)

    val hasAudio: Boolean
        get() = !acodec.isNullOrBlank() && !acodec.equals("none", ignoreCase = true)
}

internal data class ParsedYtEntry(
    val title: String?,
    val ext: String?,
    val url: String?,
    val webpageUrl: String?,
    val fileSizeBytes: Long,
    val formats: List<ParsedYtFormat>
)

internal enum class YtDlpUpdateStatus {
    UPDATED,
    ALREADY_UP_TO_DATE
}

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
    private val updateMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var lastUpdateCheckMs = 0L

    @Volatile
    private var updatedThisSession = false

    suspend fun ensureInitialized(httpClientOverride: OkHttpClient? = null) {
        if (!initialized) {
            initMutex.withLock {
                if (!initialized) {
                    withContext(Dispatchers.IO) {
                        YoutubeDL.getInstance().init(context.applicationContext)
                    }
                    initialized = true
                }
            }
        }
        maybeUpdateYtDlp(httpClientOverride = httpClientOverride, force = false)
    }

    private suspend fun maybeUpdateYtDlp(
        httpClientOverride: OkHttpClient? = null,
        force: Boolean = false
    ): Boolean = updateMutex.withLock {
        val now = System.currentTimeMillis()
        val appContext = context.applicationContext
        val currentVersion = runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull()
        val shouldCheck = force ||
            currentVersion.isNullOrBlank() ||
            (now - lastUpdateCheckMs >= UPDATE_CHECK_INTERVAL_MS)
        if (!shouldCheck) return@withLock false

        lastUpdateCheckMs = now
        val client = httpClientOverride ?: httpClient
        val binaryFile = ytdlpBinaryFile(appContext)
        val prefs = appContext.getSharedPreferences(YTDLP_SHARED_PREFS, Context.MODE_PRIVATE)
        return@withLock runCatching {
            val status = updateYtDlpBinary(
                httpClient = client,
                targetBinary = binaryFile,
                currentVersion = currentVersion,
                releasesApiUrl = YTDLP_LATEST_RELEASE_API
            ) { tag, name ->
                prefs.edit()
                    .putString(PREF_DLP_VERSION, tag)
                    .putString(PREF_DLP_VERSION_NAME, name)
                    .apply()
            }
            if (status == YtDlpUpdateStatus.UPDATED) {
                updatedThisSession = true
            }
            status == YtDlpUpdateStatus.UPDATED
        }.getOrDefault(false)
    }

    suspend fun inspect(
        url: String,
        includePlaylist: Boolean = false,
        proxyUrl: String? = null,
        httpClientOverride: OkHttpClient? = null
    ): List<ResolvedMedia> = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeYouTubeUrl(url)
        try {
            ensureInitialized(httpClientOverride)
            executeInspectWithRetry(
                normalizedUrl = normalizedUrl,
                includePlaylist = includePlaylist,
                proxyUrl = proxyUrl,
                httpClientOverride = httpClientOverride
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (lre: LinkResolutionException) {
            throw lre
        } catch (t: Throwable) {
            val ver = runCatching { YoutubeDL.getInstance().version(context.applicationContext) }.getOrNull()
            throw LinkResolutionException(
                category = FailureCategory.RESOLVER_FAILED,
                sourceLabel = "yt-dlp",
                message = formatYtDlpError(t, ver),
                cause = t
            )
        }
    }

    private suspend fun executeInspectWithRetry(
        normalizedUrl: String,
        includePlaylist: Boolean,
        proxyUrl: String?,
        httpClientOverride: OkHttpClient?
    ): List<ResolvedMedia> {
        return try {
            runInspectOnce(normalizedUrl, includePlaylist, proxyUrl)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!updatedThisSession && maybeUpdateYtDlp(httpClientOverride = httpClientOverride, force = true)) {
                runInspectOnce(normalizedUrl, includePlaylist, proxyUrl)
            } else {
                throw t
            }
        }
    }

    private fun runInspectOnce(
        normalizedUrl: String,
        includePlaylist: Boolean,
        proxyUrl: String?
    ): List<ResolvedMedia> {
        val req = YoutubeDLRequest(normalizedUrl).apply {
            addOption("--dump-single-json")
            if (!includePlaylist) addOption("--no-playlist")
            if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
        }
        val response = YoutubeDL.getInstance().execute(req, null, null)
        val rawJson = response.out.trim()
        if (rawJson.isBlank()) {
            val errDetail = extractMeaningfulErrorText(response.err).ifBlank {
                "yt-dlp returned empty metadata (exitCode=${response.exitCode})"
            }
            throw IOException(errDetail)
        }
        val mediaList = parseInspectResponse(
            jsonText = rawJson,
            requestedUrl = normalizedUrl,
            includePlaylist = includePlaylist
        )
        if (mediaList.isEmpty()) {
            throw IOException("yt-dlp returned no playable media entries for $normalizedUrl")
        }
        return mediaList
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
        val normalizedUrl = normalizeYouTubeUrl(originalUrl)
        try {
            ensureInitialized(httpClientOverride)
            outputFile.parentFile?.mkdirs()

            // Try direct segmented extraction first for single videos without playlist expansion
            if (!downloadPlaylist) {
                val infoReq = YoutubeDLRequest(normalizedUrl).apply {
                    addOption("--dump-single-json")
                    addOption("--no-playlist")
                    if (!proxyUrl.isNullOrBlank()) addOption("--proxy", proxyUrl)
                }
                val entry = runCatching {
                    val resp = YoutubeDL.getInstance().execute(infoReq, null, null)
                    parseSingleEntryFromJson(resp.out)
                }.getOrNull()

                val formats = entry?.formats.orEmpty()
                val chosen = if (!selectedFormatId.isNullOrBlank()) {
                    formats.firstOrNull { it.formatId == selectedFormatId && !it.url.isNullOrBlank() }
                } else {
                    pickBestDirectCombinedOrVideo(formats)
                }

                val videoUrl = chosen?.url
                val preferM4aAudio = chosen != null &&
                    (chosen.ext.equals("mp4", ignoreCase = true) || outputFile.extension.equals("mp4", ignoreCase = true))
                val chosenAudio = if (chosen != null && !chosen.hasAudio) {
                    pickBestAudio(formats, preferM4a = preferM4aAudio)
                } else {
                    null
                }
                val audioUrl = chosenAudio?.url

                if (!videoUrl.isNullOrBlank() && chosen.isDirectHttpStream) {
                    val headers = chosen.httpHeaders
                    val tempDir = File(outputFile.parentFile, ".yt_${System.currentTimeMillis()}").apply { mkdirs() }
                    try {
                        val videoTarget = if (audioUrl != null) File(tempDir, "v_stream.${chosen.ext ?: "mp4"}") else outputFile
                        downloadHttpWithSegmentedEngine(videoUrl, headers, videoTarget, threadCount, speedLimitKbPerSec, httpClientOverride, onProgress)

                        if (audioUrl != null) {
                            val audioTarget = File(tempDir, "a_stream.${chosenAudio?.ext ?: "m4a"}")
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
                                throw IOException("FFmpeg mux failed for YouTube/Bilibili streams: ${session.failStackTrace ?: session.output?.takeLast(300).orEmpty()}")
                            }
                        }

                        if (downloadSubtitles) {
                            runCatching {
                                val subDir = outputFile.parentFile ?: tempDir
                                val subReq = YoutubeDLRequest(normalizedUrl).apply {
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
            val dlReq = YoutubeDLRequest(normalizedUrl).apply {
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (lre: LinkResolutionException) {
            throw lre
        } catch (t: Throwable) {
            val ver = runCatching { YoutubeDL.getInstance().version(context.applicationContext) }.getOrNull()
            throw LinkResolutionException(
                category = FailureCategory.RESOLVER_FAILED,
                sourceLabel = "yt-dlp",
                message = formatYtDlpError(t, ver),
                cause = t
            )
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

    companion object {
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val YTDLP_LATEST_RELEASE_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
        private const val YTDLP_SHARED_PREFS = "youtubedl-android"
        private const val PREF_DLP_VERSION = "dlpVersion"
        private const val PREF_DLP_VERSION_NAME = "dlpVersionName"

        private val BARE_CLASS_NAME_REGEX = Regex("""^[A-Za-z0-9_$]+(?:\.[A-Za-z0-9_$]+)+$""")
        private val json = Json { ignoreUnknownKeys = true }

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

        internal fun ytdlpBinaryFile(appContext: Context): File {
            val baseDir = File(appContext.noBackupFilesDir, YoutubeDL.baseName)
            val ytdlpDir = File(baseDir, YoutubeDL.ytdlpDirName)
            return File(ytdlpDir, YoutubeDL.ytdlpBin)
        }

        internal fun updateYtDlpBinary(
            httpClient: OkHttpClient,
            targetBinary: File,
            currentVersion: String?,
            releasesApiUrl: String = YTDLP_LATEST_RELEASE_API,
            minBinaryBytes: Long = 100_000L,
            onVersionUpdated: (tag: String, name: String) -> Unit = { _, _ -> }
        ): YtDlpUpdateStatus {
            val metaReq = Request.Builder()
                .url(releasesApiUrl)
                .header("Accept", "application/vnd.github+json")
                .build()
            val releaseJson = httpClient.newCall(metaReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("GitHub release check failed (HTTP ${resp.code})")
                }
                resp.body?.string() ?: throw IOException("Empty GitHub release response")
            }

            val root = json.parseToJsonElement(releaseJson).jsonObject
            val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val releaseName = root["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { tagName }
            if (tagName.isBlank()) {
                throw IOException("Missing tag_name in yt-dlp release metadata")
            }

            if (tagName == currentVersion && targetBinary.exists() && targetBinary.length() >= minBinaryBytes) {
                return YtDlpUpdateStatus.ALREADY_UP_TO_DATE
            }

            val assets = root["assets"]?.jsonArray ?: throw IOException("No assets in yt-dlp release metadata")
            val downloadUrl = assets.firstNotNullOfOrNull { element ->
                val obj = element.jsonObject
                if (obj["name"]?.jsonPrimitive?.contentOrNull == YoutubeDL.ytdlpBin) {
                    obj["browser_download_url"]?.jsonPrimitive?.contentOrNull
                } else {
                    null
                }
            } ?: throw IOException("yt-dlp asset not found in release $tagName")

            targetBinary.parentFile?.mkdirs()
            val tmpFile = File(targetBinary.parentFile, "${targetBinary.name}.download.tmp")
            try {
                val dlReq = Request.Builder().url(downloadUrl).build()
                httpClient.newCall(dlReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Failed to download yt-dlp $tagName (HTTP ${resp.code})")
                    }
                    val body = resp.body ?: throw IOException("Empty yt-dlp binary response")
                    tmpFile.outputStream().use { out ->
                        body.byteStream().copyTo(out)
                    }
                }
                if (!tmpFile.exists() || tmpFile.length() < minBinaryBytes) {
                    throw IOException("Downloaded yt-dlp binary is unexpectedly small (${tmpFile.length()} bytes)")
                }
                if (targetBinary.exists() && !targetBinary.delete()) {
                    tmpFile.copyTo(targetBinary, overwrite = true)
                    tmpFile.delete()
                } else if (!tmpFile.renameTo(targetBinary)) {
                    tmpFile.copyTo(targetBinary, overwrite = true)
                    tmpFile.delete()
                }
                onVersionUpdated(tagName, releaseName)
                return YtDlpUpdateStatus.UPDATED
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }

        internal fun parseInspectResponse(
            jsonText: String,
            requestedUrl: String,
            includePlaylist: Boolean
        ): List<ResolvedMedia> {
            val firstJsonLine = jsonText.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("{") }
                ?: throw IOException("Unexpected yt-dlp output: ${jsonText.take(200)}")

            val root = json.parseToJsonElement(firstJsonLine).jsonObject
            val type = root["_type"]?.jsonPrimitive?.contentOrNull ?: root["type"]?.jsonPrimitive?.contentOrNull
            val entries = root["entries"] as? JsonArray

            if (includePlaylist && type == "playlist" && entries != null && entries.isNotEmpty()) {
                return entries.mapNotNull { el ->
                    val entryObj = el as? JsonObject ?: return@mapNotNull null
                    val parsed = parseEntryObject(entryObj)
                    buildResolvedMedia(parsed, parsed.webpageUrl ?: requestedUrl)
                }
            }

            val singleObj = if (type == "playlist" && entries != null && entries.isNotEmpty()) {
                (entries.firstOrNull() as? JsonObject) ?: root
            } else {
                root
            }
            val parsed = parseEntryObject(singleObj)
            return listOf(buildResolvedMedia(parsed, requestedUrl))
        }

        internal fun parseSingleEntryFromJson(jsonText: String): ParsedYtEntry? {
            val firstJsonLine = jsonText.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("{") } ?: return null
            val root = runCatching { json.parseToJsonElement(firstJsonLine).jsonObject }.getOrNull() ?: return null
            val entries = root["entries"] as? JsonArray
            val obj = if (entries != null && entries.isNotEmpty()) {
                (entries.firstOrNull() as? JsonObject) ?: root
            } else {
                root
            }
            return parseEntryObject(obj)
        }

        private fun parseEntryObject(obj: JsonObject): ParsedYtEntry {
            val formatsArr = obj["formats"] as? JsonArray
            val formats = formatsArr.orEmpty().mapNotNull { el ->
                val f = el as? JsonObject ?: return@mapNotNull null
                val headersObj = f["http_headers"] as? JsonObject
                val headers = headersObj?.entries?.mapNotNull { (k, v) ->
                    v.jsonPrimitive.contentOrNull?.let { k to it }
                }?.toMap().orEmpty()
                val size = f["filesize"]?.jsonPrimitive?.longOrNull
                    ?: f["filesize_approx"]?.jsonPrimitive?.longOrNull
                    ?: 0L
                ParsedYtFormat(
                    formatId = f["format_id"]?.jsonPrimitive?.contentOrNull,
                    url = f["url"]?.jsonPrimitive?.contentOrNull,
                    ext = f["ext"]?.jsonPrimitive?.contentOrNull,
                    vcodec = f["vcodec"]?.jsonPrimitive?.contentOrNull,
                    acodec = f["acodec"]?.jsonPrimitive?.contentOrNull,
                    protocol = f["protocol"]?.jsonPrimitive?.contentOrNull,
                    width = f["width"]?.jsonPrimitive?.intOrNull ?: 0,
                    height = f["height"]?.jsonPrimitive?.intOrNull ?: 0,
                    tbrKbps = f["tbr"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    abrKbps = f["abr"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    fileSizeBytes = size,
                    httpHeaders = headers
                )
            }
            val topSize = obj["filesize"]?.jsonPrimitive?.longOrNull
                ?: obj["filesize_approx"]?.jsonPrimitive?.longOrNull
                ?: 0L
            return ParsedYtEntry(
                title = obj["title"]?.jsonPrimitive?.contentOrNull
                    ?: obj["fulltitle"]?.jsonPrimitive?.contentOrNull,
                ext = obj["ext"]?.jsonPrimitive?.contentOrNull,
                url = obj["url"]?.jsonPrimitive?.contentOrNull,
                webpageUrl = obj["webpage_url"]?.jsonPrimitive?.contentOrNull,
                fileSizeBytes = topSize,
                formats = formats
            )
        }

        private fun buildResolvedMedia(entry: ParsedYtEntry, resolvedOriginalUrl: String): ResolvedMedia {
            val title = LinkResolver.sanitizeFileName(entry.title ?: "video_${System.currentTimeMillis()}")
            val formats = entry.formats
            val bestM4aAudio = pickBestAudio(formats, preferM4a = true)
            val bestAnyAudio = pickBestAudio(formats, preferM4a = false)

            val videoQualities = formats
                .filter { !it.url.isNullOrBlank() && it.hasVideo && it.height > 0 }
                .groupBy { it.height }
                .entries
                .sortedByDescending { it.key }
                .mapNotNull { (height, candidates) ->
                    val chosen = pickBestVideoCandidateForHeight(candidates) ?: return@mapNotNull null
                    val needsAudioMux = !chosen.hasAudio
                    val pairedAudio = if (needsAudioMux) {
                        if (chosen.ext.equals("mp4", ignoreCase = true)) bestM4aAudio ?: bestAnyAudio else bestAnyAudio
                    } else {
                        null
                    }
                    val outExt = if (chosen.ext.equals("webm", ignoreCase = true) && !needsAudioMux) {
                        "webm"
                    } else if (chosen.ext.equals("webm", ignoreCase = true) && pairedAudio?.ext.equals("webm", ignoreCase = true)) {
                        "webm"
                    } else {
                        "mp4"
                    }
                    StreamQualityOption(
                        id = chosen.formatId ?: "${height}p",
                        label = "${height}p (${chosen.ext ?: outExt})",
                        url = chosen.url!!,
                        audioUrl = pairedAudio?.url,
                        bandwidthBps = (chosen.tbrKbps * 1000.0).toLong(),
                        width = chosen.width,
                        height = height,
                        extension = outExt
                    )
                }

            val allQualities = buildList {
                addAll(videoQualities)
                bestAnyAudio?.url?.let { audioUrl ->
                    add(
                        StreamQualityOption(
                            id = bestAnyAudio.formatId ?: "bestaudio",
                            label = "Audio Only (${bestAnyAudio.ext ?: "m4a"})",
                            url = audioUrl,
                            bandwidthBps = (bestAnyAudio.abrKbps * 1000.0).toLong(),
                            extension = bestAnyAudio.ext ?: "m4a"
                        )
                    )
                }
            }

            val firstStream = allQualities.firstOrNull()
            val fileExt = firstStream?.extension ?: entry.ext ?: "mp4"
            val fileName = "$title.$fileExt"

            val firstFormatSize = formats.firstOrNull { it.formatId == firstStream?.id }?.fileSizeBytes ?: 0L
            val pairedAudioSize = if (firstStream?.audioUrl != null) {
                formats.firstOrNull { it.url == firstStream.audioUrl }?.fileSizeBytes ?: 0L
            } else {
                0L
            }
            val estimatedBytes = when {
                firstFormatSize > 0L -> firstFormatSize + pairedAudioSize
                entry.fileSizeBytes > 0L -> entry.fileSizeBytes
                else -> -1L
            }

            return ResolvedMedia(
                originalUrl = resolvedOriginalUrl,
                directUrl = firstStream?.url ?: entry.url ?: resolvedOriginalUrl,
                fileName = fileName,
                totalBytes = estimatedBytes,
                supportsRange = true,
                mimeType = LinkResolver.guessMimeFromFileName(fileName) ?: "video/mp4",
                headers = emptyMap(),
                sourceType = SourceType.YTDLP,
                availableQualities = allQualities
            )
        }

        private fun pickBestAudio(formats: List<ParsedYtFormat>, preferM4a: Boolean): ParsedYtFormat? {
            return formats
                .filter { !it.url.isNullOrBlank() && !it.hasVideo && it.hasAudio }
                .maxWithOrNull(
                    compareBy<ParsedYtFormat>(
                        { it.isDirectHttpStream },
                        { if (preferM4a) it.ext.equals("m4a", ignoreCase = true) else false },
                        { it.abrKbps },
                        { it.tbrKbps }
                    )
                )
        }

        private fun pickBestVideoCandidateForHeight(candidates: List<ParsedYtFormat>): ParsedYtFormat? {
            return candidates.maxWithOrNull(
                compareBy<ParsedYtFormat>(
                    { it.isDirectHttpStream },
                    { it.hasAudio },
                    { it.ext.equals("mp4", ignoreCase = true) },
                    { it.tbrKbps }
                )
            )
        }

        private fun pickBestDirectCombinedOrVideo(formats: List<ParsedYtFormat>): ParsedYtFormat? {
            return formats
                .filter { !it.url.isNullOrBlank() && it.hasVideo }
                .maxWithOrNull(
                    compareBy<ParsedYtFormat>(
                        { it.isDirectHttpStream },
                        { it.hasAudio },
                        { it.height },
                        { it.ext.equals("mp4", ignoreCase = true) },
                        { it.tbrKbps }
                    )
                )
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
    }
}
