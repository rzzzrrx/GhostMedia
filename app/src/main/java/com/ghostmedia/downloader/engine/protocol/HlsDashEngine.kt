package com.ghostmedia.downloader.engine.protocol

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.StreamQualityOption
import com.ghostmedia.downloader.engine.download.DownloadProgressSnapshot
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory

data class HlsSegment(
    val index: Int,
    val url: String,
    val durationSec: Double,
    val keyUri: String? = null,
    val keyIvHex: String? = null
)

data class HlsMediaPlaylist(
    val isLive: Boolean,
    val initSegmentUrl: String?,
    val segments: List<HlsSegment>,
    val targetDurationSec: Int
)

data class DashTrackPlan(
    val directBaseUrl: String?,
    val initUrl: String?,
    val segmentUrls: List<String>,
    val mimeType: String?
)

data class DashMediaPlan(
    val video: DashTrackPlan?,
    val audio: DashTrackPlan?
)

object HlsParser {
    private val ATTR_BANDWIDTH = Regex("""BANDWIDTH=(\d+)""")
    private val ATTR_RESOLUTION = Regex("""RESOLUTION=(\d+)x(\d+)""")
    private val ATTR_URI = Regex("""URI="([^"]+)"""")
    private val ATTR_METHOD = Regex("""METHOD=([A-Z0-9-]+)""")
    private val ATTR_IV = Regex("""IV=0x([0-9a-fA-F]+)""")

    fun isMasterPlaylist(content: String): Boolean =
        content.contains("#EXT-X-STREAM-INF")

    fun parseMasterPlaylist(playlistUrl: String, content: String): List<StreamQualityOption> {
        val lines = content.lineSequence().map { it.trim() }.toList()
        val variants = mutableListOf<StreamQualityOption>()
        var idx = 0
        while (idx < lines.size) {
            val line = lines[idx]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val bw = ATTR_BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val resMatch = ATTR_RESOLUTION.find(line)
                val w = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val h = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                var nextIdx = idx + 1
                while (nextIdx < lines.size && (lines[nextIdx].isEmpty() || lines[nextIdx].startsWith("#"))) {
                    nextIdx++
                }
                if (nextIdx < lines.size) {
                    val resolvedUrl = resolveRelativeUrl(playlistUrl, lines[nextIdx])
                    val mbps = if (bw > 0L) "%.1f Mbps".format(bw / 1_000_000.0) else ""
                    val label = buildString {
                        if (h > 0) append("${h}p") else append("Stream ${variants.size + 1}")
                        if (mbps.isNotEmpty()) append(" • $mbps")
                    }
                    variants += StreamQualityOption(
                        id = "hls_${variants.size}_${h}p_$bw",
                        label = label,
                        url = resolvedUrl,
                        bandwidthBps = bw,
                        width = w,
                        height = h,
                        extension = "mp4"
                    )
                }
                idx = nextIdx + 1
            } else {
                idx++
            }
        }
        return variants.sortedByDescending { it.height * 1_000_000L + it.bandwidthBps }
    }

    fun parseMediaPlaylist(playlistUrl: String, content: String): HlsMediaPlaylist {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var isLive = true
        var initSegmentUrl: String? = null
        var currentKeyUri: String? = null
        var currentKeyIv: String? = null
        var targetDuration = 6
        var pendingDuration = 0.0
        val segments = mutableListOf<HlsSegment>()

        for (line in lines) {
            when {
                line == "#EXT-X-ENDLIST" -> isLive = false
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    targetDuration = line.substringAfter(':').toIntOrNull() ?: 6
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val rawUri = ATTR_URI.find(line)?.groupValues?.get(1)
                    if (!rawUri.isNullOrBlank()) {
                        initSegmentUrl = resolveRelativeUrl(playlistUrl, rawUri)
                    }
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = ATTR_METHOD.find(line)?.groupValues?.get(1)
                    if (method == "NONE") {
                        currentKeyUri = null
                        currentKeyIv = null
                    } else if (method == "AES-128") {
                        val rawUri = ATTR_URI.find(line)?.groupValues?.get(1)
                        currentKeyUri = rawUri?.let { resolveRelativeUrl(playlistUrl, it) }
                        currentKeyIv = ATTR_IV.find(line)?.groupValues?.get(1)
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    pendingDuration = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                }
                !line.startsWith("#") -> {
                    segments += HlsSegment(
                        index = segments.size,
                        url = resolveRelativeUrl(playlistUrl, line),
                        durationSec = pendingDuration,
                        keyUri = currentKeyUri,
                        keyIvHex = currentKeyIv
                    )
                    pendingDuration = 0.0
                }
            }
        }

        return HlsMediaPlaylist(
            isLive = isLive,
            initSegmentUrl = initSegmentUrl,
            segments = segments,
            targetDurationSec = targetDuration
        )
    }
}

