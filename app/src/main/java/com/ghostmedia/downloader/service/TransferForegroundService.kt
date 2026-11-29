package com.ghostmedia.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ghostmedia.downloader.GhostMediaApp
import com.ghostmedia.downloader.MainActivity
import com.ghostmedia.downloader.data.model.DownloadStatus
import com.ghostmedia.downloader.util.MediaStoreHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class TransferForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val initialNotification = buildNotification(
            title = "GhostMedia Active",
            content = "Preparing transfers...",
            progressPercent = -1
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        val app = application as GhostMediaApp
        val nm = getSystemService(NotificationManager::class.java)

        scope.launch {
            combine(
                app.orchestrator.downloads,
                app.orchestrator.standaloneConversion
            ) { tasks, standalone -> tasks to standalone }.collectLatest { (tasks, standalone) ->
                val active = tasks.filter {
                    it.status == DownloadStatus.DOWNLOADING ||
                        it.status == DownloadStatus.RESOLVING ||
                        it.status == DownloadStatus.QUEUED ||
                        it.status == DownloadStatus.CONVERTING
                }

                if (active.isEmpty() && !standalone.isRunning) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@collectLatest
                }

                val converting = active.firstOrNull { it.status == DownloadStatus.CONVERTING }
                val downloading = active.filter { it.status == DownloadStatus.DOWNLOADING }

                val (title, body, pct) = when {
                    standalone.isRunning -> Triple(
                        "FFmpeg Converting Local File",
                        "${standalone.inputFileName ?: "Media"} • ${standalone.statusText}",
                        (standalone.progress * 100).toInt().coerceIn(0, 100)
                    )
                    converting != null -> Triple(
                        "FFmpeg Converting (${active.size} active)",
                        "${converting.fileName} • ${converting.conversionMessage ?: "Encoding..."}",
                        (converting.conversionProgress * 100).toInt().coerceIn(0, 100)
                    )
                    downloading.isNotEmpty() -> {
                        val totalSpeed = downloading.sumOf { it.speedBytesPerSec }
                        val first = downloading.first()
                        val percent = if (first.totalBytes > 0L) {
                            ((first.downloadedBytes * 100L) / first.totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        Triple(
                            "Downloading ${downloading.size} file(s) • ${MediaStoreHelper.formatSpeed(totalSpeed)}",
                            first.fileName,
                            percent
                        )
                    }
                    else -> Triple(
                        "GhostMedia Queue (${active.size})",
                        active.first().fileName,
                        -1
                    )
                }

                nm.notify(NOTIFICATION_ID, buildNotification(title, body, pct))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(title: String, content: String, progressPercent: Int): Notification {
        val openIntent = buildViewDownloadsPendingIntent(this)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(openIntent)
            .addAction(0, "View downloads", openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply {
                if (progressPercent in 0..100) {
                    setProgress(100, progressPercent, false)
                } else {
                    setProgress(100, 0, true)
                }
            }
            .build()
    }

    private fun createNotificationChannel() {
        createNotificationChannel(this)
    }

    companion object {
        private const val CHANNEL_ID = "ghostmedia_transfers"
        private const val NOTIFICATION_ID = 4201
        private const val QUEUED_NOTIFICATION_ID = 4202

        fun showQueuedNotification(context: Context, count: Int) {
            createNotificationChannel(context)
            val openIntent = buildViewDownloadsPendingIntent(context)
            val body = if (count > 1) {
                "$count downloads added to queue"
            } else {
                "Download added to queue"
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("GhostMedia Queue")
                .setContentText(body)
                .setContentIntent(openIntent)
                .addAction(0, "View downloads", openIntent)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java)
                ?.notify(QUEUED_NOTIFICATION_ID, notification)
        }

        private fun buildViewDownloadsPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Downloads & FFmpeg Conversions",
                    NotificationManager.IMPORTANCE_LOW
                )
                context.getSystemService(NotificationManager::class.java)
                    ?.createNotificationChannel(channel)
            }
        }
    }
}
