package com.ghostmedia.downloader.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ghostmedia.downloader.GhostMediaApp
import com.ghostmedia.downloader.MainActivity
import com.ghostmedia.downloader.data.db.DownloadTaskEntity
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
        const val FINISHED_CHANNEL_ID = "downloads_finished"
        private const val NOTIFICATION_ID = 4201
        private const val QUEUED_NOTIFICATION_ID = 4202
        private const val FINISHED_SUMMARY_NOTIFICATION_ID = 4203
        private const val FINISHED_GROUP_KEY = "com.ghostmedia.downloader.FINISHED_DOWNLOADS"

        fun showQueuedNotification(context: Context, count: Int) {
            if (!hasPostNotificationsPermission(context)) return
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
            notifySafely(context, QUEUED_NOTIFICATION_ID, notification)
        }

        fun showTaskFinishedNotification(context: Context, task: DownloadTaskEntity) {
            val isCompleted = task.status == DownloadStatus.COMPLETED
            val isFailed = task.status == DownloadStatus.FAILED
            if (!isCompleted && !isFailed) return
            if (!hasPostNotificationsPermission(context)) return

            createFinishedNotificationChannel(context)
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = buildViewDownloadsPendingIntent(context)

            val displayName = task.fileName.ifBlank { "Download" }
            val title = if (isCompleted) "Download complete" else "Download failed"
            val body = if (isCompleted) {
                displayName
            } else {
                val firstErrorLine = task.errorMessage
                    ?.lineSequence()
                    ?.firstOrNull { it.isNotBlank() }
                    ?.trim()
                if (!firstErrorLine.isNullOrBlank()) {
                    "$displayName • $firstErrorLine"
                } else {
                    displayName
                }
            }

            val notification = NotificationCompat.Builder(context, FINISHED_CHANNEL_ID)
                .setSmallIcon(
                    if (isCompleted) android.R.drawable.stat_sys_download_done
                    else android.R.drawable.stat_notify_error
                )
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openIntent)
                .setOngoing(false)
                .setAutoCancel(true)
                .setGroup(FINISHED_GROUP_KEY)
                .build()

            val itemId = finishedNotificationId(task.id)
            if (!notifySafely(nm, itemId, notification)) return

            val activeCount = runCatching {
                nm.activeNotifications.count { sbn ->
                    sbn.id != NOTIFICATION_ID &&
                        sbn.id != QUEUED_NOTIFICATION_ID &&
                        sbn.id != FINISHED_SUMMARY_NOTIFICATION_ID &&
                        sbn.notification.group == FINISHED_GROUP_KEY
                }
            }.getOrDefault(1).coerceAtLeast(1)

            if (activeCount < 2) {
                runCatching { nm.cancel(FINISHED_SUMMARY_NOTIFICATION_ID) }
                return
            }

            val summaryText = "$activeCount downloads finished"

            val summaryNotification = NotificationCompat.Builder(context, FINISHED_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("GhostMedia Downloads")
                .setContentText(summaryText)
                .setStyle(
                    NotificationCompat.InboxStyle()
                        .setBigContentTitle("GhostMedia Downloads")
                        .setSummaryText(summaryText)
                )
                .setContentIntent(openIntent)
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setGroup(FINISHED_GROUP_KEY)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                .build()

            notifySafely(nm, FINISHED_SUMMARY_NOTIFICATION_ID, summaryNotification)
        }

        private fun finishedNotificationId(taskId: String): Int {
            val nonNegativeHash = taskId.hashCode() and 0x0FFFFFFF
            return 10_000 + (nonNegativeHash % 1_000_000)
        }

        private fun hasPostNotificationsPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        private fun notifySafely(context: Context, id: Int, notification: Notification): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            return notifySafely(nm, id, notification)
        }

        private fun notifySafely(nm: NotificationManager, id: Int, notification: Notification): Boolean {
            return try {
                nm.notify(id, notification)
                true
            } catch (_: SecurityException) {
                false
            }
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
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val transferChannel = NotificationChannel(
                    CHANNEL_ID,
                    "Downloads & FFmpeg Conversions",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(transferChannel)
                createFinishedNotificationChannel(context)
            }
        }

        private fun createFinishedNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val finishedChannel = NotificationChannel(
                    FINISHED_CHANNEL_ID,
                    "Finished Downloads",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                context.getSystemService(NotificationManager::class.java)
                    ?.createNotificationChannel(finishedChannel)
            }
        }
    }
}