object DashParser {

    fun parseMpdQualities(mpdUrl: String, xmlText: String): List<StreamQualityOption> {
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
        }.newDocumentBuilder().parse(InputSource(StringReader(xmlText)))

        val periodDurationSec = parseIsoDurationSec(doc.documentElement.getAttribute("mediaPresentationDuration"))
        val adaptationSets = doc.getElementsByTagName("AdaptationSet")

        val videoOptions = mutableListOf<StreamQualityOption>()
        var bestAudioId: String? = null
        var bestAudioBw = -1L

        for (i in 0 until adaptationSets.length) {
            val aset = adaptationSets.item(i) as? Element ?: continue
            val contentType = aset.getAttribute("contentType").lowercase()
            val asetMime = aset.getAttribute("mimeType").lowercase()
            val reps = aset.getElementsByTagName("Representation")

            for (j in 0 until reps.length) {
                val rep = reps.item(j) as? Element ?: continue
                val repId = rep.getAttribute("id").ifBlank { "${i}_$j" }
                val mime = rep.getAttribute("mimeType").ifBlank { asetMime }.lowercase()
                val bw = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L
                val isAudio = contentType == "audio" || mime.startsWith("audio/")
                val isVideo = contentType == "video" || mime.startsWith("video/")

                if (isAudio) {
                    if (bw > bestAudioBw) {
                        bestAudioBw = bw
                        bestAudioId = repId
                    }
                } else if (isVideo || (!isAudio && rep.hasAttribute("height"))) {
                    val w = rep.getAttribute("width").toIntOrNull() ?: 0
                    val h = rep.getAttribute("height").toIntOrNull() ?: 0
                    val mbps = if (bw > 0L) "%.1f Mbps".format(bw / 1_000_000.0) else ""
                    val label = buildString {
                        if (h > 0) append("${h}p") else append("Video $repId")
                        if (mbps.isNotEmpty()) append(" • $mbps")
                    }
                    videoOptions += StreamQualityOption(
                        id = "dash:$repId",
                        label = label,
                        url = mpdUrl,
                        audioUrl = bestAudioId?.let { "dash_audio:$it" },
                        bandwidthBps = bw,
                        width = w,
                        height = h,
                        extension = "mp4"
                    )
                }
            }
        }

