package com.vertdl.downloader.engine.resolver

import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.ProxyConfig
import com.vertdl.downloader.data.model.SourceType
import com.vertdl.downloader.data.model.StreamQualityOption
import com.vertdl.downloader.data.settings.AppSettings
import com.vertdl.downloader.engine.FailureCategory
import com.vertdl.downloader.engine.LinkResolutionException
import com.vertdl.downloader.engine.download.ChunkHttpException
import com.vertdl.downloader.engine.download.SegmentedDownloadEngine
import com.vertdl.downloader.engine.protocol.DashParser
import com.vertdl.downloader.engine.protocol.FtpDownloadEngine
import com.vertdl.downloader.engine.protocol.HlsParser
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

data class ResolvedMedia(
    val originalUrl: String,
    val directUrl: String,
    val fileName: String,
    val totalBytes: Long,
    val supportsRange: Boolean,
    val mimeType: String?,
    val headers: Map<String, String>,
    val sourceType: SourceType,
    val megaKeyHex: String? = null,
    val megaNonceHex: String? = null,
    val availableQualities: List<StreamQualityOption> = emptyList(),
    val isLiveStream: Boolean = false
)

class LinkResolver(
    private val httpClient: OkHttpClient,
    private val ftpEngine: FtpDownloadEngine = FtpDownloadEngine()
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun resolve(
        url: String,
        password: String? = null,
        customHeaders: Map<String, String> = emptyMap(),
        userAgent: String = AppSettings.DEFAULT_USER_AGENT,
        includePlaylist: Boolean = false,
        httpClientOverride: OkHttpClient? = null,
        proxyConfig: ProxyConfig? = null
    ): List<ResolvedMedia> = withContext(Dispatchers.IO) {
        val activeClient = httpClientOverride ?: httpClient
        val trimmed = url.trim()
        when (detectSourceType(trimmed)) {
            SourceType.MEGA -> listOf(resolveMega(trimmed, userAgent, activeClient))
            SourceType.GOFILE -> resolveGoFile(trimmed, password, userAgent, activeClient)
            SourceType.FTP -> listOf(resolveFtp(trimmed, proxyConfig))
            SourceType.HLS -> listOf(resolveHls(trimmed, customHeaders, userAgent, activeClient))
            SourceType.DASH -> listOf(resolveDash(trimmed, customHeaders, userAgent, activeClient))
            SourceType.YTDLP -> listOf(buildYtDlpResolvedMedia(trimmed))
            SourceType.DIRECT -> listOf(resolveDirect(trimmed, customHeaders, userAgent, activeClient))
        }
    }

    fun detectSourceType(url: String): SourceType {
        val trimmed = url.trim()
        val pathOnly = trimmed.substringBefore('?').substringBefore('#').lowercase()
        return when {
            trimmed.startsWith("ftp://", ignoreCase = true) -> SourceType.FTP
            isMegaUrl(trimmed) -> SourceType.MEGA
            isGoFileUrl(trimmed) -> SourceType.GOFILE
            isYtDlpUrl(trimmed) -> SourceType.YTDLP
            pathOnly.endsWith(".m3u8") -> SourceType.HLS
            pathOnly.endsWith(".mpd") -> SourceType.DASH
            else -> SourceType.DIRECT
        }
    }

    private fun isMegaUrl(url: String): Boolean =
        url.contains("mega.nz/", ignoreCase = true) || url.contains("mega.co.nz/", ignoreCase = true)

    private fun isGoFileUrl(url: String): Boolean =
        url.contains("gofile.io/", ignoreCase = true)

    private suspend fun resolveFtp(url: String, proxyConfig: ProxyConfig? = null): ResolvedMedia {
        val target = FtpDownloadEngine.parseFtpUrl(url)
        val size = runCatching { ftpEngine.probeSize(url, proxyConfig) }.getOrDefault(-1L)
        return ResolvedMedia(
            originalUrl = url,
            directUrl = url,
            fileName = sanitizeFileName(target.fileName),
            totalBytes = size,
            supportsRange = true,
            mimeType = guessMimeFromFileName(target.fileName),
            headers = emptyMap(),
            sourceType = SourceType.FTP
        )
    }

    private fun resolveHls(
        url: String,
        customHeaders: Map<String, String>,
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): ResolvedMedia {
        val headers = buildMap {
            put("User-Agent", userAgent)
            putAll(customHeaders)
        }
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val text = activeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ChunkHttpException(resp.code, SegmentedDownloadEngine.parseRetryAfterMs(resp.header("Retry-After")), "HTTP ${resp.code} fetching HLS playlist")
            }
            resp.body?.string() ?: throw IOException("Empty HLS playlist")
        }
        val qualities = if (HlsParser.isMasterPlaylist(text)) {
            HlsParser.parseMasterPlaylist(url, text)
        } else {
            emptyList()
        }
        val firstMediaUrl = qualities.firstOrNull()?.url ?: url
        val mediaText = if (firstMediaUrl == url) {
            text
        } else {
            val mReq = Request.Builder().url(firstMediaUrl).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
            activeClient.newCall(mReq).execute().use { it.body?.string().orEmpty() }
        }
        val isLive = mediaText.isNotBlank() && HlsParser.parseMediaPlaylist(firstMediaUrl, mediaText).isLive
        val baseName = extractFileName(null, url, "video/mp4")
            .substringBeforeLast('.')
            .ifBlank { "hls_stream_${System.currentTimeMillis()}" }
        val ext = if (isLive) "ts" else "mp4"
        return ResolvedMedia(
            originalUrl = url,
            directUrl = firstMediaUrl,
            fileName = sanitizeFileName("$baseName.$ext"),
            totalBytes = -1L,
            supportsRange = false,
            mimeType = if (isLive) "video/mp2t" else "video/mp4",
            headers = headers,
            sourceType = SourceType.HLS,
            availableQualities = qualities,
            isLiveStream = isLive
        )
    }

    private fun resolveDash(
        url: String,
        customHeaders: Map<String, String>,
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): ResolvedMedia {
        val headers = buildMap {
            put("User-Agent", userAgent)
            putAll(customHeaders)
        }
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val xmlText = activeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ChunkHttpException(resp.code, SegmentedDownloadEngine.parseRetryAfterMs(resp.header("Retry-After")), "HTTP ${resp.code} fetching DASH MPD")
            }
            resp.body?.string() ?: throw IOException("Empty DASH MPD")
        }
        val qualities = DashParser.parseMpdQualities(url, xmlText)
        val baseName = extractFileName(null, url, "video/mp4")
            .substringBeforeLast('.')
            .ifBlank { "dash_stream_${System.currentTimeMillis()}" }
        return ResolvedMedia(
            originalUrl = url,
            directUrl = url,
            fileName = sanitizeFileName("$baseName.mp4"),
            totalBytes = -1L,
            supportsRange = true,
            mimeType = "video/mp4",
            headers = headers,
            sourceType = SourceType.DASH,
            availableQualities = qualities
        )
    }

    /**
     * Resolves public Mega.nz file links:
     * - https://mega.nz/file/<id>#<key>
     * - https://mega.nz/#!<id>!<key>
     */
    internal fun resolveMega(
        url: String,
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): ResolvedMedia {
        val parsed = parseMegaUrl(url)
            ?: throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "Mega",
                "Unsupported Mega URL format. Expected https://mega.nz/file/<id>#<key>"
            )

        val fileKey = runCatching { MegaCrypto.parseFileKey(parsed.key) }.getOrElse { err ->
            throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "Mega",
                err.message ?: "Invalid Mega decryption key in URL",
                err
            )
        }
        val payload = """[{"a":"g","g":1,"p":"${parsed.fileId}"}]"""
        val request = Request.Builder()
            .url("https://g.api.mega.nz/cs?id=1")
            .header("User-Agent", userAgent)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()

        val bodyText = activeClient.newCall(request).execute().use { resp ->
            if (resp.code == 429) {
                throw LinkResolutionException(FailureCategory.RATE_LIMITED, "Mega", "Mega API rate-limited (HTTP 429)")
            }
            if (!resp.isSuccessful) {
                throw LinkResolutionException(
                    FailureCategory.RESOLVER_FAILED,
                    "Mega",
                    "Mega API returned HTTP ${resp.code}"
                )
            }
            resp.body?.string() ?: throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "Mega",
                "Empty Mega API response"
            )
        }

        val root = json.parseToJsonElement(bodyText)
        if (root is JsonArray && root.isNotEmpty()) {
            val first = root[0]
            if (first is JsonObject) {
                val errCode = first["e"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                if (errCode != null && errCode < 0) {
                    throw megaErrorToException(errCode)
                }
                val directUrl = first["g"]?.jsonPrimitive?.contentOrNull
                    ?: throw LinkResolutionException(
                        FailureCategory.RESOLVER_FAILED,
                        "Mega",
                        "Mega did not return a download URL"
                    )
                val size = first["s"]?.jsonPrimitive?.longOrNull ?: -1L
                val attrB64 = first["at"]?.jsonPrimitive?.contentOrNull
                val fileName = attrB64?.let { MegaCrypto.decryptFileName(it, fileKey.aesKey) }
                    ?.takeIf { it.isNotBlank() }
                    ?: "mega_${parsed.fileId}.bin"

                return ResolvedMedia(
                    originalUrl = url,
                    directUrl = directUrl,
                    fileName = sanitizeFileName(fileName),
                    totalBytes = size,
                    supportsRange = true,
                    mimeType = guessMimeFromFileName(fileName),
                    headers = mapOf("User-Agent" to userAgent),
                    sourceType = SourceType.MEGA,
                    megaKeyHex = fileKey.aesKeyHex(),
                    megaNonceHex = fileKey.nonceHex()
                )
            } else {
                val errCode = first.jsonPrimitive.contentOrNull?.toIntOrNull()
                if (errCode != null && errCode < 0) {
                    throw megaErrorToException(errCode)
                }
            }
        }
        throw LinkResolutionException(
            FailureCategory.RESOLVER_FAILED,
            "Mega",
            "Unexpected Mega API response"
        )
    }

    private fun megaErrorToException(errCode: Int): LinkResolutionException {
        val category = when (errCode) {
            -9 -> FailureCategory.FILE_NOT_FOUND
            -17 -> FailureCategory.RATE_LIMITED
            else -> FailureCategory.RESOLVER_FAILED
        }
        return LinkResolutionException(
            category = category,
            sourceLabel = "Mega",
            message = "Mega API error $errCode (${describeMegaError(errCode)})"
        )
    }

    /**
     * Resolves GoFile links (`https://gofile.io/d/<contentId>`) using a guest account token.
     */
    internal fun resolveGoFile(
        url: String,
        password: String?,
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): List<ResolvedMedia> {
        val contentId = extractGoFileContentId(url)
            ?: throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "GoFile",
                "Could not extract GoFile content ID from URL"
            )

        val token = createGoFileGuestToken(userAgent, activeClient)

        val apiUrl = buildString {
            append("https://api.gofile.io/contents/")
            append(contentId)
            append("?wt=4fd6sg89d7s6")
            if (!password.isNullOrBlank()) {
                append("&password=")
                append(sha256Hex(password))
            }
        }

        val request = Request.Builder()
            .url(apiUrl)
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .get()
            .build()

        val bodyText = activeClient.newCall(request).execute().use { resp ->
            when (resp.code) {
                404 -> throw LinkResolutionException(FailureCategory.FILE_NOT_FOUND, "GoFile", "GoFile link not found (HTTP 404)")
                429 -> throw LinkResolutionException(FailureCategory.RATE_LIMITED, "GoFile", "GoFile API rate-limited (HTTP 429)")
            }
            if (!resp.isSuccessful) {
                throw LinkResolutionException(
                    FailureCategory.RESOLVER_FAILED,
                    "GoFile",
                    "GoFile API returned HTTP ${resp.code}"
                )
            }
            resp.body?.string() ?: throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "GoFile",
                "Empty GoFile API response"
            )
        }

        return parseGoFileContentResponse(
            originalUrl = url,
            bodyText = bodyText,
            token = token,
            userAgent = userAgent
        )
    }

    internal fun parseGoFileContentResponse(
        originalUrl: String,
        bodyText: String,
        token: String,
        userAgent: String
    ): List<ResolvedMedia> {
        val root = json.parseToJsonElement(bodyText).jsonObject
        val status = root["status"]?.jsonPrimitive?.contentOrNull
        if (status != "ok") {
            val cat = if (status?.contains("notFound", ignoreCase = true) == true) {
                FailureCategory.FILE_NOT_FOUND
            } else {
                FailureCategory.RESOLVER_FAILED
            }
            throw LinkResolutionException(cat, "GoFile", "GoFile error status: ${status ?: "unknown"}")
        }

        val data = root["data"]?.jsonObject
            ?: throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "GoFile", "GoFile response missing data object")

        val results = mutableListOf<ResolvedMedia>()
        val headers = mapOf(
            "Cookie" to "accountToken=$token",
            "User-Agent" to userAgent,
            "Referer" to "https://gofile.io/"
        )

        fun collectFile(obj: JsonObject) {
            val type = obj["type"]?.jsonPrimitive?.contentOrNull
            if (type == "file") {
                val link = obj["link"]?.jsonPrimitive?.contentOrNull ?: return
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "gofile_download.bin"
                val size = obj["size"]?.jsonPrimitive?.longOrNull ?: -1L
                val mime = obj["mimetype"]?.jsonPrimitive?.contentOrNull
                results += ResolvedMedia(
                    originalUrl = originalUrl,
                    directUrl = link,
                    fileName = sanitizeFileName(name),
                    totalBytes = size,
                    supportsRange = true,
                    mimeType = mime ?: guessMimeFromFileName(name),
                    headers = headers,
                    sourceType = SourceType.GOFILE
                )
            }
        }

        val children = data["children"]?.jsonObject
        if (children != null && children.isNotEmpty()) {
            children.values.forEach { child ->
                if (child is JsonObject) collectFile(child)
            }
        } else {
            collectFile(data)
        }

        if (results.isEmpty()) {
            throw LinkResolutionException(
                FailureCategory.FILE_NOT_FOUND,
                "GoFile",
                "No downloadable files found in GoFile link (folder may require a password or be empty)"
            )
        }
        return results
    }

    private fun createGoFileGuestToken(
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): String {
        val req = Request.Builder()
            .url("https://api.gofile.io/accounts")
            .header("User-Agent", userAgent)
            .post(buildJsonObject { }.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val bodyText = activeClient.newCall(req).execute().use { resp ->
            if (resp.code == 429) {
                throw LinkResolutionException(FailureCategory.RATE_LIMITED, "GoFile", "GoFile token API rate-limited (HTTP 429)")
            }
            if (!resp.isSuccessful) {
                throw LinkResolutionException(
                    FailureCategory.RESOLVER_FAILED,
                    "GoFile",
                    "GoFile account creation failed: HTTP ${resp.code}"
                )
            }
            resp.body?.string() ?: throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "GoFile",
                "Empty GoFile account response"
            )
        }

        val root = json.parseToJsonElement(bodyText).jsonObject
        val status = root["status"]?.jsonPrimitive?.contentOrNull
        if (status != "ok") {
            throw LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "GoFile",
                "GoFile guest token failed: ${status ?: "unknown"}"
            )
        }
        return root["data"]?.jsonObject?.get("token")?.jsonPrimitive?.contentOrNull
            ?: throw LinkResolutionException(FailureCategory.RESOLVER_FAILED, "GoFile", "GoFile response missing guest token")
    }

    /**
     * Probes a direct HTTP/HTTPS URL via HEAD (with fallback to `Range: bytes=0-0` GET)
     * to determine filename, Content-Length, and byte-range support.
     */
    internal fun resolveDirect(
        url: String,
        customHeaders: Map<String, String>,
        userAgent: String,
        activeClient: OkHttpClient = httpClient
    ): ResolvedMedia {
        val baseHeaders = buildMap {
            put("User-Agent", userAgent)
            putAll(customHeaders)
        }

        // Try HEAD first
        val headReq = Request.Builder().url(url).apply {
            baseHeaders.forEach { (k, v) -> header(k, v) }
            head()
        }.build()

        var contentLength = -1L
        var acceptRanges = false
        var contentDisposition: String? = null
        var contentType: String? = null
        var finalUrl = url
        var redirectedYtDlp: ResolvedMedia? = null

        runCatching {
            activeClient.newCall(headReq).execute().use { resp ->
                finalUrl = resp.request.url.toString()
                redirectedYtDlp = checkYtDlpRedirect(resp)
                if (redirectedYtDlp == null && resp.isSuccessful) {
                    contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    acceptRanges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                    contentDisposition = resp.header("Content-Disposition")
                    contentType = resp.header("Content-Type")?.substringBefore(';')?.trim()
                }
            }
        }
        redirectedYtDlp?.let { return it }

        // Many CDNs ignore HEAD or omit Accept-Ranges on HEAD; confirm with a 1-byte Range GET
        if (!acceptRanges || contentLength <= 0L) {
            val probeReq = Request.Builder().url(finalUrl).apply {
                baseHeaders.forEach { (k, v) -> header(k, v) }
                header("Range", "bytes=0-0")
                get()
            }.build()

            activeClient.newCall(probeReq).execute().use { resp ->
                finalUrl = resp.request.url.toString()
                checkYtDlpRedirect(resp)?.let { return it }
                if (!resp.isSuccessful && resp.code != 206) {
                    val retryAfterMs = SegmentedDownloadEngine.parseRetryAfterMs(resp.header("Retry-After"))
                    throw ChunkHttpException(
                        statusCode = resp.code,
                        retryAfterMs = retryAfterMs,
                        message = "HTTP ${resp.code} while probing URL"
                    )
                }
                if (resp.code == 206) {
                    acceptRanges = true
                    val cr = resp.header("Content-Range") // e.g. bytes 0-0/123456
                    val parsedTotal = cr?.substringAfterLast('/')?.toLongOrNull()
                    if (parsedTotal != null && parsedTotal > 0L) {
                        contentLength = parsedTotal
                    }
                } else if (resp.isSuccessful && contentLength <= 0L) {
                    contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
                if (contentDisposition == null) {
                    contentDisposition = resp.header("Content-Disposition")
                }
                if (contentType == null) {
                    contentType = resp.header("Content-Type")?.substringBefore(';')?.trim()
                }
            }
        }

        if (isYtDlpUrl(finalUrl)) {
            return buildYtDlpResolvedMedia(finalUrl)
        }

        val fileName = extractFileName(contentDisposition, finalUrl, contentType)
        return ResolvedMedia(
            originalUrl = url,
            directUrl = finalUrl,
            fileName = sanitizeFileName(fileName),
            totalBytes = contentLength,
            supportsRange = acceptRanges && contentLength > 0L,
            mimeType = contentType ?: guessMimeFromFileName(fileName),
            headers = baseHeaders,
            sourceType = SourceType.DIRECT
        )
    }

    private fun checkYtDlpRedirect(resp: Response): ResolvedMedia? {
        val requestUrl = resp.request.url.toString()
        if (isYtDlpUrl(requestUrl)) {
            return buildYtDlpResolvedMedia(requestUrl)
        }
        val locationHeader = resp.header("Location") ?: return null
        val resolvedLocation = runCatching { resp.request.url.resolve(locationHeader)?.toString() }.getOrNull()
        if (!resolvedLocation.isNullOrBlank() && isYtDlpUrl(resolvedLocation)) {
            return buildYtDlpResolvedMedia(resolvedLocation)
        }
        return null
    }

    private fun buildYtDlpResolvedMedia(rawUrl: String): ResolvedMedia {
        val normalized = YtDlpEngine.normalizeYtDlpUrl(rawUrl)
        return ResolvedMedia(
            originalUrl = normalized,
            directUrl = normalized,
            fileName = YtDlpEngine.placeholderTitleForUrl(normalized),
            totalBytes = -1L,
            supportsRange = true,
            mimeType = "video/mp4",
            headers = emptyMap(),
            sourceType = SourceType.YTDLP,
            availableQualities = YtDlpEngine.defaultQualityPresets()
        )
    }

    companion object {
        private val MEGA_FILE_REGEX =
            Regex("""mega(?:\.co)?\.nz/file/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)""")
        private val MEGA_LEGACY_REGEX =
            Regex("""mega(?:\.co)?\.nz/#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)""")
        private val GOFILE_REGEX =
            Regex("""gofile\.io/d/([A-Za-z0-9_-]+)""")
        private val CONTENT_DISP_UTF8 =
            Regex("""filename\*\s*=\s*UTF-8''([^;\r\n]+)""", RegexOption.IGNORE_CASE)
        private val CONTENT_DISP_PLAIN =
            Regex("""filename\s*=\s*"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)

        private val YOUTUBE_HOSTS = setOf(
            "youtube.com",
            "youtu.be",
            "youtube-nocookie.com"
        )

        private val BILIBILI_HOSTS = setOf(
            "bilibili.com",
            "bilibili.tv",
            "biliintl.com",
            "b23.tv",
            "bili2233.cn"
        )

        private val FACEBOOK_HOSTS = setOf(
            "facebook.com",
            "fb.watch",
            "fb.com"
        )

        private val INSTAGRAM_HOSTS = setOf(
            "instagram.com",
            "instagr.am"
        )

        private val TIKTOK_HOSTS = setOf(
            "tiktok.com"
        )

        private val TIKTOK_EXACT_HOSTS = setOf(
            "tiktokv.com"
        )

        private val YTDLP_HOSTS = YOUTUBE_HOSTS + BILIBILI_HOSTS + FACEBOOK_HOSTS + INSTAGRAM_HOSTS + TIKTOK_HOSTS

        data class ParsedMegaLink(val fileId: String, val key: String)

        internal fun extractNormalizedHost(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.isBlank()) return null
            val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val uriHost = runCatching { URI(candidate).host }.getOrNull()
            if (!uriHost.isNullOrBlank()) {
                return uriHost.lowercase().removePrefix("www.")
            }
            val afterScheme = candidate.substringAfter("://", "")
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val hostPart = authority.substringAfterLast('@').substringBefore(':')
            return hostPart.lowercase().removePrefix("www.").takeIf { it.isNotBlank() && !it.contains(' ') }
        }

        private fun hostMatchesDomains(host: String, domains: Set<String>): Boolean =
            domains.any { domain -> host == domain || host.endsWith(".$domain") }

        fun isYouTubeUrl(url: String): Boolean {
            val host = extractNormalizedHost(url) ?: return false
            return hostMatchesDomains(host, YOUTUBE_HOSTS)
        }

        fun isYouTubeShortsUrl(url: String): Boolean {
            if (!isYouTubeUrl(url)) return false
            val path = runCatching {
                val trimmed = url.trim()
                val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
                URI(candidate).rawPath.orEmpty()
            }.getOrElse {
                url.substringAfter("://", url).substringAfter('/', "").let { "/$it" }
            }.lowercase()
            return path.startsWith("/shorts/") ||
                path == "/shorts" ||
                path.startsWith("/reel/") ||
                path.startsWith("/reels/")
        }

        fun isBilibiliUrl(url: String): Boolean {
            val host = extractNormalizedHost(url) ?: return false
            return hostMatchesDomains(host, BILIBILI_HOSTS)
        }

        fun isFacebookUrl(url: String): Boolean {
            val host = extractNormalizedHost(url) ?: return false
            return hostMatchesDomains(host, FACEBOOK_HOSTS)
        }

        fun isInstagramUrl(url: String): Boolean {
            val host = extractNormalizedHost(url) ?: return false
            return hostMatchesDomains(host, INSTAGRAM_HOSTS)
        }

        fun isTikTokUrl(url: String): Boolean {
            val host = extractNormalizedHost(url) ?: return false
            return hostMatchesDomains(host, TIKTOK_HOSTS) || host in TIKTOK_EXACT_HOSTS
        }

        fun detectVideoPlatformLabel(url: String): String? = when {
            isYouTubeShortsUrl(url) -> "YouTube Shorts"
            isYouTubeUrl(url) -> "YouTube"
            isTikTokUrl(url) -> "TikTok"
            isInstagramUrl(url) -> "Instagram"
            isFacebookUrl(url) -> "Facebook"
            isBilibiliUrl(url) -> "Bilibili"
            else -> null
        }

        fun isYtDlpUrl(url: String): Boolean {
            val host = extractNormalizedHost(url)
            if (!host.isNullOrBlank()) {
                return hostMatchesDomains(host, YTDLP_HOSTS) || host in TIKTOK_EXACT_HOSTS
            }
            val lower = url.trim().lowercase()
            val allDomains = YTDLP_HOSTS + TIKTOK_EXACT_HOSTS
            return allDomains.any { domain ->
                lower.contains("://$domain") ||
                    lower.contains(".$domain") ||
                    lower.startsWith("$domain/")
            }
        }

        fun parseMegaUrl(url: String): ParsedMegaLink? {
            MEGA_FILE_REGEX.find(url)?.let {
                return ParsedMegaLink(it.groupValues[1], it.groupValues[2])
            }
            MEGA_LEGACY_REGEX.find(url)?.let {
                return ParsedMegaLink(it.groupValues[1], it.groupValues[2])
            }
            return null
        }

        fun extractGoFileContentId(url: String): String? =
            GOFILE_REGEX.find(url)?.groupValues?.getOrNull(1)

        fun extractFileName(
            contentDisposition: String?,
            url: String,
            mimeType: String?
        ): String {
            if (!contentDisposition.isNullOrBlank()) {
                CONTENT_DISP_UTF8.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { encoded ->
                    return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
                }
                CONTENT_DISP_PLAIN.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { plain ->
                    return plain.trim()
                }
            }
            val pathSegment = url.substringBefore('?').substringBefore('#')
                .substringAfterLast('/')
                .let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                .trim()

            if (pathSegment.isNotBlank() && pathSegment.contains('.')) {
                return pathSegment
            }
            val ext = mimeToExtension(mimeType)
            return if (pathSegment.isNotBlank()) "$pathSegment.$ext" else "download_${System.currentTimeMillis()}.$ext"
        }

        fun sanitizeFileName(name: String): String {
            val cleaned = name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()
            return cleaned.ifBlank { "download_${System.currentTimeMillis()}.bin" }
        }

        fun mimeToExtension(mimeType: String?): String = when (mimeType?.lowercase()) {
            "video/mp4" -> "mp4"
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/x-msvideo" -> "avi"
            "audio/mpeg" -> "mp3"
            "audio/mp4" -> "m4a"
            "audio/ogg", "audio/opus" -> "opus"
            "audio/flac" -> "flac"
            "audio/wav", "audio/x-wav" -> "wav"
            "application/zip", "application/x-zip-compressed" -> "zip"
            "application/vnd.rar", "application/x-rar-compressed" -> "rar"
            "application/x-7z-compressed" -> "7z"
            "application/x-tar" -> "tar"
            "application/gzip", "application/x-gzip" -> "gz"
            "application/x-bzip2" -> "bz2"
            "application/x-xz" -> "xz"
            "application/zstd" -> "zst"
            else -> "bin"
        }

        fun guessMimeFromFileName(name: String): String? {
            return when (name.substringAfterLast('.', "").lowercase()) {
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "avi" -> "video/x-msvideo"
                "flv" -> "video/x-flv"
                "ts" -> "video/mp2t"
                "mp3" -> "audio/mpeg"
                "m4a", "aac" -> "audio/mp4"
                "opus" -> "audio/opus"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "zip" -> "application/zip"
                "rar" -> "application/vnd.rar"
                "7z" -> "application/x-7z-compressed"
                "tar" -> "application/x-tar"
                "gz", "tgz" -> "application/gzip"
                "bz2", "tbz2" -> "application/x-bzip2"
                "xz", "txz" -> "application/x-xz"
                "zst" -> "application/zstd"
                "vtt" -> "text/vtt"
                "srt" -> "application/x-subrip"
                "ass", "ssa" -> "text/x-ssa"
                "lrc" -> "text/plain"
                "ttml" -> "application/ttml+xml"
                else -> null
            }
        }

        fun isLikelyVideoFile(name: String, mimeType: String?): Boolean {
            if (mimeType?.startsWith("video/", ignoreCase = true) == true) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "wmv", "ts", "m4v", "3gp")
        }

        fun isLikelyAudioFile(name: String, mimeType: String?): Boolean {
            if (mimeType?.startsWith("audio/", ignoreCase = true) == true) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in setOf("mp3", "m4a", "aac", "opus", "ogg", "flac", "wav", "mka", "wma")
        }

        private val COMPRESSED_EXTENSIONS = setOf(
            "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "zst", "cab", "lzma"
        )

        private val COMPRESSED_MIME_TYPES = setOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/x-rar-compressed",
            "application/vnd.rar",
            "application/x-7z-compressed",
            "application/gzip",
            "application/x-gzip",
            "application/x-tar",
            "application/x-bzip2",
            "application/x-xz",
            "application/zstd",
            "application/x-compressed"
        )

        fun isLikelyCompressedFile(name: String, mimeType: String?): Boolean {
            val normalizedMime = mimeType?.substringBefore(';')?.trim()?.lowercase()
            if (normalizedMime != null && normalizedMime in COMPRESSED_MIME_TYPES) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in COMPRESSED_EXTENSIONS
        }

        fun classifyCategory(name: String, mimeType: String?): DownloadCategory = when {
            isLikelyVideoFile(name, mimeType) -> DownloadCategory.VIDEOS
            isLikelyAudioFile(name, mimeType) -> DownloadCategory.MUSICS
            isLikelyCompressedFile(name, mimeType) -> DownloadCategory.COMPRESSED
            else -> DownloadCategory.OTHERS
        }

        fun parseHeadersText(raw: String): Map<String, String> = buildMap {
            raw.lineSequence().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        put(key, value)
                    }
                }
            }
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun describeMegaError(code: Int): String = when (code) {
            -2 -> "Invalid arguments"
            -9 -> "File or folder not found"
            -11 -> "Access denied"
            -16 -> "Account blocked"
            -17 -> "Bandwidth quota exceeded"
            -18 -> "Resource temporarily unavailable"
            else -> "API failure"
        }
    }
}
