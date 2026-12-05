package com.vertdl.downloader.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import com.vertdl.downloader.data.db.DownloadDao
import com.vertdl.downloader.data.db.DownloadTaskEntity
import com.vertdl.downloader.data.model.AudioConversionRequest
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.ChunkSegment
import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.DownloadStatus
import com.vertdl.downloader.data.model.MediaProbeInfo
import com.vertdl.downloader.data.model.ProtocolDownloadConfig
import com.vertdl.downloader.data.model.ProxyConfig
import com.vertdl.downloader.data.model.SourceType
import com.vertdl.downloader.data.model.TaskProxyMode
import com.vertdl.downloader.data.settings.AppSettings
import com.vertdl.downloader.data.settings.SettingsRepository
import com.vertdl.downloader.engine.download.ChunkHttpException
import com.vertdl.downloader.engine.download.DownloadProgressSnapshot
import com.vertdl.downloader.engine.download.SegmentedDownloadEngine
import com.vertdl.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.vertdl.downloader.engine.network.ProxyAutoDetector
import com.vertdl.downloader.engine.network.ProxyClientFactory
import com.vertdl.downloader.engine.network.ProxyDetectionResult
import com.vertdl.downloader.engine.protocol.FtpDownloadEngine
import com.vertdl.downloader.engine.protocol.HlsDashDownloader
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import com.vertdl.downloader.engine.protocol.YtDlpUpdateResult
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.engine.resolver.ResolvedMedia
import com.vertdl.downloader.service.TransferForegroundService
import com.vertdl.downloader.util.BatchUrlParser
import com.vertdl.downloader.util.MediaStoreHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class EnqueueOptions(
    val url: String,
    val password: String? = null,
    val customFileName: String? = null,
    val customHeaders: Map<String, String> = emptyMap(),
    val threadCount: Int = 0,
    val startPaused: Boolean = false,
    val autoConvertToAudio: Boolean = false,
    val audioFormat: AudioFormat = AudioFormat.M4A,
    val audioBitrateKbps: Int = 192,
    val deleteVideoAfterConvert: Boolean = false,
    val selectedQualityUrl: String? = null,
    val protocolConfig: ProtocolDownloadConfig = ProtocolDownloadConfig()
)

data class StandaloneConversionState(
    val isRunning: Boolean = false,
    val inputFileName: String? = null,
    val progress: Float = 0f,
    val statusText: String = "",
    val outputFilePath: String? = null,
    val error: String? = null
)

