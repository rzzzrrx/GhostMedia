package com.ghostmedia.downloader.util

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

object MediaStoreHelper {

    fun getAppDownloadDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return File(base, "GhostMedia").apply { mkdirs() }
    }

    fun getAppAudioDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(base, "GhostMediaAudio").apply { mkdirs() }
    }

    /**
     * Copies a completed download or converted audio file into public Android Downloads/Music
     * via MediaStore (API 29+) so it appears in system file managers and music players.
     */
    fun publishToMediaStore(
        context: Context,
        sourceFile: File,
        mimeType: String,
        isAudio: Boolean
    ): Uri? {
        if (!sourceFile.exists() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val resolver = context.contentResolver
        val collection = if (isAudio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (isAudio) {
            "${Environment.DIRECTORY_MUSIC}/GhostMedia"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/GhostMedia"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, sourceFile.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * Copies a user-picked SAF content:// URI into an app cache file so FFprobe/FFmpeg can read it reliably.
     */
    fun copyUriToTempFile(context: Context, uri: Uri): File? {
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "picked_media_${System.currentTimeMillis()}"

        val cacheDir = File(context.cacheDir, "picked_media").apply { mkdirs() }
        val target = File(cacheDir, displayName)
        return try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { out ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: return null
            target
        } catch (_: Exception) {
            null
        }
    }

    fun openFileWithExternalApp(context: Context, file: File, mimeType: String?) {
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Open with"))
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble() / 1024.0
        var unitIdx = 0
        while (value >= 1024.0 && unitIdx < units.lastIndex) {
            value /= 1024.0
            unitIdx++
        }
        return "%.2f %s".format(value, units[unitIdx])
    }

    fun formatSpeed(bytesPerSec: Long): String =
        if (bytesPerSec <= 0L) "0 KB/s" else "${formatBytes(bytesPerSec)}/s"

    fun formatEta(downloaded: Long, total: Long, speedBps: Long): String {
        if (total <= 0L || speedBps <= 0L || downloaded >= total) return "--:--"
        val remainingSec = (total - downloaded) / speedBps
        val hrs = remainingSec / 3600
        val mins = (remainingSec % 3600) / 60
        val secs = remainingSec % 60
        return if (hrs > 0) "%d:%02d:%02d".format(hrs, mins, secs) else "%02d:%02d".format(mins, secs)
    }
}
