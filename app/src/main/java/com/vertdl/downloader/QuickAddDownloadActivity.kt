package com.vertdl.downloader

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.vertdl.downloader.ui.MainViewModel
import com.vertdl.downloader.ui.components.AddDownloadDialog
import com.vertdl.downloader.ui.theme.VertDlTheme
import com.vertdl.downloader.ui.theme.resolveDarkTheme
import com.vertdl.downloader.util.IntentDownloadParser

/**
 * Transparent dialog-themed activity for browser-triggered downloads.
 * Floats directly over the calling browser, enqueues/starts the download
 * in the background, and finishes immediately so the user stays in the browser.
 * Full vert-dl app opens only when the user taps "View downloads" on the notification.
 */
class QuickAddDownloadActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!applyIntent(intent)) {
            finishPopup()
            return
        }

        setContent {
            val settings by viewModel.settings.collectAsState()
            val darkTheme = resolveDarkTheme(settings.themeMode)

            VertDlTheme(darkTheme = darkTheme) {
                val addDialog by viewModel.addDialog.collectAsState()

                if (addDialog.isVisible) {
                    AddDownloadDialog(
                        state = addDialog,
                        onDismiss = {
                            viewModel.closeAddDialog()
                            finishPopup()
                        },
                        onBatchModeChange = viewModel::updateDialogBatchMode,
                        onBatchTextChange = viewModel::updateDialogBatchText,
                        onToggleBatchItem = viewModel::toggleBatchItemSelected,
                        onPasteFromClipboard = { text -> viewModel.pasteIntoDialogFromClipboardText(text) },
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
                        onStartNow = {
                            viewModel.submitDownload(startPaused = false)
                            Toast.makeText(
                                this@QuickAddDownloadActivity,
                                "Download started in background",
                                Toast.LENGTH_SHORT
                            ).show()
                            finishPopup()
                        },
                        onQueuePaused = {
                            viewModel.submitDownload(startPaused = true)
                            Toast.makeText(
                                this@QuickAddDownloadActivity,
                                "Added to queue",
                                Toast.LENGTH_SHORT
                            ).show()
                            finishPopup()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!applyIntent(intent)) {
            finishPopup()
        }
    }

    private fun finishPopup() {
        if (isFinishing || isDestroyed) return
        if (isTaskRoot) {
            finishAndRemoveTask()
        } else {
            finish()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun applyIntent(intent: Intent?): Boolean {
        val parsed = IntentDownloadParser.parse(intent) ?: return false
        viewModel.openAddDialog(
            initialUrl = parsed.url,
            headers = parsed.headers,
            autoProbe = true
        )
        parsed.suggestedFileName?.let { viewModel.updateDialogFileName(it) }
        return true
    }
}