class DownloadOrchestrator(
    private val context: Context,
    private val dao: DownloadDao,
    private val settingsRepository: SettingsRepository,
    private val linkResolver: LinkResolver,
    private val downloadEngine: SegmentedDownloadEngine,
    private val ffmpegConverter: FfmpegAudioConverter,
    private val hlsDashDownloader: HlsDashDownloader? = null,
    private val ftpEngine: FtpDownloadEngine = FtpDownloadEngine(),
    private val ytDlpEngine: YtDlpEngine? = null,
    private val proxyClientFactory: ProxyClientFactory? = null,
    private val proxyAutoDetector: ProxyAutoDetector = ProxyAutoDetector.forAndroidContext(context)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val queueMutex = Mutex()

    private val _standaloneConversion = MutableStateFlow(StandaloneConversionState())
    val standaloneConversion: StateFlow<StandaloneConversionState> = _standaloneConversion.asStateFlow()

    private val liveProgress = MutableStateFlow<Map<String, DownloadProgressSnapshot>>(emptyMap())

    val downloads: Flow<List<DownloadTaskEntity>> = combine(dao.observeAll(), liveProgress) { tasks, progressMap ->
        if (progressMap.isEmpty()) {
            tasks
        } else {
            tasks.map { task ->
                val live = if (task.status == DownloadStatus.DOWNLOADING) progressMap[task.id] else null
                if (live != null) {
                    task.copy(
                        downloadedBytes = live.downloadedBytes,
                        totalBytes = if (live.totalBytes > 0L) live.totalBytes else task.totalBytes,
                        speedBytesPerSec = live.speedBytesPerSec,
                        chunksJson = json.encodeToString(live.chunks)
                    )
                } else {
                    task
                }
            }
        }
    }

    init {
        scope.launch { cleanupOrphanedStagingDirs() }
    }

    suspend fun detectAutoProxy(): ProxyDetectionResult = withContext(Dispatchers.IO) {
        proxyAutoDetector.detect(probeLocalhost = true)
    }

    suspend fun awaitYtDlpVersion(): String? {
        val yt = ytDlpEngine ?: return null
        runCatching { yt.ensureReady() }
        return yt.getActiveVersion()
    }

    suspend fun updateYtDlpNightly(): Result<YtDlpUpdateResult> {
        val yt = ytDlpEngine ?: return Result.failure(IllegalStateException("yt-dlp engine not initialized"))
        return yt.updateToNightly()
    }

    private fun ytDlpStagingRoot(): File = File(context.filesDir, "ytdlp_staging")

    private fun ytDlpStagingDir(taskId: String): File =
        File(ytDlpStagingRoot(), taskId)

    internal suspend fun cleanupOrphanedStagingDirs() = withContext(Dispatchers.IO) {
        runCatching {
            val root = ytDlpStagingRoot()
            if (!root.exists() || !root.isDirectory) return@runCatching
            val retainedTaskIds = dao.getByStatuses(RETAINED_STAGING_STATUSES)
                .map { it.id }
                .toHashSet()
            root.listFiles()?.forEach { child ->
                if (child.name !in retainedTaskIds) {
                    child.deleteRecursively()
                }
            }
        }
    }

    private fun resolveTaskNetwork(
        settings: AppSettings,
        protocolConfig: ProtocolDownloadConfig
    ): Pair<ProxyConfig, OkHttpClient?> {
        val effective = proxyAutoDetector.resolveEffectiveProxy(
            globalProxy = settings.globalProxy,
            taskMode = protocolConfig.proxyMode,
            taskCustomProxy = protocolConfig.customProxy,
            probeLocalhostOnAuto = true
        )
        val client = proxyClientFactory?.clientFor(effective, probeLocalhostOnAuto = false)
        return effective to client
    }

    suspend fun inspectLink(
        url: String,
        password: String? = null,
        includePlaylist: Boolean = false,
        proxyMode: TaskProxyMode = TaskProxyMode.USE_GLOBAL,
        customProxy: ProxyConfig? = null
    ): Result<List<ResolvedMedia>> {
        return runCatching {
            val settings = settingsRepository.settings.first()
            val (effectiveProxy, clientOverride) = resolveTaskNetwork(
                settings,
                ProtocolDownloadConfig(proxyMode = proxyMode, customProxy = customProxy)
            )
            linkResolver.resolve(
                url = url,
                password = password,
                userAgent = settings.userAgent,
                includePlaylist = includePlaylist,
                httpClientOverride = clientOverride,
                proxyConfig = effectiveProxy
            )
        }
    }

    fun rememberLastFolder(category: DownloadCategory, folderUri: String?) {
        scope.launch {
            settingsRepository.updateLastFolder(category, folderUri)
        }
    }

    fun enqueueFromOptions(options: EnqueueOptions) {
        scope.launch {
            val settings = settingsRepository.settings.first()
            enqueueSingleOptions(options, settings)
            if (!options.startPaused) {
                scheduleNextQueuedTasks()
            } else {
                runCatching { TransferForegroundService.showQueuedNotification(context, 1) }
            }
        }
    }

    fun enqueueBatchFromOptions(urls: List<String>, template: EnqueueOptions) {
        val uniqueUrls = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueUrls.isEmpty()) return
        scope.launch {
            val settings = settingsRepository.settings.first()
            val semaphore = Semaphore(3)
            coroutineScope {
                uniqueUrls.map { url ->
                    async {
                        semaphore.withPermit {
                            enqueueSingleOptions(
                                template.copy(url = url, customFileName = null),
                                settings
                            )
                        }
                    }
                }.awaitAll()
            }
            if (!template.startPaused) {
                scheduleNextQueuedTasks()
            } else {
                runCatching { TransferForegroundService.showQueuedNotification(context, uniqueUrls.size) }
            }
        }
    }

    private suspend fun enqueueSingleOptions(options: EnqueueOptions, settings: AppSettings) {
        val taskId = UUID.randomUUID().toString()
        val trimmedUrl = BatchUrlParser.extractShareUrlOrKeep(options.url).trim()
        val detectedSource = linkResolver.detectSourceType(trimmedUrl)

        if (detectedSource == SourceType.YTDLP) {
            upsertYtDlpTask(
                taskId = taskId,
                rawUrl = trimmedUrl,
                options = options
            )
            ensureForegroundServiceRunning()
            return
        }

        val placeholder = DownloadTaskEntity(
            id = taskId,
            originalUrl = trimmedUrl,
            headersJson = json.encodeToString(options.customHeaders),
            fileName = LinkResolver.extractFileName(null, trimmedUrl, null),
            sourceType = detectedSource,
            threadCount = options.threadCount,
            status = DownloadStatus.RESOLVING,
            autoConvertToAudio = options.autoConvertToAudio,
            audioFormat = options.audioFormat,
            audioBitrateKbps = options.audioBitrateKbps,
            deleteVideoAfterConvert = options.deleteVideoAfterConvert,
            protocolMetadataJson = json.encodeToString(options.protocolConfig)
        )
        dao.upsert(placeholder)
        ensureForegroundServiceRunning()

        try {
            val (effectiveProxy, clientOverride) = resolveTaskNetwork(settings, options.protocolConfig)
            val resolvedList = linkResolver.resolve(
                url = trimmedUrl,
                password = options.password,
                customHeaders = options.customHeaders,
                userAgent = settings.userAgent,
                includePlaylist = options.protocolConfig.downloadPlaylist,
                httpClientOverride = clientOverride,
                proxyConfig = effectiveProxy
            )

            // First resolved file reuses placeholder ID; additional GoFile folder items spawn queued tasks
            resolvedList.forEachIndexed { idx, media ->
                val id = if (idx == 0) taskId else UUID.randomUUID().toString()
                if (media.sourceType == SourceType.YTDLP) {
                    upsertYtDlpTask(
                        taskId = id,
                        rawUrl = media.originalUrl,
                        options = if (idx == 0) options else options.copy(customFileName = null)
                    )
                    return@forEachIndexed
                }
                val preferredName = if (idx == 0 && !options.customFileName.isNullOrBlank()) {
                    LinkResolver.sanitizeFileName(options.customFileName)
                } else {
                    media.fileName
                }
                val category = LinkResolver.classifyCategory(preferredName, media.mimeType)
                val outputFile = uniqueFile(
                    MediaStoreHelper.getAppDownloadDir(
                        context = context,
                        category = category,
                        forcePrivate = !options.protocolConfig.customFolderUri.isNullOrBlank()
                    ),
                    preferredName
                )
                val shouldAutoConvert = options.autoConvertToAudio &&
                    LinkResolver.isLikelyVideoFile(outputFile.name, media.mimeType)

                val resolvedDirect = if (idx == 0 && !options.selectedQualityUrl.isNullOrBlank()) {
                    options.selectedQualityUrl
                } else {
                    media.directUrl
                }
                val selectedQualitySize = if (idx == 0 && !options.protocolConfig.selectedQualityId.isNullOrBlank()) {
                    media.availableQualities
                        .firstOrNull { it.id == options.protocolConfig.selectedQualityId }
                        ?.estimatedSizeBytes
                        ?.takeIf { it > 0L }
                } else {
                    null
                }

                val entity = DownloadTaskEntity(
                    id = id,
                    originalUrl = media.originalUrl,
                    resolvedUrl = resolvedDirect,
                    headersJson = json.encodeToString(media.headers),
                    fileName = outputFile.name,
                    mimeType = media.mimeType,
                    sourceType = media.sourceType,
                    totalBytes = selectedQualitySize ?: media.totalBytes,
                    supportsRange = media.supportsRange,
                    threadCount = options.threadCount,
                    status = if (options.startPaused) DownloadStatus.PAUSED else DownloadStatus.QUEUED,
                    outputFilePath = outputFile.absolutePath,
                    megaKeyHex = media.megaKeyHex,
                    megaNonceHex = media.megaNonceHex,
                    autoConvertToAudio = shouldAutoConvert,
                    audioFormat = options.audioFormat,
                    audioBitrateKbps = options.audioBitrateKbps,
                    deleteVideoAfterConvert = options.deleteVideoAfterConvert,
                    protocolMetadataJson = json.encodeToString(
                        options.protocolConfig.copy(isLiveStream = media.isLiveStream)
                    )
                )
                dao.upsert(entity)
            }
        } catch (e: Exception) {
            val failedTask = placeholder.copy(
                status = DownloadStatus.FAILED,
                errorMessage = DownloadErrorFormatter.format(e).toDisplayMessage()
            )
            dao.upsert(failedTask)
            notifyTaskFinished(failedTask)
        }
    }

    fun pauseDownload(taskId: String) {
        scope.launch {
            ytDlpEngine?.destroyTaskProcess(taskId)
            activeJobs.remove(taskId)?.cancelAndJoin()
            val task = dao.getById(taskId) ?: return@launch
            if (task.status == DownloadStatus.DOWNLOADING ||
                task.status == DownloadStatus.QUEUED ||
                task.status == DownloadStatus.RESOLVING
            ) {
                dao.update(
                    task.copy(
                        status = DownloadStatus.PAUSED,
                        speedBytesPerSec = 0L
                    )
                )
            }
            scheduleNextQueuedTasks()
        }
    }

    fun resumeDownload(taskId: String) {
        scope.launch {
            val task = dao.getById(taskId) ?: return@launch
            if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
                val err = task.errorMessage.orEmpty()
                val shouldRefreshLink = task.sourceType != SourceType.DIRECT &&
                    (err.contains("expired", ignoreCase = true) ||
                        err.contains("HTTP 403") ||
                        err.contains("HTTP 410"))
                dao.update(
                    task.copy(
                        status = DownloadStatus.QUEUED,
                        resolvedUrl = if (shouldRefreshLink) null else task.resolvedUrl,
                        errorMessage = null
                    )
                )
                ensureForegroundServiceRunning()
                scheduleNextQueuedTasks()
            }
        }
    }

    /**
     * Replaces the URL (and optional headers) on a PAUSED or FAILED task, re-resolves it,
     * preserves the same task ID, partial file path, and downloaded chunks, and resumes
     * from the last saved byte offset. Works for DIRECT, Mega, and GoFile links.
     */
    fun updateTaskLink(
        taskId: String,
        newUrl: String,
        customHeaders: Map<String, String> = emptyMap(),
        password: String? = null
    ) {
        scope.launch {
            val trimmedUrl = BatchUrlParser.extractShareUrlOrKeep(newUrl).trim()
            if (trimmedUrl.isBlank()) return@launch

            activeJobs.remove(taskId)?.cancelAndJoin()
            val existing = dao.getById(taskId) ?: return@launch
            if (existing.status != DownloadStatus.PAUSED && existing.status != DownloadStatus.FAILED) {
                return@launch
            }

            if (LinkResolver.isYtDlpUrl(trimmedUrl)) {
                val normalized = normalizeAndLogYtDlpUrl(trimmedUrl)
                dao.update(
                    existing.copy(
                        originalUrl = normalized,
                        resolvedUrl = null,
                        sourceType = SourceType.YTDLP,
                        fileName = existing.fileName.ifBlank { YtDlpEngine.placeholderTitleForUrl(normalized) },
                        status = DownloadStatus.QUEUED,
                        errorMessage = null
                    )
                )
                ensureForegroundServiceRunning()
                scheduleNextQueuedTasks()
                return@launch
            }

            val settings = settingsRepository.settings.first()
            dao.update(
                existing.copy(
                    status = DownloadStatus.RESOLVING,
                    errorMessage = null
                )
            )
            ensureForegroundServiceRunning()

            try {
                val existingProtocolConfig = runCatching {
                    json.decodeFromString<ProtocolDownloadConfig>(existing.protocolMetadataJson)
                }.getOrDefault(ProtocolDownloadConfig())
                val (effectiveProxy, clientOverride) = resolveTaskNetwork(settings, existingProtocolConfig)
                val resolved = linkResolver.resolve(
                    url = trimmedUrl,
                    password = password,
                    customHeaders = customHeaders,
                    userAgent = settings.userAgent,
                    httpClientOverride = clientOverride,
                    proxyConfig = effectiveProxy
                ).first()

                if (resolved.sourceType == SourceType.YTDLP) {
                    val normalized = normalizeAndLogYtDlpUrl(resolved.originalUrl)
                    dao.update(
                        existing.copy(
                            originalUrl = normalized,
                            resolvedUrl = null,
                            sourceType = SourceType.YTDLP,
                            fileName = existing.fileName.ifBlank { YtDlpEngine.placeholderTitleForUrl(normalized) },
                            status = DownloadStatus.QUEUED,
                            errorMessage = null
                        )
                    )
                    scheduleNextQueuedTasks()
                    return@launch
                }

                if (existing.totalBytes > 0L && resolved.totalBytes > 0L && existing.totalBytes != resolved.totalBytes) {
                    finishTaskWithStatus(
                        existing.copy(
                            status = DownloadStatus.FAILED,
                            errorMessage = "Link mismatch: new URL is ${MediaStoreHelper.formatBytes(resolved.totalBytes)}, " +
                                "but saved file expects ${MediaStoreHelper.formatBytes(existing.totalBytes)}.\n" +
                                "Next: Paste a mirror of the exact same file and tap Retry."
                        )
                    )
                    return@launch
                }

                if (existing.downloadedBytes > 0L && !resolved.supportsRange) {
                    finishTaskWithStatus(
                        existing.copy(
                            status = DownloadStatus.FAILED,
                            errorMessage = "Resume unsupported: new URL server does not support HTTP Range requests.\n" +
                                "Next: Use a link/mirror that supports resume to keep your saved chunks."
                        )
                    )
                    return@launch
                }

                val mergedHeaders = buildMap {
                    putAll(resolved.headers)
                    putAll(customHeaders)
                }
                val category = LinkResolver.classifyCategory(resolved.fileName, resolved.mimeType)
                val targetPath = existing.outputFilePath.ifBlank {
                    uniqueFile(MediaStoreHelper.getAppDownloadDir(context, category), resolved.fileName).absolutePath
                }
                val resolvedName = if (existing.outputFilePath.isNotBlank()) {
                    existing.fileName
                } else {
                    File(targetPath).name
                }

                dao.update(
                    existing.copy(
                        originalUrl = trimmedUrl,
                        resolvedUrl = resolved.directUrl,
                        headersJson = json.encodeToString(mergedHeaders),
                        fileName = resolvedName,
                        mimeType = resolved.mimeType ?: existing.mimeType,
                        sourceType = resolved.sourceType,
                        totalBytes = if (existing.totalBytes > 0L) existing.totalBytes else resolved.totalBytes,
                        supportsRange = resolved.supportsRange,
                        outputFilePath = targetPath,
                        megaKeyHex = resolved.megaKeyHex,
                        megaNonceHex = resolved.megaNonceHex,
                        status = DownloadStatus.QUEUED,
                        errorMessage = null
                    )
                )
                scheduleNextQueuedTasks()
            } catch (e: Exception) {
                finishTaskWithStatus(
                    existing.copy(
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        errorMessage = DownloadErrorFormatter.format(e).toDisplayMessage()
                    )
                )
            }
        }
    }

    fun cancelAndDelete(taskId: String, deleteFiles: Boolean = false) {
        scope.launch {
            cancelAndDeleteNow(taskId, deleteFiles)
        }
    }

    internal suspend fun cancelAndDeleteNow(taskId: String, deleteFiles: Boolean = false) {
        ytDlpEngine?.destroyTaskProcess(taskId)
        activeJobs.remove(taskId)?.cancelAndJoin()
        val task = dao.getById(taskId)
        if (task != null) {
            cleanupTaskFiles(task, deleteFiles)
            dao.deleteById(taskId)
        } else {
            runCatching { ytDlpStagingDir(taskId).deleteRecursively() }
        }
        scheduleNextQueuedTasks()
    }

    private fun cleanupTaskFiles(task: DownloadTaskEntity, deleteCompletedFiles: Boolean) {
        runCatching { ytDlpStagingDir(task.id).deleteRecursively() }

        val isCompleted = task.status == DownloadStatus.COMPLETED
        val shouldDeleteOutputs = !isCompleted || deleteCompletedFiles

        if (task.outputFilePath.isNotBlank()) {
            val outFile = File(task.outputFilePath)
            // Always clean up partial/temp artifacts (.part, .ytdl, .tmp, .hls_*, .dash_*)
            listOf(
                File("${outFile.absolutePath}.part"),
                File("${outFile.absolutePath}.ytdl"),
                File("${outFile.absolutePath}.tmp")
            ).forEach { tmp -> runCatching { if (tmp.exists()) tmp.delete() } }

            val base = outFile.nameWithoutExtension
            runCatching {
                outFile.parentFile?.listFiles()?.forEach { sibling ->
                    if (sibling.isDirectory &&
                        (sibling.name.startsWith(".hls_${base}_") || sibling.name.startsWith(".dash_${base}_"))
                    ) {
                        sibling.deleteRecursively()
                    }
                }
            }

            if (shouldDeleteOutputs) {
                runCatching { if (outFile.exists()) outFile.delete() }
            }
        }

        if (shouldDeleteOutputs) {
            if (!task.convertedAudioPath.isNullOrBlank()) {
                runCatching {
                    val audioFile = File(task.convertedAudioPath)
                    if (audioFile.exists()) audioFile.delete()
                }
            }

            val extraPaths = runCatching {
                json.decodeFromString<List<String>>(task.additionalOutputPathsJson)
            }.getOrDefault(emptyList())
            extraPaths.forEach { path ->
                if (path.isNotBlank()) {
                    runCatching {
                        val f = File(path)
                        if (f.exists()) f.delete()
                    }
                }
            }
        }

        if (isCompleted && deleteCompletedFiles) {
            val exportedUris = runCatching {
                json.decodeFromString<List<String>>(task.exportedUrisJson)
            }.getOrDefault(emptyList())
            exportedUris.forEach { uriString ->
                runCatching { MediaStoreHelper.deleteExportedUri(context, uriString) }
            }
        }
    }

    private suspend fun upsertYtDlpTask(
        taskId: String,
        rawUrl: String,
        options: EnqueueOptions
    ) {
        val normalizedUrl = normalizeAndLogYtDlpUrl(rawUrl)
        val displayName = options.customFileName
            ?.takeIf { it.isNotBlank() }
            ?.let { LinkResolver.sanitizeFileName(it) }
            ?: YtDlpEngine.placeholderTitleForUrl(normalizedUrl)
        val entity = DownloadTaskEntity(
            id = taskId,
            originalUrl = normalizedUrl,
            resolvedUrl = null,
            headersJson = json.encodeToString(options.customHeaders),
            fileName = displayName,
            mimeType = if (YtDlpEngine.isAudioOnlySelection(options.protocolConfig.selectedQualityId)) {
                "audio/mp4"
            } else {
                "video/mp4"
            },
            sourceType = SourceType.YTDLP,
            threadCount = options.threadCount,
            status = if (options.startPaused) DownloadStatus.PAUSED else DownloadStatus.QUEUED,
            outputFilePath = "",
            autoConvertToAudio = options.autoConvertToAudio,
            audioFormat = options.audioFormat,
            audioBitrateKbps = options.audioBitrateKbps,
            deleteVideoAfterConvert = options.deleteVideoAfterConvert,
            protocolMetadataJson = json.encodeToString(options.protocolConfig)
        )
        dao.upsert(entity)
    }

    fun convertTaskToAudio(
        taskId: String,
        format: AudioFormat,
        bitrateKbps: Int,
        deleteVideoAfterConvert: Boolean = false
    ) {
        scope.launch {
            val task = dao.getById(taskId) ?: return@launch
            if (activeJobs.containsKey(taskId)) return@launch

            val existingFile = task.outputFilePath.takeIf { it.isNotBlank() }?.let(::File)
            val resolvedInputFile = if (existingFile != null && existingFile.exists()) {
                existingFile
            } else {
                MediaStoreHelper.parseExportedUris(task.exportedUrisJson)
                    .firstNotNullOfOrNull { uriStr ->
                        runCatching { Uri.parse(uriStr) }.getOrNull()?.let { uri ->
                            MediaStoreHelper.copyUriToTempFile(context, uri)
                        }
                    }
            } ?: return@launch

            ensureForegroundServiceRunning()
            val job = launch {
                runConversionForTask(
                    task = task.copy(
                        outputFilePath = resolvedInputFile.absolutePath,
                        audioFormat = format,
                        audioBitrateKbps = bitrateKbps,
                        deleteVideoAfterConvert = deleteVideoAfterConvert
                    ),
                    deleteTempInputAfterConvert = existingFile == null || !existingFile.exists()
                )
            }
            activeJobs[taskId] = job
            job.invokeOnCompletion { activeJobs.remove(taskId) }
        }
    }

    suspend fun probeFile(path: String): MediaProbeInfo? = ffmpegConverter.probeMedia(path)

    fun startStandaloneConversion(
        inputPath: String,
        format: AudioFormat,
        bitrateKbps: Int,
        deleteOriginal: Boolean,
        knownProbeInfo: MediaProbeInfo? = null
    ) {
        scope.launch {
            val inputFile = File(inputPath)
            _standaloneConversion.value = StandaloneConversionState(
                isRunning = true,
                inputFileName = inputFile.name,
                progress = 0.01f,
                statusText = "Preparing FFmpeg..."
            )
            ensureForegroundServiceRunning()

            val baseName = inputFile.nameWithoutExtension
            val outputDir = MediaStoreHelper.getAppAudioDir(context)
            val result = ffmpegConverter.convertToAudio(
                AudioConversionRequest(
                    inputPath = inputPath,
                    outputDir = outputDir.absolutePath,
                    outputBaseName = baseName,
                    format = format,
                    bitrateKbps = bitrateKbps,
                    deleteOriginalVideo = deleteOriginal,
                    knownProbeInfo = knownProbeInfo
                )
            ) { pct, msg ->
                _standaloneConversion.value = _standaloneConversion.value.copy(
                    progress = pct,
                    statusText = msg
                )
            }

            result.onSuccess { outFile ->
                val resolvedMime = LinkResolver.guessMimeFromFileName(outFile.name) ?: format.mimeType
                val publishedUri = MediaStoreHelper.publishToMediaStore(
                    context = context,
                    sourceFile = outFile,
                    mimeType = resolvedMime,
                    isAudio = true
                )
                val finalDisplayPath = if (publishedUri?.scheme.equals("content", ignoreCase = true) &&
                    MediaStoreHelper.isInternalAppWorkingFile(context, outFile)
                ) {
                    val directPublicPath = MediaStoreHelper.resolveDirectReadableFile(context, publishedUri!!)?.absolutePath
                    runCatching { outFile.delete() }
                    directPublicPath ?: publishedUri.toString()
                } else {
                    outFile.absolutePath
                }
                _standaloneConversion.value = StandaloneConversionState(
                    isRunning = false,
                    inputFileName = inputFile.name,
                    progress = 1f,
                    statusText = "Saved ${outFile.name}",
                    outputFilePath = finalDisplayPath
                )
            }.onFailure { err ->
                _standaloneConversion.value = StandaloneConversionState(
                    isRunning = false,
                    inputFileName = inputFile.name,
                    progress = 0f,
                    statusText = "Conversion failed",
                    error = err.message ?: "FFmpeg conversion error"
                )
            }
        }
    }

    fun clearFinished() {
        scope.launch {
            runCatching {
                val finished = dao.getByStatuses(FINISHED_STATUSES)
                finished.forEach { task ->
                    ytDlpStagingDir(task.id).deleteRecursively()
                }
            }
            dao.clearFinished()
            cleanupOrphanedStagingDirs()
        }
    }

    private suspend fun scheduleNextQueuedTasks() {
        queueMutex.withLock {
            val settings = settingsRepository.settings.first()
            val runningCount = activeJobs.size
            val availableSlots = (settings.maxConcurrentDownloads - runningCount).coerceAtLeast(0)
            if (availableSlots == 0) return

            val queued = dao.getByStatuses(listOf(DownloadStatus.QUEUED))
                .filterNot { activeJobs.containsKey(it.id) }
                .sortedBy { it.createdAt }
            queued.take(availableSlots).forEach { task ->
                val job = scope.launch(start = CoroutineStart.LAZY) { executeDownloadTask(task.id) }
                if (activeJobs.putIfAbsent(task.id, job) != null) {
                    job.cancel()
                    return@forEach
                }
                job.invokeOnCompletion {
                    activeJobs.remove(task.id, job)
                    scope.launch { scheduleNextQueuedTasks() }
                }
                job.start()
            }
        }
    }

    private suspend fun executeDownloadTask(taskId: String) {
        val initialTask = dao.getById(taskId) ?: return
        val settings = settingsRepository.settings.first()
        var lastDbFlushMs = 0L

        try {
            // Re-resolve Mega/GoFile URL if resuming after a long pause where CDN URL may have expired
            var currentTask = initialTask
            val protocolConfig = runCatching {
                json.decodeFromString<ProtocolDownloadConfig>(currentTask.protocolMetadataJson)
            }.getOrDefault(ProtocolDownloadConfig())
            val (effectiveProxy, clientOverride) = resolveTaskNetwork(settings, protocolConfig)

            if (currentTask.sourceType != SourceType.YTDLP && currentTask.resolvedUrl.isNullOrBlank()) {
                dao.update(currentTask.copy(status = DownloadStatus.RESOLVING))
                val resolved = linkResolver.resolve(
                    url = currentTask.originalUrl,
                    userAgent = settings.userAgent,
                    httpClientOverride = clientOverride,
                    proxyConfig = effectiveProxy
                ).first()
                val category = LinkResolver.classifyCategory(resolved.fileName, resolved.mimeType)
                // Preserve existing partial file path if resuming from saved chunks
                val outFile = if (currentTask.outputFilePath.isNotBlank()) {
                    File(currentTask.outputFilePath).also { it.parentFile?.mkdirs() }
                } else {
                    uniqueFile(
                        MediaStoreHelper.getAppDownloadDir(context, category),
                        resolved.fileName
                    )
                }
                currentTask = currentTask.copy(
                    resolvedUrl = resolved.directUrl,
                    headersJson = json.encodeToString(resolved.headers),
                    fileName = outFile.name,
                    mimeType = resolved.mimeType,
                    totalBytes = if (currentTask.totalBytes > 0L) currentTask.totalBytes else resolved.totalBytes,
                    supportsRange = resolved.supportsRange,
                    outputFilePath = outFile.absolutePath,
                    megaKeyHex = resolved.megaKeyHex,
                    megaNonceHex = resolved.megaNonceHex
                )
            }

            val initialRunStatus = if (currentTask.sourceType == SourceType.YTDLP) {
                DownloadStatus.RESOLVING
            } else {
                DownloadStatus.DOWNLOADING
            }
            dao.update(currentTask.copy(status = initialRunStatus, errorMessage = null))

            val headers = runCatching {
                json.decodeFromString<Map<String, String>>(currentTask.headersJson)
            }.getOrDefault(emptyMap())

            val existingChunks = runCatching {
                json.decodeFromString<List<ChunkSegment>>(currentTask.chunksJson)
            }.getOrDefault(emptyList())

            var targetFile = File(currentTask.outputFilePath)
            val extraExportEntries = mutableListOf<Pair<File, DownloadCategory>>()

            val onProgressSnapshot: suspend (DownloadProgressSnapshot) -> Unit = { snapshot ->
                liveProgress.update { it + (taskId to snapshot) }
                val now = System.currentTimeMillis()
                val isFinal = (snapshot.totalBytes > 0L && snapshot.downloadedBytes >= snapshot.totalBytes) ||
                    snapshot.speedBytesPerSec == 0L
                if (isFinal || now - lastDbFlushMs >= PROGRESS_DB_FLUSH_INTERVAL_MS) {
                    lastDbFlushMs = now
                    dao.updateProgress(
                        id = taskId,
                        downloadedBytes = snapshot.downloadedBytes,
                        totalBytes = snapshot.totalBytes,
                        speedBytesPerSec = snapshot.speedBytesPerSec,
                        chunksJson = json.encodeToString(snapshot.chunks)
                    )
                }
            }

            when (currentTask.sourceType) {
                SourceType.HLS -> {
                    val hls = hlsDashDownloader ?: throw IllegalStateException("HLS downloader not initialized")
                    hls.downloadHls(
                        playlistUrl = currentTask.resolvedUrl ?: currentTask.originalUrl,
                        headers = headers,
                        outputFile = targetFile,
                        threadCount = currentTask.threadCount,
                        isLiveRecording = protocolConfig.isLiveStream,
                        liveDurationLimitSec = protocolConfig.liveDurationLimitSec,
                        httpClientOverride = clientOverride,
                        onProgress = onProgressSnapshot
                    )
                }
                SourceType.DASH -> {
                    val dash = hlsDashDownloader ?: throw IllegalStateException("DASH downloader not initialized")
                    dash.downloadDash(
                        mpdUrl = currentTask.originalUrl,
                        headers = headers,
                        outputFile = targetFile,
                        threadCount = currentTask.threadCount,
                        selectedVideoId = protocolConfig.selectedQualityId,
                        selectedAudioId = protocolConfig.selectedAudioUrl,
                        speedLimitKbPerSec = settings.speedLimitKbPerSec,
                        httpClientOverride = clientOverride,
                        onProgress = onProgressSnapshot
                    )
                }
                SourceType.FTP -> {
                    ftpEngine.download(
                        url = currentTask.resolvedUrl ?: currentTask.originalUrl,
                        outputFile = targetFile,
                        resumeOffset = currentTask.downloadedBytes,
                        proxyConfig = effectiveProxy,
                        onProgress = onProgressSnapshot
                    )
                }
                SourceType.YTDLP -> {
                    val yt = ytDlpEngine ?: throw IllegalStateException("yt-dlp engine not initialized")
                    val stagingDir = ytDlpStagingDir(taskId)
                    val customName = currentTask.fileName.takeUnless {
                        it == YtDlpEngine.placeholderTitleForUrl(currentTask.originalUrl)
                    }
                    val ytResult = yt.download(
                        taskId = taskId,
                        originalUrl = currentTask.originalUrl,
                        stagingDir = stagingDir,
                        customFileName = customName,
                        threadCount = currentTask.threadCount,
                        selectedQualityId = protocolConfig.selectedQualityId,
                        downloadSubtitles = protocolConfig.downloadSubtitles,
                        downloadPlaylist = protocolConfig.downloadPlaylist,
                        speedLimitKbPerSec = settings.speedLimitKbPerSec,
                        proxyUrl = effectiveProxy.toProxyUrl(),
                        knownTotalBytes = currentTask.totalBytes,
                        httpClientOverride = clientOverride,
                        customHeaders = headers,
                        onTitleDiscovered = { discoveredName ->
                            val row = dao.getById(taskId) ?: currentTask
                            dao.update(row.copy(fileName = discoveredName))
                        },
                        onDownloadStarted = {
                            val row = dao.getById(taskId) ?: currentTask
                            if (row.status == DownloadStatus.RESOLVING) {
                                dao.update(row.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null))
                            }
                        },
                        onProgress = onProgressSnapshot
                    )

                    val forcePrivate = !protocolConfig.customFolderUri.isNullOrBlank()
                    val filesToMove = if (protocolConfig.downloadPlaylist) {
                        ytResult.mediaFiles
                    } else {
                        listOf(ytResult.primaryFile)
                    }
                    val movedMediaFiles = filesToMove.map { srcFile ->
                        val guessedMime = LinkResolver.guessMimeFromFileName(srcFile.name)
                        val fileCat = LinkResolver.classifyCategory(srcFile.name, guessedMime)
                        val destDir = MediaStoreHelper.getAppDownloadDir(
                            context = context,
                            category = fileCat,
                            forcePrivate = forcePrivate
                        )
                        val destFile = uniqueFile(destDir, srcFile.name)
                        moveOrCopyFile(srcFile, destFile)
                        destFile
                    }
                    val primaryMoved = movedMediaFiles.maxByOrNull { it.length() }
                        ?: throw IllegalStateException("No finalized media file produced by yt-dlp")
                    targetFile = primaryMoved
                    val primaryMime = LinkResolver.guessMimeFromFileName(primaryMoved.name) ?: "video/mp4"
                    val primaryCategory = LinkResolver.classifyCategory(primaryMoved.name, primaryMime)
                    movedMediaFiles
                        .filter { it.absolutePath != primaryMoved.absolutePath }
                        .forEach { extraMedia ->
                            val extraMime = LinkResolver.guessMimeFromFileName(extraMedia.name)
                            extraExportEntries.add(
                                extraMedia to LinkResolver.classifyCategory(extraMedia.name, extraMime)
                            )
                        }

                    val primaryParent = primaryMoved.parentFile
                    if (primaryParent != null) {
                        ytResult.subtitleFiles.forEach { subSrc ->
                            val subDest = uniqueFile(primaryParent, subSrc.name)
                            moveOrCopyFile(subSrc, subDest)
                            extraExportEntries.add(subDest to primaryCategory)
                        }
                    }
                    stagingDir.deleteRecursively()

                    val latestBeforeExport = dao.getById(taskId) ?: currentTask
                    dao.update(
                        latestBeforeExport.copy(
                            fileName = primaryMoved.name,
                            mimeType = primaryMime,
                            outputFilePath = primaryMoved.absolutePath
                        )
                    )
                }
                SourceType.DIRECT, SourceType.GOFILE, SourceType.MEGA -> {
                    downloadEngine.download(
                        directUrl = currentTask.resolvedUrl!!,
                        headers = headers,
                        outputFile = targetFile,
                        totalBytes = currentTask.totalBytes,
                        supportsRange = currentTask.supportsRange,
                        threadCount = currentTask.threadCount,
                        existingChunks = existingChunks,
                        megaKeyHex = currentTask.megaKeyHex,
                        megaNonceHex = currentTask.megaNonceHex,
                        speedLimitKbPerSec = settings.speedLimitKbPerSec,
                        httpClientOverride = clientOverride,
                        onProgress = onProgressSnapshot
                    )
                }
            }

            // Post-download hash verification (MD5 / SHA-1 / SHA-256) when expectedHash is provided
            var verificationNote: String? = null
            if (!protocolConfig.expectedHash.isNullOrBlank()) {
                val verification = HashVerifier.verify(
                    file = targetFile,
                    expectedHash = protocolConfig.expectedHash,
                    explicitAlgorithm = protocolConfig.expectedHashAlgorithm
                )
                if (!verification.matched) {
                    val latestFailed = dao.getById(taskId) ?: currentTask
                    finishTaskWithStatus(
                        latestFailed.copy(
                            status = DownloadStatus.FAILED,
                            speedBytesPerSec = 0L,
                            errorMessage = "Hash mismatch (${verification.algorithm.label}): " +
                                "expected ${verification.expected}, got ${verification.actual}.\n" +
                                "Next: Tap Delete or Retry to re-download from a clean source."
                        )
                    )
                    return
                }
                verificationNote = "Verified ${verification.algorithm.label}: ${verification.actual.take(12)}..."
            }

            // Reconcile downloadedBytes & totalBytes with the actual finished file on disk before export/conversion
            val actualFileSize = targetFile.takeIf { it.exists() && it.length() > 0L }?.length()
            var latest = dao.getById(taskId) ?: currentTask
            if (actualFileSize != null && (latest.downloadedBytes != actualFileSize || latest.totalBytes != actualFileSize)) {
                val reconciledChunksJson = json.encodeToString(
                    listOf(ChunkSegment(0, 0L, (actualFileSize - 1L).coerceAtLeast(0L), actualFileSize, active = false))
                )
                latest = latest.copy(
                    downloadedBytes = actualFileSize,
                    totalBytes = actualFileSize,
                    chunksJson = reconciledChunksJson
                )
                dao.update(latest)
            }

            // Export video/file (+ playlist items & subtitles) to custom folder if chosen, otherwise MediaStore.
            // When auto-converting a video with deleteVideoAfterConvert enabled, defer exporting the video
            // so we don't leave a duplicate video in Download/vert-dl/Videos after conversion succeeds.
            val latestProtocolConfig = runCatching {
                json.decodeFromString<ProtocolDownloadConfig>(latest.protocolMetadataJson)
            }.getOrNull()
            val customFolderUri = latestProtocolConfig?.customFolderUri
            val primaryExportCategory = LinkResolver.classifyCategory(latest.fileName, latest.mimeType)
            val willAutoConvert = latest.autoConvertToAudio &&
                LinkResolver.isLikelyVideoFile(latest.fileName, latest.mimeType)
            val deferPrimaryVideoExport = willAutoConvert && latest.deleteVideoAfterConvert
            val exportEntries = if (deferPrimaryVideoExport) {
                extraExportEntries.toList()
            } else {
                listOf(targetFile to primaryExportCategory) + extraExportEntries
            }
            val persistedExportUris = LinkedHashSet<String>()
            runCatching {
                persistedExportUris.addAll(json.decodeFromString<List<String>>(latest.exportedUrisJson))
            }
            val additionalOutputPaths = LinkedHashSet<String>()
            runCatching {
                additionalOutputPaths.addAll(json.decodeFromString<List<String>>(latest.additionalOutputPathsJson))
            }
            extraExportEntries.forEach { (extraFile, _) ->
                additionalOutputPaths.add(extraFile.absolutePath)
            }

            var updatedPrimaryOutputPath = latest.outputFilePath
            exportEntries.forEach { (fileToExport, exportCategory) ->
                val exportedUri = exportSingleFile(
                    fileToExport = fileToExport,
                    exportCategory = exportCategory,
                    fallbackMime = latest.mimeType,
                    customFolderUri = customFolderUri
                )
                if (exportedUri != null) {
                    persistedExportUris.add(exportedUri)
                    // When exported via MediaStore/SAF content:// URI and not needed for pending
                    // auto-conversion, remove the internal staging copy so only 1 file exists on device.
                    val isContentExport = exportedUri.startsWith("content://", ignoreCase = true)
                    val isPrimaryNeededForConvert = willAutoConvert &&
                        fileToExport.absolutePath == targetFile.absolutePath
                    if (isContentExport && !isPrimaryNeededForConvert &&
                        MediaStoreHelper.isInternalAppWorkingFile(context, fileToExport)
                    ) {
                        val resolvedPublicPath = runCatching { Uri.parse(exportedUri) }.getOrNull()
                            ?.let { MediaStoreHelper.resolveDirectReadableFile(context, it)?.absolutePath }
                        runCatching { if (fileToExport.exists()) fileToExport.delete() }
                        if (fileToExport.absolutePath == targetFile.absolutePath) {
                            updatedPrimaryOutputPath = resolvedPublicPath ?: ""
                        }
                        additionalOutputPaths.remove(fileToExport.absolutePath)
                    }
                }
            }

            latest = latest.copy(
                outputFilePath = updatedPrimaryOutputPath,
                exportedUrisJson = json.encodeToString(persistedExportUris.toList()),
                additionalOutputPathsJson = json.encodeToString(additionalOutputPaths.toList())
            )
            dao.update(latest)

            if (willAutoConvert) {
                runConversionForTask(
                    task = latest,
                    deferredPrimaryVideoExport = deferPrimaryVideoExport,
                    primaryExportCategory = primaryExportCategory,
                    customFolderUri = customFolderUri
                )
            } else {
                finishTaskWithStatus(
                    latest.copy(
                        status = DownloadStatus.COMPLETED,
                        speedBytesPerSec = 0L,
                        conversionMessage = verificationNote ?: latest.conversionMessage,
                        completedAt = System.currentTimeMillis()
                    )
                )
            }
        } catch (ce: CancellationException) {
            // Pause or cancel already updated DB status; preserve chunksJson if paused
            throw ce
        } catch (e: Exception) {
            val latest = dao.getById(taskId) ?: initialTask
            finishTaskWithStatus(
                latest.copy(
                    status = DownloadStatus.FAILED,
                    speedBytesPerSec = 0L,
                    errorMessage = DownloadErrorFormatter.format(e).toDisplayMessage()
                )
            )
        } finally {
            liveProgress.update { it - taskId }
        }
    }

    private fun exportSingleFile(
        fileToExport: File,
        exportCategory: DownloadCategory,
        fallbackMime: String?,
        customFolderUri: String?
    ): String? {
        val fileMime = LinkResolver.guessMimeFromFileName(fileToExport.name)
            ?: fallbackMime
            ?: "application/octet-stream"
        val exportedCustomUri = if (!customFolderUri.isNullOrBlank()) {
            MediaStoreHelper.exportToTreeUri(
                context = context,
                sourceFile = fileToExport,
                treeUriString = customFolderUri,
                mimeType = fileMime
            )
        } else {
            null
        }
        val exportedUri = exportedCustomUri ?: MediaStoreHelper.publishToMediaStore(
            context = context,
            sourceFile = fileToExport,
            mimeType = fileMime,
            isAudio = false,
            category = exportCategory
        )
        return exportedUri?.toString()
    }

    private suspend fun runConversionForTask(
        task: DownloadTaskEntity,
        deferredPrimaryVideoExport: Boolean = false,
        primaryExportCategory: DownloadCategory = DownloadCategory.VIDEOS,
        customFolderUri: String? = null,
        deleteTempInputAfterConvert: Boolean = false
    ) {
        dao.updateConversionState(
            id = task.id,
            status = DownloadStatus.CONVERTING,
            progress = 0.01f,
            message = "Starting FFmpeg..."
        )

        val videoFile = File(task.outputFilePath)
        val audioDir = MediaStoreHelper.getAppAudioDir(context)
        val result = ffmpegConverter.convertToAudio(
            AudioConversionRequest(
                inputPath = videoFile.absolutePath,
                outputDir = audioDir.absolutePath,
                outputBaseName = videoFile.nameWithoutExtension,
                format = task.audioFormat,
                bitrateKbps = task.audioBitrateKbps,
                deleteOriginalVideo = task.deleteVideoAfterConvert
            )
        ) { progress, msg ->
            scope.launch {
                dao.updateConversionState(
                    id = task.id,
                    status = DownloadStatus.CONVERTING,
                    progress = progress,
                    message = msg
                )
            }
        }

        result.onSuccess { audioFile ->
            val resolvedMime = LinkResolver.guessMimeFromFileName(audioFile.name) ?: task.audioFormat.mimeType
            val audioUri = MediaStoreHelper.publishToMediaStore(
                context = context,
                sourceFile = audioFile,
                mimeType = resolvedMime,
                isAudio = true
            )
            val latest = dao.getById(task.id) ?: task
            val existingUris = runCatching {
                json.decodeFromString<List<String>>(latest.exportedUrisJson)
            }.getOrDefault(emptyList())
            val updatedUris = LinkedHashSet<String>()
            if (task.deleteVideoAfterConvert && !deferredPrimaryVideoExport) {
                existingUris.forEach { uriString ->
                    runCatching { MediaStoreHelper.deleteExportedUri(context, uriString) }
                }
            } else {
                updatedUris.addAll(existingUris)
            }
            if (audioUri != null) updatedUris.add(audioUri.toString())

            // Clean up internal staging copies once exported to MediaStore/SAF so no duplicates remain
            var finalConvertedAudioPath = audioFile.absolutePath
            if (audioUri?.scheme.equals("content", ignoreCase = true) &&
                MediaStoreHelper.isInternalAppWorkingFile(context, audioFile)
            ) {
                val resolvedAudioPath = MediaStoreHelper.resolveDirectReadableFile(context, audioUri!!)?.absolutePath
                runCatching { if (audioFile.exists()) audioFile.delete() }
                finalConvertedAudioPath = resolvedAudioPath ?: ""
            }
            if ((deleteTempInputAfterConvert ||
                    (existingUris.any { it.startsWith("content://", ignoreCase = true) } &&
                        MediaStoreHelper.isInternalAppWorkingFile(context, videoFile))) &&
                videoFile.exists()
            ) {
                runCatching { videoFile.delete() }
            }

            val finalOutputFilePath = if ((task.deleteVideoAfterConvert || deleteTempInputAfterConvert) && !videoFile.exists()) {
                ""
            } else if (!videoFile.exists() && existingUris.any { it.startsWith("content://", ignoreCase = true) }) {
                ""
            } else {
                latest.outputFilePath
            }
            finishTaskWithStatus(
                latest.copy(
                    status = DownloadStatus.COMPLETED,
                    speedBytesPerSec = 0L,
                    outputFilePath = finalOutputFilePath,
                    conversionProgress = 1f,
                    conversionMessage = "Audio ready: ${audioFile.name}",
                    convertedAudioPath = finalConvertedAudioPath,
                    exportedUrisJson = json.encodeToString(updatedUris.toList()),
                    completedAt = System.currentTimeMillis()
                )
            )
        }.onFailure { err ->
            if (deleteTempInputAfterConvert && videoFile.exists()) {
                runCatching { videoFile.delete() }
            }
            val latest = dao.getById(task.id) ?: task
            val updatedUris = LinkedHashSet<String>().apply {
                runCatching { addAll(json.decodeFromString<List<String>>(latest.exportedUrisJson)) }
            }
            if (deferredPrimaryVideoExport && videoFile.exists()) {
                exportSingleFile(
                    fileToExport = videoFile,
                    exportCategory = primaryExportCategory,
                    fallbackMime = latest.mimeType,
                    customFolderUri = customFolderUri
                )?.let { updatedUris.add(it) }
            }
            finishTaskWithStatus(
                latest.copy(
                    status = DownloadStatus.COMPLETED,
                    speedBytesPerSec = 0L,
                    conversionProgress = 0f,
                    conversionMessage = "Conversion error: ${err.message}",
                    exportedUrisJson = json.encodeToString(updatedUris.toList()),
                    completedAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun normalizeAndLogYtDlpUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val normalized = YtDlpEngine.normalizeYtDlpUrl(trimmed)
        if (normalized != trimmed) {
            runCatching {
                Log.d(YtDlpEngine.LOG_TAG, "Canonicalized yt-dlp URL: $trimmed -> $normalized")
            }
        }
        return normalized
    }

    private suspend fun finishTaskWithStatus(task: DownloadTaskEntity) {
        dao.update(task)
        notifyTaskFinished(task)
    }

    private fun notifyTaskFinished(task: DownloadTaskEntity) {
        runCatching {
            TransferForegroundService.showTaskFinishedNotification(context, task)
        }
    }

    private fun ensureForegroundServiceRunning() {
        val intent = Intent(context, TransferForegroundService::class.java)
        runCatching {
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun moveOrCopyFile(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        if (!source.renameTo(destination)) {
            source.copyTo(destination, overwrite = true)
            source.delete()
        }
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val base = fileName.substringBeforeLast('.', fileName)
        val ext = fileName.substringAfterLast('.', "")
        var candidate = File(dir, fileName)
        var counter = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "${base}_$counter.$ext" else "${base}_$counter"
            candidate = File(dir, nextName)
            counter++
        }
        return candidate
    }

    companion object {
        private const val PROGRESS_DB_FLUSH_INTERVAL_MS = 2000L
        private val RETAINED_STAGING_STATUSES = listOf(
            DownloadStatus.QUEUED,
            DownloadStatus.RESOLVING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.PAUSED,
            DownloadStatus.CONVERTING,
            DownloadStatus.FAILED
        )
        private val FINISHED_STATUSES = listOf(
            DownloadStatus.COMPLETED,
            DownloadStatus.FAILED,
            DownloadStatus.CANCELED
        )
    }
}
