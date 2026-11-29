package com.ghostmedia.downloader.ui.components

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.unit.dp
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.StreamQualityOption
import com.ghostmedia.downloader.ui.AddDialogState
import com.ghostmedia.downloader.util.MediaStoreHelper

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AddDownloadDialog(
    state: AddDialogState,
    onDismiss: () -> Unit,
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
    onStartNow: () -> Unit,
    onQueuePaused: () -> Unit
) {
    if (!state.isVisible) return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("1DM / Ghost Download Grabber") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    label = { Text("URL (Direct, Mega, GoFile, HLS/DASH, FTP, YT/Bilibili)") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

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
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(
                                    "${first.sourceType.name} • ${MediaStoreHelper.formatBytes(first.totalBytes)}"
                                )
                            }
                        )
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
                    label = { Text("File name (optional override)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (state.url.contains("gofile.io", ignoreCase = true)) {
                    OutlinedTextField(
                        value = state.password,
                        onValueChange = onPasswordChange,
                        label = { Text("GoFile Password (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                val qualities = state.resolvedItems.firstOrNull()?.availableQualities.orEmpty()
                if (qualities.isNotEmpty()) {
                    Text("Stream Quality", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        qualities.forEach { q ->
                            FilterChip(
                                selected = state.selectedQuality?.id == q.id,
                                onClick = { onQualityChange(q) },
                                label = { Text(q.label) }
                            )
                        }
                    }
                }

                val isVideoSite = state.url.contains("youtube.com", ignoreCase = true) ||
                    state.url.contains("youtu.be", ignoreCase = true) ||
                    state.url.contains("bilibili.com", ignoreCase = true) ||
                    state.url.contains("b23.tv", ignoreCase = true)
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

                Column {
                    Text(
                        text = "Connections (Threads): ${state.threadCount}",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = state.threadCount.toFloat(),
                        onValueChange = { onThreadsChange(it.toInt()) },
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
                    enabled = state.url.isNotBlank()
                ) {
                    Text("Queue")
                }
                Button(
                    onClick = onStartNow,
                    enabled = state.url.isNotBlank()
                ) {
                    Text("Start")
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
