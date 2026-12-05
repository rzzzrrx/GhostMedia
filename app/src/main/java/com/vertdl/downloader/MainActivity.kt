package com.vertdl.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.vertdl.downloader.ui.MainViewModel
import com.vertdl.downloader.ui.components.AddDownloadDialog
import com.vertdl.downloader.ui.screens.BrowserSnifferScreen
import com.vertdl.downloader.ui.screens.ConverterScreen
import com.vertdl.downloader.ui.screens.DownloadsScreen
import com.vertdl.downloader.ui.screens.SettingsScreen
import com.vertdl.downloader.ui.theme.VertDlTheme
import com.vertdl.downloader.ui.theme.resolveDarkTheme
import com.vertdl.downloader.util.BatchUrlParser

private enum class AppTab(val label: String) {
    DOWNLOADS("Downloads"),
    BROWSER("Browser"),
    CONVERTER("Converter"),
    SETTINGS("Settings")
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        handleIncomingIntent(intent)

        setContent {
            val downloads by viewModel.downloads.collectAsState()
            val settings by viewModel.settings.collectAsState()
            val addDialog by viewModel.addDialog.collectAsState()
            val sniffedLinks by viewModel.sniffedLinks.collectAsState()
            val converterState by viewModel.converterState.collectAsState()
            val standaloneConversion by viewModel.standaloneConversion.collectAsState()
            val clipboardDetection by viewModel.clipboardDetection.collectAsState()
            val proxyFeedback by viewModel.proxyFeedback.collectAsState()
            val ytDlpState by viewModel.ytDlpState.collectAsState()

            val darkTheme = resolveDarkTheme(settings.themeMode)
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }

            VertDlTheme(darkTheme = darkTheme) {
                var selectedTab by rememberSaveable { mutableStateOf(AppTab.DOWNLOADS) }

                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    floatingActionButton = {
                        if (selectedTab == AppTab.DOWNLOADS) {
                            FloatingActionButton(
                                onClick = { viewModel.openAddDialog() },
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                shape = RoundedCornerShape(16.dp),
                                elevation = FloatingActionButtonDefaults.elevation(
                                    defaultElevation = 2.dp,
                                    pressedElevation = 4.dp
                                )
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "Add Download")
                            }
                        }
                    },
                    bottomBar = {
                        Column {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 1.dp
                            )
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                tonalElevation = 0.dp
                            ) {
                                val navColors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.DOWNLOADS,
                                    onClick = { selectedTab = AppTab.DOWNLOADS },
                                    icon = { Icon(Icons.Default.Download, null) },
                                    label = { Text(AppTab.DOWNLOADS.label) },
                                    colors = navColors
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.BROWSER,
                                    onClick = { selectedTab = AppTab.BROWSER },
                                    icon = { Icon(Icons.Default.Language, null) },
                                    label = { Text(AppTab.BROWSER.label) },
                                    colors = navColors
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.CONVERTER,
                                    onClick = { selectedTab = AppTab.CONVERTER },
                                    icon = { Icon(Icons.Default.AudioFile, null) },
                                    label = { Text(AppTab.CONVERTER.label) },
                                    colors = navColors
                                )
                                NavigationBarItem(
                                    selected = selectedTab == AppTab.SETTINGS,
                                    onClick = { selectedTab = AppTab.SETTINGS },
                                    icon = { Icon(Icons.Default.Settings, null) },
                                    label = { Text(AppTab.SETTINGS.label) },
                                    colors = navColors
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        when (selectedTab) {
                            AppTab.DOWNLOADS -> DownloadsScreen(
                                tasks = downloads,
                                isDarkTheme = darkTheme,
                                onToggleTheme = { viewModel.toggleDayNightMode(darkTheme) },
                                clipboardDetection = clipboardDetection,
                                onAcceptClipboard = viewModel::acceptClipboardBanner,
                                onDismissClipboard = viewModel::dismissClipboardBanner,
                                onOpenBatchAdd = { viewModel.openAddDialog(batchMode = true) },
                                onPause = viewModel::pauseDownload,
                                onResume = viewModel::resumeDownload,
                                onUpdateLink = viewModel::updateTaskLink,
                                onDelete = { id, deleteFiles -> viewModel.deleteDownload(id, deleteFiles) },
                                onClearFinished = viewModel::clearFinished,
                                onConvertNow = viewModel::convertTaskNow
                            )
                            AppTab.BROWSER -> BrowserSnifferScreen(
                                sniffedLinks = sniffedLinks,
                                onSniffedLink = viewModel::recordSniffedLink,
                                onClearSniffed = viewModel::clearSniffedLinks,
                                onGrabUrl = { url, headers ->
                                    viewModel.openAddDialog(
                                        initialUrl = url,
                                        headers = headers,
                                        autoProbe = true
                                    )
                                }
                            )
                            AppTab.CONVERTER -> ConverterScreen(
                                converterState = converterState,
                                conversionProgress = standaloneConversion,
                                downloadedTasks = downloads,
                                onPickUri = viewModel::selectLocalUriForConverter,
                                onPickExistingFile = viewModel::selectExistingFileForConverter,
                                onFormatChange = viewModel::updateConverterFormat,
                                onBitrateChange = viewModel::updateConverterBitrate,
                                onDeleteOriginalChange = viewModel::updateConverterDeleteOriginal,
                                onStartConversion = viewModel::startStandaloneConversion
                            )
                            AppTab.SETTINGS -> SettingsScreen(
                                settings = settings,
                                proxyFeedback = proxyFeedback,
                                ytDlpState = ytDlpState,
                                onThemeModeChange = viewModel::setThemeMode,
                                onThreadsChange = viewModel::setDefaultThreads,
                                onMaxConcurrentChange = viewModel::setMaxConcurrent,
                                onSpeedLimitChange = viewModel::setSpeedLimitKb,
                                onAutoConvertChange = viewModel::setDefaultAutoConvert,
                                onAudioFormatChange = viewModel::setDefaultAudioFormat,
                                onBitrateChange = viewModel::setDefaultBitrate,
                                onDeleteAfterConvertChange = viewModel::setDeleteAfterConvert,
                                onGlobalProxyChange = viewModel::setGlobalProxy,
                                onAutoDetectProxy = viewModel::autoDetectGlobalProxy,
                                onClipboardDetectionChange = viewModel::setClipboardDetectionEnabled,
                                onUpdateYtDlpNightly = viewModel::updateYtDlpNightly
                            )
                        }
                    }

