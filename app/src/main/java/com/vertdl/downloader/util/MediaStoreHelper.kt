package com.vertdl.downloader.util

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
import com.vertdl.downloader.data.db.DownloadTaskEntity
import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.ProtocolDownloadConfig
import com.vertdl.downloader.engine.resolver.LinkResolver
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

object MediaStoreHelper {

    const val DEFAULT_DOWNLOAD_RELATIVE_PATH = "Download/vert-dl"
    const val DEFAULT_AUDIO_RELATIVE_PATH = "Download/vert-dl/Converted"
    private const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
    private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "opus", "flac", "wav", "ogg", "mka", "aac")
    private val json = Json { ignoreUnknownKeys = true }

    internal data class TaskFolderTarget(
        val customTreeUri: String?,
        val relativePath: String,
        val fallbackDir: File?
    )

    fun getAppDownloadDir(
        context: Context,
        category: DownloadCategory = DownloadCategory.OTHERS,
        forcePrivate: Boolean = false
    ): File {
        // On Android 10+ (Scoped Storage) or when exporting to a custom SAF folder, stage in
        // internal private storage so only the single exported MediaStore/SAF file is visible
        // to the user's Files app (avoiding duplicate copies in Download/ or Android/data/).
        if (!forcePrivate && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (publicDir != null) {
                val appDir = File(publicDir, "vert-dl/${category.folderName}")
                if ((appDir.exists() || appDir.mkdirs()) && appDir.canWrite()) {
                    return appDir
                }
            }
        }
        return File(context.filesDir, "vert_dl_work/${category.folderName}").apply { mkdirs() }
    }

    fun getAppAudioDir(context: Context): File {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (publicDir != null) {
                val appDir = File(publicDir, "vert-dl/Converted")
                if ((appDir.exists() || appDir.mkdirs()) && appDir.canWrite()) {
                    return appDir
                }
            }
        }
        return File(context.filesDir, "vert_dl_work/Converted").apply { mkdirs() }
    }

    fun isInternalAppWorkingFile(context: Context, file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        if (canonical.isBlank()) return false
        val privateRoots = listOfNotNull(
            context.filesDir,
            context.cacheDir,
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        ).mapNotNull { dir ->
            runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
                .trimEnd('/')
                .takeIf { it.isNotBlank() && it != "/" }
        }
        return privateRoots.any { root -> canonical.startsWith("$root/") || canonical == root }
    }

    /**
     * Indexes or publishes a completed download/audio file into Android's public MediaStore.
     * Downloads go into Download/vert-dl/{Videos,Musics,Compressed,Others}, while converted
     * video-to-audio files stay in their own Download/vert-dl/Converted folder.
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
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = if (isAudio) {
            "${Environment.DIRECTORY_DOWNLOADS}/vert-dl/Converted"
        } else {
            val sub = (category ?: DownloadCategory.OTHERS).folderName
            "${Environment.DIRECTORY_DOWNLOADS}/vert-dl/$sub"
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
        if (uriString.isNullOrBlank()) return "Default (vert-dl)"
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

    fun openTaskMedia(context: Context, task: DownloadTaskEntity) {
        val outputFile = task.outputFilePath.takeIf { it.isNotBlank() }?.let(::File)
        if (outputFile != null && outputFile.exists()) {
            openFileWithExternalApp(context, outputFile, task.mimeType)
            return
        }

        val exportedUris = parseExportedUris(task.exportedUrisJson)
        val convertedFile = task.convertedAudioPath?.takeIf { it.isNotBlank() }?.let(::File)
        val audioMime = convertedFile?.name?.let { LinkResolver.guessMimeFromFileName(it) }
            ?: task.audioFormat.mimeType

        val audioUris = selectAudioUriCandidates(exportedUris, convertedFile)
        for (uriStr in audioUris) {
            if (openUriWithExternalApp(context, uriStr, audioMime)) return
        }

        if (convertedFile != null && convertedFile.exists()) {
            openFileWithExternalApp(context, convertedFile, audioMime)
            return
        }

        val fallbackMime = if (convertedFile != null) audioMime else task.mimeType
        for (uriStr in exportedUris) {
            if (uriStr !in audioUris && openUriWithExternalApp(context, uriStr, fallbackMime)) {
                return
            }
        }

        runCatching {
            Toast.makeText(context, "File no longer exists on device", Toast.LENGTH_SHORT).show()
        }
    }

    fun openDefaultVertDlFolder(context: Context): Boolean {
        val defaultDir = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?.let { File(it, "vert-dl") }
        }.getOrNull()
        return openFolder(
            context = context,
            customTreeUri = null,
            targetRelativePath = DEFAULT_DOWNLOAD_RELATIVE_PATH,
            fallbackDir = defaultDir
        )
    }

    fun openFolderForTask(context: Context, task: DownloadTaskEntity): Boolean {
        val target = resolveTaskFolderTarget(task)
        return openFolder(
            context = context,
            customTreeUri = target.customTreeUri,
            targetRelativePath = target.relativePath,
            fallbackDir = target.fallbackDir
        )
    }

    fun openContainingFolder(context: Context, file: File) {
        val folder = file.parentFile ?: return
        val relPath = extractRelativePathFromFile(folder) ?: DEFAULT_DOWNLOAD_RELATIVE_PATH
        openFolder(
            context = context,
            customTreeUri = null,
            targetRelativePath = relPath,
            fallbackDir = folder
        )
    }

    fun openFolder(
        context: Context,
        customTreeUri: String? = null,
        targetRelativePath: String = DEFAULT_DOWNLOAD_RELATIVE_PATH,
        fallbackDir: File? = null
    ): Boolean {
        // 1) Configured SAF tree URI: resolve via buildDocumentUriUsingTree and launch ACTION_VIEW
        if (!customTreeUri.isNullOrBlank()) {
            val treeUri = runCatching { Uri.parse(customTreeUri.trim()) }.getOrNull()
            if (treeUri != null) {
                val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                val docUri = if (!docId.isNullOrBlank()) {
                    runCatching { DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) }.getOrNull()
                } else {
                    treeUri
                }
                if (docUri != null) {
                    if (tryStartFolderViewIntent(
                            context = context,
                            uri = docUri,
                            mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                            grantUriPermissions = true
                        )
                    ) {
                        return true
                    }
                    if (tryStartFolderViewIntent(
                            context = context,
                            uri = docUri,
                            mimeType = "resource/folder",
                            grantUriPermissions = true
                        )
                    ) {
                        return true
                    }
                }
            }
        }

        // 2) Primary external storage DocumentsUI URI for the target relative path
        val cleanRel = targetRelativePath.trim().trim('/').ifEmpty { DEFAULT_DOWNLOAD_RELATIVE_PATH }
        val primaryDocUri = runCatching {
            DocumentsContract.buildDocumentUri(
                EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY,
                buildPrimaryExternalDocumentId(cleanRel)
            )
        }.getOrNull()
        if (primaryDocUri != null &&
            tryStartFolderViewIntent(
                context = context,
                uri = primaryDocUri,
                mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                grantUriPermissions = false
            )
        ) {
            return true
        }

        // 3) Third-party file manager directory intent ("resource/folder") via FileProvider or doc URI
        val resolvedDir = resolveExistingOrCreatableFolder(fallbackDir, cleanRel)
        if (resolvedDir != null) {
            val folderUri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", resolvedDir)
            }.getOrNull()
            if (folderUri != null &&
                tryStartFolderViewIntent(
                    context = context,
                    uri = folderUri,
                    mimeType = "resource/folder",
                    grantUriPermissions = true
                )
            ) {
                return true
            }
        }
        if (primaryDocUri != null &&
            tryStartFolderViewIntent(
                context = context,
                uri = primaryDocUri,
                mimeType = "resource/folder",
                grantUriPermissions = false
            )
        ) {
            return true
        }

        // 4) Final fallback: system Downloads viewer + path toast
        val displayLocation = resolvedDir?.absolutePath ?: cleanRel
        runCatching {
            Toast.makeText(context, "Saved in: $displayLocation", Toast.LENGTH_LONG).show()
        }
        return runCatching {
            val downloadsIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(downloadsIntent)
            true
        }.getOrDefault(false)
    }

    internal fun buildPrimaryExternalDocumentId(relativePath: String): String {
        val clean = relativePath.trim().trim('/')
        return if (clean.isEmpty()) "primary:" else "primary:$clean"
    }

    internal fun extractRelativePathFromFile(
        folder: File,
        storageRoot: File? = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
    ): String? {
        val rootPath = storageRoot?.let {
            runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)
        } ?: return null
        val folderPath = runCatching { folder.canonicalPath }.getOrDefault(folder.absolutePath)
        val relPath = when {
            folderPath == rootPath -> ""
            folderPath.startsWith("$rootPath/") -> folderPath.removePrefix("$rootPath/")
            else -> return null
        }
        val normalized = relPath.trimStart('/')
        if (normalized.equals("Android/data", ignoreCase = true) ||
            normalized.startsWith("Android/data/", ignoreCase = true) ||
            normalized.equals("Android/obb", ignoreCase = true) ||
            normalized.startsWith("Android/obb/", ignoreCase = true)
        ) {
            return null
        }
        return relPath
    }

    internal fun resolveTaskFolderTarget(
        task: DownloadTaskEntity,
        storageRoot: File? = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
    ): TaskFolderTarget {
        val customFolderUri = runCatching {
            json.decodeFromString<ProtocolDownloadConfig>(task.protocolMetadataJson)
                .customFolderUri
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()

        val outputFile = task.outputFilePath.takeIf { it.isNotBlank() }?.let(::File)
        val convertedFile = task.convertedAudioPath?.takeIf { it.isNotBlank() }?.let(::File)
        val outputExists = outputFile?.exists() == true
        val category = LinkResolver.classifyCategory(task.fileName, task.mimeType)
        val categoryRelativePath = "$DEFAULT_DOWNLOAD_RELATIVE_PATH/${category.folderName}"

        if (outputExists && outputFile != null) {
            val parent = outputFile.parentFile
            val rel = parent?.let { extractRelativePathFromFile(it, storageRoot) } ?: categoryRelativePath
            return TaskFolderTarget(
                customTreeUri = customFolderUri,
                relativePath = rel,
                fallbackDir = parent
            )
        }

        if (convertedFile != null) {
            val parent = convertedFile.parentFile
            val rel = parent?.let { extractRelativePathFromFile(it, storageRoot) } ?: DEFAULT_AUDIO_RELATIVE_PATH
            return TaskFolderTarget(
                customTreeUri = null,
                relativePath = rel,
                fallbackDir = parent
            )
        }

        if (customFolderUri != null) {
            return TaskFolderTarget(
                customTreeUri = customFolderUri,
                relativePath = categoryRelativePath,
                fallbackDir = outputFile?.parentFile
            )
        }

        if (outputFile != null) {
            val parent = outputFile.parentFile
            val rel = parent?.let { extractRelativePathFromFile(it, storageRoot) } ?: categoryRelativePath
            return TaskFolderTarget(
                customTreeUri = null,
                relativePath = rel,
                fallbackDir = parent
            )
        }

        val exportedUris = parseExportedUris(task.exportedUrisJson)
        if (exportedUris.any(::isAudioUri)) {
            return TaskFolderTarget(
                customTreeUri = null,
                relativePath = DEFAULT_AUDIO_RELATIVE_PATH,
                fallbackDir = null
            )
        }

        return TaskFolderTarget(
            customTreeUri = null,
            relativePath = categoryRelativePath,
            fallbackDir = null
        )
    }

    internal fun parseExportedUris(exportedUrisJson: String): List<String> =
        runCatching { json.decodeFromString<List<String>>(exportedUrisJson) }
            .getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    internal fun selectAudioUriCandidates(
        exportedUris: List<String>,
        convertedFile: File?
    ): List<String> {
        if (exportedUris.isEmpty()) return emptyList()
        val convertedName = convertedFile?.name
        return exportedUris.filter { uriStr ->
            isAudioUri(uriStr) || (convertedName != null && uriStr.contains(convertedName, ignoreCase = true))
        }
    }

    private fun isAudioUri(uriString: String): Boolean {
        if (uriString.contains("/audio/", ignoreCase = true) ||
            uriString.contains("/converted/", ignoreCase = true)
        ) {
            return true
        }
        val pathPart = uriString.substringBefore('?').substringBefore('#')
        val ext = pathPart.substringAfterLast('.', "").lowercase()
        return ext in AUDIO_EXTENSIONS
    }

    fun openPathOrUri(context: Context, pathOrUri: String, mimeType: String?): Boolean {
        val trimmed = pathOrUri.trim()
        if (trimmed.isBlank()) return false
        if (trimmed.startsWith("content://", ignoreCase = true) || trimmed.startsWith("file://", ignoreCase = true)) {
            return openUriWithExternalApp(context, trimmed, mimeType)
        }
        val file = File(trimmed)
        if (!file.exists()) return false
        openFileWithExternalApp(context, file, mimeType)
        return true
    }

    private fun openUriWithExternalApp(context: Context, uriString: String, mimeType: String?): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val file = uri.path?.let(::File) ?: return false
            if (!file.exists()) return false
            openFileWithExternalApp(context, file, mimeType)
            return true
        }
        if (!uri.scheme.equals("content", ignoreCase = true)) return false

        val exists = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        if (!exists) return false

        val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
            ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolvedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(Intent.createChooser(intent, "Open with"))
            true
        }.getOrDefault(false)
    }

    private fun tryStartFolderViewIntent(
        context: Context,
        uri: Uri,
        mimeType: String,
        grantUriPermissions: Boolean
    ): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(
                if (grantUriPermissions) {
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                } else {
                    Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun resolveExistingOrCreatableFolder(fallbackDir: File?, cleanRel: String): File? {
        if (fallbackDir != null && (fallbackDir.exists() || fallbackDir.mkdirs())) {
            return fallbackDir
        }
        val storageCandidate = runCatching {
            File(Environment.getExternalStorageDirectory(), cleanRel)
        }.getOrNull()
        if (storageCandidate != null && (storageCandidate.exists() || storageCandidate.mkdirs())) {
            return storageCandidate
        }
        return fallbackDir?.parentFile?.takeIf { it.exists() }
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
