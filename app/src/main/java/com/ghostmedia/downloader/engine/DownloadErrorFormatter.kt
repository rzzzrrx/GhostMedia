package com.ghostmedia.downloader.engine

import com.ghostmedia.downloader.engine.download.ChunkHttpException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

enum class FailureCategory {
    RATE_LIMITED,
    CONNECTION_DROPPED,
    RESOLVER_FAILED,
    FILE_NOT_FOUND,
    SERVER_ERROR,
    UNKNOWN
}

data class FormattedDownloadError(
    val category: FailureCategory,
    val title: String,
    val detail: String,
    val nextStep: String
) {
    fun toDisplayMessage(): String = "$title: $detail\nNext: $nextStep"
}

class LinkResolutionException(
    val category: FailureCategory,
    val sourceLabel: String,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

object DownloadErrorFormatter {

    fun format(throwable: Throwable): FormattedDownloadError {
        if (throwable is LinkResolutionException) {
            return when (throwable.category) {
                FailureCategory.FILE_NOT_FOUND -> FormattedDownloadError(
                    category = FailureCategory.FILE_NOT_FOUND,
                    title = "File not found (${throwable.sourceLabel})",
                    detail = throwable.message ?: "The requested file was removed or does not exist.",
                    nextStep = "Check that the link is still active or request a new link."
                )
                FailureCategory.RATE_LIMITED -> FormattedDownloadError(
                    category = FailureCategory.RATE_LIMITED,
                    title = "Rate-limited (${throwable.sourceLabel})",
                    detail = throwable.message ?: "Too many requests or bandwidth quota reached.",
                    nextStep = "Wait a few minutes or lower connections in Settings, then tap Retry."
                )
                else -> FormattedDownloadError(
                    category = FailureCategory.RESOLVER_FAILED,
                    title = "Resolver failed (${throwable.sourceLabel})",
                    detail = throwable.message ?: "Could not extract a downloadable link.",
                    nextStep = "Verify the URL (and password if GoFile is protected), then tap Retry."
                )
            }
        }

        if (throwable is ChunkHttpException) {
            return when {
                throwable.statusCode == 429 -> {
                    val waitHint = throwable.retryAfterMs?.let { ms ->
                        val sec = (ms / 1000L).coerceAtLeast(1L)
                        " Server asked to wait ${sec}s."
                    }.orEmpty()
                    FormattedDownloadError(
                        category = FailureCategory.RATE_LIMITED,
                        title = "Rate-limited (HTTP 429)",
                        detail = "Server rejected requests after automatic retries.$waitHint",
                        nextStep = "Wait briefly or lower connections in Settings, then tap Retry to resume from the last saved chunk."
                    )
                }
                throwable.statusCode == 404 || throwable.statusCode == 410 || throwable.statusCode == 403 -> {
                    val reason = when (throwable.statusCode) {
                        404 -> "File not found on server (HTTP 404)."
                        410 -> "Download URL expired or removed (HTTP 410)."
                        else -> "Access denied or CDN link expired (HTTP 403)."
                    }
                    FormattedDownloadError(
                        category = FailureCategory.FILE_NOT_FOUND,
                        title = "File not found / Link expired (HTTP ${throwable.statusCode})",
                        detail = reason,
                        nextStep = "Tap Retry to refresh Mega/GoFile links from the last saved chunk, or update the URL."
                    )
                }
                throwable.statusCode >= 500 -> FormattedDownloadError(
                    category = FailureCategory.SERVER_ERROR,
                    title = "Server error (HTTP ${throwable.statusCode})",
                    detail = "Host returned HTTP ${throwable.statusCode} after 5 chunk retries.",
                    nextStep = "The host is temporarily overloaded — tap Retry later to resume from the last saved chunk."
                )
                else -> FormattedDownloadError(
                    category = FailureCategory.UNKNOWN,
                    title = "HTTP ${throwable.statusCode} error",
                    detail = throwable.message ?: "Unexpected HTTP response.",
                    nextStep = "Check link permissions and tap Retry to resume from the last saved chunk."
                )
            }
        }

        if (throwable is FileNotFoundException) {
            return FormattedDownloadError(
                category = FailureCategory.FILE_NOT_FOUND,
                title = "File not found",
                detail = throwable.message ?: "Target file is missing or inaccessible on storage.",
                nextStep = "Check storage availability or restart the download."
            )
        }

        val msg = throwable.message.orEmpty()
        if (throwable is EOFException ||
            throwable is ProtocolException ||
            throwable is SocketTimeoutException ||
            throwable is SocketException ||
            throwable is ConnectException ||
            throwable is UnknownHostException ||
            throwable is SSLException ||
            msg.contains("unexpected end of stream", ignoreCase = true)
        ) {
            val detail = when {
                throwable is UnknownHostException -> "Could not resolve host (offline or DNS failure)."
                throwable is SocketTimeoutException -> "Connection timed out while waiting for data."
                throwable is ConnectException -> "Could not connect to the remote server."
                throwable is SSLException -> "TLS/SSL handshake or encrypted stream dropped."
                msg.contains("unexpected end of stream", ignoreCase = true) || throwable is EOFException ->
                    "Server closed the stream early before finishing a chunk."
                else -> msg.ifBlank { "Network connection dropped during transfer." }
            }
            return FormattedDownloadError(
                category = FailureCategory.CONNECTION_DROPPED,
                title = "Connection dropped",
                detail = detail,
                nextStep = "Check your internet connection and tap Retry to resume from the last saved chunk."
            )
        }

        return FormattedDownloadError(
            category = FailureCategory.UNKNOWN,
            title = "Download interrupted",
            detail = msg.ifBlank { throwable::class.simpleName ?: "Unexpected error" },
            nextStep = "Tap Retry to resume from the last saved chunk."
        )
    }
}