        // Pair video options with discovered best audio representation if audio came after video
        val finalAudioRef = bestAudioId?.let { "dash_audio:$it" }
        return videoOptions.map { opt ->
            if (opt.audioUrl == null && finalAudioRef != null) opt.copy(audioUrl = finalAudioRef) else opt
        }.sortedByDescending { it.height * 1_000_000L + it.bandwidthBps }
            .ifEmpty {
                listOf(
                    StreamQualityOption(
                        id = "dash:best",
                        label = if (periodDurationSec > 0) "DASH Best (${periodDurationSec.toInt()}s)" else "DASH Best",
                        url = mpdUrl,
                        extension = "mp4"
                    )
                )
            }
    }

    fun buildTrackPlans(
        mpdUrl: String,
        xmlText: String,
        selectedVideoId: String?,
        selectedAudioId: String?
    ): DashMediaPlan {
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
        }.newDocumentBuilder().parse(InputSource(StringReader(xmlText)))

        val period = doc.getElementsByTagName("Period").item(0) as? Element
        val mpdBaseUrl = directChildText(doc.documentElement, "BaseURL")
            ?.let { resolveRelativeUrl(mpdUrl, it) } ?: mpdUrl
        val periodBaseUrl = period?.let { directChildText(it, "BaseURL") }
            ?.let { resolveRelativeUrl(mpdBaseUrl, it) } ?: mpdBaseUrl
        val periodDurationSec = parseIsoDurationSec(
            period?.getAttribute("duration")?.takeIf { it.isNotBlank() }
                ?: doc.documentElement.getAttribute("mediaPresentationDuration")
        )

        val cleanVideoId = selectedVideoId?.removePrefix("dash:")
        val cleanAudioId = selectedAudioId?.removePrefix("dash_audio:")

        var videoPlan: DashTrackPlan? = null
        var audioPlan: DashTrackPlan? = null
        var bestVideoBw = -1L
        var bestAudioBw = -1L

        val adaptationSets = doc.getElementsByTagName("AdaptationSet")
        for (i in 0 until adaptationSets.length) {
            val aset = adaptationSets.item(i) as? Element ?: continue
            val asetBase = directChildText(aset, "BaseURL")?.let { resolveRelativeUrl(periodBaseUrl, it) } ?: periodBaseUrl
            val asetTemplate = directChildElement(aset, "SegmentTemplate")
            val contentType = aset.getAttribute("contentType").lowercase()
            val asetMime = aset.getAttribute("mimeType").lowercase()
            val reps = aset.getElementsByTagName("Representation")

            for (j in 0 until reps.length) {
                val rep = reps.item(j) as? Element ?: continue
                val repId = rep.getAttribute("id")
                val mime = rep.getAttribute("mimeType").ifBlank { asetMime }.lowercase()
                val bw = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L
                val isAudio = contentType == "audio" || mime.startsWith("audio/")
                val isVideo = contentType == "video" || mime.startsWith("video/") || (!isAudio && rep.hasAttribute("height"))

                if (isVideo) {
                    val matchesExplicit = cleanVideoId != null && cleanVideoId != "best" && repId == cleanVideoId
                    if (matchesExplicit || (cleanVideoId == null || cleanVideoId == "best") && bw > bestVideoBw) {
                        bestVideoBw = if (matchesExplicit) Long.MAX_VALUE else bw
                        videoPlan = extractTrackPlan(asetBase, asetTemplate, rep, mime, periodDurationSec)
                    }
                } else if (isAudio) {
                    val matchesExplicit = cleanAudioId != null && repId == cleanAudioId
                    if (matchesExplicit || cleanAudioId == null && bw > bestAudioBw) {
                        bestAudioBw = if (matchesExplicit) Long.MAX_VALUE else bw
                        audioPlan = extractTrackPlan(asetBase, asetTemplate, rep, mime, periodDurationSec)
                    }
                }
            }
        }

        return DashMediaPlan(video = videoPlan, audio = audioPlan)
    }

    private fun extractTrackPlan(
        asetBaseUrl: String,
        asetTemplate: Element?,
        rep: Element,
        mime: String,
        periodDurationSec: Double
    ): DashTrackPlan {
        val repId = rep.getAttribute("id")
        val bw = rep.getAttribute("bandwidth")
        val repBase = directChildText(rep, "BaseURL")?.let { resolveRelativeUrl(asetBaseUrl, it) }
        val template = directChildElement(rep, "SegmentTemplate") ?: asetTemplate

        if (template != null) {
            val initAttr = template.getAttribute("initialization")
            val mediaAttr = template.getAttribute("media")
            val startNumber = template.getAttribute("startNumber").toLongOrNull() ?: 1L
            val timescale = template.getAttribute("timescale").toLongOrNull()?.coerceAtLeast(1L) ?: 1L
            val segDuration = template.getAttribute("duration").toLongOrNull() ?: 0L

            fun substituteVars(tpl: String, number: Long? = null, time: Long? = null): String {
                var out = tpl.replace("\$RepresentationID\$", repId).replace("\$Bandwidth\$", bw)
                if (number != null) out = out.replace("\$Number\$", number.toString())
                if (time != null) out = out.replace("\$Time\$", time.toString())
                return resolveRelativeUrl(repBase ?: asetBaseUrl, out)
            }

            val initUrl = initAttr.takeIf { it.isNotBlank() }?.let { substituteVars(it) }
            val segments = mutableListOf<String>()
            val timeline = directChildElement(template, "SegmentTimeline")
            if (timeline != null) {
                var currentTime = 0L
                var currentNumber = startNumber
                val sNodes = timeline.getElementsByTagName("S")
                for (k in 0 until sNodes.length) {
                    val s = sNodes.item(k) as? Element ?: continue
                    val tAttr = s.getAttribute("t").toLongOrNull()
                    if (tAttr != null) currentTime = tAttr
                    val d = s.getAttribute("d").toLongOrNull() ?: 0L
                    val r = s.getAttribute("r").toLongOrNull() ?: 0L
                    for (repIdx in 0..r) {
                        segments += substituteVars(mediaAttr, number = currentNumber, time = currentTime)
                        currentTime += d
                        currentNumber++
                    }
                }
            } else if (segDuration > 0L && periodDurationSec > 0.0) {
                val segLenSec = segDuration.toDouble() / timescale.toDouble()
                val count = kotlin.math.ceil(periodDurationSec / segLenSec).toInt().coerceAtLeast(1)
                for (idx in 0 until count) {
                    segments += substituteVars(mediaAttr, number = startNumber + idx)
                }
            }

            return DashTrackPlan(
                directBaseUrl = if (segments.isEmpty()) repBase else null,
                initUrl = initUrl,
                segmentUrls = segments,
                mimeType = mime
            )
        }

        val segList = directChildElement(rep, "SegmentList")
        if (segList != null) {
            val initUrl = directChildElement(segList, "Initialization")
                ?.getAttribute("sourceURL")
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveRelativeUrl(repBase ?: asetBaseUrl, it) }
            val segUrls = mutableListOf<String>()
            val nodes = segList.getElementsByTagName("SegmentURL")
            for (k in 0 until nodes.length) {
                val u = (nodes.item(k) as? Element)?.getAttribute("media")
                if (!u.isNullOrBlank()) {
                    segUrls += resolveRelativeUrl(repBase ?: asetBaseUrl, u)
                }
            }
            return DashTrackPlan(directBaseUrl = null, initUrl = initUrl, segmentUrls = segUrls, mimeType = mime)
        }

        return DashTrackPlan(directBaseUrl = repBase, initUrl = null, segmentUrls = emptyList(), mimeType = mime)
    }

    private fun directChildText(parent: Element, tag: String): String? =
        directChildElement(parent, tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    private fun directChildElement(parent: Element, tag: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == tag) return node
        }
        return null
    }

    internal fun parseIsoDurationSec(raw: String?): Double {
        if (raw.isNullOrBlank() || !raw.startsWith("PT", ignoreCase = true)) return 0.0
        val regex = Regex("""PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?""", RegexOption.IGNORE_CASE)
        val m = regex.find(raw) ?: return 0.0
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val s = m.groupValues[3].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + min * 60.0 + s
    }
}