                    AddDownloadDialog(
                        state = addDialog,
                        onDismiss = viewModel::closeAddDialog,
                        onBatchModeChange = viewModel::updateDialogBatchMode,
                        onBatchTextChange = viewModel::updateDialogBatchText,
                        onToggleBatchItem = viewModel::toggleBatchItemSelected,
                        onPasteFromClipboard = viewModel::pasteIntoDialogFromClipboardText,
                        onUrlChange = viewModel::updateDialogUrl,
                        onPasswordChange = viewModel::updateDialogPassword,
                        onFileNameChange = viewModel::updateDialogFileName,
                        onProbe = viewModel::probeCurrentUrl,
                        onThreadsChange = viewModel::updateDialogThreads,
                        onAutoConvertChange = viewModel::updateDialogAutoConvert,
                        onFormatChange = viewModel::updateDialogAudioFormat,
                        onBitrateChange = viewModel::updateDialogBitrate,
                        onDeleteOriginalChange = viewModel::updateDialogDeleteOriginal,
                        onQualityChange = viewModel::updateDialogQuality,
                        onSubtitlesChange = viewModel::updateDialogSubtitles,
                        onPlaylistChange = viewModel::updateDialogPlaylist,
                        onLiveDurationChange = viewModel::updateDialogLiveDurationMinutes,
                        onExpectedHashChange = viewModel::updateDialogExpectedHash,
                        onHashAlgorithmChange = viewModel::updateDialogHashAlgorithm,
                        onProxyModeChange = viewModel::updateDialogProxyMode,
                        onCustomProxyTypeChange = viewModel::updateDialogCustomProxyType,
                        onCustomProxyHostChange = viewModel::updateDialogCustomProxyHost,
                        onCustomProxyPortChange = viewModel::updateDialogCustomProxyPort,
                        onCustomProxyUsernameChange = viewModel::updateDialogCustomProxyUsername,
                        onCustomProxyPasswordChange = viewModel::updateDialogCustomProxyPassword,
                        onAutoDetectProxy = viewModel::autoDetectDialogProxy,
                        onFolderChange = viewModel::updateDialogFolderUri,
                        onStartNow = { viewModel.submitDownload(startPaused = false) },
                        onQueuePaused = { viewModel.submitDownload(startPaused = true) }
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            checkClipboardForLinks()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun checkClipboardForLinks() {
        runCatching {
            val cm = getSystemService(ClipboardManager::class.java) ?: return
            if (!cm.hasPrimaryClip()) return
            val clipText = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(this)
                ?.toString()
            viewModel.checkClipboardText(clipText)
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val extracted = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return

        val urlMatch = BatchUrlParser.extractPrimaryUrl(extracted) ?: return
        val headers = extractHeadersFromIntent(intent)
        val suggestedName = intent.getStringExtra("filename")
            ?: intent.getStringExtra("extra_filename")
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)

        viewModel.openAddDialog(
            initialUrl = urlMatch,
            headers = headers,
            autoProbe = true
        )
        if (!suggestedName.isNullOrBlank()) {
            viewModel.updateDialogFileName(suggestedName)
        }
    }

    private fun extractHeadersFromIntent(intent: Intent): Map<String, String> = buildMap {
        intent.getBundleExtra("com.android.browser.headers")?.let { bundle ->
            for (key in bundle.keySet()) {
                bundle.getString(key)?.let { value -> put(key, value) }
            }
        }
        intent.getStringExtra("Referer")?.let { put("Referer", it) }
        intent.getStringExtra("referer")?.let { put("Referer", it) }
        intent.getStringExtra("Cookie")?.let { put("Cookie", it) }
        intent.getStringExtra("cookies")?.let { put("Cookie", it) }
        intent.getStringExtra("User-Agent")?.let { put("User-Agent", it) }
        intent.getStringExtra("user_agent")?.let { put("User-Agent", it) }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
