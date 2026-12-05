package com.vertdl.downloader.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.ProxyConfig
import com.vertdl.downloader.data.model.ProxyType
import com.vertdl.downloader.data.model.ThemeMode
import com.vertdl.downloader.data.settings.AppSettings
import com.vertdl.downloader.engine.network.ProxyUriParser
import com.vertdl.downloader.ui.ProxyUiFeedback
import com.vertdl.downloader.ui.YtDlpUiState
import com.vertdl.downloader.ui.theme.LocalVertDlColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    proxyFeedback: ProxyUiFeedback = ProxyUiFeedback(),
    ytDlpState: YtDlpUiState = YtDlpUiState(),
    onThemeModeChange: (ThemeMode) -> Unit = {},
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
    val vertColors = LocalVertDlColors.current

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
                        text = "Settings",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "vert-dl preferences",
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
            // Appearance (Day / Night / System)
            SettingsSectionCard(title = "Appearance") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        Triple(ThemeMode.SYSTEM, "System", Icons.Default.BrightnessAuto),
                        Triple(ThemeMode.DAY, "Day", Icons.Default.LightMode),
                        Triple(ThemeMode.NIGHT, "Night", Icons.Default.DarkMode)
                    ).forEach { (mode, label, icon) ->
                        val selected = settings.themeMode == mode
                        Surface(
                            onClick = { onThemeModeChange(mode) },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else vertColors.cardBorder
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 11.dp, horizontal = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
                Text(
                    text = "Day uses low-glare warm stone; Night uses calm muted slate.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Download Engine
            SettingsSectionCard(title = "Download Engine") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (settings.defaultThreads <= 0) {
                            "Connections per file: Auto"
                        } else {
                            "Connections per file: ${settings.defaultThreads}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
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
                        "Adapts parallel connections automatically based on host speed"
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

                Text(
                    text = "Max simultaneous downloads: ${settings.maxConcurrentDownloads}",
                    style = MaterialTheme.typography.bodyMedium
                )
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

            // Audio Studio Defaults
            SettingsSectionCard(title = "Audio Studio Defaults") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-convert downloaded videos",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "Off by default to avoid extra audio copies",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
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
                    Text(
                        text = "Delete video after conversion",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = settings.deleteVideoAfterConvert,
                        onCheckedChange = onDeleteAfterConvertChange
                    )
                }
            }

            // Proxy
            GlobalProxySettingsCard(
                currentProxy = settings.globalProxy,
                feedback = proxyFeedback,
                onSaveProxy = onGlobalProxyChange,
                onAutoDetectProxy = onAutoDetectProxy
            )

            // Clipboard
            SettingsSectionCard(title = "Link Capture & Clipboard") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-detect clipboard links", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "Shows a quiet prompt when copied text contains a downloadable URL",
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

            // yt-dlp Engine
            SettingsSectionCard(title = "yt-dlp Extractor") {
                Text(
                    text = "Active version: ${ytDlpState.activeVersion ?: "Initializing..."}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Fast-path segmented downloader + FFmpeg remux for YouTube/Shorts, TikTok, Instagram, Facebook, Bilibili, and 1000+ sites. Sign in via the Browser tab to supply cookies for login-gated reels.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onUpdateYtDlpNightly,
                    enabled = !ytDlpState.isUpdating,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (ytDlpState.isUpdating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (ytDlpState.isUpdating) "Updating Nightly..." else "Check yt-dlp Nightly Update")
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

            // About
            SettingsSectionCard(title = "Storage & Architecture") {
                Text(
                    text = "Downloads export cleanly to Download/vert-dl/{Videos, Musics, Compressed, Others, Converted} via MediaStore.\n" +
                        "Powered by RandomAccessFile chunking, work-stealing HTTP workers, yt-dlp, and built-in FFmpeg.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    val vertColors = LocalVertDlColors.current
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
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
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

    SettingsSectionCard(title = "Global Proxy") {
        Text(
            text = "Active: ${currentProxy.toDisplayLabel()}",
            style = MaterialTheme.typography.labelSmall,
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

        OutlinedButton(
            onClick = onAutoDetectProxy,
            enabled = !feedback.isDetecting,
            shape = RoundedCornerShape(12.dp)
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
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                label = { Text("Port (1 - 65535)") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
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
                    label = { Text("Username") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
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
                enabled = host.isNotBlank() && parsedPort in 1..65535,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Save Global Proxy")
            }
        }
    }
}
