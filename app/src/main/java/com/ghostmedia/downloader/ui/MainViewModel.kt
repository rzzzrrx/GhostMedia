package com.ghostmedia.downloader.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ghostmedia.downloader.GhostMediaApp
import com.ghostmedia.downloader.data.db.DownloadTaskEntity
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.MediaProbeInfo
import com.ghostmedia.downloader.data.model.ProtocolDownloadConfig
import com.ghostmedia.downloader.data.model.StreamQualityOption
import com.ghostmedia.downloader.data.settings.AppSettings
import com.ghostmedia.downloader.engine.EnqueueOptions
import com.ghostmedia.downloader.engine.StandaloneConversionState
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.ghostmedia.downloader.engine.resolver.ResolvedMedia
import com.ghostmedia.downloader.util.MediaStoreHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SniffedLink(
    val url: String,
    val fileName: String,
    val mimeType: String?,
    val headers: Map<String, String> = emptyMap(),
    val capturedAt: Long = System.currentTimeMillis()
)

data class AddDialogState(
    val isVisible: Boolean = false,
    val url: String = "",
    val password: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val isProbing: Boolean = false,
    val probeError: String? = null,
    val resolvedItems: List<ResolvedMedia> = emptyList(),
    val editableFileName: String = "",
    val threadCount: Int = 8,
    val autoConvert: Boolean = true,
    val audioFormat: AudioFormat = AudioFormat.COPY,
    val bitrateKbps: Int = 192,
    val deleteVideoAfterConvert: Boolean = false,
    val selectedQuality: StreamQualityOption? = null,
    val downloadSubtitles: Boolean = false,
    val downloadPlaylist: Boolean = false,
    val liveDurationLimitMinutes: String = "",
    val expectedHash: String = "",
    val hashAlgorithm: String = "AUTO"
)

