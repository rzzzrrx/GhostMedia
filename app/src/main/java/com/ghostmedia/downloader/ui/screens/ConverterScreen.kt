package com.ghostmedia.downloader.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ghostmedia.downloader.data.db.DownloadTaskEntity
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.DownloadStatus
import com.ghostmedia.downloader.engine.StandaloneConversionState
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.ghostmedia.downloader.ui.ConverterScreenState
import com.ghostmedia.downloader.ui.theme.EmeraldAccent
import com.ghostmedia.downloader.ui.theme.RoseError
import com.ghostmedia.downloader.ui.theme.VioletAccent
import com.ghostmedia.downloader.util.MediaStoreHelper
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
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onPickUri(uri)
    }

    val downloadedVideos = downloadedTasks.filter {
        it.status == DownloadStatus.COMPLETED &&
            it.outputFilePath.isNotBlank() &&
            File(it.outputFilePath).exists() &&
            LinkResolver.isLikelyVideoFile(it.fileName, it.mimeType)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "FFmpeg Studio",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = "Extract or transcode audio tracks offline from any Mega, GoFile, or local video file.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedButton(
            onClick = { filePicker.launch(arrayOf("video/*", "audio/*")) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.FolderOpen, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Pick Video / Media From Storage")
        }

        if (downloadedVideos.isNotEmpty()) {
            Text(
                text = "Recent Downloaded Videos",
                style = MaterialTheme.typography.labelLarge
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                downloadedVideos.take(6).forEach { task ->
                    FilterChip(
                        selected = converterState.selectedFilePath == task.outputFilePath,
                        onClick = { onPickExistingFile(task.outputFilePath, task.fileName) },
                        label = { Text(task.fileName, maxLines = 1) }
                    )
                }
            }
        }

        if (converterState.isProbing) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Inspecting streams with FFprobe...", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (converterState.selectedFileName != null) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.AudioFile, null, tint = VioletAccent)
                        Text(
                            text = converterState.selectedFileName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    converterState.probeInfo?.let { info ->
                        val durSec = info.durationMs / 1000L
                        Text(
                            text = "Duration: ${durSec / 60}m ${durSec % 60}s • Video: ${info.videoCodec ?: "none"} • Audio: ${info.audioCodec ?: "none"} (${info.audioSampleRate ?: 0} Hz)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Text("Output Format", style = MaterialTheme.typography.labelLarge)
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Delete source file after conversion", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = converterState.deleteOriginal,
                onCheckedChange = onDeleteOriginalChange
            )
        }

        Button(
            onClick = onStartConversion,
            enabled = converterState.selectedFilePath != null && !conversionProgress.isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Transform, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (conversionProgress.isRunning) "Converting..." else "Convert Video to Audio")
        }

        if (conversionProgress.isRunning || conversionProgress.outputFilePath != null || conversionProgress.error != null) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (conversionProgress.isRunning) {
                        LinearProgressIndicator(
                            progress = { conversionProgress.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        text = conversionProgress.error ?: conversionProgress.statusText,
                        color = when {
                            conversionProgress.error != null -> RoseError
                            conversionProgress.outputFilePath != null -> EmeraldAccent
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    conversionProgress.outputFilePath?.let { outPath ->
                        val outFile = File(outPath)
                        if (outFile.exists()) {
                            OutlinedButton(
                                onClick = {
                                    val mime = LinkResolver.guessMimeFromFileName(outFile.name) ?: converterState.format.mimeType
                                    MediaStoreHelper.openFileWithExternalApp(
                                        context,
                                        outFile,
                                        mime
                                    )
                                }
                            ) {
                                Icon(Icons.Default.PlayArrow, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Play Converted Audio")
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(48.dp))
    }
}
