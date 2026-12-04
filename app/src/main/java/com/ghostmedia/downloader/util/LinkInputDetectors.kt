package com.ghostmedia.downloader.util

import com.ghostmedia.downloader.data.model.SourceType
import com.ghostmedia.downloader.engine.protocol.YtDlpEngine
import com.ghostmedia.downloader.engine.resolver.LinkResolver

data class BatchUrlItem(
    val url: String,
    val suggestedFileName: String,
    val sourceType: SourceType
)

data class ClipboardDetectionResult(
    val rawText: String,
    val urls: List<String>
) {
    val isBatch: Boolean get() = urls.size > 1
    val primaryUrl: String get() = urls.first()
}

object BatchUrlParser {
    private val URL_REGEX = Regex("""(?:https?|ftp)://[^\s<>"'`【】「」『』《》]+""", RegexOption.IGNORE_CASE)
    private val TRAILING_PUNCTUATION = setOf(
        '.', ',', ';', ':', '!', '?', '>', '"', '\'',
        '。', '，', '；', '：', '！', '？', '、', '”', '’', '》', '」', '』', '】'
    )
    private val SHARE_TEXT_DELIMITERS = setOf('【', '】', '「', '」', '『', '』', '《', '》', '，', '。', '！', '？')
    private val BILIBILI_DOMAINS = setOf("bilibili.com", "bilibili.tv", "biliintl.com", "b23.tv", "bili2233.cn")

    fun parseUrls(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        URL_REGEX.findAll(rawText).forEach { match ->
            val cleaned = cleanTrailingPunctuation(match.value)
            if (isValidUrlShape(cleaned)) {
                seen.add(cleaned)
            }
        }
        return seen.toList()
    }

    fun extractPrimaryUrl(rawText: String): String? = parseUrls(rawText).firstOrNull()

    fun extractShareUrlOrKeep(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return rawInput
        val hasShareNoise = rawInput.any { it.isWhitespace() } ||
            !(trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("ftp://", ignoreCase = true)) ||
            trimmed.any { it in SHARE_TEXT_DELIMITERS }
        if (!hasShareNoise) return rawInput
        return extractPrimaryUrl(rawInput) ?: rawInput
    }

    fun isBilibiliUrl(url: String): Boolean {
        val host = LinkResolver.extractNormalizedHost(url) ?: return false
        return BILIBILI_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }
    }

    fun parseBatchItems(rawText: String): List<BatchUrlItem> {
        return parseUrls(rawText).map { url ->
            val sourceType = detectSourceType(url)
            val suggestedName = if (sourceType == SourceType.YTDLP) {
                YtDlpEngine.placeholderTitleForUrl(url)
            } else {
                LinkResolver.extractFileName(null, url, null)
            }
            BatchUrlItem(
                url = url,
                suggestedFileName = suggestedName,
                sourceType = sourceType
            )
        }
    }

    fun detectSourceType(url: String): SourceType {
        val trimmed = extractShareUrlOrKeep(url).trim()
        val pathOnly = trimmed.substringBefore('?').substringBefore('#').lowercase()
        return when {
            trimmed.startsWith("ftp://", ignoreCase = true) -> SourceType.FTP
            trimmed.contains("mega.nz/", ignoreCase = true) ||
                trimmed.contains("mega.co.nz/", ignoreCase = true) -> SourceType.MEGA
            trimmed.contains("gofile.io/", ignoreCase = true) -> SourceType.GOFILE
            isBilibiliUrl(trimmed) || LinkResolver.isYtDlpUrl(trimmed) -> SourceType.YTDLP
            pathOnly.endsWith(".m3u8") -> SourceType.HLS
            pathOnly.endsWith(".mpd") -> SourceType.DASH
            else -> SourceType.DIRECT
        }
    }

    private fun cleanTrailingPunctuation(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty()) {
            val last = s.last()
            val shouldTrim = when (last) {
                ')' -> s.count { it == ')' } > s.count { it == '(' }
                ']' -> s.count { it == ']' } > s.count { it == '[' }
                '）' -> s.count { it == '）' } > s.count { it == '（' }
                in TRAILING_PUNCTUATION -> true
                else -> false
            }
            if (!shouldTrim) break
            s = s.dropLast(1)
        }
        return s
    }

    private fun isValidUrlShape(url: String): Boolean {
        val afterScheme = url.substringAfter("://", "")
        if (afterScheme.isBlank()) return false
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        return host.isNotBlank() && !host.startsWith('.')
    }
}

object ClipboardLinkDetector {

    private val DOWNLOAD_EXTENSIONS = setOf(
        // Video
        "mp4", "mkv", "webm", "mov", "avi", "flv", "wmv", "ts", "m4v", "3gp", "mpg", "mpeg",
        // Streams
        "m3u8", "mpd",
        // Audio
        "mp3", "m4a", "aac", "opus", "ogg", "flac", "wav", "mka", "wma",
        // Archives / Disk / Installers / Binaries
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz", "zst",
        "iso", "img", "bin", "apk", "apks", "xapk", "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage",
        // Documents / Torrents
        "pdf", "epub", "mobi", "torrent"
    )

    private val DOWNLOAD_HINTS = listOf(
        "/download",
        "/dl/",
        "download=",
        "dl=",
        "filename=",
        "response-content-disposition",
        "attachment"
    )

    fun detectDownloadLinks(clipboardText: String?): List<String> {
        if (clipboardText.isNullOrBlank()) return emptyList()
        return BatchUrlParser.parseUrls(clipboardText).filter { isLikelyDownloadLink(it) }
    }

    fun classifyClipboardText(
        clipboardText: String?,
        lastHandledText: String?
    ): ClipboardDetectionResult? {
        if (clipboardText.isNullOrBlank() || clipboardText == lastHandledText) return null
        val links = detectDownloadLinks(clipboardText)
        if (links.isEmpty()) return null
        return ClipboardDetectionResult(rawText = clipboardText, urls = links)
    }

    fun isLikelyDownloadLink(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return false

        val sourceType = BatchUrlParser.detectSourceType(trimmed)
        if (sourceType != SourceType.DIRECT) {
            return true
        }

        val cleanPath = trimmed.substringBefore('?').substringBefore('#').lowercase()
        val ext = cleanPath.substringAfterLast('/', "").substringAfterLast('.', "")
        if (ext in DOWNLOAD_EXTENSIONS) {
            return true
        }

        val lower = trimmed.lowercase()
        return DOWNLOAD_HINTS.any { hint -> lower.contains(hint) }
    }
}
