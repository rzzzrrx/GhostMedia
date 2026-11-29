package com.ghostmedia.downloader.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.ProxyConfig
import com.ghostmedia.downloader.data.model.ProxyType
import com.ghostmedia.downloader.data.settings.AppSettings
import com.ghostmedia.downloader.engine.network.ProxyUriParser
import com.ghostmedia.downloader.ui.ProxyUiFeedback
import com.ghostmedia.downloader.ui.YtDlpUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    proxyFeedback: ProxyUiFeedback = ProxyUiFeedback(),
    ytDlpState: YtDlpUiState = YtDlpUiState(),
    onThreadsChange: (Int) -> Unit,
    onMaxConcurrentChange: (Int) -> Unit,
    onSpeedLimitChange: (Int) -> Unit,
    onAutoConvertChange: (Boolean) -> Unit,
    onAudioFormatChange: (AudioFormat) -> Unit,
    onBitrateChange: (Int) -> Unit,
    onDeleteAfterConvertChange: (Boolean) -> Unit,
    onGlobalProxyChange: (ProxyConfig) -> Unit = {},
    onAutoDetectProxy: () -> Unit = {},
    onClipboardDetectionChange: (Boolean) -> Unit = {},
    onUpdateYtDlpNightly: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (settings.defaultThreads <= 0) {
                            "Default Connections per File: Auto"
                        } else {
                            "Default Connections per File: ${settings.defaultThreads}"
                        },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = settings.defaultThreads <= 0,
                        onClick = { onThreadsChange(0) },
                        label = { Text("Auto") }
                    )
                }
                Text(
                    text = if (settings.defaultThreads <= 0) {
                        "Probes host & bandwidth on start and adapts connections dynamically"
                    } else {
                        "Manual override (tap Auto to restore automatic scaling)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = (if (settings.defaultThreads <= 0) 8 else settings.defaultThreads).toFloat(),
                    onValueChange = { onThreadsChange(it.toInt().coerceIn(1, 16)) },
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

        GlobalProxySettingsCard(
            currentProxy = settings.globalProxy,
            feedback = proxyFeedback,
            onSaveProxy = onGlobalProxyChange,
            onAutoDetectProxy = onAutoDetectProxy
        )

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Link Capture & Clipboard",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-detect clipboard links")
                        Text(
                            text = "Prompts when copied text contains downloadable or batch URLs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.clipboardDetectionEnabled,
                        onCheckedChange = onClipboardDetectionChange
                    )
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
                    text = "yt-dlp Engine (YouTube & Bilibili)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Active yt-dlp version: ${ytDlpState.activeVersion ?: "Initializing..."}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Single-pass pure yt-dlp extraction + bundled FFmpeg muxing",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onUpdateYtDlpNightly,
                    enabled = !ytDlpState.isUpdating
                ) {
                    if (ytDlpState.isUpdating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (ytDlpState.isUpdating) "Updating Nightly..." else "Update yt-dlp (Nightly)")
                }
                if (!ytDlpState.statusMessage.isNullOrBlank()) {
                    Text(
                        text = ytDlpState.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ytDlpState.isError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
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
                        "• Single-pass pure yt-dlp (0.18.1 + Nightly channel + FFmpeg 0.17.4)\n" +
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GlobalProxySettingsCard(
    currentProxy: ProxyConfig,
    feedback: ProxyUiFeedback,
    onSaveProxy: (ProxyConfig) -> Unit,
    onAutoDetectProxy: () -> Unit
) {
    var selectedType by remember(currentProxy) { mutableStateOf(currentProxy.type) }
    var host by remember(currentProxy) { mutableStateOf(currentProxy.host) }
    var portText by remember(currentProxy) {
        mutableStateOf(if (currentProxy.port > 0) currentProxy.port.toString() else "")
    }
    var username by remember(currentProxy) { mutableStateOf(currentProxy.username) }
    var password by remember(currentProxy) { mutableStateOf(currentProxy.password) }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Global Proxy (SOCKS5 / HTTP / HTTPS)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "Active: ${currentProxy.toDisplayLabel()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ProxyType.entries.forEach { type ->
                    FilterChip(
                        selected = selectedType == type,
                        onClick = {
                            selectedType = type
                            if (type == ProxyType.NONE || type == ProxyType.AUTO) {
                                onSaveProxy(ProxyConfig(type = type))
                            }
                        },
                        label = { Text(type.label) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onAutoDetectProxy,
                    enabled = !feedback.isDetecting
                ) {
                    if (feedback.isDetecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (feedback.isDetecting) "Detecting..." else "Auto-Detect Proxy")
                }
            }

            if (!feedback.statusMessage.isNullOrBlank()) {
                Text(
                    text = feedback.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (selectedType == ProxyType.HTTP || selectedType == ProxyType.HTTPS || selectedType == ProxyType.SOCKS5) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { raw ->
                        val parsed = if (raw.contains("://") || raw.contains('@')) {
                            ProxyUriParser.parseProxyString(raw, defaultType = selectedType)
                        } else null
                        if (parsed != null) {
                            selectedType = parsed.type
                            host = parsed.host
                            portText = parsed.port.toString()
                            username = parsed.username
                            password = parsed.password
                        } else {
                            host = raw
                        }
                    },
                    label = { Text("Host or URI (e.g. 127.0.0.1 or socks5://...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("Port (1 - 65535)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username (optional)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password (optional)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.weight(1f)
                    )
                }

                val parsedPort = portText.toIntOrNull() ?: 0
                Button(
                    onClick = {
                        onSaveProxy(
                            ProxyConfig(
                                type = selectedType,
                                host = host.trim(),
                                port = parsedPort,
                                username = username,
                                password = password
                            )
                        )
                    },
                    enabled = host.isNotBlank() && parsedPort in 1..65535
                ) {
                    Text("Save Global Proxy")
                }
            }
        }
    }
}