data class ConverterScreenState(
    val selectedFilePath: String? = null,
    val selectedFileName: String? = null,
    val isProbing: Boolean = false,
    val probeInfo: MediaProbeInfo? = null,
    val format: AudioFormat = AudioFormat.COPY,
    val bitrateKbps: Int = 192,
    val deleteOriginal: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as GhostMediaApp
    private val orchestrator = app.orchestrator
    private val settingsRepo = app.settingsRepository

    val downloads: StateFlow<List<DownloadTaskEntity>> = orchestrator.downloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val settings: StateFlow<AppSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val standaloneConversion: StateFlow<StandaloneConversionState> = orchestrator.standaloneConversion

    private val _addDialog = MutableStateFlow(AddDialogState())
    val addDialog: StateFlow<AddDialogState> = _addDialog.asStateFlow()

    private val _sniffedLinks = MutableStateFlow<List<SniffedLink>>(emptyList())
    val sniffedLinks: StateFlow<List<SniffedLink>> = _sniffedLinks.asStateFlow()

    private val _converterState = MutableStateFlow(ConverterScreenState())
    val converterState: StateFlow<ConverterScreenState> = _converterState.asStateFlow()

    fun openAddDialog(
        initialUrl: String = "",
        headers: Map<String, String> = emptyMap(),
        autoProbe: Boolean = false
    ) {
        val currentSettings = settings.value
        _addDialog.value = AddDialogState(
            isVisible = true,
            url = initialUrl,
            customHeaders = headers,
            threadCount = currentSettings.defaultThreads,
            autoConvert = currentSettings.defaultAutoConvert,
            audioFormat = currentSettings.defaultAudioFormat,
            bitrateKbps = currentSettings.defaultAudioBitrateKbps,
            deleteVideoAfterConvert = currentSettings.deleteVideoAfterConvert
        )
        if (autoProbe && initialUrl.isNotBlank()) {
            probeCurrentUrl()
        }
    }

    fun closeAddDialog() {
        _addDialog.value = _addDialog.value.copy(isVisible = false)
    }

    fun updateDialogUrl(url: String) {
        _addDialog.value = _addDialog.value.copy(url = url, probeError = null)
    }

    fun updateDialogPassword(password: String) {
        _addDialog.value = _addDialog.value.copy(password = password)
    }

    fun updateDialogFileName(name: String) {
        _addDialog.value = _addDialog.value.copy(editableFileName = name)
    }

    fun updateDialogThreads(threads: Int) {
        _addDialog.value = _addDialog.value.copy(threadCount = threads.coerceIn(1, 16))
    }

    fun updateDialogAutoConvert(enabled: Boolean) {
        _addDialog.value = _addDialog.value.copy(autoConvert = enabled)
    }

    fun updateDialogAudioFormat(format: AudioFormat) {
        _addDialog.value = _addDialog.value.copy(audioFormat = format)
    }

    fun updateDialogBitrate(kbps: Int) {
        _addDialog.value = _addDialog.value.copy(bitrateKbps = kbps)
    }

    fun updateDialogDeleteOriginal(enabled: Boolean) {
        _addDialog.value = _addDialog.value.copy(deleteVideoAfterConvert = enabled)
    }

    fun updateDialogQuality(option: StreamQualityOption) {
        _addDialog.value = _addDialog.value.copy(selectedQuality = option)
    }

    fun updateDialogSubtitles(enabled: Boolean) {
        _addDialog.value = _addDialog.value.copy(downloadSubtitles = enabled)
    }

    fun updateDialogPlaylist(enabled: Boolean) {
        _addDialog.value = _addDialog.value.copy(downloadPlaylist = enabled)
    }

    fun updateDialogLiveDurationMinutes(minutes: String) {
        _addDialog.value = _addDialog.value.copy(liveDurationLimitMinutes = minutes.filter { it.isDigit() })
    }

    fun updateDialogExpectedHash(hash: String) {
        _addDialog.value = _addDialog.value.copy(expectedHash = hash)
    }

    fun updateDialogHashAlgorithm(alg: String) {
        _addDialog.value = _addDialog.value.copy(hashAlgorithm = alg)
    }

    fun probeCurrentUrl() {
        val state = _addDialog.value
        if (state.url.isBlank()) return
        viewModelScope.launch {
            _addDialog.value = state.copy(isProbing = true, probeError = null, resolvedItems = emptyList(), selectedQuality = null)
            val result = orchestrator.inspectLink(
                url = state.url.trim(),
                password = state.password.takeIf { it.isNotBlank() },
                includePlaylist = state.downloadPlaylist
            )
            result.onSuccess { items ->
                val first = items.firstOrNull()
                _addDialog.value = _addDialog.value.copy(
                    isProbing = false,
                    resolvedItems = items,
                    editableFileName = first?.fileName ?: _addDialog.value.editableFileName,
                    selectedQuality = first?.availableQualities?.firstOrNull()
                )
            }.onFailure { err ->
                _addDialog.value = _addDialog.value.copy(
                    isProbing = false,
                    probeError = err.message ?: "Failed to inspect link"
                )
            }
        }
    }

    fun submitDownload(startPaused: Boolean) {
        val state = _addDialog.value
        if (state.url.isBlank()) return
        val chosenQuality = state.selectedQuality
        val limitSec = (state.liveDurationLimitMinutes.toLongOrNull() ?: 0L) * 60L
        orchestrator.enqueueFromOptions(
            EnqueueOptions(
                url = state.url.trim(),
                password = state.password.takeIf { it.isNotBlank() },
                customFileName = state.editableFileName.takeIf { it.isNotBlank() },
                customHeaders = state.customHeaders,
                threadCount = state.threadCount,
                startPaused = startPaused,
                autoConvertToAudio = state.autoConvert,
                audioFormat = state.audioFormat,
                audioBitrateKbps = state.bitrateKbps,
                deleteVideoAfterConvert = state.deleteVideoAfterConvert,
                selectedQualityUrl = chosenQuality?.url,
                protocolConfig = ProtocolDownloadConfig(
                    selectedQualityId = chosenQuality?.id,
                    selectedQualityLabel = chosenQuality?.label,
                    selectedAudioUrl = chosenQuality?.audioUrl,
                    downloadSubtitles = state.downloadSubtitles,
                    downloadPlaylist = state.downloadPlaylist,
                    liveDurationLimitSec = limitSec,
                    expectedHash = state.expectedHash.trim().takeIf { it.isNotEmpty() },
                    expectedHashAlgorithm = state.hashAlgorithm
                )
            )
        )
        closeAddDialog()
    }

    fun pauseDownload(id: String) = orchestrator.pauseDownload(id)
    fun resumeDownload(id: String) = orchestrator.resumeDownload(id)
    fun updateTaskLink(id: String, newUrl: String, headersText: String, password: String?) {
        orchestrator.updateTaskLink(
            taskId = id,
            newUrl = newUrl,
            customHeaders = LinkResolver.parseHeadersText(headersText),
            password = password?.takeIf { it.isNotBlank() }
        )
    }
    fun deleteDownload(id: String) = orchestrator.cancelAndDelete(id)
    fun clearFinished() = orchestrator.clearFinished()

    fun convertTaskNow(
        taskId: String,
        format: AudioFormat,
        bitrateKbps: Int,
        deleteVideo: Boolean
    ) = orchestrator.convertTaskToAudio(taskId, format, bitrateKbps, deleteVideo)

    fun recordSniffedLink(link: SniffedLink) {
        _sniffedLinks.update { current ->
            if (current.any { it.url == link.url }) current else listOf(link) + current.take(49)
        }
    }

    fun clearSniffedLinks() {
        _sniffedLinks.value = emptyList()
    }

    // Standalone FFmpeg Studio actions
    fun selectLocalUriForConverter(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _converterState.value = _converterState.value.copy(isProbing = true)
            val cached = MediaStoreHelper.copyUriToTempFile(app, uri)
            if (cached != null) {
                val probe = orchestrator.probeFile(cached.absolutePath)
                _converterState.value = _converterState.value.copy(
                    selectedFilePath = cached.absolutePath,
                    selectedFileName = cached.name,
                    isProbing = false,
                    probeInfo = probe
                )
            } else {
                _converterState.value = _converterState.value.copy(isProbing = false)
            }
        }
    }

    fun selectExistingFileForConverter(path: String, fileName: String) {
        viewModelScope.launch {
            _converterState.value = _converterState.value.copy(
                selectedFilePath = path,
                selectedFileName = fileName,
                isProbing = true
            )
            val probe = orchestrator.probeFile(path)
            _converterState.value = _converterState.value.copy(
                isProbing = false,
                probeInfo = probe
            )
        }
    }

    fun updateConverterFormat(format: AudioFormat) {
        _converterState.value = _converterState.value.copy(format = format)
    }

    fun updateConverterBitrate(kbps: Int) {
        _converterState.value = _converterState.value.copy(bitrateKbps = kbps)
    }

    fun updateConverterDeleteOriginal(enabled: Boolean) {
        _converterState.value = _converterState.value.copy(deleteOriginal = enabled)
    }

    fun startStandaloneConversion() {
        val st = _converterState.value
        val path = st.selectedFilePath ?: return
        orchestrator.startStandaloneConversion(
            inputPath = path,
            format = st.format,
            bitrateKbps = st.bitrateKbps,
            deleteOriginal = st.deleteOriginal,
            knownProbeInfo = st.probeInfo
        )
    }

    // Settings mutations
    fun setDefaultThreads(n: Int) = viewModelScope.launch { settingsRepo.updateThreads(n) }
    fun setMaxConcurrent(n: Int) = viewModelScope.launch { settingsRepo.updateMaxConcurrent(n) }
    fun setDefaultAutoConvert(b: Boolean) = viewModelScope.launch { settingsRepo.updateAutoConvert(b) }
    fun setDefaultAudioFormat(f: AudioFormat) = viewModelScope.launch { settingsRepo.updateAudioFormat(f) }
    fun setDefaultBitrate(kbps: Int) = viewModelScope.launch { settingsRepo.updateAudioBitrate(kbps) }
    fun setDeleteAfterConvert(b: Boolean) = viewModelScope.launch { settingsRepo.updateDeleteAfterConvert(b) }
    fun setSpeedLimitKb(limit: Int) = viewModelScope.launch { settingsRepo.updateSpeedLimitKb(limit) }
}
