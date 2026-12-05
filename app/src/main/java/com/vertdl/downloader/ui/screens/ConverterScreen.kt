package com.vertdl.downloader.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vertdl.downloader.data.db.DownloadTaskEntity
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.DownloadStatus
import com.vertdl.downloader.engine.StandaloneConversionState
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.ui.ConverterScreenState
import com.vertdl.downloader.ui.theme.LocalVertDlColors
import com.vertdl.downloader.util.MediaStoreHelper
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConverterScreen(
    converterState: ConverterScreenState,
    conversionProgress: StandaloneConversionState,
    downloadedTasks: List<DownloadTaskEntity>,
    onPickUri: (Uri) -> Unit,
    onPickExistingFile: (path: String, name: String) -> Unit,
    onFormatChange: (AudioFormat) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onDeleteOriginalChange: (Boolean) -> Unit,
    onStartConversion: () -> Unit
) {
    val context = LocalContext.current
    val vertColors = LocalVertDlColors.current
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onPickUri(uri)
    }

    val downloadedVideos = downloadedTasks.filter { task ->
        task.status == DownloadStatus.COMPLETED &&
            LinkResolver.isLikelyVideoFile(task.fileName, task.mimeType) &&
            ((task.outputFilePath.isNotBlank() && File(task.outputFilePath).exists()) ||
                MediaStoreHelper.parseExportedUris(task.exportedUrisJson).isNotEmpty())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Calm Header
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(
                        text = "Audio Converter",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Offline FFmpeg extraction & transcoding",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                HorizontalDivider(color = vertColors.cardBorder, thickness = 1.dp)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Source Picker Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, vertColors.cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Source Media",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )

                    OutlinedButton(
                        onClick = { filePicker.launch(arrayOf("video/*", "audio/*")) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Pick Video or Audio File")
                    }

                    if (downloadedVideos.isNotEmpty()) {
                        Text(
                            text = "Recent Downloaded Videos",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            downloadedVideos.take(6).forEach { task ->
                                val hasDirectPath = task.outputFilePath.isNotBlank() && File(task.outputFilePath).exists()
                                val firstUri = MediaStoreHelper.parseExportedUris(task.exportedUrisJson).firstOrNull()
                                FilterChip(
                                    selected = (hasDirectPath && converterState.selectedFilePath == task.outputFilePath) ||
                                        converterState.selectedFileName == task.fileName,
                                    onClick = {
                                        if (hasDirectPath) {
                                            onPickExistingFile(task.outputFilePath, task.fileName)
                                        } else if (firstUri != null) {
                                            onPickUri(Uri.parse(firstUri))
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = task.fileName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                )
                            }
                        }
                    }

                    if (converterState.isProbing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(
                                text = "Inspecting streams with FFprobe...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (converterState.selectedFileName != null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AudioFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = converterState.selectedFileName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                converterState.probeInfo?.let { info ->
                                    val durSec = info.durationMs / 1000L
                                    Text(
                                        text = "${durSec / 60}m ${durSec % 60}s • video: ${info.videoCodec ?: "none"} • audio: ${info.audioCodec ?: "none"} (${info.audioSampleRate ?: 0} Hz)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Format & Bitrate Card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, vertColors.cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Output Settings",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )

                    Text("Format", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AudioFormat.entries.forEach { fmt ->
                            FilterChip(
                                selected = converterState.format == fmt,
                                onClick = { onFormatChange(fmt) },
                                label = { Text(fmt.label) }
                            )
                        }
                    }

                    if (converterState.format.supportsBitrate) {
                        Text("Bitrate", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(96, 128, 192, 256, 320).forEach { kbps ->
                                FilterChip(
                                    selected = converterState.bitrateKbps == kbps,
                                    onClick = { onBitrateChange(kbps) },
                                    label = { Text("${kbps} kbps") }
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = vertColors.cardBorder, thickness = 1.dp)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Delete source file after conversion",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = converterState.deleteOriginal,
                            onCheckedChange = onDeleteOriginalChange
                        )
                    }

                    Button(
                        onClick = onStartConversion,
                        enabled = converterState.selectedFilePath != null && !conversionProgress.isRunning,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(Icons.Default.Transform, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (conversionProgress.isRunning) "Converting..." else "Convert to Audio")
                    }
                }
            }

            // Progress / Result Card
            if (conversionProgress.isRunning || conversionProgress.outputFilePath != null || conversionProgress.error != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, vertColors.cardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (conversionProgress.isRunning) {
                            LinearProgressIndicator(
                                progress = { conversionProgress.progress.coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape),
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                            )
                        }
                        Text(
                            text = conversionProgress.error ?: conversionProgress.statusText,
                            color = when {
                                conversionProgress.error != null -> MaterialTheme.colorScheme.error
                                conversionProgress.outputFilePath != null -> vertColors.success
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                        conversionProgress.outputFilePath?.let { outPath ->
                            val isContentUri = outPath.startsWith("content://", ignoreCase = true)
                            val outFile = if (isContentUri) null else File(outPath)
                            if (isContentUri || (outFile != null && outFile.exists())) {
                                OutlinedButton(
                                    onClick = {
                                        val mime = outFile?.name?.let { LinkResolver.guessMimeFromFileName(it) }
                                            ?: converterState.format.mimeType
                                        MediaStoreHelper.openPathOrUri(context, outPath, mime)
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Play Converted Audio")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}
