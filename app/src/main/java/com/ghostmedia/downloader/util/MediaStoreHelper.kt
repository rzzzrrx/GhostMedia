package com.ghostmedia.downloader.util

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import com.ghostmedia.downloader.data.model.DownloadCategory
import java.io.File
import java.io.FileOutputStream

object MediaStoreHelper {

    fun getAppDownloadDir(
        context: Context,
        category: DownloadCategory = DownloadCategory.OTHERS
    ): File {
        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (publicDir != null) {
            val ghostDir = File(publicDir, "GhostMedia/${category.folderName}")
            if ((ghostDir.exists() || ghostDir.mkdirs()) && ghostDir.canWrite()) {
                return ghostDir
            }
        }
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return File(base, "GhostMedia/${category.folderName}").apply { mkdirs() }
    }

    fun getAppAudioDir(context: Context): File {
        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        if (publicDir != null) {
            val ghostDir = File(publicDir, "GhostMedia")
            if ((ghostDir.exists() || ghostDir.mkdirs()) && ghostDir.canWrite()) {
                return ghostDir
            }
        }
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(base, "GhostMediaAudio").apply { mkdirs() }
    }

    /**
     * Indexes or publishes a completed download/audio file into Android's public MediaStore.
     * Downloads go into Download/GhostMedia/{Videos,Musics,Others}, while converted video-to-audio
     * files stay in their own Music/GhostMedia folder.
     */
    fun publishToMediaStore(
        context: Context,
        sourceFile: File,
        mimeType: String,
        isAudio: Boolean,
        category: DownloadCategory? = null
    ): Uri? {
        if (!sourceFile.exists()) return null

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || isInPublicMediaDirectory(sourceFile)) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(sourceFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return Uri.fromFile(sourceFile)
        }

        val resolver = context.contentResolver
        val collection = if (isAudio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (isAudio) {
            "${Environment.DIRECTORY_MUSIC}/GhostMedia"
        } else {
            val sub = (category ?: DownloadCategory.OTHERS).folderName
            "${Environment.DIRECTORY_DOWNLOADS}/GhostMedia/$sub"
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

    fun formatFolderUriForDisplay(uriString: String?): String {
        if (uriString.isNullOrBlank()) return "Default (GhostMedia)"
        val decoded = Uri.decode(uriString)
        val treePart = decoded.substringAfter("/tree/", missingDelimiterValue = decoded)
        val pathPart = treePart.substringAfter(':', missingDelimiterValue = treePart)
        return pathPart.ifBlank { decoded }
    }

    fun exportToTreeUri(
        context: Context,
        sourceFile: File,
        treeUriString: String,
        mimeType: String
    ): Uri? {
        if (!sourceFile.exists() || treeUriString.isBlank()) return null
        val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return null
        val resolver = context.contentResolver
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val createdUri = DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                mimeType,
                sourceFile.name
            ) ?: return null
            resolver.openOutputStream(createdUri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: return null
            createdUri
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Deletes an exported MediaStore, SAF document, or file:// URI.
     * Catches SecurityException cleanly when external files were moved/deleted or ownership changed.
     */
    fun deleteExportedUri(context: Context, uriString: String): Boolean {
        val trimmed = uriString.trim()
        if (trimmed.isBlank()) return false
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false

        if (uri.scheme.equals("file", ignoreCase = true)) {
            val file = uri.path?.let(::File) ?: return false
            return runCatching { !file.exists() || file.delete() }.getOrDefault(false)
        }

        if (uri.scheme.equals("content", ignoreCase = true)) {
            val resolver = context.contentResolver
            if (DocumentsContract.isDocumentUri(context, uri)) {
                val docDeleted = try {
                    DocumentsContract.deleteDocument(resolver, uri)
                } catch (_: SecurityException) {
                    return false
                } catch (_: Exception) {
                    false
                }
                if (docDeleted) return true
            }
            return try {
                resolver.delete(uri, null, null) > 0
            } catch (_: SecurityException) {
                false
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    private fun isInPublicMediaDirectory(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val publicRoots = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        ).map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        return publicRoots.any { root -> canonical.startsWith("$root/") || canonical == root }
    }

    /**
     * Resolves a direct readable [File] path from [uri] whenever possible (`file://`, SAF `primary:` /
     * `raw:` documents, or `MediaStore.MediaColumns.DATA`), avoiding an unnecessary full-file copy.
     * Falls back to copying into the app cache only when the provider path is not directly readable.
     */
    fun copyUriToTempFile(context: Context, uri: Uri): File? {
        resolveDirectReadableFile(context, uri)?.let { return it }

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

    fun resolveDirectReadableFile(context: Context, uri: Uri): File? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val f = uri.path?.let(::File)
            if (f != null && f.exists() && f.canRead()) return f
        }

        if (DocumentsContract.isDocumentUri(context, uri)) {
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            if (docId != null) {
                if (docId.startsWith("raw:")) {
                    val rawFile = File(docId.removePrefix("raw:"))
                    if (rawFile.exists() && rawFile.canRead()) return rawFile
                }
                if (uri.authority == "com.android.externalstorage.documents") {
                    val split = docId.split(":", limit = 2)
                    if (split.size == 2 && split[0].equals("primary", ignoreCase = true)) {
                        val candidate = File(Environment.getExternalStorageDirectory(), split[1])
                        if (candidate.exists() && candidate.canRead()) return candidate
                    }
                }
            }
        }

        if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                @Suppress("DEPRECATION")
                val dataCol = MediaStore.MediaColumns.DATA
                context.contentResolver.query(uri, arrayOf(dataCol), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val path = cursor.getString(0)
                        if (!path.isNullOrBlank()) {
                            val candidate = File(path)
                            if (candidate.exists() && candidate.canRead()) return candidate
                        }
                    }
                }
            }
        }
        return null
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

    fun openContainingFolder(context: Context, file: File) {
        val folder = file.parentFile ?: return
        if (!folder.exists()) return

        val storageRoot = runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull()
        val folderPath = runCatching { folder.canonicalPath }.getOrDefault(folder.absolutePath)

        // 1) Try opening the exact directory via Android's DocumentsUI / Files app
        if (storageRoot != null && folderPath.startsWith("$storageRoot/")) {
            val relPath = folderPath.removePrefix("$storageRoot/")
            val docUri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:$relPath"
            )
            val docIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(docIntent) }.isSuccess) return
        }

        // 2) Try third-party file manager directory intent via FileProvider
        val folderUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", folder)
        }.getOrNull()
        if (folderUri != null) {
            val resourceIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(folderUri, "resource/folder")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(resourceIntent) }.isSuccess) return
        }

        // 3) Fallback to system Downloads viewer + path toast
        Toast.makeText(context, "Saved in: ${folder.absolutePath}", Toast.LENGTH_LONG).show()
        runCatching {
            val downloadsIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(downloadsIntent)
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
