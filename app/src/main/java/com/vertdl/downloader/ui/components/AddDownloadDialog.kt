package com.vertdl.downloader.ui.components

import androidx.compose.foundation.clickable
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.ProxyType
import com.vertdl.downloader.data.model.SourceType
import com.vertdl.downloader.data.model.StreamQualityOption
import com.vertdl.downloader.data.model.TaskProxyMode
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.ui.AddDialogState
import com.vertdl.downloader.util.BatchUrlParser
import com.vertdl.downloader.util.MediaStoreHelper

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddDownloadDialog(
    state: AddDialogState,
    onDismiss: () -> Unit,
    onBatchModeChange: (Boolean) -> Unit = {},
    onBatchTextChange: (String) -> Unit = {},
    onToggleBatchItem: (String) -> Unit = {},
    onPasteFromClipboard: (String?) -> Unit = {},
    onUrlChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onFileNameChange: (String) -> Unit,
    onProbe: () -> Unit,
    onThreadsChange: (Int) -> Unit,
    onAutoConvertChange: (Boolean) -> Unit,
    onFormatChange: (AudioFormat) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onDeleteOriginalChange: (Boolean) -> Unit,
    onQualityChange: (StreamQualityOption) -> Unit = {},
    onSubtitlesChange: (Boolean) -> Unit = {},
    onPlaylistChange: (Boolean) -> Unit = {},
    onLiveDurationChange: (String) -> Unit = {},
    onExpectedHashChange: (String) -> Unit = {},
    onHashAlgorithmChange: (String) -> Unit = {},
    onProxyModeChange: (TaskProxyMode) -> Unit = {},
    onCustomProxyTypeChange: (ProxyType) -> Unit = {},
    onCustomProxyHostChange: (String) -> Unit = {},
    onCustomProxyPortChange: (String) -> Unit = {},
    onCustomProxyUsernameChange: (String) -> Unit = {},
    onCustomProxyPasswordChange: (String) -> Unit = {},
    onAutoDetectProxy: () -> Unit = {},
    onFolderChange: (String?) -> Unit = {},
    onStartNow: () -> Unit,
    onQueuePaused: () -> Unit
) {
    if (!state.isVisible) return

    val context = androidx.compose.ui.platform.LocalContext.current
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            onFolderChange(uri.toString())
        }
    }

    val clipboardManager = LocalClipboardManager.current
    val selectedBatchCount = state.selectedBatchUrls.size
    val canSubmit = if (state.isBatchMode) {
        selectedBatchCount > 0
    } else {
        state.url.isNotBlank()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text("Add Download", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = !state.isBatchMode,
                            onClick = { onBatchModeChange(false) },
                            label = { Text("Single") }
                        )
                        FilterChip(
                            selected = state.isBatchMode,
                            onClick = { onBatchModeChange(true) },
                            label = { Text("Batch") }
                        )
                    }
                    AssistChip(
                        onClick = {
                            val clip = clipboardManager.getText()?.text
                            onPasteFromClipboard(clip)
                        },
                        leadingIcon = {
                            Icon(Icons.Default.ContentPaste, null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("Paste") }
                    )
                }

                if (state.isBatchMode) {
                    OutlinedTextField(
                        value = state.batchUrlsText,
                        onValueChange = onBatchTextChange,
                        label = { Text("Batch URLs (one per line or mixed text)") },
                        singleLine = false,
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Detected ${state.parsedBatchItems.size} link(s) • $selectedBatchCount selected",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    state.parsedBatchItems.forEach { item ->
                        val isSelected = item.url !in state.excludedBatchUrls
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleBatchItem(item.url) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = { onToggleBatchItem(item.url) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${item.sourceType.name} • ${item.suggestedFileName}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.url,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                } else {
                    val isVideoSite = LinkResolver.isYtDlpUrl(state.url) ||
                        state.resolvedItems.firstOrNull()?.sourceType == SourceType.YTDLP
                    val detectedPlatform = LinkResolver.detectVideoPlatformLabel(state.url)

                    OutlinedTextField(
                        value = state.url,
                        onValueChange = { rawInput ->
                            onUrlChange(BatchUrlParser.extractShareUrlOrKeep(rawInput))
                        },
                        label = { Text("URL (YT/Shorts, TikTok, IG, FB, Bilibili, Mega, Direct)") },
                        singleLine = false,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (isVideoSite) {
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(
                                    if (detectedPlatform != null) {
                                        "$detectedPlatform • yt-dlp fast grab"
                                    } else {
                                        "yt-dlp • Single-pass resolve & download"
                                    }
                                )
                            }
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = onProbe,
                                enabled = !state.isProbing && state.url.isNotBlank()
                            ) {
                                if (state.isProbing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(if (state.isProbing) "Resolving..." else "Fetch File Info")
                            }

                            if (state.resolvedItems.isNotEmpty()) {
                                val first = state.resolvedItems.first()
                                val displayBytes = state.selectedQuality?.estimatedSizeBytes?.takeIf { it > 0L }
                                    ?: first.totalBytes
                                AssistChip(
                                    onClick = {},
                                    label = {
                                        Text(
                                            "${first.sourceType.name} • ${MediaStoreHelper.formatBytes(displayBytes)}"
                                        )
                                    }
                                )
                            }
                        }
                    }

                    if (state.probeError != null) {
                        Text(
                            text = state.probeError,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    if (state.resolvedItems.size > 1) {
                        Text(
                            text = "Detected ${state.resolvedItems.size} files in folder — all will be queued.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    OutlinedTextField(
                        value = state.editableFileName,
                        onValueChange = onFileNameChange,
                        label = {
                            Text(
                                if (isVideoSite) {
                                    "File name (optional override — auto from video title)"
                                } else {
                                    "File name (optional override)"
                                }
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    val folderLabel = MediaStoreHelper.formatFolderUriForDisplay(state.customFolderUri)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Save to",
                                style = MaterialTheme.typography.labelMedium
                            )
                            Text(
                                text = folderLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (state.customFolderUri != null) {
                                TextButton(onClick = { onFolderChange(null) }) {
                                    Text("Reset")
                                }
                            }
                            OutlinedButton(onClick = { folderPickerLauncher.launch(null) }) {
                                Text("Choose")
                            }
                        }
                    }

                    if (state.url.contains("gofile.io", ignoreCase = true)) {
                        OutlinedTextField(
                            value = state.password,
                            onValueChange = onPasswordChange,
                            label = { Text("GoFile Password (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    val qualities = if (isVideoSite) {
                        YtDlpEngine.defaultQualityPresets()
                    } else {
                        state.resolvedItems.firstOrNull()?.availableQualities.orEmpty()
                    }
                    if (qualities.isNotEmpty()) {
                        Text(
                            text = if (isVideoSite) "Quality Preset (yt-dlp)" else "Stream Quality",
                            style = MaterialTheme.typography.labelMedium
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            qualities.forEach { q ->
                                FilterChip(
                                    selected = (state.selectedQuality?.id ?: qualities.first().id) == q.id,
                                    onClick = { onQualityChange(q) },
                                    label = { Text(q.label) }
                                )
                            }
                        }
                    }

                    if (isVideoSite) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Download subtitles (optional)", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = state.downloadSubtitles, onCheckedChange = onSubtitlesChange)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Download full playlist (optional)", style = MaterialTheme.typography.bodySmall)
                            Switch(checked = state.downloadPlaylist, onCheckedChange = onPlaylistChange)
                        }
                    }

                    val isHls = state.url.substringBefore('?').lowercase().endsWith(".m3u8") ||
                        state.resolvedItems.firstOrNull()?.isLiveStream == true
                    if (isHls) {
                        OutlinedTextField(
                            value = state.liveDurationLimitMinutes,
                            onValueChange = onLiveDurationChange,
                            label = { Text("Live M3U8 duration limit (minutes, optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    OutlinedTextField(
                        value = state.expectedHash,
                        onValueChange = onExpectedHashChange,
                        label = { Text("Expected Hash MD5/SHA1/SHA256 (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (state.expectedHash.isNotBlank()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("AUTO", "MD5", "SHA1", "SHA256").forEach { alg ->
                                FilterChip(
                                    selected = state.hashAlgorithm == alg,
                                    onClick = { onHashAlgorithmChange(alg) },
                                    label = { Text(alg) }
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Proxy (Per-Task)", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TaskProxyMode.entries.forEach { mode ->
                            FilterChip(
                                selected = state.proxyMode == mode,
                                onClick = { onProxyModeChange(mode) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                    if (state.proxyMode == TaskProxyMode.CUSTOM) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            listOf(ProxyType.SOCKS5, ProxyType.HTTP, ProxyType.HTTPS, ProxyType.AUTO).forEach { pType ->
                                FilterChip(
                                    selected = state.customProxyType == pType,
                                    onClick = { onCustomProxyTypeChange(pType) },
                                    label = { Text(pType.label) }
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = onAutoDetectProxy,
                            enabled = !state.isDetectingProxy
                        ) {
                            if (state.isDetectingProxy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(if (state.isDetectingProxy) "Detecting..." else "Auto-Detect Proxy")
                        }
                        if (!state.proxyAutoDetectNote.isNullOrBlank()) {
                            Text(
                                text = state.proxyAutoDetectNote,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.customProxyType != ProxyType.AUTO && state.customProxyType != ProxyType.NONE) {
                            OutlinedTextField(
                                value = state.customProxyHost,
                                onValueChange = onCustomProxyHostChange,
                                label = { Text("Proxy host or URI") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = state.customProxyPort,
                                onValueChange = onCustomProxyPortChange,
                                label = { Text("Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = state.customProxyUsername,
                                    onValueChange = onCustomProxyUsernameChange,
                                    label = { Text("User") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = state.customProxyPassword,
                                    onValueChange = onCustomProxyPasswordChange,
                                    label = { Text("Pass") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                val isYtDlpInput = !state.isBatchMode && (
                    LinkResolver.isYtDlpUrl(state.url) ||
                        state.resolvedItems.firstOrNull()?.sourceType == SourceType.YTDLP
                    )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isYtDlpInput) {
                                if (state.threadCount <= 0) {
                                    "Concurrent Fragments: Auto (4)"
                                } else {
                                    "Concurrent Fragments: ${state.threadCount}"
                                }
                            } else if (state.threadCount <= 0) {
                                "Connections (Threads): Auto"
                            } else {
                                "Connections (Threads): ${state.threadCount}"
                            },
                            style = MaterialTheme.typography.labelLarge
                        )
                        FilterChip(
                            selected = state.threadCount <= 0,
                            onClick = { onThreadsChange(0) },
                            label = { Text("Auto") }
                        )
                    }
                    Text(
                        text = if (isYtDlpInput) {
                            "Uses yt-dlp fast path / --concurrent-fragments for video sites"
                        } else if (state.threadCount <= 0) {
                            "Probes host & bandwidth; adjusts threads automatically"
                        } else {
                            "Manual override (tap Auto to restore automatic scaling)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = (if (state.threadCount <= 0) 4 else state.threadCount).toFloat(),
                        onValueChange = { onThreadsChange(it.toInt().coerceIn(1, 16)) },
                        valueRange = 1f..16f,
                        steps = 14
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-convert video to audio",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Runs built-in FFmpeg right after download",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.autoConvert,
                        onCheckedChange = onAutoConvertChange
                    )
                }

                if (state.autoConvert) {
                    Text("Target Format", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AudioFormat.entries.forEach { fmt ->
                            FilterChip(
                                selected = state.audioFormat == fmt,
                                onClick = { onFormatChange(fmt) },
                                label = { Text(fmt.name) }
                            )
                        }
                    }

                    if (state.audioFormat.supportsBitrate) {
                        Text("Audio Bitrate", style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(128, 192, 256, 320).forEach { kbps ->
                                FilterChip(
                                    selected = state.bitrateKbps == kbps,
                                    onClick = { onBitrateChange(kbps) },
                                    label = { Text("${kbps}k") }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Delete video after conversion",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Switch(
                            checked = state.deleteVideoAfterConvert,
                            onCheckedChange = onDeleteOriginalChange
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = onQueuePaused,
                    enabled = canSubmit
                ) {
                    Text(if (state.isBatchMode) "Queue ($selectedBatchCount)" else "Queue")
                }
                Button(
                    onClick = onStartNow,
                    enabled = canSubmit,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (state.isBatchMode) "Start ($selectedBatchCount)" else "Start")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