class HlsDashDownloader(
    private val httpClient: OkHttpClient,
    private val segmentedEngine: SegmentedDownloadEngine
) {
    suspend fun downloadHls(
        playlistUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        threadCount: Int,
        isLiveRecording: Boolean = false,
        liveDurationLimitSec: Long = 0L,
        httpClientOverride: OkHttpClient? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        val activeClient = httpClientOverride ?: httpClient
        val playlistText = fetchText(activeClient, playlistUrl, headers)
        val targetMediaUrl = if (HlsParser.isMasterPlaylist(playlistText)) {
            HlsParser.parseMasterPlaylist(playlistUrl, playlistText).firstOrNull()?.url ?: playlistUrl
        } else {
            playlistUrl
        }
        val mediaText = if (targetMediaUrl == playlistUrl) playlistText else fetchText(activeClient, targetMediaUrl, headers)
        val playlist = HlsParser.parseMediaPlaylist(targetMediaUrl, mediaText)
        if (isLiveRecording || playlist.isLive) {
            recordLiveHls(
                mediaPlaylistUrl = targetMediaUrl,
                headers = headers,
                outputFile = outputFile,
                durationLimitSec = liveDurationLimitSec,
                httpClientOverride = activeClient,
                onProgress = onProgress
            )
            return@withContext
        }
        if (playlist.segments.isEmpty()) {
            throw IOException("HLS playlist contains no media segments")
        }

        val tempDir = File(outputFile.parentFile, ".hls_${outputFile.nameWithoutExtension}_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val keyCache = mutableMapOf<String, ByteArray>()
            val initFile = playlist.initSegmentUrl?.let { initUrl ->
                val f = File(tempDir, "init.mp4")
                downloadBytesToFile(activeClient, initUrl, headers, f, null, null)
                f
            }

            val segFiles = Array(playlist.segments.size) { idx -> File(tempDir, "seg_%06d.part".format(idx)) }
            val completedCount = AtomicInteger(0)
            val totalBytesDownloaded = AtomicLong(0L)
            val nextIdx = AtomicInteger(0)
            val keyMutex = Mutex()
            val workers = if (threadCount <= 0) 4 else threadCount.coerceIn(1, 8)

            coroutineScope {
                val jobs = (0 until workers).map {
                    launch(Dispatchers.IO) {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val idx = nextIdx.getAndIncrement()
                            if (idx >= playlist.segments.size) break
                            val seg = playlist.segments[idx]
                            val keyBytes = seg.keyUri?.let { uri ->
                                keyMutex.withLock {
                                    keyCache.getOrPut(uri) { fetchBytes(activeClient, uri, headers) }
                                }
                            }
                            val ivBytes = if (keyBytes != null) buildHlsIv(seg.keyIvHex, seg.index) else null
                            downloadBytesToFile(activeClient, seg.url, headers, segFiles[idx], keyBytes, ivBytes)
                            val done = completedCount.incrementAndGet()
                            val bytes = totalBytesDownloaded.addAndGet(segFiles[idx].length())
                            val estTotal = if (done > 0) (bytes * playlist.segments.size) / done else -1L
                            onProgress(
                                DownloadProgressSnapshot(
                                    downloadedBytes = bytes,
                                    totalBytes = estTotal,
                                    speedBytesPerSec = 0L,
                                    chunks = listOf(ChunkSegment(0, 0L, (estTotal - 1L).coerceAtLeast(0L), bytes, active = true))
                                )
                            )
                        }
                    }
                }
                jobs.forEach { it.join() }
            }

            val joinedRaw = File(tempDir, if (initFile != null) "joined.mp4" else "joined.ts")
            FileOutputStream(joinedRaw).use { out ->
                initFile?.inputStream()?.use { it.copyTo(out) }
                segFiles.forEach { segFile ->
                    if (segFile.exists()) segFile.inputStream().use { it.copyTo(out) }
                }
            }

            outputFile.parentFile?.mkdirs()
            val args = if (initFile != null) {
                arrayOf("-y", "-i", joinedRaw.absolutePath, "-c", "copy", outputFile.absolutePath)
            } else {
                arrayOf("-y", "-i", joinedRaw.absolutePath, "-c", "copy", "-bsf:a", "aac_adtstoasc", outputFile.absolutePath)
            }
            val session = FFmpegKit.executeWithArguments(args)
            if (!ReturnCode.isSuccess(session.returnCode) || !outputFile.exists() || outputFile.length() == 0L) {
                // Fallback: copy joined stream directly if FFmpeg remux fails on unusual TS container
                joinedRaw.copyTo(outputFile, overwrite = true)
            }
            val finalSize = outputFile.length()
            onProgress(
                DownloadProgressSnapshot(
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = 0L,
                    chunks = listOf(ChunkSegment(0, 0L, (finalSize - 1L).coerceAtLeast(0L), finalSize, active = false))
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * Records a live M3U8 stream continuously to a `.ts` file until `#EXT-X-ENDLIST` appears,
     * [durationLimitSec] is reached (if > 0), or the user stops/cancels the task.
     */
    suspend fun recordLiveHls(
        mediaPlaylistUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        durationLimitSec: Long = 0L,
        pollIntervalMsOverride: Long? = null,
        httpClientOverride: OkHttpClient? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        val activeClient = httpClientOverride ?: httpClient
        outputFile.parentFile?.mkdirs()
        val seenSegmentUrls = LinkedHashSet<String>()
        val keyCache = mutableMapOf<String, ByteArray>()
        var initWritten = false
        var totalBytesWritten = outputFile.length().coerceAtLeast(0L)
        var recordedDurationSec = 0.0
        val startMs = System.currentTimeMillis()
        var emptyPolls = 0

        FileOutputStream(outputFile, true).use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val playlistText = fetchText(activeClient, mediaPlaylistUrl, headers)
                val playlist = HlsParser.parseMediaPlaylist(mediaPlaylistUrl, playlistText)

                if (!initWritten && !playlist.initSegmentUrl.isNullOrBlank()) {
                    val initBytes = fetchBytes(activeClient, playlist.initSegmentUrl, headers)
                    out.write(initBytes)
                    totalBytesWritten += initBytes.size
                    initWritten = true
                }

                var newSegmentsInPoll = 0
                for (seg in playlist.segments) {
                    currentCoroutineContext().ensureActive()
                    if (seenSegmentUrls.contains(seg.url)) continue
                    seenSegmentUrls.add(seg.url)
                    if (seenSegmentUrls.size > 512) {
                        seenSegmentUrls.iterator().let { it.next(); it.remove() }
                    }

                    val keyBytes = seg.keyUri?.let { uri ->
                        keyCache.getOrPut(uri) { fetchBytes(activeClient, uri, headers) }
                    }
                    val ivBytes = if (keyBytes != null) buildHlsIv(seg.keyIvHex, seg.index) else null
                    val raw = fetchBytes(activeClient, seg.url, headers)
                    val data = if (keyBytes != null && ivBytes != null) {
                        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                        cipher.doFinal(raw)
                    } else {
                        raw
                    }
                    out.write(data)
                    out.flush()
                    totalBytesWritten += data.size
                    recordedDurationSec += seg.durationSec
                    newSegmentsInPoll++

                    onProgress(
                        DownloadProgressSnapshot(
                            downloadedBytes = totalBytesWritten,
                            totalBytes = -1L,
                            speedBytesPerSec = 0L,
                            chunks = listOf(ChunkSegment(0, 0L, totalBytesWritten.coerceAtLeast(1L) - 1L, totalBytesWritten, active = true))
                        )
                    )

                    if (durationLimitSec > 0L) {
                        val wallElapsedSec = (System.currentTimeMillis() - startMs) / 1000L
                        if (recordedDurationSec >= durationLimitSec || wallElapsedSec >= durationLimitSec) {
                            return@use
                        }
                    }
                }

                if (!playlist.isLive) break
                if (durationLimitSec > 0L) {
                    val wallElapsedSec = (System.currentTimeMillis() - startMs) / 1000L
                    if (recordedDurationSec >= durationLimitSec || wallElapsedSec >= durationLimitSec) break
                }

                emptyPolls = if (newSegmentsInPoll == 0) emptyPolls + 1 else 0
                if (emptyPolls >= 30) break

                val waitMs = pollIntervalMsOverride ?: ((playlist.targetDurationSec * 500L).coerceIn(1500L, 6000L))
                delay(waitMs)
            }
        }

        val finalSize = outputFile.length()
        onProgress(
            DownloadProgressSnapshot(
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                speedBytesPerSec = 0L,
                chunks = listOf(ChunkSegment(0, 0L, (finalSize - 1L).coerceAtLeast(0L), finalSize, active = false))
            )
        )
    }

    suspend fun downloadDash(
        mpdUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        threadCount: Int,
        selectedVideoId: String?,
        selectedAudioId: String?,
        speedLimitKbPerSec: Int,
        httpClientOverride: OkHttpClient? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        val activeClient = httpClientOverride ?: httpClient
        val mpdText = fetchText(activeClient, mpdUrl, headers)
        val plan = DashParser.buildTrackPlans(mpdUrl, mpdText, selectedVideoId, selectedAudioId)
        val videoTrack = plan.video ?: throw IOException("No downloadable video track found in DASH MPD")

        val tempDir = File(outputFile.parentFile, ".dash_${outputFile.nameWithoutExtension}_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val videoOut = if (plan.audio == null) outputFile else File(tempDir, "video_track.mp4")
            downloadDashTrack(activeClient, videoTrack, headers, videoOut, threadCount, speedLimitKbPerSec, onProgress)

            val audioTrack = plan.audio
            if (audioTrack != null) {
                val videoBytesActual = videoOut.length().coerceAtLeast(0L)
                val audioOut = File(tempDir, "audio_track.m4a")
                downloadDashTrack(activeClient, audioTrack, headers, audioOut, threadCount, speedLimitKbPerSec) { audioSnap ->
                    val combinedDownloaded = videoBytesActual + audioSnap.downloadedBytes
                    val combinedTotal = if (audioSnap.totalBytes > 0L) {
                        videoBytesActual + audioSnap.totalBytes
                    } else {
                        combinedDownloaded
                    }
                    onProgress(
                        DownloadProgressSnapshot(
                            downloadedBytes = combinedDownloaded,
                            totalBytes = combinedTotal.coerceAtLeast(combinedDownloaded),
                            speedBytesPerSec = audioSnap.speedBytesPerSec,
                            chunks = audioSnap.chunks
                        )
                    )
                }
                val session = FFmpegKit.executeWithArguments(
                    arrayOf(
                        "-y",
                        "-i", videoOut.absolutePath,
                        "-i", audioOut.absolutePath,
                        "-c", "copy",
                        outputFile.absolutePath
                    )
                )
                if (!ReturnCode.isSuccess(session.returnCode) || !outputFile.exists() || outputFile.length() == 0L) {
                    throw IOException("FFmpeg mux failed while combining DASH video and audio")
                }
            }

            val finalSize = outputFile.length()
            onProgress(
                DownloadProgressSnapshot(
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    speedBytesPerSec = 0L,
                    chunks = listOf(ChunkSegment(0, 0L, (finalSize - 1L).coerceAtLeast(0L), finalSize, active = false))
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun downloadDashTrack(
        activeClient: OkHttpClient,
        track: DashTrackPlan,
        headers: Map<String, String>,
        targetFile: File,
        threadCount: Int,
        speedLimitKbPerSec: Int,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) {
        val directUrl = track.directBaseUrl
        if (!directUrl.isNullOrBlank() && track.segmentUrls.isEmpty()) {
            // Use existing IDM / Ghost-Downloader-3 segmented engine for direct DASH BaseURL tracks!
            val probeReq = Request.Builder().url(directUrl).apply {
                headers.forEach { (k, v) -> header(k, v) }
                header("Range", "bytes=0-0")
            }.build()
            var totalBytes = -1L
            var supportsRange = false
            activeClient.newCall(probeReq).execute().use { resp ->
                if (resp.code == 206) {
                    supportsRange = true
                    totalBytes = resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
                } else if (resp.isSuccessful) {
                    totalBytes = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
            }
            segmentedEngine.download(
                directUrl = directUrl,
                headers = headers,
                outputFile = targetFile,
                totalBytes = totalBytes,
                supportsRange = supportsRange,
                threadCount = threadCount,
                existingChunks = emptyList(),
                speedLimitKbPerSec = speedLimitKbPerSec,
                httpClientOverride = activeClient,
                onProgress = onProgress
            )
            return
        }

        val tempDir = File(targetFile.parentFile, ".segs_${System.nanoTime()}").apply { mkdirs() }
        try {
            val initFile = track.initUrl?.let { initUrl ->
                File(tempDir, "init.mp4").also { downloadBytesToFile(activeClient, initUrl, headers, it, null, null) }
            }
            val segFiles = Array(track.segmentUrls.size) { idx -> File(tempDir, "seg_%06d.m4s".format(idx)) }
            val nextIdx = AtomicInteger(0)
            val totalBytes = AtomicLong(0L)
            val doneCount = AtomicInteger(0)
            val workers = if (threadCount <= 0) 4 else threadCount.coerceIn(1, 8)

            coroutineScope {
                val jobs = (0 until workers).map {
                    launch(Dispatchers.IO) {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val idx = nextIdx.getAndIncrement()
                            if (idx >= track.segmentUrls.size) break
                            downloadBytesToFile(activeClient, track.segmentUrls[idx], headers, segFiles[idx], null, null)
                            val done = doneCount.incrementAndGet()
                            val bytes = totalBytes.addAndGet(segFiles[idx].length())
                            val est = if (done > 0) (bytes * track.segmentUrls.size) / done else -1L
                            onProgress(
                                DownloadProgressSnapshot(
                                    downloadedBytes = bytes,
                                    totalBytes = est,
                                    speedBytesPerSec = 0L,
                                    chunks = listOf(ChunkSegment(0, 0L, (est - 1L).coerceAtLeast(0L), bytes, active = true))
                                )
                            )
                        }
                    }
                }
                jobs.forEach { it.join() }
            }

            targetFile.parentFile?.mkdirs()
            FileOutputStream(targetFile).use { out ->
                initFile?.inputStream()?.use { it.copyTo(out) }
                segFiles.forEach { if (it.exists()) it.inputStream().use { inp -> inp.copyTo(out) } }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun fetchText(activeClient: OkHttpClient, url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        return activeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} fetching manifest")
            resp.body?.string() ?: throw IOException("Empty manifest response")
        }
    }

    private fun fetchBytes(activeClient: OkHttpClient, url: String, headers: Map<String, String>): ByteArray {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        return activeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} fetching encryption key")
            resp.body?.bytes() ?: throw IOException("Empty encryption key")
        }
    }

    private fun downloadBytesToFile(
        activeClient: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        outFile: File,
        aesKey: ByteArray?,
        aesIv: ByteArray?
    ) {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val raw = activeClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} downloading segment")
            resp.body?.bytes() ?: throw IOException("Empty segment body")
        }
        val data = if (aesKey != null && aesIv != null) {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
            cipher.doFinal(raw)
        } else {
            raw
        }
        outFile.writeBytes(data)
    }

    private fun buildHlsIv(ivHex: String?, seqIndex: Int): ByteArray {
        if (!ivHex.isNullOrBlank()) {
            val clean = ivHex.padStart(32, '0').takeLast(32)
            return ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        val iv = ByteArray(16)
        ByteBuffer.wrap(iv, 8, 8).putLong(seqIndex.toLong())
        return iv
    }
}

internal fun resolveRelativeUrl(baseUrl: String, relative: String): String {
    if (relative.startsWith("http://", ignoreCase = true) || relative.startsWith("https://", ignoreCase = true)) {
        return relative
    }
    return runCatching { URI(baseUrl).resolve(relative).toString() }.getOrDefault(relative)
}
