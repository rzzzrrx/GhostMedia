package com.vertdl.downloader.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import com.vertdl.downloader.data.model.ChunkSegment
import com.vertdl.downloader.ui.theme.LocalVertDlColors

/**
 * Multi-segment chunk progress bar styled to match the vert-dl calm hairline aesthetic.
 * Renders each worker's byte-range slice proportionally across the pill track.
 */
@Composable
fun ChunkProgressBar(
    chunks: List<ChunkSegment>,
    totalBytes: Long,
    fallbackFraction: Float,
    modifier: Modifier = Modifier
) {
    val vertColors = LocalVertDlColors.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val dividerColor = MaterialTheme.colorScheme.surfaceContainerLow
    val segmentColors = vertColors.chunkPalette

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(trackColor)
    ) {
        if (chunks.isEmpty() || totalBytes <= 0L) {
            val fillWidth = size.width * fallbackFraction.coerceIn(0f, 1f)
            if (fillWidth > 0f) {
                drawRect(
                    color = primaryColor,
                    topLeft = Offset.Zero,
                    size = Size(fillWidth, size.height)
                )
            }
            return@Canvas
        }

        val totalF = totalBytes.toFloat()
        chunks.forEach { chunk ->
            val leftX = (chunk.startByte.toFloat() / totalF) * size.width
            val downloadedWidth = (chunk.downloadedBytes.toFloat() / totalF) * size.width
            val color = segmentColors[chunk.id % segmentColors.size]
            if (downloadedWidth > 0f) {
                drawRect(
                    color = if (chunk.isComplete) vertColors.success else color,
                    topLeft = Offset(leftX, 0f),
                    size = Size(downloadedWidth.coerceAtLeast(1.5f), size.height)
                )
            }
            if (leftX > 1f) {
                drawLine(
                    color = dividerColor,
                    start = Offset(leftX, 0f),
                    end = Offset(leftX, size.height),
                    strokeWidth = 1.5f
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChunkDetailsGrid(chunks: List<ChunkSegment>) {
    val vertColors = LocalVertDlColors.current
    val segmentColors = vertColors.chunkPalette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "Segments (${chunks.count { it.active }} active / ${chunks.size} total)",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            chunks.sortedBy { it.id }.forEach { chunk ->
                val pct = if (chunk.totalLength > 0L) {
                    ((chunk.downloadedBytes * 100L) / chunk.totalLength).toInt().coerceIn(0, 100)
                } else 0
                val dotColor = when {
                    chunk.isComplete -> vertColors.success
                    chunk.active -> segmentColors[chunk.id % segmentColors.size]
                    else -> MaterialTheme.colorScheme.outline
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = "#${chunk.id + 1}: $pct%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}
