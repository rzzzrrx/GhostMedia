package com.ghostmedia.downloader.ui.screens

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.settings.AppSettings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onThreadsChange: (Int) -> Unit,
    onMaxConcurrentChange: (Int) -> Unit,
    onSpeedLimitChange: (Int) -> Unit,
    onAutoConvertChange: (Boolean) -> Unit,
    onAudioFormatChange: (AudioFormat) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onDeleteAfterConvertChange: (Boolean) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Engine & FFmpeg Settings",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "IDM / Ghost Segmented Downloader",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )

                Text("Default Connections per File: ${settings.defaultThreads}")
                Slider(
                    value = settings.defaultThreads.toFloat(),
                    onValueChange = { onThreadsChange(it.toInt()) },
                    valueRange = 1f..16f,
                    steps = 14
                )

                Text("Max Simultaneous Downloads: ${settings.maxConcurrentDownloads}")
                Slider(
                    value = settings.maxConcurrentDownloads.toFloat(),
                    onValueChange = { onMaxConcurrentChange(it.toInt()) },
                    valueRange = 1f..6f,
                    steps = 4
                )

                Text("Speed Limit", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Unlimited", 512 to "512 KB/s", 2048 to "2 MB/s", 5120 to "5 MB/s").forEach { (limit, label) ->
                        FilterChip(
                            selected = settings.speedLimitKbPerSec == limit,
                            onClick = { onSpeedLimitChange(limit) },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Built-in FFmpeg Audio Defaults",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Auto-convert downloaded videos", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.defaultAutoConvert,
                        onCheckedChange = onAutoConvertChange
                    )
                }

                Text("Default Output Format", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AudioFormat.entries.forEach { fmt ->
                        FilterChip(
                            selected = settings.defaultAudioFormat == fmt,
                            onClick = { onAudioFormatChange(fmt) },
                            label = { Text(fmt.name) }
                        )
                    }
                }

                if (settings.defaultAudioFormat.supportsBitrate) {
                    Text("Default Audio Bitrate", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(128, 192, 256, 320).forEach { kbps ->
                            FilterChip(
                                selected = settings.defaultAudioBitrateKbps == kbps,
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
                    Text("Delete video after conversion", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.deleteVideoAfterConvert,
                        onCheckedChange = onDeleteAfterConvertChange
                    )
                }
            }
        }

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Architecture Notes",
                    style = MaterialTheme.typography.labelLarge
                )
                Text(
                    text = "• Zero-merge RandomAccessFile chunking + dynamic work-stealing\n" +
                        "• Streaming AES-128-CTR per-chunk decryption for Mega.nz\n" +
                        "• GoFile guest token & folder API extraction\n" +
                        "• Offline FFmpeg + FFprobe (ffmpeg-kit-full 8.1.9) with MediaStore export",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(48.dp))
    }
}
