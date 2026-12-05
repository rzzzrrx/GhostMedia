package com.vertdl.downloader.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vertdl.downloader.data.db.DownloadTaskEntity
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.ChunkSegment
import com.vertdl.downloader.data.model.DownloadStatus
import com.vertdl.downloader.data.model.SourceType
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.ui.components.ChunkProgressBar
import com.vertdl.downloader.ui.theme.LocalVertDlColors
import com.vertdl.downloader.util.ClipboardDetectionResult
import com.vertdl.downloader.util.MediaStoreHelper
import kotlinx.serialization.json.Json
import java.io.File

private enum class QueueFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    COMPLETED("Done"),
    FAILED("Failed")
}

private val chunkJson = Json { ignoreUnknownKeys = true }

@Composable
fun DownloadsScreen(
    tasks: List<DownloadTaskEntity>,
    isDarkTheme: Boolean = false,
    onToggleTheme: () -> Unit = {},
    clipboardDetection: ClipboardDetectionResult? = null,
    onAcceptClipboard: () -> Unit = {},
    onDismissClipboard: () -> Unit = {},
    onOpenBatchAdd: () -> Unit = {},
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onUpdateLink: (taskId: String, newUrl: String, headersText: String, password: String?) -> Unit,
    onDelete: (taskId: String, deleteFiles: Boolean) -> Unit,
    onClearFinished: () -> Unit,
    onConvertNow: (String, AudioFormat, Int, Boolean) -> Unit
) {
    val context = LocalContext.current
    val vertColors = LocalVertDlColors.current
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf(QueueFilter.ALL) }
    var editingLinkTask by remember { mutableStateOf<DownloadTaskEntity?>(null) }
    var pendingDeleteTask by remember { mutableStateOf<DownloadTaskEntity?>(null) }

    val activeCount = remember(tasks) {
        tasks.count {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.RESOLVING ||
                it.status == DownloadStatus.QUEUED ||
                it.status == DownloadStatus.CONVERTING ||
                it.status == DownloadStatus.PAUSED
        }
    }
    val completedCount = remember(tasks) {
        tasks.count { it.status == DownloadStatus.COMPLETED }
    }
    val failedCount = remember(tasks) {
        tasks.count { it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELED }
    }
    val hasFinished = completedCount > 0 || failedCount > 0

    val filteredTasks = remember(tasks, searchQuery, selectedFilter) {
        tasks
            .filter { task ->
                when (selectedFilter) {
                    QueueFilter.ALL -> true
                    QueueFilter.ACTIVE -> task.status == DownloadStatus.DOWNLOADING ||
                        task.status == DownloadStatus.RESOLVING ||
                        task.status == DownloadStatus.QUEUED ||
                        task.status == DownloadStatus.CONVERTING ||
                        task.status == DownloadStatus.PAUSED
                    QueueFilter.COMPLETED -> task.status == DownloadStatus.COMPLETED
                    QueueFilter.FAILED -> task.status == DownloadStatus.FAILED || task.status == DownloadStatus.CANCELED
                }
            }
            .filter { task ->
                searchQuery.isBlank() || task.fileName.contains(searchQuery.trim(), ignoreCase = true)
            }
    }

    val totalSpeedBytes = remember(tasks) {
        tasks.filter { it.status == DownloadStatus.DOWNLOADING }.sumOf { it.speedBytesPerSec }
    }
    val downloadingNow = remember(tasks) {
        tasks.count {
            it.status == DownloadStatus.DOWNLOADING ||
                it.status == DownloadStatus.RESOLVING ||
                it.status == DownloadStatus.CONVERTING
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Calm Top App Bar (Stitch vert-dl header)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "vert-dl",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val telemetrySubtitle = when {
                                downloadingNow > 0 -> "$downloadingNow active • ${formatSpeedMb(totalSpeedBytes)} MB/s"
                                tasks.isNotEmpty() -> "${tasks.size} item${if (tasks.size == 1) "" else "s"} • idle"
                                else -> "Ready"
                            }
                            Text(
                                text = telemetrySubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (downloadingNow > 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        HeaderIconAction(
                            onClick = onToggleTheme,
                            contentDescription = if (isDarkTheme) "Switch to Day Mode" else "Switch to Night Mode",
                            icon = {
                                Icon(
                                    imageVector = if (isDarkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                                    contentDescription = if (isDarkTheme) "Day mode" else "Night mode",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                        HeaderIconAction(
                            onClick = { MediaStoreHelper.openDefaultVertDlFolder(context) },
                            contentDescription = "Open vert-dl folder",
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.FolderOpen,
                                    contentDescription = "Open vert-dl folder",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                        HeaderIconAction(
                            onClick = onOpenBatchAdd,
                            contentDescription = "Batch add URLs",
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.LibraryAdd,
                                    contentDescription = "Batch add URLs",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                        HeaderIconAction(
                            onClick = {
                                showSearch = !showSearch
                                if (!showSearch) searchQuery = ""
                            },
                            contentDescription = "Search downloads",
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = "Search downloads",
                                    tint = if (showSearch) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                    }
                }
                HorizontalDivider(color = vertColors.cardBorder, thickness = 1.dp)
            }
        }

        // Collapsible Search Bar
        AnimatedVisibility(visible = showSearch) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 12.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, vertColors.cardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.weight(1f),
                            decorationBox = { innerTextField ->
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        text = "Filter by filename...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                innerTextField()
                            }
                        )
                        if (searchQuery.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear search",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable { searchQuery = "" }
                            )
                        }
                    }
                }
            }
        }

        // Filter Pill Row + Clear Done
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf(
                    QueueFilter.ALL to tasks.size,
                    QueueFilter.ACTIVE to activeCount,
                    QueueFilter.COMPLETED to completedCount,
                    QueueFilter.FAILED to failedCount
                ).forEach { (filter, count) ->
                    val isSelected = selectedFilter == filter
                    Surface(
                        onClick = { selectedFilter = filter },
                        shape = CircleShape,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.background
                        },
                        border = if (isSelected) null else BorderStroke(1.dp, vertColors.cardBorder)
                    ) {
                        Text(
                            text = "${filter.label} ($count)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            if (hasFinished) {
                TextButton(
                    onClick = onClearFinished,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Clear done",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Clipboard detection banner
            if (clipboardDetection != null) {
                item(key = "clipboard_banner") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentPaste,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Link detected in clipboard",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = clipboardDetection.primaryUrl,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = onAcceptClipboard) {
                                Text("Add", color = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = onDismissClipboard, modifier = Modifier.size(32.dp)) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Dismiss",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (filteredTasks.isEmpty()) {
                item(key = "empty_state") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, vertColors.cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 40.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            Text(
                                text = when {
                                    searchQuery.isNotBlank() -> "No matching downloads"
                                    selectedFilter != QueueFilter.ALL -> "No ${selectedFilter.label.lowercase()} transfers"
                                    else -> "Your queue is clear"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Tap + to paste a link from YouTube/Shorts, TikTok, Instagram, Facebook, Bilibili, Mega, GoFile, or any direct URL.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(filteredTasks, key = { it.id }) { task ->
                    DownloadItemCard(
                        task = task,
                        onPause = { onPause(task.id) },
                        onResume = { onResume(task.id) },
                        onDelete = {
                            if (task.status == DownloadStatus.COMPLETED) {
                                pendingDeleteTask = task
                            } else {
                                onDelete(task.id, true)
                            }
                        },
                        onEditLink = { editingLinkTask = task },
                        onConvertNow = {
                            onConvertNow(task.id, AudioFormat.M4A, 192, false)
                        }
                    )
                }
            }
        }
    }

    editingLinkTask?.let { task ->
        UpdateLinkDialog(
            task = task,
            onDismiss = { editingLinkTask = null },
            onSubmit = { newUrl, headersText, password ->
                onUpdateLink(task.id, newUrl, headersText, password)
                editingLinkTask = null
            }
        )
    }

    pendingDeleteTask?.let { task ->
        RemoveCompletedDownloadDialog(
            task = task,
            onDismiss = { pendingDeleteTask = null },
            onConfirm = { alsoDeleteFiles ->
                onDelete(task.id, alsoDeleteFiles)
                pendingDeleteTask = null
            }
        )
    }
}

@Composable
private fun HeaderIconAction(
    onClick: () -> Unit,
    contentDescription: String,
    icon: @Composable () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
    ) {
        icon()
    }
}

@Composable
private fun DownloadItemCard(
    task: DownloadTaskEntity,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onEditLink: () -> Unit,
    onConvertNow: () -> Unit
) {
    val context = LocalContext.current
    val vertColors = LocalVertDlColors.current
    val isCompleted = task.status == DownloadStatus.COMPLETED
    val resolvedCompletedBytes = remember(task.id, task.status, task.outputFilePath, task.downloadedBytes, task.totalBytes) {
        if (!isCompleted) {
            null
        } else if (task.downloadedBytes > 0L && task.downloadedBytes == task.totalBytes) {
            task.downloadedBytes
        } else if (task.outputFilePath.isNotBlank()) {
            File(task.outputFilePath).takeIf { it.exists() && it.length() > 0L }?.length()
                ?: task.downloadedBytes.takeIf { it > 0L }
                ?: task.totalBytes.takeIf { it > 0L }
        } else {
            task.downloadedBytes.takeIf { it > 0L } ?: task.totalBytes.takeIf { it > 0L }
        }
    }
    val displayDownloaded = if (isCompleted && resolvedCompletedBytes != null) {
        resolvedCompletedBytes
    } else {
        task.downloadedBytes
    }
    val displayTotal = if (isCompleted && resolvedCompletedBytes != null) {
        resolvedCompletedBytes
    } else {
        task.totalBytes
    }
    val progress = if (isCompleted) {
        1f
    } else if (task.status == DownloadStatus.CONVERTING) {
        task.conversionProgress.coerceIn(0f, 1f)
    } else if (displayTotal > 0L) {
        (displayDownloaded.toFloat() / displayTotal.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val percentInt = (progress * 100).toInt()
    val isDownloading = task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.RESOLVING
    val isConverting = task.status == DownloadStatus.CONVERTING
    val isPaused = task.status == DownloadStatus.PAUSED
    val isFailed = task.status == DownloadStatus.FAILED

    val chunks = remember(task.chunksJson) {
        if (task.chunksJson.isBlank() || task.chunksJson == "[]") {
            emptyList()
        } else {
            runCatching { chunkJson.decodeFromString<List<ChunkSegment>>(task.chunksJson) }.getOrDefault(emptyList())
        }
    }

    val fileIcon = remember(task.fileName, task.sourceType) {
        val lower = task.fileName.lowercase()
        when {
            task.sourceType == SourceType.YTDLP ||
                lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") -> Icons.Default.VideoFile
            lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".m4a") || lower.endsWith(".wav") || lower.endsWith(".ogg") -> Icons.Default.AudioFile
            lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z") || lower.endsWith(".tar") || lower.endsWith(".gz") || lower.endsWith(".tgz") -> Icons.Default.FolderZip
            else -> Icons.Default.InsertDriveFile
        }
    }

    val sourceBadge = when (task.sourceType) {
        SourceType.YTDLP -> LinkResolver.detectVideoPlatformLabel(task.originalUrl) ?: "yt-dlp"
        SourceType.DIRECT -> "Direct"
        SourceType.GOFILE -> "GoFile"
        SourceType.MEGA -> "Mega"
        SourceType.HLS -> "HLS"
        SourceType.DASH -> "DASH"
        SourceType.FTP -> "FTP"
    }

    val hasOpenableMedia = isCompleted && (
        task.outputFilePath.isNotBlank() ||
            !task.convertedAudioPath.isNullOrBlank() ||
            task.exportedUrisJson != "[]"
        )
    val canConvertToAudio = isCompleted &&
        hasOpenableMedia &&
        task.convertedAudioPath.isNullOrBlank() &&
        LinkResolver.isLikelyVideoFile(task.fileName, task.mimeType)

    val (pillBg, pillFg, statusLabel) = when {
        task.status == DownloadStatus.RESOLVING -> Triple(
            vertColors.warningContainer,
            vertColors.onWarningContainer,
            "Resolving"
        )
        isDownloading -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Downloading"
        )
        isConverting -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            "Converting"
        )
        isCompleted -> Triple(
            vertColors.successContainer,
            vertColors.onSuccessContainer,
            "Completed"
        )
        isFailed -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            "Failed"
        )
        isPaused -> Triple(
            vertColors.warningContainer,
            vertColors.onWarningContainer,
            "Paused"
        )
        else -> Triple(
            MaterialTheme.colorScheme.surfaceContainer,
            MaterialTheme.colorScheme.onSurfaceVariant,
            task.status.name.lowercase().replaceFirstChar { it.uppercase() }
        )
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, vertColors.cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = hasOpenableMedia) {
                MediaStoreHelper.openTaskMedia(context, task)
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Card Header
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (isCompleted) vertColors.successContainer else MaterialTheme.colorScheme.surfaceContainer
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = fileIcon,
                        contentDescription = null,
                        tint = if (isCompleted) vertColors.success else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = task.fileName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = sourceBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isDownloading && task.threadCount > 0) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = "${task.threadCount}T",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(pillBg)
                                .padding(horizontal = 9.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontSize = 11.sp,
                                color = pillFg
                            )
                        }
                    }
                }
            }

            // Progress Bar + Tabular Telemetry
            if (!isCompleted) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (isDownloading && chunks.size > 1 && displayTotal > 0L) {
                        ChunkProgressBar(
                            chunks = chunks,
                            totalBytes = displayTotal,
                            fallbackFraction = progress
                        )
                    } else {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(CircleShape),
                            color = when {
                                isFailed -> MaterialTheme.colorScheme.error
                                isPaused -> vertColors.warning
                                else -> MaterialTheme.colorScheme.primary
                            },
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val sizeText = if (displayTotal > 0L) {
                            "${MediaStoreHelper.formatBytes(displayDownloaded)} / ${MediaStoreHelper.formatBytes(displayTotal)}"
                        } else if (displayDownloaded > 0L) {
                            MediaStoreHelper.formatBytes(displayDownloaded)
                        } else {
                            ""
                        }
                        Text(
                            text = when {
                                isFailed -> task.errorMessage ?: "Download failed"
                                task.status == DownloadStatus.RESOLVING -> "Resolving stream..."
                                isConverting -> task.conversionMessage ?: "Converting audio..."
                                else -> sizeText
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (isFailed) 3 else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (task.status == DownloadStatus.DOWNLOADING) {
                                Text(
                                    text = "${formatSpeedMb(task.speedBytesPerSec)} MB/s",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Text(
                                text = "$percentInt%",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            } else {
                // Completed metadata line
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = MediaStoreHelper.formatBytes(displayTotal.takeIf { it > 0L } ?: displayDownloaded),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!task.conversionMessage.isNullOrBlank()) {
                        Text(
                            text = task.conversionMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = vertColors.success,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Hairline Footer Action Row
            HorizontalDivider(color = vertColors.cardBorder, thickness = 1.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isDownloading) {
                        TextButton(
                            onClick = onPause,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Pause", style = MaterialTheme.typography.labelMedium)
                        }
                    } else if (isPaused || isFailed || task.status == DownloadStatus.QUEUED) {
                        TextButton(
                            onClick = onResume,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (isFailed) "Retry" else "Resume",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                        if (task.sourceType != SourceType.YTDLP) {
                            IconButton(
                                onClick = onEditLink,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = "Edit download link",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    } else if (hasOpenableMedia) {
                        TextButton(
                            onClick = { MediaStoreHelper.openTaskMedia(context, task) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Open", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canConvertToAudio) {
                        TextButton(
                            onClick = onConvertNow,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AudioFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "To Audio",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (isCompleted || !task.convertedAudioPath.isNullOrBlank() || task.outputFilePath.isNotBlank()) {
                        IconButton(
                            onClick = { MediaStoreHelper.openFolderForTask(context, task) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.FolderOpen,
                                contentDescription = "Open folder",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (isCompleted) Icons.Default.DeleteOutline else Icons.Default.Close,
                            contentDescription = if (isCompleted) "Remove download" else "Cancel download",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun formatSpeedMb(bytesPerSec: Long): String {
    val mb = bytesPerSec / (1024.0 * 1024.0)
    return String.format("%.1f", mb)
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
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        title = { Text("Update Download Link") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "${task.fileName} (${MediaStoreHelper.formatBytes(task.downloadedBytes)} saved — keeps downloaded chunks)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = newUrl,
                    onValueChange = { newUrl = it },
                    label = { Text("New URL (Direct, Mega, or GoFile)") },
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = headersText,
                    onValueChange = { headersText = it },
                    label = { Text("Optional headers (Key: Value per line)") },
                    maxLines = 4,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                if (newUrl.contains("gofile.io", ignoreCase = true)) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("GoFile Password (optional)") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(newUrl, headersText, password.takeIf { it.isNotBlank() }) },
                enabled = newUrl.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                )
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

@Composable
private fun RemoveCompletedDownloadDialog(
    task: DownloadTaskEntity,
    onDismiss: () -> Unit,
    onConfirm: (alsoDeleteFiles: Boolean) -> Unit
) {
    var alsoDeleteFiles by remember(task.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        title = { Text("Remove from list") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Remove \"${task.fileName}\" from your downloads list?",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { alsoDeleteFiles = !alsoDeleteFiles }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = alsoDeleteFiles,
                        onCheckedChange = { alsoDeleteFiles = it }
                    )
                    Text(
                        text = "Also delete downloaded file(s)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(alsoDeleteFiles) },
                shape = RoundedCornerShape(12.dp),
                colors = if (alsoDeleteFiles) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                } else {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                }
            ) {
                Text(if (alsoDeleteFiles) "Delete" else "Remove")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
