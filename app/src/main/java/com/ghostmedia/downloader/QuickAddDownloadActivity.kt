package com.ghostmedia.downloader

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ghostmedia.downloader.ui.MainViewModel
import com.ghostmedia.downloader.ui.components.AddDownloadDialog
import com.ghostmedia.downloader.ui.theme.GhostMediaTheme
import com.ghostmedia.downloader.util.IntentDownloadParser

/**
 * Transparent dialog-themed activity for browser-triggered downloads.
 * Floats directly over the calling browser without opening the full app
 * unless the user explicitly taps "View downloads".
 */
class QuickAddDownloadActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!applyIntent(intent)) {
            finish()
            return
        }

        setContent {
            GhostMediaTheme(darkTheme = true) {
                val addDialog by viewModel.addDialog.collectAsState()
                var submittedStatus by remember { mutableStateOf<String?>(null) }

                if (addDialog.isVisible) {
                    AddDownloadDialog(
                        state = addDialog,
                        onDismiss = {
                            viewModel.closeAddDialog()
                            finish()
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
                            submittedStatus = "Download started"
                        },
                        onQueuePaused = {
                            viewModel.submitDownload(startPaused = true)
                            submittedStatus = "Added to queue"
                        }
                    )
                } else if (submittedStatus != null) {
                    AlertDialog(
                        onDismissRequest = { finish() },
                        title = { Text(submittedStatus ?: "Download ready") },
                        text = {
                            Text("You can continue browsing or open GhostMedia to view downloads.")
                        },
                        confirmButton = {
                            Button(onClick = {
                                startActivity(
                                    Intent(this@QuickAddDownloadActivity, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                    }
                                )
                                finish()
                            }) {
                                Text("View downloads")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { finish() }) {
                                Text("Done")
                            }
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
            finish()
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
