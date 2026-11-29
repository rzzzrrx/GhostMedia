package com.ghostmedia.downloader.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ghostmedia.downloader.data.db.DownloadTaskEntity
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.DownloadStatus
import com.ghostmedia.downloader.data.model.ProtocolDownloadConfig
import com.ghostmedia.downloader.data.model.TaskProxyMode
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.ghostmedia.downloader.ui.components.ChunkDetailsGrid
import com.ghostmedia.downloader.ui.components.ChunkProgressBar
import com.ghostmedia.downloader.ui.theme.CyanAccent
import com.ghostmedia.downloader.ui.theme.EmeraldAccent
import com.ghostmedia.downloader.ui.theme.RoseError
import com.ghostmedia.downloader.ui.theme.VioletAccent
import com.ghostmedia.downloader.util.ClipboardDetectionResult
import com.ghostmedia.downloader.util.MediaStoreHelper
import kotlinx.serialization.json.Json
import java.io.File

private enum class DownloadFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    COMPLETED("Completed")
}

@Composable
fun DownloadsScreen(
    tasks: List<DownloadTaskEntity>,
    clipboardDetection: ClipboardDetectionResult? = null,
    onAcceptClipboard: () -> Unit = {},
    onDismissClipboard: () -> Unit = {},
    onOpenBatchAdd: () -> Unit = {},
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onUpdateLink: (taskId: String, newUrl: String, headersText: String, password: String?) -> Unit,
    onDelete: (String) -> Unit,
    onClearFinished: () -> Unit,
    onConvertNow: (taskId: String, format: AudioFormat, bitrateKbps: Int, deleteVideo: Boolean) -> Unit
) {
    var filter by remember { mutableStateOf(DownloadFilter.ALL) }
    var convertModalTask by remember { mutableStateOf<DownloadTaskEntity?>(null) }
    var updateLinkModalTask by remember { mutableStateOf<DownloadTaskEntity?>(null) }

    val filtered = remember(tasks, filter) {
        when (filter) {
            DownloadFilter.ALL -> tasks
            DownloadFilter.ACTIVE -> tasks.filter {
                it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.RESOLVING ||
                    it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.PAUSED ||
                    it.status == DownloadStatus.CONVERTING
            }
            DownloadFilter.COMPLETED -> tasks.filter { it.status == DownloadStatus.COMPLETED }
        }
    }

    val totalSpeed = tasks.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBytesPerSec }
    val activeCount = tasks.count {
        it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.CONVERTING
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Live speed header + filters
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DownloadFilter.entries.forEach { item ->
                    FilterChip(
                        selected = filter == item,
                        onClick = { filter = item },
                        label = { Text(item.label) }
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onOpenBatchAdd) {
                    Icon(Icons.Default.PlaylistAdd, contentDescription = "Batch Add URLs")
                }
                if (tasks.any { it.status == DownloadStatus.COMPLETED || it.status == DownloadStatus.FAILED }) {
                    TextButton(onClick = onClearFinished) {
                        Text("Clear")
                    }
                }
            }
        }

        if (clipboardDetection != null) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.ContentPaste,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = if (clipboardDetection.isBatch) {
                                "${clipboardDetection.urls.size} download links in clipboard"
                            } else {
                                "Download link detected in clipboard"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    Text(
                        text = clipboardDetection.primaryUrl,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = onDismissClipboard) {
                            Text("Dismiss")
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = onAcceptClipboard) {
                            Text(if (clipboardDetection.isBatch) "Batch Add (${clipboardDetection.urls.size})" else "Grab")
                        }
                    }
                }
            }
        }

        if (activeCount > 0 || totalSpeed > 0L) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$activeCount active transfer(s)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = MediaStoreHelper.formatSpeed(totalSpeed),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = CyanAccent
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                    )
                    Text(
                        text = "No downloads yet",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Tap + to grab a Mega.nz, GoFile.io, or direct media URL with multi-thread acceleration & FFmpeg audio conversion.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { it.id }) { task ->
                    DownloadTaskCard(
                        task = task,
                        onPause = { onPause(task.id) },
                        onResume = { onResume(task.id) },
                        onOpenUpdateLinkModal = { updateLinkModalTask = task },
                        onDelete = { onDelete(task.id) },
                        onOpenConvertModal = { convertModalTask = task }
                    )
                }
                item { Spacer(Modifier.height(72.dp)) }
            }
        }
    }

    convertModalTask?.let { target ->
        QuickConvertDialog(
            task = target,
            onDismiss = { convertModalTask = null },
            onConvert = { format, bitrate, deleteVideo ->
                onConvertNow(target.id, format, bitrate, deleteVideo)
                convertModalTask = null
            }
        )
    }

    updateLinkModalTask?.let { target ->
        UpdateLinkDialog(
            task = target,
            onDismiss = { updateLinkModalTask = null },
            onSubmit = { newUrl, headersText, password ->
                onUpdateLink(target.id, newUrl, headersText, password)
                updateLinkModalTask = null
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadTaskCard(
    task: DownloadTaskEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onOpenUpdateLinkModal: () -> Unit,
    onDelete: () -> Unit,
    onOpenConvertModal: () -> Unit
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }

    val chunks = remember(task.chunksJson) {
        runCatching { Json.decodeFromString<List<ChunkSegment>>(task.chunksJson) }
            .getOrDefault(emptyList())
    }
    val protocolConfig = remember(task.protocolMetadataJson) {
        runCatching {
            Json { ignoreUnknownKeys = true }
                .decodeFromString<ProtocolDownloadConfig>(task.protocolMetadataJson)
        }.getOrDefault(ProtocolDownloadConfig())
    }

    val fraction = if (task.totalBytes > 0L) {
        (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = task.sourceType.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        if (task.supportsRange) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = if (task.threadCount <= 0) "AUTO" else "${task.threadCount}T",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        val proxyBadge = when (protocolConfig.proxyMode) {
                            TaskProxyMode.DIRECT -> "DIRECT"
                            TaskProxyMode.CUSTOM -> protocolConfig.customProxy?.type?.label ?: "PROXY"
                            TaskProxyMode.USE_GLOBAL -> null
                        }
                        if (proxyBadge != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = proxyBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = task.status.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = when (task.status) {
                                DownloadStatus.COMPLETED -> EmeraldAccent
                                DownloadStatus.FAILED -> RoseError
                                DownloadStatus.CONVERTING -> VioletAccent
                                DownloadStatus.DOWNLOADING -> CyanAccent
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = task.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (task.status) {
                        DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED, DownloadStatus.RESOLVING -> {
                            IconButton(onClick = onPause) {
                                Icon(Icons.Default.Pause, contentDescription = "Pause")
                            }
                        }
                        DownloadStatus.PAUSED, DownloadStatus.FAILED -> {
                            IconButton(onClick = onResume) {
                                Icon(
                                    imageVector = if (task.status == DownloadStatus.FAILED) Icons.Default.Refresh else Icons.Default.PlayArrow,
                                    contentDescription = "Resume"
                                )
                            }
                        }
                        else -> {}
                    }
                    IconButton(onClick = { expanded = !expanded }) {
                        Icon(
                            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = "Details"
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // IDM / Ghost-Downloader-3 segmented progress bar
            ChunkProgressBar(
                chunks = chunks,
                totalBytes = task.totalBytes,
                fallbackFraction = fraction
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val pctText = if (task.totalBytes > 0L) "${(fraction * 100).toInt()}%" else "..."
                Text(
                    text = "${MediaStoreHelper.formatBytes(task.downloadedBytes)} / ${MediaStoreHelper.formatBytes(task.totalBytes)} ($pctText)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (task.status == DownloadStatus.DOWNLOADING) {
                    val eta = MediaStoreHelper.formatEta(task.downloadedBytes, task.totalBytes, task.speedBytesPerSec)
                    Text(
                        text = "${MediaStoreHelper.formatSpeed(task.speedBytesPerSec)} • ETA $eta",
                        style = MaterialTheme.typography.bodySmall,
                        color = CyanAccent
                    )
                }
            }

            // FFmpeg conversion status bar
            if (task.status == DownloadStatus.CONVERTING) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { task.conversionProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = VioletAccent
                    )
                    Text(
                        text = "FFmpeg: ${task.conversionMessage ?: "Converting to ${task.audioFormat.name}..."}",
                        style = MaterialTheme.typography.labelSmall,
                        color = VioletAccent
                    )
                }
            }

            if (!task.errorMessage.isNullOrBlank()) {
                Surface(
                    color = RoseError.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = task.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = RoseError,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            if (!task.conversionMessage.isNullOrBlank() && task.status == DownloadStatus.COMPLETED) {
                Text(
                    text = task.conversionMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = EmeraldAccent
                )
            }

            if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AssistChip(
                        onClick = onOpenUpdateLinkModal,
                        leadingIcon = {
                            Icon(Icons.Default.Link, null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("Update link") }
                    )
                }
            }

            // Action row when download finished
            if (task.status == DownloadStatus.COMPLETED) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val hasSourceFile = task.outputFilePath.isNotBlank() && File(task.outputFilePath).exists()
                    val hasConvertedAudio = !task.convertedAudioPath.isNullOrBlank() &&
                        File(task.convertedAudioPath).exists()

                    if (hasSourceFile && LinkResolver.isLikelyVideoFile(task.fileName, task.mimeType)) {
                        AssistChip(
                            onClick = onOpenConvertModal,
                            leadingIcon = {
                                Icon(Icons.Default.AudioFile, null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Convert Audio") }
                        )
                    }
                    if (hasConvertedAudio) {
                        AssistChip(
                            onClick = {
                                val f = File(task.convertedAudioPath!!)
                                val mime = LinkResolver.guessMimeFromFileName(f.name) ?: task.audioFormat.mimeType
                                MediaStoreHelper.openFileWithExternalApp(context, f, mime)
                            },
                            leadingIcon = {
                                Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Play Audio") }
                        )
                    } else if (hasSourceFile) {
                        AssistChip(
                            onClick = {
                                val f = File(task.outputFilePath)
                                MediaStoreHelper.openFileWithExternalApp(context, f, task.mimeType)
                            },
                            leadingIcon = {
                                Icon(Icons.Default.OpenInNew, null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Open") }
                        )
                    }
                    val folderTarget = when {
                        hasSourceFile -> File(task.outputFilePath)
                        hasConvertedAudio -> File(task.convertedAudioPath!!)
                        else -> null
                    }
                    if (folderTarget != null) {
                        AssistChip(
                            onClick = { MediaStoreHelper.openContainingFolder(context, folderTarget) },
                            leadingIcon = {
                                Icon(Icons.Default.FolderOpen, null, modifier = Modifier.size(16.dp))
                            },
                            label = { Text("Open in Folder") }
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded && chunks.isNotEmpty()) {
                ChunkDetailsGrid(chunks = chunks)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickConvertDialog(
    task: DownloadTaskEntity,
    onDismiss: () -> Unit,
    onConvert: (AudioFormat, Int, Boolean) -> Unit
) {
    var format by remember { mutableStateOf(task.audioFormat) }
    var bitrate by remember { mutableIntStateOf(task.audioBitrateKbps) }
    var deleteVideo by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("FFmpeg Video -> Audio") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = task.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text("Format", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AudioFormat.entries.forEach { fmt ->
                        FilterChip(
                            selected = format == fmt,
                            onClick = { format = fmt },
                            label = { Text(fmt.name) }
                        )
                    }
                }
                if (format.supportsBitrate) {
                    Text("Bitrate", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(128, 192, 256, 320).forEach { kbps ->
                            FilterChip(
                                selected = bitrate == kbps,
                                onClick = { bitrate = kbps },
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
                    Text("Delete original video", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = deleteVideo, onCheckedChange = { deleteVideo = it })
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConvert(format, bitrate, deleteVideo) }) {
                Text("Convert")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun UpdateLinkDialog(
    task: DownloadTaskEntity,
    onDismiss: () -> Unit,
    onSubmit: (newUrl: String, headersText: String, password: String?) -> Unit
) {
    var newUrl by remember { mutableStateOf(task.originalUrl) }
    val initialHeaders = remember(task.headersJson) {
        runCatching {
            Json.decodeFromString<Map<String, String>>(task.headersJson)
                .filterKeys { !it.equals("User-Agent", ignoreCase = true) }
                .entries.joinToString("\n") { "${it.key}: ${it.value}" }
        }.getOrDefault("")
    }
    var headersText by remember { mutableStateOf(initialHeaders) }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update Download Link") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "${task.fileName} (${MediaStoreHelper.formatBytes(task.downloadedBytes)} saved — keeps all downloaded chunks)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = newUrl,
                    onValueChange = { newUrl = it },
                    label = { Text("New URL (Direct, Mega, or GoFile)") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = headersText,
                    onValueChange = { headersText = it },
                    label = { Text("Optional headers (Key: Value per line)") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                if (newUrl.contains("gofile.io", ignoreCase = true)) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("GoFile Password (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(newUrl, headersText, password.takeIf { it.isNotBlank() }) },
                enabled = newUrl.isNotBlank()
            ) {
                Text("Update & Resume")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
