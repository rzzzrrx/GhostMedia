package com.vertdl.downloader.engine

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.sqlite.db.SupportSQLiteDatabase
import com.vertdl.downloader.data.db.AppDatabase
import com.vertdl.downloader.data.db.DownloadDao
import com.vertdl.downloader.data.db.DownloadTaskEntity
import com.vertdl.downloader.data.model.AudioConversionRequest
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.ChunkSegment
import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.DownloadStatus
import com.vertdl.downloader.data.model.ProxyConfig
import com.vertdl.downloader.data.model.ProxyType
import com.vertdl.downloader.data.model.SourceType
import com.vertdl.downloader.data.model.TaskProxyMode
import com.vertdl.downloader.data.settings.AppSettings
import com.vertdl.downloader.data.settings.SettingsRepository
import com.vertdl.downloader.engine.browser.AdBlocker
import com.vertdl.downloader.engine.download.BandwidthEstimator
import com.vertdl.downloader.engine.download.ChunkHttpException
import com.vertdl.downloader.engine.download.DownloadProgressSnapshot
import com.vertdl.downloader.engine.download.HostProfileTracker
import com.vertdl.downloader.engine.download.SegmentedDownloadEngine
import com.vertdl.downloader.engine.download.SlidingWindowSpeedTracker
import com.vertdl.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.vertdl.downloader.engine.network.BrowserHttpProfile
import com.vertdl.downloader.engine.network.BrowserTlsSocketFactory
import com.vertdl.downloader.engine.network.HttpsProxySocketFactory
import com.vertdl.downloader.engine.network.ProxyAutoDetector
import com.vertdl.downloader.engine.network.ProxyClientFactory
import com.vertdl.downloader.engine.network.ProxySupport
import com.vertdl.downloader.engine.network.ProxyUriParser
import com.vertdl.downloader.engine.protocol.DashParser
import com.vertdl.downloader.engine.protocol.FtpDownloadEngine
import com.vertdl.downloader.engine.protocol.HlsDashDownloader
import com.vertdl.downloader.engine.protocol.HlsParser
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import com.vertdl.downloader.engine.protocol.YtDlpExecResult
import com.vertdl.downloader.engine.protocol.YtDlpJsonParseResult
import com.vertdl.downloader.engine.protocol.YtDlpRemuxResult
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.engine.resolver.MegaCrypto
import com.vertdl.downloader.engine.resolver.toHex
import com.vertdl.downloader.util.BatchUrlParser
import com.vertdl.downloader.util.ClipboardLinkDetector
import com.vertdl.downloader.util.MediaStoreHelper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class EngineUnitTest {

    @Test
    fun `mega key parsing and arbitrary-offset CTR decryption matches full encryption`() {
        val rawKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val keyB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        val parsed = MegaCrypto.parseFileKey(keyB64Url)

        val plaintext = ByteArray(5000) { ((it * 13) and 0xFF).toByte() }

        val fullIv = ByteArray(16)
        System.arraycopy(parsed.nonce, 0, fullIv, 0, 8)
        val encCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(parsed.aesKey, "AES"), IvParameterSpec(fullIv))
        }
        val ciphertext = encCipher.doFinal(plaintext)

        // Decrypt second slice starting at non-16-aligned offset 1373
        val offset = 1373
        val slice = ciphertext.copyOfRange(offset, ciphertext.size)
        val decryptor = MegaCrypto.createStreamDecryptor(parsed.aesKey, parsed.nonce, offset.toLong())
        decryptor.decryptInPlace(slice, slice.size)

        assertArrayEquals(plaintext.copyOfRange(offset, plaintext.size), slice)
    }

    @Test
    fun `chunk splitting and dynamic work stealing preserve full contiguous range`() {
        val totalBytes = 10L * 1024L * 1024L
        val chunks = SegmentedDownloadEngine.createInitialChunks(totalBytes, 4).toMutableList()
        assertEquals(4, chunks.size)
        assertEquals(totalBytes, chunks.sumOf { it.totalLength })

        // Simulate worker 0 finishing early while worker 1 still has a large chunk
        chunks[0] = chunks[0].copy(currentOffset = chunks[0].endByte + 1L)
        val stolen = SegmentedDownloadEngine.tryStealChunk(chunks)
        assertNotNull(stolen)
        assertEquals(5, chunks.size)
        assertEquals(totalBytes, chunks.sumOf { it.totalLength })
    }

    @Test
    fun `segmented engine downloads and verifies multi-range MockWebServer response`() = runTest {
        val payload = ByteArray(2 * 1024 * 1024) { ((it * 31) and 0xFF).toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val rangeHeader = request.getHeader("Range")
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val parts = rangeHeader.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                    val slice = payload.copyOfRange(start, end + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(slice))
                }
                return MockResponse().setResponseCode(200).setBody(Buffer().write(payload))
            }
        }
        server.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_dl_test").toFile()
            val outFile = File(tmpDir, "test.bin")
            val engine = SegmentedDownloadEngine(OkHttpClient())

            engine.download(
                directUrl = server.url("/video.mp4").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 4,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `segmented engine decrypts Mega CTR stream across multi-thread chunks`() = runTest {
        val rawKey = ByteArray(32) { (it + 11).toByte() }
        val keyB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        val parsed = MegaCrypto.parseFileKey(keyB64Url)

        val plaintext = ByteArray(1536 * 1024) { ((it * 17) and 0xFF).toByte() }
        val iv = ByteArray(16).also { System.arraycopy(parsed.nonce, 0, it, 0, 8) }
        val ciphertext = Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(parsed.aesKey, "AES"), IvParameterSpec(iv))
            doFinal(plaintext)
        }

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = range[0].toInt()
                val end = range[1].toInt().coerceAtMost(ciphertext.lastIndex)
                return MockResponse()
                    .setResponseCode(206)
                    .setBody(Buffer().write(ciphertext.copyOfRange(start, end + 1)))
            }
        }
        server.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_mega_test").toFile()
            val outFile = File(tmpDir, "mega_video.mp4")
            val engine = SegmentedDownloadEngine(OkHttpClient())

            engine.download(
                directUrl = server.url("/mega").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = plaintext.size.toLong(),
                supportsRange = true,
                threadCount = 4,
                existingChunks = emptyList(),
                megaKeyHex = parsed.aesKey.toHex(),
                megaNonceHex = parsed.nonce.toHex()
            ) {}

            assertArrayEquals(plaintext, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `link resolver parses Mega and GoFile URLs and GoFile JSON`() {
        val megaParsed = LinkResolver.parseMegaUrl("https://mega.nz/file/AbCd1234#XyZ98765_abcd-efg")
        assertNotNull(megaParsed)
        assertEquals("AbCd1234", megaParsed?.fileId)
        assertEquals("XyZ98765_abcd-efg", megaParsed?.key)

        val goFileId = LinkResolver.extractGoFileContentId("https://gofile.io/d/K8mN2p")
        assertEquals("K8mN2p", goFileId)

        val resolver = LinkResolver(OkHttpClient())
        val sampleJson = """
            {
              "status": "ok",
              "data": {
                "type": "folder",
                "children": {
                  "item1": {
                    "type": "file",
                    "name": "clip.mp4",
                    "size": 10485760,
                    "mimetype": "video/mp4",
                    "link": "https://store1.gofile.io/download/clip.mp4"
                  }
                }
              }
            }
        """.trimIndent()
        val resolved = resolver.parseGoFileContentResponse(
            originalUrl = "https://gofile.io/d/K8mN2p",
            bodyText = sampleJson,
            token = "guest_tok_123",
            userAgent = "TestAgent"
        )
        assertEquals(1, resolved.size)
        assertEquals("clip.mp4", resolved[0].fileName)
        assertEquals("accountToken=guest_tok_123", resolved[0].headers["Cookie"])
    }

    @Test
    fun `ffmpeg arg builder stream-copies matching codecs and applies fast encoding flags`() {
        val mp3ReencodeArgs = FfmpegAudioConverter.buildFfmpegArgs(
            AudioConversionRequest(
                inputPath = "/tmp/video.mp4",
                outputDir = "/tmp/out",
                outputBaseName = "video",
                format = AudioFormat.MP3,
                bitrateKbps = 320
            ),
            outputPath = "/tmp/out/video.mp3",
            sourceAudioCodec = "aac"
        )
        assertTrue(mp3ReencodeArgs.contains("-threads"))
        assertTrue(mp3ReencodeArgs.contains("0"))
        assertTrue(mp3ReencodeArgs.contains("-vn"))
        assertTrue(mp3ReencodeArgs.contains("libmp3lame"))
        assertTrue(mp3ReencodeArgs.contains("320k"))

        // AAC source -> M4A target should stream-copy
        val aacToM4aArgs = FfmpegAudioConverter.buildFfmpegArgs(
            AudioConversionRequest(
                inputPath = "/tmp/video.mp4",
                outputDir = "/tmp/out",
                outputBaseName = "video",
                format = AudioFormat.M4A
            ),
            outputPath = "/tmp/out/video.m4a",
            sourceAudioCodec = "aac"
        )
        assertTrue(aacToM4aArgs.contains("copy"))
        assertFalse(aacToM4aArgs.contains("aac"))

        // MP3 source -> MP3 target should stream-copy
        val mp3ToMp3Args = FfmpegAudioConverter.buildFfmpegArgs(
            AudioConversionRequest(
                inputPath = "/tmp/audio.mp4",
                outputDir = "/tmp/out",
                outputBaseName = "audio",
                format = AudioFormat.MP3
            ),
            outputPath = "/tmp/out/audio.mp3",
            sourceAudioCodec = "mp3"
        )
        assertTrue(mp3ToMp3Args.contains("copy"))
        assertFalse(mp3ToMp3Args.contains("libmp3lame"))

        // M4A re-encode omits -movflags +faststart
        val opusToM4aArgs = FfmpegAudioConverter.buildFfmpegArgs(
            AudioConversionRequest(
                inputPath = "/tmp/video.webm",
                outputDir = "/tmp/out",
                outputBaseName = "video",
                format = AudioFormat.M4A,
                bitrateKbps = 192
            ),
            outputPath = "/tmp/out/video.m4a",
            sourceAudioCodec = "opus"
        )
        assertTrue(opusToM4aArgs.contains("aac"))
        assertFalse(opusToM4aArgs.contains("-movflags"))
        assertFalse(opusToM4aArgs.contains("+faststart"))

        // FLAC uses compression_level 1
        val flacArgs = FfmpegAudioConverter.buildFfmpegArgs(
            AudioConversionRequest(
                inputPath = "/tmp/video.mp4",
                outputDir = "/tmp/out",
                outputBaseName = "video",
                format = AudioFormat.FLAC
            ),
            outputPath = "/tmp/out/video.flac",
            sourceAudioCodec = "aac"
        )
        assertTrue(flacArgs.contains("-compression_level"))
        assertTrue(flacArgs.contains("1"))
        assertFalse(flacArgs.contains("5"))

        val m4aExt = FfmpegAudioConverter.resolveOutputExtension(AudioFormat.M4A, "aac")
        assertEquals("m4a", m4aExt)
        assertEquals(AudioFormat.M4A, AudioFormat.entries.first())
        assertFalse(AudioFormat.entries.any { it.name == "COPY" })
    }

    @Test
    fun `adblocker blocks known ad and popunder domains while allowing file hosters`() {
        assertTrue(AdBlocker.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", false))
        assertTrue(AdBlocker.shouldBlock("https://cdn.popads.net/pop.js", false))
        assertTrue(AdBlocker.shouldBlock("https://sub.adsterra.com/banner", true))

        assertFalse(AdBlocker.shouldBlock("https://mega.nz/file/AbCd#Key", true))
        assertFalse(AdBlocker.shouldBlock("https://gofile.io/d/K8mN2p", true))
        assertFalse(AdBlocker.shouldBlock("https://store1.gofile.io/download/clip.mp4", false))
    }

    @Test
    fun `link resolver classifies downloads into 1DM category folders`() {
        assertEquals(DownloadCategory.VIDEOS, LinkResolver.classifyCategory("movie.mkv", null))
        assertEquals(DownloadCategory.VIDEOS, LinkResolver.classifyCategory("stream", "video/mp4"))
        assertEquals(DownloadCategory.MUSICS, LinkResolver.classifyCategory("track.mp3", null))
        assertEquals(DownloadCategory.MUSICS, LinkResolver.classifyCategory("voice.m4a", "audio/mp4"))
        assertEquals(DownloadCategory.COMPRESSED, LinkResolver.classifyCategory("archive.zip", "application/zip"))
        assertEquals(DownloadCategory.COMPRESSED, LinkResolver.classifyCategory("release.rar", null))
        assertEquals(DownloadCategory.OTHERS, LinkResolver.classifyCategory("notes.pdf", "application/pdf"))
    }

    @Test
    fun `backoff schedule and Retry-After header parsing work as expected`() {
        assertEquals(1000L, SegmentedDownloadEngine.computeBackoffMs(1, null))
        assertEquals(2000L, SegmentedDownloadEngine.computeBackoffMs(2, null))
        assertEquals(4000L, SegmentedDownloadEngine.computeBackoffMs(3, null))
        assertEquals(8000L, SegmentedDownloadEngine.computeBackoffMs(4, null))
        assertEquals(16000L, SegmentedDownloadEngine.computeBackoffMs(5, null))
        assertEquals(7000L, SegmentedDownloadEngine.computeBackoffMs(1, 7000L))
        assertEquals(5000L, SegmentedDownloadEngine.parseRetryAfterMs("5"))
    }

    @Test
    fun `segmented engine retries single bad chunk on 429 with Retry-After and reduces threads without failing siblings`() = runTest {
        val payload = ByteArray(2 * 1024 * 1024) { ((it * 23) and 0xFF).toByte() }
        val chunkHits = ConcurrentHashMap<Int, AtomicInteger>()
        val activeConcurrent = AtomicInteger(0)
        val peakConcurrentAfter429 = AtomicInteger(0)
        val sawRepeated429 = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cur = activeConcurrent.incrementAndGet()
                if (sawRepeated429.get() >= 2) {
                    peakConcurrentAfter429.updateAndGet { maxOf(it, cur) }
                }
                try {
                    val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                    val chunkBucket = start / (512 * 1024)
                    val hit = chunkHits.computeIfAbsent(chunkBucket) { AtomicInteger(0) }.incrementAndGet()

                    // Only chunk 1 hits HTTP 429 three times with Retry-After: 3
                    if (chunkBucket == 1 && hit <= 3) {
                        sawRepeated429.incrementAndGet()
                        return MockResponse()
                            .setResponseCode(429)
                            .addHeader("Retry-After", "3")
                    }
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
                } finally {
                    activeConcurrent.decrementAndGet()
                }
            }
        }
        server.start()

        val recordedBackoffs = mutableListOf<Long>()
        try {
            val tmpDir = Files.createTempDirectory("ghost_429_test").toFile()
            val outFile = File(tmpDir, "video.mp4")
            val engine = SegmentedDownloadEngine(OkHttpClient(), backoffDelayFn = { ms -> synchronized(recordedBackoffs) { recordedBackoffs.add(ms) } })

            engine.download(
                directUrl = server.url("/video.mp4").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 4,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            // Retry-After: 3 -> at least 3000ms for attempt 1 & 2, and 4000ms for attempt 3
            assertTrue(recordedBackoffs.any { it >= 3000L })
            assertEquals(3, recordedBackoffs.size)
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `segmented engine recovers from premature EOF and saves progress for chunk-level resume`() = runTest {
        val payload = ByteArray(1024 * 1024) { ((it * 19) and 0xFF).toByte() }
        val chunkZeroStarts = mutableListOf<Int>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)

                if (start < 512 * 1024) {
                    val isFirst = synchronized(chunkZeroStarts) {
                        chunkZeroStarts.add(start)
                        chunkZeroStarts.size == 1
                    }
                    // On chunk 0's first request, cut stream at 64 KB (unexpected EOF)
                    if (isFirst) {
                        val partial = payload.copyOfRange(0, 64 * 1024)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Length", (end - start + 1).toString())
                            .setBody(Buffer().write(partial))
                            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    }
                }
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }
        server.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_eof_test").toFile()
            val outFile = File(tmpDir, "eof.mp4")
            val engine = SegmentedDownloadEngine(OkHttpClient())

            var lastSnapshot: DownloadProgressSnapshot? = null
            engine.download(
                directUrl = server.url("/eof.mp4").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 2,
                existingChunks = emptyList()
            ) { snap -> lastSnapshot = snap }

            assertArrayEquals(payload, outFile.readBytes())
            assertEquals(listOf(0, 64 * 1024), chunkZeroStarts)
            assertNotNull(lastSnapshot)
            assertEquals(payload.size.toLong(), lastSnapshot!!.downloadedBytes)
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `segmented engine preserves completed chunks when one chunk permanently fails and resumes from last saved chunk`() = runTest {
        val payload = ByteArray(1024 * 1024) { ((it * 29) and 0xFF).toByte() }
        val failChunkOne = AtomicInteger(1)
        val requestedOffsets = mutableListOf<Int>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                synchronized(requestedOffsets) { requestedOffsets.add(start) }

                if (start >= 512 * 1024 && failChunkOne.get() == 1) {
                    return MockResponse().setResponseCode(500)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }
        server.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_resume_test").toFile()
            val outFile = File(tmpDir, "resume.mp4")
            val engine = SegmentedDownloadEngine(OkHttpClient(), backoffDelayFn = {})
            var savedChunks: List<ChunkSegment> = emptyList()

            val failed = runCatching {
                engine.download(
                    directUrl = server.url("/resume.mp4").toString(),
                    headers = emptyMap(),
                    outputFile = outFile,
                    totalBytes = payload.size.toLong(),
                    supportsRange = true,
                    threadCount = 2,
                    existingChunks = emptyList()
                ) { snap -> savedChunks = snap.chunks }
            }
            assertTrue(failed.isFailure)
            // Chunk 0 finished completely while Chunk 1 failed, and its progress was saved
            assertTrue(savedChunks.any { it.startByte == 0L && it.isComplete })
            assertTrue(savedChunks.any { it.startByte > 0L && !it.isComplete })

            // Resume with savedChunks: chunk 0 must NOT be requested again
            requestedOffsets.clear()
            failChunkOne.set(0)
            engine.download(
                directUrl = server.url("/resume.mp4").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 2,
                existingChunks = savedChunks
            ) {}

            assertFalse(requestedOffsets.contains(0))
            assertArrayEquals(payload, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `error formatter produces actionable messages for rate-limit, dropped connection, resolver, and missing file`() {
        val rateLimitMsg = DownloadErrorFormatter.format(ChunkHttpException(429, 10_000L, "HTTP 429")).toDisplayMessage()
        assertTrue(rateLimitMsg.contains("Rate-limited"))
        assertTrue(rateLimitMsg.contains("10s"))
        assertTrue(rateLimitMsg.contains("last saved chunk"))

        val droppedMsg = DownloadErrorFormatter.format(SocketTimeoutException("timeout")).toDisplayMessage()
        assertTrue(droppedMsg.contains("Connection dropped"))
        assertTrue(droppedMsg.contains("last saved chunk"))

        val resolverMsg = DownloadErrorFormatter.format(
            LinkResolutionException(FailureCategory.RESOLVER_FAILED, "GoFile", "Bad password")
        ).toDisplayMessage()
        assertTrue(resolverMsg.contains("Resolver failed (GoFile)"))

        val notFoundMsg = DownloadErrorFormatter.format(ChunkHttpException(404, null, "HTTP 404")).toDisplayMessage()
        assertTrue(notFoundMsg.contains("File not found"))
    }

    @Test
    fun `mid-download link update switches direct URL and headers while resuming only remaining chunks`() = runTest {
        val payload = ByteArray(1024 * 1024) { ((it * 37) and 0xFF).toByte() }
        val server1 = MockWebServer()
        val server2 = MockWebServer()

        server1.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                if (start >= 512 * 1024) {
                    return MockResponse().setResponseCode(403)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }

        val server2Requests = mutableListOf<Pair<Int, String?>>()
        server2.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                synchronized(server2Requests) {
                    server2Requests.add(start to request.getHeader("Authorization"))
                }
                if (request.getHeader("Authorization") != "Bearer new-mirror-token") {
                    return MockResponse().setResponseCode(401)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }

        server1.start()
        server2.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_update_link_test").toFile()
            val outFile = File(tmpDir, "movie.mp4")
            val engine = SegmentedDownloadEngine(OkHttpClient())
            var savedChunks: List<ChunkSegment> = emptyList()

            val firstRun = runCatching {
                engine.download(
                    directUrl = server1.url("/old-mirror.mp4").toString(),
                    headers = emptyMap(),
                    outputFile = outFile,
                    totalBytes = payload.size.toLong(),
                    supportsRange = true,
                    threadCount = 2,
                    existingChunks = emptyList()
                ) { snap -> savedChunks = snap.chunks }
            }
            assertTrue(firstRun.isFailure)
            assertTrue(savedChunks.any { it.startByte == 0L && it.isComplete })

            val parsedHeaders = LinkResolver.parseHeadersText("Authorization: Bearer new-mirror-token\nReferer: https://mirror.example/")
            assertEquals("Bearer new-mirror-token", parsedHeaders["Authorization"])

            // Continue on server2 with updated URL & headers, reusing exact same file and chunks
            engine.download(
                directUrl = server2.url("/new-mirror.mp4").toString(),
                headers = parsedHeaders,
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 2,
                existingChunks = savedChunks
            ) {}

            assertTrue(server2Requests.isNotEmpty())
            assertTrue(server2Requests.all { it.first >= 512 * 1024 && it.second == "Bearer new-mirror-token" })
            assertArrayEquals(payload, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            server1.shutdown()
            server2.shutdown()
        }
    }

    @Test
    fun `hls parser extracts master qualities and vod vs live media segments`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720
            low/prog.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080
            high/prog.m3u8
        """.trimIndent()
        val qualities = HlsParser.parseMasterPlaylist("https://cdn.example.com/live/master.m3u8", master)
        assertEquals(2, qualities.size)
        assertEquals(1080, qualities[0].height)
        assertEquals("https://cdn.example.com/live/high/prog.m3u8", qualities[0].url)

        val vod = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/key.bin",IV=0x00000000000000000000000000000001
            #EXTINF:6.0,
            seg1.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val parsedVod = HlsParser.parseMediaPlaylist("https://cdn.example.com/live/high/prog.m3u8", vod)
        assertFalse(parsedVod.isLive)
        assertEquals("https://cdn.example.com/live/high/init.mp4", parsedVod.initSegmentUrl)
        assertEquals(1, parsedVod.segments.size)
        assertEquals("https://cdn.example.com/live/high/seg1.ts", parsedVod.segments[0].url)
        assertEquals("https://cdn.example.com/key.bin", parsedVod.segments[0].keyUri)

        val live = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXTINF:4.0,
            chunk_101.ts
        """.trimIndent()
        assertTrue(HlsParser.parseMediaPlaylist("https://cdn.example.com/live.m3u8", live).isLive)
    }

    @Test
    fun `dash parser extracts quality options and segment template URLs`() {
        val mpd = """
            <MPD mediaPresentationDuration="PT12S">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v720" width="1280" height="720" bandwidth="2500000">
                    <SegmentTemplate initialization="init_${'$'}RepresentationID${'$'}.mp4" media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.m4s" startNumber="1" timescale="1" duration="6"/>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation id="a128" bandwidth="128000">
                    <BaseURL>audio.m4a</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val qualities = DashParser.parseMpdQualities("https://cdn.example.com/dash/manifest.mpd", mpd)
        assertEquals(1, qualities.size)
        assertEquals(720, qualities[0].height)
        assertEquals("dash_audio:a128", qualities[0].audioUrl)

        val plan = DashParser.buildTrackPlans(
            "https://cdn.example.com/dash/manifest.mpd",
            mpd,
            qualities[0].id,
            qualities[0].audioUrl
        )
        assertEquals("https://cdn.example.com/dash/init_v720.mp4", plan.video?.initUrl)
        assertEquals(
            listOf(
                "https://cdn.example.com/dash/seg_v720_1.m4s",
                "https://cdn.example.com/dash/seg_v720_2.m4s"
            ),
            plan.video?.segmentUrls
        )
        assertEquals("https://cdn.example.com/dash/audio.m4a", plan.audio?.directBaseUrl)
    }

    @Test
    fun `ftp engine parses urls, pasv replies, and downloads with REST resume`() = runTest {
        val target = FtpDownloadEngine.parseFtpUrl("ftp://user:pass@files.example.com:2121/pub/video.bin")
        assertEquals("files.example.com", target.host)
        assertEquals(2121, target.port)
        assertEquals("user", target.username)
        assertEquals("pass", target.password)
        assertEquals("/pub/video.bin", target.remotePath)

        val pasv = FtpDownloadEngine.parsePasvEndpoint("Entering Passive Mode (127,0,0,1,19,136).")
        assertEquals("127.0.0.1" to (19 * 256 + 136), pasv)

        val payload = ByteArray(128 * 1024) { ((it * 7) and 0xFF).toByte() }
        val ctrlServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val dataServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val dataPort = dataServer.localPort
        val p1 = dataPort ushr 8
        val p2 = dataPort and 0xFF
        val serverThread = Thread {
            ctrlServer.accept().use { ctrl ->
                val reader = BufferedReader(InputStreamReader(ctrl.getInputStream()))
                val writer = BufferedWriter(OutputStreamWriter(ctrl.getOutputStream()))
                fun send(line: String) {
                    writer.write("$line\r\n")
                    writer.flush()
                }
                send("220 MockFTP Ready")
                var restOffset = 0
                while (true) {
                    val cmd = reader.readLine() ?: break
                    when {
                        cmd.startsWith("USER") -> send("331 Password required")
                        cmd.startsWith("PASS") -> send("230 Logged in")
                        cmd.startsWith("TYPE") -> send("200 Type set to I")
                        cmd.startsWith("SIZE") -> send("213 ${payload.size}")
                        cmd.startsWith("PASV") -> send("227 Entering Passive Mode (127,0,0,1,$p1,$p2)")
                        cmd.startsWith("REST") -> {
                            restOffset = cmd.substringAfter(' ').trim().toInt()
                            send("350 Restarting at $restOffset")
                        }
                        cmd.startsWith("RETR") -> {
                            send("150 Opening binary data connection")
                            dataServer.accept().use { dataSock ->
                                dataSock.getOutputStream().write(payload, restOffset, payload.size - restOffset)
                                dataSock.getOutputStream().flush()
                            }
                            send("226 Transfer complete")
                        }
                        cmd.startsWith("QUIT") -> {
                            send("221 Goodbye")
                            break
                        }
                    }
                }
            }
        }
        serverThread.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_ftp_test").toFile()
            val outFile = File(tmpDir, "video.bin")
            // Pre-populate first 32 KB to verify REST offset resume
            val resumeAt = 32 * 1024
            outFile.writeBytes(payload.copyOfRange(0, resumeAt))

            val ftp = FtpDownloadEngine()
            ftp.download(
                url = "ftp://user:pass@127.0.0.1:${ctrlServer.localPort}/pub/video.bin",
                outputFile = outFile,
                resumeOffset = resumeAt.toLong()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            serverThread.join(3000)
            ctrlServer.close()
            dataServer.close()
        }
    }

    @Test
    fun `link resolver detects HLS, DASH, FTP, YouTube and Bilibili source types`() {
        val resolver = LinkResolver(OkHttpClient())
        assertEquals(SourceType.HLS, resolver.detectSourceType("https://cdn.example.com/stream/master.m3u8?token=abc"))
        assertEquals(SourceType.DASH, resolver.detectSourceType("https://cdn.example.com/dash/video.mpd"))
        assertEquals(SourceType.FTP, resolver.detectSourceType("ftp://mirror.example.com/file.iso"))
        assertEquals(SourceType.YTDLP, resolver.detectSourceType("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(SourceType.YTDLP, resolver.detectSourceType("https://www.bilibili.com/video/BV1xx411c7mD"))
    }

    @Test
    fun `hash verifier validates MD5, SHA1, and SHA256 with auto detection and detects mismatches`() {
        val tmpDir = Files.createTempDirectory("ghost_hash_test").toFile()
        val file = File(tmpDir, "sample.bin")
        val content = "GhostMedia checksum payload 12345".toByteArray()
        file.writeBytes(content)

        try {
            val md5 = HashVerifier.computeFileHash(file, HashAlgorithm.MD5)
            val sha1 = HashVerifier.computeFileHash(file, HashAlgorithm.SHA1)
            val sha256 = HashVerifier.computeFileHash(file, HashAlgorithm.SHA256)

            assertEquals(32, md5.length)
            assertEquals(40, sha1.length)
            assertEquals(64, sha256.length)

            assertTrue(HashVerifier.verify(file, md5).matched)
            assertTrue(HashVerifier.verify(file, sha1.uppercase()).matched)
            assertTrue(HashVerifier.verify(file, sha256).matched)
            assertFalse(HashVerifier.verify(file, "0".repeat(64)).matched)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `live M3U8 recorder captures sliding window segments to TS without duplicates`() = runTest {
        val seg1 = ByteArray(188 * 4) { 0x47.toByte() }
        val seg2 = ByteArray(188 * 4) { 0x48.toByte() }
        val seg3 = ByteArray(188 * 4) { 0x49.toByte() }
        val playlistPolls = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/live.m3u8" -> {
                        val poll = playlistPolls.incrementAndGet()
                        val body = if (poll == 1) {
                            """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:2
                            #EXTINF:2.0,
                            /seg1.ts
                            #EXTINF:2.0,
                            /seg2.ts
                            """.trimIndent()
                        } else {
                            """
                            #EXTM3U
                            #EXT-X-TARGETDURATION:2
                            #EXTINF:2.0,
                            /seg2.ts
                            #EXTINF:2.0,
                            /seg3.ts
                            #EXT-X-ENDLIST
                            """.trimIndent()
                        }
                        MockResponse().setResponseCode(200).setBody(body)
                    }
                    "/seg1.ts" -> MockResponse().setResponseCode(200).setBody(Buffer().write(seg1))
                    "/seg2.ts" -> MockResponse().setResponseCode(200).setBody(Buffer().write(seg2))
                    "/seg3.ts" -> MockResponse().setResponseCode(200).setBody(Buffer().write(seg3))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val tmpDir = Files.createTempDirectory("ghost_live_hls_test").toFile()
            val outFile = File(tmpDir, "live_capture.ts")
            val client = OkHttpClient()
            val downloader = HlsDashDownloader(client, SegmentedDownloadEngine(client))

            downloader.recordLiveHls(
                mediaPlaylistUrl = server.url("/live.m3u8").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                durationLimitSec = 0L,
                pollIntervalMsOverride = 10L
            ) {}

            // Expected: seg1 + seg2 + seg3 (seg2 NOT duplicated across sliding window polls)
            assertArrayEquals(seg1 + seg2 + seg3, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `browser TLS profile enforces Chrome cipher ordering, ALPN, and browser HTTP headers`() {
        val spec = BrowserHttpProfile.buildChromeConnectionSpec()
        val tlsVersions = spec.tlsVersions.orEmpty()
        assertEquals(listOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2), tlsVersions)
        assertEquals(BrowserHttpProfile.CHROME_CIPHER_SUITES, spec.cipherSuites)

        // Verify reverse-ordered supported ciphers get sorted into Chrome order
        val reversed = BrowserHttpProfile.CHROME_CIPHER_NAMES.reversed().toTypedArray()
        val ordered = BrowserTlsSocketFactory.orderSupportedCiphers(reversed)
        assertArrayEquals(BrowserHttpProfile.CHROME_CIPHER_NAMES.toTypedArray(), ordered)

        // Verify SSLSocket configuration sets TLS 1.3/1.2, Chrome cipher order, and ALPN
        val baseFactory = SSLContext.getDefault().socketFactory
        val browserFactory = BrowserTlsSocketFactory(baseFactory)
        val socket = browserFactory.createSocket() as SSLSocket
        socket.use { sslSocket ->
            assertTrue(sslSocket.enabledProtocols.contains("TLSv1.2"))
            val enabledList = sslSocket.enabledCipherSuites.toList()
            val expectedFiltered = BrowserHttpProfile.CHROME_CIPHER_NAMES.filter {
                it in sslSocket.supportedCipherSuites
            }
            assertEquals(expectedFiltered, enabledList)
            assertTrue(sslSocket.sslParameters.applicationProtocols.toList().containsAll(listOf("h2", "http/1.1")))
        }

        // Verify BrowserHeaderInterceptor injects Chrome headers without overwriting explicit ones
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.start()
        try {
            val client = BrowserHttpProfile.createBrowserOkHttpClient(
                userAgentProvider = { "Mozilla/5.0 Chrome/131.0.0.0 Test" }
            )
            assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), client.protocols)
            assertEquals(128, client.dispatcher.maxRequests)
            assertEquals(32, client.dispatcher.maxRequestsPerHost)
            client.newCall(Request.Builder().url(server.url("/default")).get().build()).execute().use {
                assertTrue(it.isSuccessful)
            }
            val req1 = server.takeRequest()
            assertEquals("Mozilla/5.0 Chrome/131.0.0.0 Test", req1.getHeader("User-Agent"))
            assertEquals("?1", req1.getHeader("Sec-CH-UA-Mobile"))
            assertEquals("\"Android\"", req1.getHeader("Sec-CH-UA-Platform"))
            assertNotNull(req1.getHeader("Sec-CH-UA"))
            assertEquals("cors", req1.getHeader("Sec-Fetch-Mode"))
            assertEquals("en-US,en;q=0.9", req1.getHeader("Accept-Language"))

            client.newCall(
                Request.Builder()
                    .url(server.url("/override"))
                    .header("User-Agent", "CustomAgent/2.0")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            ).execute().use {
                assertTrue(it.isSuccessful)
            }
            val req2 = server.takeRequest()
            assertEquals("CustomAgent/2.0", req2.getHeader("User-Agent"))
            assertEquals("application/json", req2.getHeader("Accept"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `auto bandwidth detection sizes chunks proportionally and probes before splitting`() = runTest {
        assertEquals(8, SegmentedDownloadEngine.AUTO_MAX_THREADS)

        val totalSize = 200L * 1024L * 1024L
        val slowPlan = SegmentedDownloadEngine.planChunksForBandwidth(
            totalBytes = totalSize,
            maxThreads = SegmentedDownloadEngine.AUTO_MAX_THREADS,
            bandwidthBytesPerSec = 128L * 1024L // 128 KB/s
        )
        assertEquals(2, slowPlan.targetThreads)
        assertEquals(2, slowPlan.chunks.size)
        assertEquals(totalSize, slowPlan.chunks.sumOf { it.totalLength })

        val fastPlan = SegmentedDownloadEngine.planChunksForBandwidth(
            totalBytes = totalSize,
            maxThreads = SegmentedDownloadEngine.AUTO_MAX_THREADS,
            bandwidthBytesPerSec = 20L * 1024L * 1024L // 20 MB/s
        )
        assertEquals(8, fastPlan.targetThreads)
        assertEquals(8, fastPlan.chunks.size)
        assertEquals(totalSize, fastPlan.chunks.sumOf { it.totalLength })
        assertTrue(fastPlan.chunkSizeBytes >= 4L * 1024L * 1024L)

        val manualPlan = SegmentedDownloadEngine.planChunksForBandwidth(
            totalBytes = totalSize,
            maxThreads = 16,
            bandwidthBytesPerSec = 20L * 1024L * 1024L
        )
        assertEquals(16, manualPlan.targetThreads)
        assertEquals(16, manualPlan.chunks.size)
        assertEquals(totalSize, manualPlan.chunks.sumOf { it.totalLength })

        // End-to-end probe-then-plan download on a 2 MB file with 1 MB probe threshold
        val payload = ByteArray(2 * 1024 * 1024) { ((it * 41) and 0xFF).toByte() }
        val requestedRanges = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!
                synchronized(requestedRanges) { requestedRanges.add(range) }
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }
        server.start()

        try {
            val estimator = BandwidthEstimator()
            val tmpDir = Files.createTempDirectory("ghost_bw_probe_test").toFile()
            val outFile = File(tmpDir, "probed.bin")
            val engine = SegmentedDownloadEngine(
                httpClient = OkHttpClient(),
                bandwidthEstimator = estimator,
                autoBandwidthProbeThresholdBytes = 1024L * 1024L
            )

            engine.download(
                directUrl = server.url("/probed.bin").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 4,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            assertEquals("bytes=0-${SegmentedDownloadEngine.PROBE_CHUNK_BYTES - 1L}", requestedRanges.first())
            assertTrue(estimator.currentBps() > 0L)
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `dynamic thread allocation splits faster segment first and reduces threads on 503 throttling`() = runTest {
        // Pure unit test: faster active segment is chosen over slower active segment of equal size
        val chunks = mutableListOf(
            ChunkSegment(id = 0, startByte = 0L, endByte = 4L * 1024L * 1024L - 1L, active = true),
            ChunkSegment(id = 1, startByte = 4L * 1024L * 1024L, endByte = 8L * 1024L * 1024L - 1L, active = true)
        )
        val speeds = mapOf(
            0 to 120_000L,    // slow segment
            1 to 8_000_000L   // fast segment
        )
        val split = SegmentedDownloadEngine.trySplitFastestSegment(chunks, speeds)
        assertNotNull(split)
        assertFalse(split!!.active)
        assertTrue(split.startByte > 4L * 1024L * 1024L)
        assertEquals(0L, split.startByte % SegmentedDownloadEngine.BLOCK_ALIGN_BYTES)
        assertEquals(8L * 1024L * 1024L, chunks.sumOf { it.totalLength })

        // End-to-end HTTP 503 throttle reduction + recovery test
        val payload = ByteArray(1024 * 1024) { ((it * 13) and 0xFF).toByte() }
        val chunkHits = ConcurrentHashMap<Int, AtomicInteger>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val parts = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                val bucket = start / (512 * 1024)
                val hit = chunkHits.computeIfAbsent(bucket) { AtomicInteger(0) }.incrementAndGet()
                if (bucket == 1 && hit <= 2) {
                    return MockResponse()
                        .setResponseCode(503)
                        .addHeader("Retry-After", "1")
                }
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }
        server.start()

        val backoffs = mutableListOf<Long>()
        try {
            val tmpDir = Files.createTempDirectory("ghost_503_test").toFile()
            val outFile = File(tmpDir, "throttled.bin")
            val engine = SegmentedDownloadEngine(OkHttpClient(), backoffDelayFn = { ms -> synchronized(backoffs) { backoffs.add(ms) } })

            engine.download(
                directUrl = server.url("/throttled.bin").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 4,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            assertEquals(2, backoffs.size)
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `proxy uri parser and config formatting handle SOCKS5, HTTP, HTTPS, IPv6, and credentials`() {
        val socks = ProxyUriParser.parseProxyString("socks5://alice:p%40ss@127.0.0.1:1080")
        assertNotNull(socks)
        assertEquals(ProxyType.SOCKS5, socks!!.type)
        assertEquals("127.0.0.1", socks.host)
        assertEquals(1080, socks.port)
        assertEquals("alice", socks.username)
        assertEquals("p@ss", socks.password)
        assertTrue(socks.isExplicitProxy)
        assertEquals("socks5://alice:p%40ss@127.0.0.1:1080", socks.toProxyUrl())

        val https = ProxyUriParser.parseProxyString("https://proxy.example.com:8443")
        assertNotNull(https)
        assertEquals(ProxyType.HTTPS, https!!.type)
        assertEquals("proxy.example.com", https.host)
        assertEquals(8443, https.port)
        assertEquals("https://proxy.example.com:8443", https.toProxyUrl())

        val ipv6 = ProxyUriParser.parseProxyString("[::1]:7890", defaultType = ProxyType.HTTP)
        assertNotNull(ipv6)
        assertEquals(ProxyType.HTTP, ipv6!!.type)
        assertEquals("::1", ipv6.host)
        assertEquals(7890, ipv6.port)
        assertEquals("http://[::1]:7890", ipv6.toProxyUrl())

        assertNull(ProxyUriParser.parseProxyString(""))
        assertNull(ProxyUriParser.parseProxyString("ftp://invalid:21"))
        assertNull(ProxyUriParser.parseProxyString("host-without-port"))
        assertFalse(ProxyConfig(ProxyType.HTTP, "127.0.0.1", 0).isExplicitProxy)
    }

    @Test
    fun `proxy auto-detector resolves system properties, env vars, local SOCKS5 and HTTP probes, and per-task overrides`() {
        val propDetector = ProxyAutoDetector(
            systemPropertyGetter = { key ->
                when (key) {
                    "socksProxyHost" -> "10.0.0.5"
                    "socksProxyPort" -> "10808"
                    else -> null
                }
            },
            envGetter = { null }
        )
        val propResult = propDetector.detect(probeLocalhost = false)
        assertEquals(ProxyType.SOCKS5, propResult.config.type)
        assertEquals("10.0.0.5", propResult.config.host)
        assertEquals(10808, propResult.config.port)

        val envDetector = ProxyAutoDetector(
            systemPropertyGetter = { null },
            envGetter = { key -> if (key == "ALL_PROXY") "https://edge.proxy:8443" else null }
        )
        val envResult = envDetector.detect(probeLocalhost = false)
        assertEquals(ProxyType.HTTPS, envResult.config.type)
        assertEquals("edge.proxy", envResult.config.host)
        assertEquals(8443, envResult.config.port)

        // Per-task override resolution: USE_GLOBAL, DIRECT, CUSTOM
        val globalAuto = ProxyConfig(type = ProxyType.AUTO)
        assertEquals(
            ProxyConfig(ProxyType.HTTPS, "edge.proxy", 8443),
            envDetector.resolveEffectiveProxy(globalAuto, TaskProxyMode.USE_GLOBAL, probeLocalhostOnAuto = false)
        )
        assertEquals(
            ProxyConfig(type = ProxyType.NONE),
            envDetector.resolveEffectiveProxy(globalAuto, TaskProxyMode.DIRECT, probeLocalhostOnAuto = false)
        )
        val customSocks = ProxyConfig(ProxyType.SOCKS5, "192.168.1.2", 1080)
        assertEquals(
            customSocks,
            envDetector.resolveEffectiveProxy(globalAuto, TaskProxyMode.CUSTOM, customSocks, probeLocalhostOnAuto = false)
        )

        // Real localhost socket probe: SOCKS5 listener and HTTP listener
        val socksListener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val httpListener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val socksThread = Thread {
            runCatching {
                socksListener.accept().use { s ->
                    val inp = s.getInputStream()
                    val ver = inp.read()
                    val nMethods = inp.read()
                    repeat(nMethods.coerceAtLeast(0)) { inp.read() }
                    if (ver == 0x05) {
                        s.getOutputStream().write(byteArrayOf(0x05, 0x00))
                        s.getOutputStream().flush()
                    }
                }
            }
        }.apply { start() }
        val httpThread = Thread {
            runCatching {
                // First probe attempts SOCKS5 greeting (rejected/closed), second probe sends HTTP OPTIONS
                httpListener.accept().close()
                httpListener.accept().use { s ->
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
            }
        }.apply { start() }

        try {
            assertEquals(
                ProxyType.SOCKS5,
                ProxyAutoDetector.probeLocalProxyProtocol("127.0.0.1", socksListener.localPort)
            )
            assertEquals(
                ProxyType.HTTP,
                ProxyAutoDetector.probeLocalProxyProtocol("127.0.0.1", httpListener.localPort)
            )
            val localDetector = ProxyAutoDetector(
                systemPropertyGetter = { null },
                envGetter = { null },
                localProbePorts = listOf(socksListener.localPort to ProxyType.SOCKS5)
            )
            // Start a second accept for localDetector
            val secondSocks = Thread {
                runCatching {
                    socksListener.accept().use { s ->
                        val inp = s.getInputStream()
                        inp.read(); val n = inp.read(); repeat(n.coerceAtLeast(0)) { inp.read() }
                        s.getOutputStream().write(byteArrayOf(0x05, 0x00))
                        s.getOutputStream().flush()
                    }
                }
            }.apply { start() }
            val detected = localDetector.detect(probeLocalhost = true)
            assertEquals(ProxyType.SOCKS5, detected.config.type)
            assertEquals(socksListener.localPort, detected.config.port)
            secondSocks.join(1500)
        } finally {
            socksThread.join(1500)
            httpThread.join(1500)
            socksListener.close()
            httpListener.close()
        }
    }

    @Test
    fun `SOCKS5 proxy authenticates RFC 1929 and tunnels multi-thread SegmentedDownloadEngine traffic`() = runTest {
        val payload = ByteArray(512 * 1024) { ((it * 43) and 0xFF).toByte() }
        val targetServer = MockWebServer()
        targetServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range != null && range.startsWith("bytes=")) {
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Connection", "close")
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
                }
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Connection", "close")
                    .setBody(Buffer().write(payload))
            }
        }
        targetServer.start()

        val socksServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val socksConnections = AtomicInteger(0)
        val executor = Executors.newCachedThreadPool()
        val acceptLoop = Thread {
            while (!socksServer.isClosed) {
                val client = runCatching { socksServer.accept() }.getOrNull() ?: break
                executor.submit {
                    runCatching {
                        client.use { c ->
                            val inp = c.getInputStream()
                            val out = c.getOutputStream()
                            val ver = inp.read()
                            val nMethods = inp.read()
                            val methods = ByteArray(nMethods)
                            var r = 0
                            while (r < nMethods) r += inp.read(methods, r, nMethods - r)
                            assertEquals(0x05, ver)
                            assertTrue(methods.contains(0x02.toByte()))
                            out.write(byteArrayOf(0x05, 0x02)) // Require RFC 1929 user/pass
                            out.flush()

                            val authVer = inp.read()
                            val uLen = inp.read()
                            val uBytes = ByteArray(uLen).also { inp.readNBytes(it, 0, uLen) }
                            val pLen = inp.read()
                            val pBytes = ByteArray(pLen).also { inp.readNBytes(it, 0, pLen) }
                            assertEquals(0x01, authVer)
                            val ok = String(uBytes) == "ghost" && String(pBytes) == "secret"
                            out.write(byteArrayOf(0x01, if (ok) 0x00 else 0x01))
                            out.flush()
                            if (!ok) return@use

                            val cmdHead = ByteArray(4).also { inp.readNBytes(it, 0, 4) }
                            assertEquals(0x01, cmdHead[1].toInt())
                            val dstHost = when (cmdHead[3].toInt() and 0xFF) {
                                0x01 -> {
                                    val ip = ByteArray(4).also { inp.readNBytes(it, 0, 4) }
                                    InetAddress.getByAddress(ip).hostAddress
                                }
                                0x03 -> {
                                    val len = inp.read()
                                    val dom = ByteArray(len).also { inp.readNBytes(it, 0, len) }
                                    String(dom)
                                }
                                else -> throw IOException("Unexpected ATYP")
                            }
                            val portBytes = ByteArray(2).also { inp.readNBytes(it, 0, 2) }
                            val dstPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

                            Socket().use { upstream ->
                                upstream.connect(InetSocketAddress(dstHost, dstPort), 5000)
                                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                                out.flush()
                                socksConnections.incrementAndGet()

                                val t1 = Thread {
                                    runCatching { inp.copyTo(upstream.getOutputStream()); upstream.shutdownOutput() }
                                }
                                val t2 = Thread {
                                    runCatching { upstream.getInputStream().copyTo(out); c.shutdownOutput() }
                                }
                                t1.start(); t2.start()
                                t1.join(5000); t2.join(5000)
                            }
                        }
                    }
                }
            }
        }.apply { start() }

        try {
            val tmpDir = Files.createTempDirectory("ghost_socks5_test").toFile()
            val outFile = File(tmpDir, "tunneled.bin")
            val proxyCfg = ProxyConfig(
                type = ProxyType.SOCKS5,
                host = "127.0.0.1",
                port = socksServer.localPort,
                username = "ghost",
                password = "secret"
            )
            val proxiedClient = BrowserHttpProfile.createBrowserOkHttpClient(proxyConfig = proxyCfg)
            val engine = SegmentedDownloadEngine(OkHttpClient())

            engine.download(
                directUrl = targetServer.url("/tunneled.bin").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 2,
                existingChunks = emptyList(),
                httpClientOverride = proxiedClient
            ) {}

            assertTrue(socksConnections.get() >= 1)
            assertArrayEquals(payload, outFile.readBytes())
            tmpDir.deleteRecursively()
        } finally {
            socksServer.close()
            acceptLoop.join(2000)
            executor.shutdownNow()
            targetServer.shutdown()
        }
    }

    @Test
    fun `HTTP and HTTPS proxy builders configure OkHttp and ProxySupport tunnels HTTP CONNECT`() {
        val httpProxyServer = MockWebServer()
        httpProxyServer.enqueue(MockResponse().setResponseCode(407).addHeader("Proxy-Authenticate", "Basic realm=\"proxy\""))
        httpProxyServer.enqueue(MockResponse().setResponseCode(200).setBody("via-http-proxy"))
        httpProxyServer.start()

        try {
            val factory = ProxyClientFactory(OkHttpClient())
            val httpCfg = ProxyConfig(
                type = ProxyType.HTTP,
                host = httpProxyServer.hostName,
                port = httpProxyServer.port,
                username = "u1",
                password = "p1"
            )
            val httpClient = factory.clientFor(httpCfg)
            httpClient.newCall(Request.Builder().url("http://download.example.test/file.bin").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("via-http-proxy", resp.body?.string())
            }
            httpProxyServer.takeRequest() // 407 challenge
            val authedReq = httpProxyServer.takeRequest()
            assertTrue(authedReq.getHeader("Proxy-Authorization")?.startsWith("Basic ") == true)

            // Verify HTTPS proxy configures HTTP proxy route + HttpsProxySocketFactory
            val httpsCfg = ProxyConfig(type = ProxyType.HTTPS, host = "proxy.tls.example", port = 8443, username = "u", password = "p")
            val httpsBuilder = OkHttpClient.Builder()
            ProxySupport.applyProxyToOkHttpBuilder(httpsBuilder, httpsCfg)
            val builtHttps = httpsBuilder.build()
            assertEquals(Proxy.Type.HTTP, builtHttps.proxy?.type())
            assertTrue(builtHttps.socketFactory is HttpsProxySocketFactory)
        } finally {
            httpProxyServer.shutdown()
        }

        // Verify raw TCP HTTP CONNECT tunnel (used by FTP engine)
        val connectServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val receivedConnect = StringBuilder()
        val connectThread = Thread {
            connectServer.accept().use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    receivedConnect.append(line).append('\n')
                }
                sock.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\nPING".toByteArray())
                sock.getOutputStream().flush()
            }
        }.apply { start() }

        try {
            val tunneled = ProxySupport.openTunneledSocket(
                targetHost = "ftp.example.com",
                targetPort = 21,
                connectTimeoutMs = 3000,
                readTimeoutMs = 3000,
                proxyConfig = ProxyConfig(ProxyType.HTTP, "127.0.0.1", connectServer.localPort, "u", "p")
            )
            tunneled.use { s ->
                val buf = ByteArray(4)
                val read = s.getInputStream().read(buf)
                assertEquals(4, read)
                assertEquals("PING", String(buf))
            }
            assertTrue(receivedConnect.toString().contains("CONNECT ftp.example.com:21 HTTP/1.1"))
            assertTrue(receivedConnect.toString().contains("Proxy-Authorization: Basic"))
        } finally {
            connectThread.join(1500)
            connectServer.close()
        }
    }

    @Test
    fun `batch url parser extracts, cleans, deduplicates, and classifies mixed multi-line URLs`() {
        val raw = """
            Grab these links:
            (https://mega.nz/file/AbCd1234#Key987)
            https://gofile.io/d/K8mN2p,
            https://cdn.example.com/movie.mp4.
            https://en.wikipedia.org/wiki/File_(archive).zip
            https://mega.nz/file/AbCd1234#Key987
            ftp://mirror.example.com/pub/image.iso
            https://youtu.be/dQw4w9WgXcQ
        """.trimIndent()

        val urls = BatchUrlParser.parseUrls(raw)
        assertEquals(
            listOf(
                "https://mega.nz/file/AbCd1234#Key987",
                "https://gofile.io/d/K8mN2p",
                "https://cdn.example.com/movie.mp4",
                "https://en.wikipedia.org/wiki/File_(archive).zip",
                "ftp://mirror.example.com/pub/image.iso",
                "https://youtu.be/dQw4w9WgXcQ"
            ),
            urls
        )

        val items = BatchUrlParser.parseBatchItems(raw)
        assertEquals(SourceType.MEGA, items[0].sourceType)
        assertEquals(SourceType.GOFILE, items[1].sourceType)
        assertEquals(SourceType.DIRECT, items[2].sourceType)
        assertEquals("movie.mp4", items[2].suggestedFileName)
        assertEquals(SourceType.FTP, items[4].sourceType)
        assertEquals(SourceType.YTDLP, items[5].sourceType)
        assertEquals("YouTube Video", items[5].suggestedFileName)
        assertFalse(items[5].suggestedFileName.endsWith(".bin"))
    }

    @Test
    fun `clipboard link detector detects single and batch download links while ignoring non-download text`() {
        assertNull(ClipboardLinkDetector.classifyClipboardText("just some random notes", null))
        assertNull(ClipboardLinkDetector.classifyClipboardText("https://google.com", null))

        val singleClip = "Check this out https://cdn.example.com/release/app-v2.apk"
        val singleResult = ClipboardLinkDetector.classifyClipboardText(singleClip, null)
        assertNotNull(singleResult)
        assertFalse(singleResult!!.isBatch)
        assertEquals("https://cdn.example.com/release/app-v2.apk", singleResult.primaryUrl)

        // Same clipboard text already handled -> returns null
        assertNull(ClipboardLinkDetector.classifyClipboardText(singleClip, singleClip))

        val batchClip = """
            https://mega.nz/file/AbCd#Key123
            https://example.com/page-without-file
            https://cdn.example.com/video.m3u8?token=xyz
            https://example.com/get?download=1&id=99
        """.trimIndent()
        val batchResult = ClipboardLinkDetector.classifyClipboardText(batchClip, null)
        assertNotNull(batchResult)
        assertTrue(batchResult!!.isBatch)
        assertEquals(
            listOf(
                "https://mega.nz/file/AbCd#Key123",
                "https://cdn.example.com/video.m3u8?token=xyz",
                "https://example.com/get?download=1&id=99"
            ),
            batchResult.urls
        )
    }

    @Test
    fun `auto thread mode is default and host profile tracker identifies rate-limiting hosts and headers`() {
        assertEquals(AppSettings.AUTO_THREADS, AppSettings().defaultThreads)
        assertEquals(0, AppSettings().defaultThreads)

        assertTrue(HostProfileTracker.isKnownRateLimitedHost("bunkr.si"))
        assertTrue(HostProfileTracker.isKnownRateLimitedHost("media-files.bunkr.ru"))
        assertTrue(HostProfileTracker.isKnownRateLimitedHost("cdn.bunkrr.su"))
        assertTrue(HostProfileTracker.isKnownRateLimitedHost("cyberdrop.me"))
        assertFalse(HostProfileTracker.isKnownRateLimitedHost("cdn.example.com"))

        val limitedHeaders = Headers.headersOf("X-RateLimit-Remaining", "2")
        assertTrue(HostProfileTracker.hasRateLimitHeaders(limitedHeaders))

        val generousHeaders = Headers.headersOf("X-RateLimit-Limit", "1000", "X-RateLimit-Remaining", "999")
        assertFalse(HostProfileTracker.hasRateLimitHeaders(generousHeaders))

        val tracker = HostProfileTracker()
        tracker.recordProbe("cdn.example.com", 20_000_000L, rateLimited = false)
        assertFalse(tracker.isRateLimited("cdn.example.com"))
        tracker.recordThrottle("cdn.example.com", 3)
        assertTrue(tracker.isRateLimited("cdn.example.com"))
        assertEquals(3, tracker.profileFor("cdn.example.com")?.learnedMaxThreads)
    }

    @Test
    fun `auto thread mode probes host and starts low on rate-limit headers then scales down on 429`() = runTest {
        val payload = ByteArray(2 * 1024 * 1024) { ((it * 29) and 0xFF).toByte() }
        val activeConcurrent = AtomicInteger(0)
        val peakConcurrent = AtomicInteger(0)
        val requestedRanges = mutableListOf<String>()
        val chunkHits = ConcurrentHashMap<Int, AtomicInteger>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cur = activeConcurrent.incrementAndGet()
                peakConcurrent.updateAndGet { maxOf(it, cur) }
                try {
                    val range = request.getHeader("Range")!!
                    synchronized(requestedRanges) { requestedRanges.add(range) }
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                    val bucket = start / (512 * 1024)
                    val hit = chunkHits.computeIfAbsent(bucket) { AtomicInteger(0) }.incrementAndGet()

                    if (bucket == 2 && hit == 1) {
                        return MockResponse()
                            .setResponseCode(429)
                            .addHeader("Retry-After", "1")
                    }
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .addHeader("X-RateLimit-Remaining", "3")
                        .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
                } finally {
                    activeConcurrent.decrementAndGet()
                }
            }
        }
        server.start()

        val backoffs = mutableListOf<Long>()
        try {
            val estimator = BandwidthEstimator().apply {
                // Seed high global bandwidth to verify Auto still probes fresh host instead of blasting 16 threads
                recordSample(50L * 1024L * 1024L, 1_000_000_000L)
            }
            val tracker = HostProfileTracker()
            val tmpDir = Files.createTempDirectory("ghost_auto_host_test").toFile()
            val outFile = File(tmpDir, "auto_limited.bin")
            val engine = SegmentedDownloadEngine(
                httpClient = OkHttpClient(),
                backoffDelayFn = { ms -> synchronized(backoffs) { backoffs.add(ms) } },
                bandwidthEstimator = estimator,
                hostProfileTracker = tracker
            )

            val url = server.url("/auto_limited.bin").toString()
            val host = HostProfileTracker.extractHost(url)
            engine.download(
                directUrl = url,
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = SegmentedDownloadEngine.AUTO_THREADS,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outFile.readBytes())
            assertEquals("bytes=0-${SegmentedDownloadEngine.PROBE_CHUNK_BYTES - 1L}", requestedRanges.first())
            assertTrue(peakConcurrent.get() <= SegmentedDownloadEngine.AUTO_RATE_LIMITED_INITIAL_THREADS)
            assertTrue(tracker.isRateLimited(host))
            assertEquals(1, backoffs.size)
            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `youtu be short links normalize to canonical youtube watch URLs`() {
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU",
            YtDlpEngine.normalizeYouTubeUrl("https://youtu.be/u_QS0sjg6YU")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU&t=42&si=abc123",
            YtDlpEngine.normalizeYouTubeUrl("http://youtu.be/u_QS0sjg6YU?t=42&si=abc123")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU&list=PL123#t=10",
            YtDlpEngine.normalizeYouTubeUrl("https://www.youtu.be/u_QS0sjg6YU?list=PL123&feature=youtu.be#t=10")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU",
            YtDlpEngine.normalizeYouTubeUrl("https://www.youtube.com/watch?v=u_QS0sjg6YU")
        )
        assertEquals(
            "https://youtu.be/",
            YtDlpEngine.normalizeYouTubeUrl("https://youtu.be/")
        )
    }

    @Test
    fun `link resolver classifies YouTube and Bilibili as YTDLP without bin fallback`() = runTest {
        val resolver = LinkResolver(OkHttpClient())

        val ytResolved = resolver.resolve("https://youtu.be/u_QS0sjg6YU")
        assertEquals(1, ytResolved.size)
        assertEquals(SourceType.YTDLP, ytResolved.first().sourceType)
        assertEquals("https://www.youtube.com/watch?v=u_QS0sjg6YU", ytResolved.first().originalUrl)
        assertEquals("YouTube Video", ytResolved.first().fileName)
        assertFalse(ytResolved.first().fileName.endsWith(".bin"))

        val biliResolved = resolver.resolve("https://www.bilibili.com/video/BV1xx411c7mD")
        assertEquals(1, biliResolved.size)
        assertEquals(SourceType.YTDLP, biliResolved.first().sourceType)
        assertEquals("Bilibili Video", biliResolved.first().fileName)
        assertFalse(biliResolved.first().fileName.endsWith(".bin"))
    }

    @Test
    fun `yt-dlp single-pass options enforce network flags, proxy Direct override, playlist toggle, and concurrent fragments`() {
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU&t=42",
            YtDlpEngine.stripPlaylistParamsForSingleVideo(
                "https://www.youtube.com/watch?v=u_QS0sjg6YU&list=PL123&index=4&start_radio=1&t=42"
            )
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=PL123",
            YtDlpEngine.stripPlaylistParamsForSingleVideo("https://www.youtube.com/playlist?list=PL123")
        )

        val directAutoOpts = YtDlpEngine.buildDownloadOptionPairs(
            outputTemplate = "/tmp/staging/%(title).180B.%(ext)s",
            threadCount = 0, // Auto -> 4 concurrent fragments without bandwidth prober
            selectedQualityId = "1080p",
            downloadSubtitles = false,
            downloadPlaylist = false,
            speedLimitKbPerSec = 0,
            proxyUrl = null
        )
        assertTrue(directAutoOpts.any { it.first == "--force-ipv4" })
        assertTrue(directAutoOpts.any { it.first == "--socket-timeout" && it.second == "20" })
        assertTrue(directAutoOpts.any { it.first == "--retries" && it.second == "3" })
        assertTrue(directAutoOpts.any { it.first == "--fragment-retries" && it.second == "3" })
        assertTrue(directAutoOpts.any { it.first == "--extractor-retries" && it.second == "3" })
        assertTrue(directAutoOpts.any { it.first == "--no-playlist" })
        assertFalse(directAutoOpts.any { it.first == "--yes-playlist" })
        assertTrue(directAutoOpts.any { it.first == "--proxy=" && it.second == null })
        assertFalse(directAutoOpts.any { it.second != null && it.second!!.isBlank() })
        assertTrue(directAutoOpts.any { it.first == "--concurrent-fragments" && it.second == "4" })
        assertTrue(directAutoOpts.any { it.first == "-f" && it.second == "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best" })
        assertEquals("bestvideo[height<=720]+bestaudio/best[height<=720]/best", YtDlpEngine.resolveFormatSelector("720p"))
        assertEquals("bestvideo[height<=480]+bestaudio/best[height<=480]/best", YtDlpEngine.resolveFormatSelector("480p"))
        assertTrue(directAutoOpts.any { it.first == "--merge-output-format" && it.second == "mp4" })

        val playlistProxyOpts = YtDlpEngine.buildDownloadOptionPairs(
            outputTemplate = "/tmp/staging/%(playlist_index)02d - %(title).180B.%(ext)s",
            threadCount = 8,
            selectedQualityId = "bestaudio",
            downloadSubtitles = true,
            downloadPlaylist = true,
            speedLimitKbPerSec = 2048,
            proxyUrl = "socks5://127.0.0.1:1080"
        )
        assertTrue(playlistProxyOpts.any { it.first == "--yes-playlist" })
        assertFalse(playlistProxyOpts.any { it.first == "--no-playlist" })
        assertTrue(playlistProxyOpts.any { it.first == "--proxy" && it.second == "socks5://127.0.0.1:1080" })
        assertTrue(playlistProxyOpts.any { it.first == "--concurrent-fragments" && it.second == "8" })
        assertTrue(playlistProxyOpts.any { it.first == "-f" && it.second == "bestaudio/best" })
        assertFalse(playlistProxyOpts.any { it.first == "--merge-output-format" })
        assertTrue(playlistProxyOpts.any { it.first == "--limit-rate" && it.second == "2048K" })
        assertTrue(playlistProxyOpts.any { it.first == "--write-subs" })
    }

    @Test
    fun `yt-dlp YoutubeDLRequest buildCommand keeps -f paired with format selector and uses single-token --proxy= in Direct mode`() = runTest {
        val targetUrl = "https://www.youtube.com/watch?v=u_QS0sjg6YU"
        val presets = listOf(
            "480p" to "bestvideo[height<=480]+bestaudio/best[height<=480]/best",
            "1080p" to "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best"
        )
        val directProxyInputs = listOf(null, "", "   ")

        for (directProxy in directProxyInputs) {
            for ((presetId, expectedFormat) in presets) {
                val request: YoutubeDLRequest = YtDlpEngine.buildDownloadRequest(
                    effectiveUrl = targetUrl,
                    outputTemplate = "/tmp/staging/%(title).180B.%(ext)s",
                    threadCount = 0,
                    selectedQualityId = presetId,
                    downloadSubtitles = false,
                    downloadPlaylist = false,
                    speedLimitKbPerSec = 0,
                    proxyUrl = directProxy
                )
                val cmd = request.buildCommand()

                assertTrue("Expected single-token --proxy= in $cmd", cmd.contains("--proxy="))
                assertFalse("Unexpected bare --proxy in Direct mode: $cmd", cmd.contains("--proxy"))

                cmd.forEachIndexed { idx, token ->
                    if (token == "--proxy") {
                        val next = cmd.getOrNull(idx + 1)
                        assertNotNull(next)
                        assertFalse("Bare --proxy preceded flag $next in $cmd", next!!.startsWith("-"))
                    }
                }

                val formatFlagIdx = cmd.indexOf("-f")
                assertTrue("Expected -f flag in $cmd", formatFlagIdx >= 0 && formatFlagIdx + 1 < cmd.size)
                assertEquals(expectedFormat, cmd[formatFlagIdx + 1])
                assertEquals(targetUrl, cmd.last())
            }
        }

        // Verify explicit proxy credentials are masked when logging buildCommand()
        val tmpDir = Files.createTempDirectory("ghost_yt_proxy_log").toFile()
        val logs = mutableListOf<String>()
        try {
            val context = mockk<android.content.Context>(relaxed = true)
            val engine = YtDlpEngine(
                context = context,
                logger = { _, msg -> synchronized(logs) { logs.add(msg) } },
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    val proxyIdx = cmd.indexOf("--proxy")
                    assertTrue(proxyIdx >= 0 && proxyIdx + 1 < cmd.size)
                    assertEquals("http://alice:s3cr3t@127.0.0.1:8080", cmd[proxyIdx + 1])
                    val fIdx = cmd.indexOf("-f")
                    assertEquals("bestvideo[height<=480]+bestaudio/best[height<=480]/best", cmd[fIdx + 1])

                    val outFile = File(tmpDir, "Sample.mp4")
                    outFile.writeBytes(byteArrayOf(1, 2, 3, 4))
                    callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                versionProvider = { "2026.11.25" }
            )

            engine.download(
                taskId = "proxy_log_task",
                originalUrl = targetUrl,
                stagingDir = tmpDir,
                selectedQualityId = "480p",
                proxyUrl = "http://alice:s3cr3t@127.0.0.1:8080"
            ) {}

            val buildCmdLog = logs.firstOrNull { it.contains("buildCommand=") }
            assertNotNull("Expected buildCommand log entry", buildCmdLog)
            assertTrue(buildCmdLog!!.contains("http://***:***@127.0.0.1:8080"))
            assertFalse(logs.any { it.contains("alice") || it.contains("s3cr3t") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `yt-dlp error formatter extracts real errors and avoids bare obfuscated class names`() {
        val stderr = """
            WARNING: Your yt-dlp version (2025.11.12) is older than 90 days!
            WARNING: [youtube] No supported JavaScript runtime could be found.
            ERROR: [youtube] u_QS0sjg6YU: Sign in to confirm you are not a bot.
        """.trimIndent()
        val formatted = YtDlpEngine.formatYtDlpError(RuntimeException(stderr), "2026.11.23")
        assertTrue(formatted.contains("2026.11.23"))
        assertTrue(formatted.contains("ERROR: [youtube] u_QS0sjg6YU: Sign in to confirm you are not a bot."))
        assertFalse(formatted.contains("WARNING:"))

        // Obfuscated bare class name wrapper (e.g. G3.e) falls back to real class + stack frame instead of 'G3.e'
        val obfuscatedMsgFormatted = YtDlpEngine.formatYtDlpError(RuntimeException("G3.e"), null)
        assertFalse(obfuscatedMsgFormatted.endsWith("G3.e"))
        assertTrue(obfuscatedMsgFormatted.contains("RuntimeException"))

        // DownloadErrorFormatter surfaces LinkResolutionException detail cleanly
        val lre = LinkResolutionException(
            category = FailureCategory.RESOLVER_FAILED,
            sourceLabel = "yt-dlp",
            message = "yt-dlp (2026.11.23): ERROR: Video unavailable"
        )
        val uiMsg = DownloadErrorFormatter.format(lre).toDisplayMessage()
        assertTrue(uiMsg.contains("ERROR: Video unavailable"))
    }

    @Test
    fun `yt-dlp progress line parser extracts real bytes and speed`() {
        val approxLine = "[download]  53.4% of ~ 115.83MiB at    4.25MiB/s ETA 00:12"
        val parsedApprox = YtDlpEngine.parseYtDlpProgressLine(approxLine)
        assertNotNull(parsedApprox)
        val expectedTotal = (115.83 * 1024.0 * 1024.0).toLong()
        assertEquals(expectedTotal, parsedApprox!!.totalBytes)
        assertEquals((expectedTotal * 0.534).toLong(), parsedApprox.downloadedBytes)
        assertEquals((4.25 * 1024.0 * 1024.0).toLong(), parsedApprox.speedBytesPerSec)

        val completeLine = "[download] 100% of   61.84MiB in 00:15 at  4.12MiB/s"
        val parsedDone = YtDlpEngine.parseYtDlpProgressLine(completeLine)
        assertNotNull(parsedDone)
        assertEquals(parsedDone!!.totalBytes, parsedDone.downloadedBytes)
        assertTrue(parsedDone.speedBytesPerSec > 0L)

        assertNull(YtDlpEngine.parseYtDlpProgressLine("[youtube] Extracting URL"))
    }

    @Test
    fun `yt-dlp single-pass download executes once, discovers title, logs output, and reports real file size`() = runTest {
        val tmpDir = Files.createTempDirectory("ghost_yt_single_pass").toFile()
        val payload = ByteArray(128 * 1024) { ((it * 11) and 0xFF).toByte() }
        val execCalls = AtomicInteger(0)
        val logs = mutableListOf<String>()
        val discoveredTitles = mutableListOf<String>()
        var startedNotified = false
        val snapshots = mutableListOf<DownloadProgressSnapshot>()

        try {
            val context = mockk<android.content.Context>(relaxed = true)
            val engine = YtDlpEngine(
                context = context,
                logger = { _, msg -> synchronized(logs) { logs.add(msg) } },
                requestExecutor = { _, processId, callback ->
                    assertTrue(processId.startsWith("yt_task1_"))
                    execCalls.incrementAndGet()
                    val outFile = File(tmpDir, "Sample Clip.mp4")
                    outFile.writeBytes(payload)
                    callback(0f, -1L, "[youtube] u_QS0sjg6YU: Downloading webpage")
                    callback(50f, 5L, "[download] Destination: ${File(tmpDir, "Sample Clip.f137.mp4").absolutePath}")
                    callback(50f, 5L, "[download]  50.0% of 128.00KiB at 64.00KiB/s ETA 00:01")
                    callback(100f, 0L, "[Merger] Merging formats into \"${outFile.absolutePath}\"")
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                versionProvider = { "2026.11.25" }
            )

            val result = engine.download(
                taskId = "task1",
                originalUrl = "https://youtu.be/u_QS0sjg6YU?list=PL123",
                stagingDir = tmpDir,
                threadCount = 0,
                selectedQualityId = "best",
                downloadSubtitles = false,
                downloadPlaylist = false,
                speedLimitKbPerSec = 0,
                proxyUrl = null,
                onTitleDiscovered = { discoveredTitles.add(it) },
                onDownloadStarted = { startedNotified = true }
            ) { snap ->
                synchronized(snapshots) { snapshots.add(snap) }
            }

            assertEquals(1, execCalls.get())
            assertTrue(startedNotified)
            assertTrue(discoveredTitles.contains("Sample Clip.mp4"))
            assertTrue(logs.any { it.contains("Downloading webpage") })
            assertEquals("Sample Clip.mp4", result.primaryFile.name)
            assertArrayEquals(payload, result.primaryFile.readBytes())
            val lastSnap = snapshots.last()
            assertEquals(payload.size.toLong(), lastSnap.downloadedBytes)
            assertEquals(payload.size.toLong(), lastSnap.totalBytes)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `yt-dlp surfaces real stderr on failure and destroys process on cancellation or timeout`() = runTest {
        val tmpDir = Files.createTempDirectory("ghost_yt_fail_cancel").toFile()
        try {
            val context = mockk<android.content.Context>(relaxed = true)
            val destroyedIds = CopyOnWriteArrayList<String>()

            // 1. Real stderr surfaced immediately on failure
            val failEngine = YtDlpEngine(
                context = context,
                requestExecutor = { _, _, callback ->
                    callback(0f, -1L, "WARNING: [youtube] Falling back")
                    callback(0f, -1L, "ERROR: [youtube] abc123: Video unavailable")
                    YtDlpExecResult(out = "", err = "ERROR: [youtube] abc123: Video unavailable", exitCode = 1)
                },
                processDestroyer = { pid -> destroyedIds.add(pid); true },
                versionProvider = { "2026.11.25" }
            )

            var failure: Throwable? = null
            try {
                failEngine.download(
                    taskId = "fail_task",
                    originalUrl = "https://www.youtube.com/watch?v=abc123",
                    stagingDir = File(tmpDir, "fail")
                ) {}
            } catch (t: Throwable) {
                failure = t
            }
            assertNotNull(failure)
            assertTrue(failure is LinkResolutionException)
            assertTrue(failure!!.message!!.contains("ERROR: [youtube] abc123: Video unavailable"))

            // 2. Resolution timeout invokes destroyProcessById and fails fast
            val timeoutUnblock = CountDownLatch(1)
            val timeoutEngine = YtDlpEngine(
                context = context,
                resolutionTimeoutMs = 80L,
                requestExecutor = { _, _, _ ->
                    timeoutUnblock.await(5, TimeUnit.SECONDS)
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                processDestroyer = { pid ->
                    destroyedIds.add(pid)
                    timeoutUnblock.countDown()
                    true
                },
                versionProvider = { "2026.11.25" }
            )

            var timeoutErr: Throwable? = null
            try {
                timeoutEngine.download(
                    taskId = "timeout_task",
                    originalUrl = "https://www.youtube.com/watch?v=abc123",
                    stagingDir = File(tmpDir, "timeout")
                ) {}
            } catch (t: Throwable) {
                timeoutErr = t
            }
            assertNotNull(timeoutErr)
            assertTrue(timeoutErr is LinkResolutionException)
            assertTrue(destroyedIds.any { it.startsWith("yt_timeout_task_") })

            // 3. Cancellation destroys active processId immediately
            val cancelExecStarted = CountDownLatch(1)
            val cancelExecUnblock = CountDownLatch(1)
            val cancelEngine = YtDlpEngine(
                context = context,
                resolutionTimeoutMs = 10_000L,
                requestExecutor = { _, _, callback ->
                    callback(0f, -1L, "[youtube] Extracting URL")
                    cancelExecStarted.countDown()
                    cancelExecUnblock.await(5, TimeUnit.SECONDS)
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                processDestroyer = { pid ->
                    destroyedIds.add(pid)
                    cancelExecUnblock.countDown()
                    true
                },
                versionProvider = { "2026.11.25" }
            )

            val job = launch {
                cancelEngine.download(
                    taskId = "cancel_task",
                    originalUrl = "https://www.youtube.com/watch?v=abc123",
                    stagingDir = File(tmpDir, "cancel")
                ) {}
            }
            withContext(Dispatchers.IO) {
                assertTrue(
                    "Expected yt-dlp executor to start before cancellation",
                    cancelExecStarted.await(5, TimeUnit.SECONDS)
                )
            }
            job.cancelAndJoin()
            assertTrue(destroyedIds.any { it.startsWith("yt_cancel_task_") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `yt-dlp ensureReady retries after transient init failure and subtitle mime types resolve`() = runTest {
        val attempts = AtomicInteger(0)
        val context = mockk<android.content.Context>(relaxed = true)
        val engine = YtDlpEngine(
            context = context,
            readyInitializer = {
                if (attempts.incrementAndGet() == 1) {
                    throw IOException("Transient init failure")
                }
            }
        )

        var firstErr: Throwable? = null
        try {
            engine.ensureReady()
        } catch (t: Throwable) {
            firstErr = t
        }
        assertNotNull(firstErr)
        assertEquals(1, attempts.get())

        // Second call retries and succeeds, then third call is cached as ready
        engine.ensureReady()
        engine.ensureReady()
        assertEquals(2, attempts.get())

        assertEquals("text/vtt", LinkResolver.guessMimeFromFileName("video.en.vtt"))
        assertEquals("application/x-subrip", LinkResolver.guessMimeFromFileName("video.en.srt"))
    }

    @Test
    fun `orchestrator staging cleanup retains active or retryable tasks and removes orphaned dirs`() = runTest {
        val tmpDir = Files.createTempDirectory("ghost_staging_sweep").toFile()
        try {
            val stagingRoot = File(tmpDir, "ytdlp_staging").apply { mkdirs() }
            val activeDir = File(stagingRoot, "active_task").apply { mkdirs(); File(this, "part.tmp").writeText("a") }
            val failedDir = File(stagingRoot, "failed_task").apply { mkdirs(); File(this, "part.tmp").writeText("b") }
            val orphanDir = File(stagingRoot, "orphan_task").apply { mkdirs(); File(this, "part.tmp").writeText("c") }
            val completedDir = File(stagingRoot, "completed_task").apply { mkdirs(); File(this, "part.tmp").writeText("d") }

            val context = mockk<android.content.Context>(relaxed = true)
            every { context.filesDir } returns tmpDir

            val dao = mockk<DownloadDao>(relaxed = true)
            every { dao.observeAll() } returns flowOf(emptyList())
            coEvery { dao.getByStatuses(any()) } returns listOf(
                DownloadTaskEntity(id = "active_task", originalUrl = "https://youtu.be/a", fileName = "a", status = DownloadStatus.PAUSED),
                DownloadTaskEntity(id = "failed_task", originalUrl = "https://youtu.be/b", fileName = "b", status = DownloadStatus.FAILED)
            )

            val orchestrator = DownloadOrchestrator(
                context = context,
                dao = dao,
                settingsRepository = mockk(relaxed = true),
                linkResolver = LinkResolver(OkHttpClient()),
                downloadEngine = SegmentedDownloadEngine(OkHttpClient()),
                ffmpegConverter = FfmpegAudioConverter()
            )

            orchestrator.cleanupOrphanedStagingDirs()

            assertTrue(activeDir.exists())
            assertTrue(failedDir.exists())
            assertFalse(orphanDir.exists())
            assertFalse(completedDir.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `bilibili detection covers all bilibili domains and extracts urls from pasted share text`() = runTest {
        val bilibiliUrls = listOf(
            "https://www.bilibili.com/video/BV1v7yGzsEVi",
            "https://www.bilibili.com/video/BV1v7yGzsEVi?p=2&share_source=copy_web",
            "https://m.bilibili.com/video/BV1v7yGzsEVi",
            "https://bilibili.com/video/BV1v7yGzsEVi",
            "https://www.bilibili.tv/en/video/2048912345",
            "https://bilibili.tv/video/2048912345",
            "https://www.biliintl.com/en/play/34613/341736",
            "https://b23.tv/BV1v7yGzsEVi",
            "https://bili2233.cn/abc123"
        )

        val resolver = LinkResolver(OkHttpClient())
        for (url in bilibiliUrls) {
            assertTrue("Expected LinkResolver.isYtDlpUrl true for $url", LinkResolver.isYtDlpUrl(url))
            assertTrue("Expected BatchUrlParser.isBilibiliUrl true for $url", BatchUrlParser.isBilibiliUrl(url))
            assertEquals("Expected SourceType.YTDLP in BatchUrlParser for $url", SourceType.YTDLP, BatchUrlParser.detectSourceType(url))
            assertEquals("Expected SourceType.YTDLP in LinkResolver for $url", SourceType.YTDLP, resolver.detectSourceType(url))
            assertTrue("Expected clipboard detector match for $url", ClipboardLinkDetector.isLikelyDownloadLink(url))

            val resolved = resolver.resolve(url)
            assertEquals(1, resolved.size)
            assertEquals(SourceType.YTDLP, resolved.first().sourceType)
            assertEquals("Bilibili Video", resolved.first().fileName)
            assertFalse(resolved.first().fileName.endsWith(".bin"))
        }

        // Negative checks: non-Bilibili domains must not match
        assertFalse(LinkResolver.isYtDlpUrl("https://evil-bilibili.com/video.mp4"))
        assertFalse(LinkResolver.isYtDlpUrl("https://google.com/?q=bilibili.com"))
        assertEquals(SourceType.DIRECT, resolver.detectSourceType("https://evil-bilibili.com/video.mp4"))

        // Pasted share text with title + embedded link (with CJK brackets & punctuation)
        val shareTexts = listOf(
            "【4K60FPS】Awesome Bilibili Video https://www.bilibili.com/video/BV1v7yGzsEVi?share_source=copy_web" to
                "https://www.bilibili.com/video/BV1v7yGzsEVi?share_source=copy_web",
            "【标题】https://b23.tv/BV1v7yGzsEVi【哔哩哔哩】" to
                "https://b23.tv/BV1v7yGzsEVi",
            "Check this out：https://m.bilibili.com/video/BV1v7yGzsEVi！" to
                "https://m.bilibili.com/video/BV1v7yGzsEVi",
            "Watch on bilibili.tv https://www.bilibili.tv/en/video/2048912345" to
                "https://www.bilibili.tv/en/video/2048912345",
            "Short share https://bili2233.cn/xyz987." to
                "https://bili2233.cn/xyz987"
        )

        for ((shareText, expectedUrl) in shareTexts) {
            assertEquals(expectedUrl, BatchUrlParser.extractPrimaryUrl(shareText))
            assertEquals(expectedUrl, BatchUrlParser.extractShareUrlOrKeep(shareText))
            val clipResult = ClipboardLinkDetector.classifyClipboardText(shareText, null)
            assertNotNull("Expected clipboard detection for: $shareText", clipResult)
            assertEquals(expectedUrl, clipResult!!.primaryUrl)
            assertEquals(SourceType.YTDLP, BatchUrlParser.detectSourceType(shareText))
        }
    }

    @Test
    fun `link resolver re-classifies generic short url redirecting to bilibili or youtube as YTDLP instead of bin`() = runTest {
        val resolver = LinkResolver(OkHttpClient())

        // 1. Followed redirect whose final request URL lands on bilibili.com HTML page
        val followedRedirectClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val redirectedReq = chain.request().newBuilder()
                    .url("https://www.bilibili.com/video/BV1v7yGzsEVi")
                    .build()
                Response.Builder()
                    .request(redirectedReq)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/html; charset=utf-8")
                    .body("<html><body>Bilibili page</body></html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

        val resolvedFromFollowed = resolver.resolve(
            url = "https://short.example.com/abc",
            httpClientOverride = followedRedirectClient
        )
        assertEquals(1, resolvedFromFollowed.size)
        assertEquals(SourceType.YTDLP, resolvedFromFollowed.first().sourceType)
        assertEquals("https://www.bilibili.com/video/BV1v7yGzsEVi", resolvedFromFollowed.first().originalUrl)
        assertEquals("Bilibili Video", resolvedFromFollowed.first().fileName)
        assertFalse(resolvedFromFollowed.first().fileName.endsWith(".bin"))

        // 2. Unfollowed 302 Location redirect to youtu.be via MockWebServer
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://youtu.be/dQw4w9WgXcQ")
        )
        server.start()
        try {
            val noFollowClient = OkHttpClient.Builder().followRedirects(false).build()
            val resolvedFromLocation = resolver.resolve(
                url = server.url("/go").toString(),
                httpClientOverride = noFollowClient
            )
            assertEquals(1, resolvedFromLocation.size)
            assertEquals(SourceType.YTDLP, resolvedFromLocation.first().sourceType)
            assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", resolvedFromLocation.first().originalUrl)
            assertEquals("YouTube Video", resolvedFromLocation.first().fileName)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `database migration 2 to 3 adds exportedUrisJson and additionalOutputPathsJson columns`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        AppDatabase.MIGRATION_2_3.migrate(db)
        verify {
            db.execSQL("ALTER TABLE downloads ADD COLUMN exportedUrisJson TEXT NOT NULL DEFAULT '[]'")
        }
        verify {
            db.execSQL("ALTER TABLE downloads ADD COLUMN additionalOutputPathsJson TEXT NOT NULL DEFAULT '[]'")
        }
    }

    @Test
    fun `orchestrator cancelAndDeleteNow handles completed optional deletion and cleans temp files`() = runTest {
        val tmpDir = Files.createTempDirectory("ghost_delete_test").toFile()
        mockkStatic(Uri::class)
        mockkStatic(DocumentsContract::class)
        try {
            val contentResolver = mockk<ContentResolver>(relaxed = true)
            val context = mockk<android.content.Context>(relaxed = true)
            every { context.filesDir } returns tmpDir
            every { context.contentResolver } returns contentResolver

            val okUri = mockk<Uri>(relaxed = true) { every { scheme } returns "content" }
            val secErrUri = mockk<Uri>(relaxed = true) { every { scheme } returns "content" }
            val safUri = mockk<Uri>(relaxed = true) { every { scheme } returns "content" }
            every { Uri.parse("content://media/external/downloads/101") } returns okUri
            every { Uri.parse("content://media/external/downloads/102") } returns secErrUri
            every { Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsub.srt") } returns safUri
            every { DocumentsContract.isDocumentUri(context, okUri) } returns false
            every { DocumentsContract.isDocumentUri(context, secErrUri) } returns false
            every { DocumentsContract.isDocumentUri(context, safUri) } returns true
            every { DocumentsContract.deleteDocument(contentResolver, safUri) } returns true
            every { contentResolver.delete(okUri, null, null) } returns 1
            every { contentResolver.delete(secErrUri, null, null) } throws SecurityException("Ownership changed")

            // 1. Completed task with deleteFiles = false: keeps internal file and exported URIs
            val keepFile = File(tmpDir, "kept_video.mp4").apply { writeText("video") }
            val keepTask = DownloadTaskEntity(
                id = "keep_task",
                originalUrl = "https://www.bilibili.com/video/BV1v7yGzsEVi",
                fileName = "kept_video.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = keepFile.absolutePath,
                exportedUrisJson = """["content://media/external/downloads/101"]"""
            )

            // 2. Completed task with deleteFiles = true: deletes internal + extra + MediaStore/SAF URIs cleanly
            val delVideo = File(tmpDir, "del_video.mp4").apply { writeText("video") }
            val delSub = File(tmpDir, "del_video.en.srt").apply { writeText("sub") }
            val delAudio = File(tmpDir, "del_video.mp3").apply { writeText("audio") }
            val delTask = DownloadTaskEntity(
                id = "del_task",
                originalUrl = "https://www.bilibili.com/video/BV1v7yGzsEVi",
                fileName = "del_video.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = delVideo.absolutePath,
                convertedAudioPath = delAudio.absolutePath,
                additionalOutputPathsJson = """["${delSub.absolutePath.replace("\\", "\\\\")}"]""",
                exportedUrisJson = """["content://media/external/downloads/101","content://media/external/downloads/102","content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsub.srt"]"""
            )

            // 3. Paused task: always wipes partial file, .part, and staging dir
            val partialFile = File(tmpDir, "paused_video.mp4").apply { writeText("partial") }
            val partTempFile = File("${partialFile.absolutePath}.part").apply { writeText("part") }
            val stagingDir = File(tmpDir, "ytdlp_staging/paused_task").apply {
                mkdirs()
                File(this, "frag.part").writeText("frag")
            }
            val pausedTask = DownloadTaskEntity(
                id = "paused_task",
                originalUrl = "https://www.bilibili.com/video/BV1v7yGzsEVi",
                fileName = "paused_video.mp4",
                status = DownloadStatus.PAUSED,
                outputFilePath = partialFile.absolutePath
            )

            val dao = mockk<DownloadDao>(relaxed = true)
            every { dao.observeAll() } returns flowOf(emptyList())
            coEvery { dao.getByStatuses(any()) } answers {
                val statuses = firstArg<List<DownloadStatus>>()
                if (DownloadStatus.PAUSED in statuses) listOf(pausedTask) else emptyList()
            }
            coEvery { dao.getById("keep_task") } returns keepTask
            coEvery { dao.getById("del_task") } returns delTask
            coEvery { dao.getById("paused_task") } returns pausedTask

            val settingsRepository = mockk<SettingsRepository>(relaxed = true)
            every { settingsRepository.settings } returns flowOf(AppSettings())

            val orchestrator = DownloadOrchestrator(
                context = context,
                dao = dao,
                settingsRepository = settingsRepository,
                linkResolver = LinkResolver(OkHttpClient()),
                downloadEngine = SegmentedDownloadEngine(OkHttpClient()),
                ffmpegConverter = FfmpegAudioConverter()
            )

            orchestrator.cancelAndDeleteNow("keep_task", deleteFiles = false)
            assertTrue(keepFile.exists())
            coVerify { dao.deleteById("keep_task") }
            verify(exactly = 0) { contentResolver.delete(any(), any(), any()) }

            orchestrator.cancelAndDeleteNow("del_task", deleteFiles = true)
            assertFalse(delVideo.exists())
            assertFalse(delSub.exists())
            assertFalse(delAudio.exists())
            coVerify { dao.deleteById("del_task") }
            verify(exactly = 1) { contentResolver.delete(okUri, null, null) }
            verify(exactly = 1) { contentResolver.delete(secErrUri, null, null) }
            verify(exactly = 1) { DocumentsContract.deleteDocument(contentResolver, safUri) }

            orchestrator.cancelAndDeleteNow("paused_task", deleteFiles = false)
            assertFalse(partialFile.exists())
            assertFalse(partTempFile.exists())
            assertFalse(stagingDir.exists())
            coVerify { dao.deleteById("paused_task") }
        } finally {
            unmockkStatic(DocumentsContract::class)
            unmockkStatic(Uri::class)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `normalizeYtDlpUrl canonicalizes bilibili com mobile and localized video links while leaving bilibili tv unchanged`() {
        assertEquals(
            "https://www.bilibili.com/video/BV1XFypz2EbJ?p=1",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://www.bilibili.com/en/video/BV1XFypz2EbJ/?buvid=abc&p=1&share_source=COPY"
            )
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1XFypz2EbJ",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://www.bilibili.com/id/video/BV1XFypz2EbJ/?share_source=COPY"
            )
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1XFypz2EbJ?p=2",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://bilibili.com/zh-Hans/video/BV1XFypz2EbJ/?p=2&spm_id_from=333.1007"
            )
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1XFypz2EbJ",
            YtDlpEngine.normalizeYtDlpUrl("https://m.bilibili.com/video/BV1XFypz2EbJ")
        )
        assertEquals(
            "https://www.bilibili.com/video/BV1XFypz2EbJ",
            YtDlpEngine.normalizeYtDlpUrl("https://www.bilibili.com/s/video/BV1XFypz2EbJ/?spm_id_from=333.1007")
        )
        assertEquals(
            "https://www.bilibili.tv/en/video/12345",
            YtDlpEngine.normalizeYtDlpUrl("https://www.bilibili.tv/en/video/12345")
        )
        assertEquals(
            "https://www.youtube.com/watch?v=u_QS0sjg6YU&t=42",
            YtDlpEngine.normalizeYtDlpUrl("https://youtu.be/u_QS0sjg6YU?t=42")
        )
    }

    @Test
    fun `yt-dlp expands bilibili short links via MockWebServer and stub resolver and logs canonicalized URL`() = runTest {
        // 1. MockWebServer: HEAD returns 405 -> falls back to GET without reading body -> 302 Location
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader(
                    "Location",
                    "https://www.bilibili.com/en/video/BV1XFypz2EbJ/?buvid=abc&p=1&share_source=COPY"
                )
        )
        // Hop 1 (HEAD -> 302 to b23.tv) -> Hop 2 (HEAD -> 302 to localized bilibili.com)
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "http://b23.tv:${server.port}/hop2")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader(
                    "Location",
                    "https://m.bilibili.com/zh-Hans/video/BV1XFypz2EbJ/?p=3&vd_source=xyz"
                )
        )
        // Failure fallback case: 500 on both HEAD and GET
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))


        val tmpDir = Files.createTempDirectory("ghost_bili_short_test").toFile()
        try {
            val loopbackClient = OkHttpClient.Builder()
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        listOf(InetAddress.getLoopbackAddress())
                })
                .build()

            val expandedFromGet = YtDlpEngine.expandBilibiliShortUrl(
                rawUrl = "http://bili2233.cn:${server.port}/DBUP0HL",
                httpClient = loopbackClient
            )
            assertEquals(
                "https://www.bilibili.com/video/BV1XFypz2EbJ?p=1",
                YtDlpEngine.normalizeYtDlpUrl(expandedFromGet)
            )
            assertEquals("HEAD", server.takeRequest().method)
            assertEquals("GET", server.takeRequest().method)

            val expandedMultiHop = YtDlpEngine.expandBilibiliShortUrl(
                rawUrl = "http://bili2233.cn:${server.port}/DBUP0HL",
                httpClient = loopbackClient
            )
            assertEquals(
                "https://www.bilibili.com/video/BV1XFypz2EbJ?p=3",
                YtDlpEngine.normalizeYtDlpUrl(expandedMultiHop)
            )
            assertEquals("HEAD", server.takeRequest().method)
            assertEquals("HEAD", server.takeRequest().method)

            val failedFallbackInput = "http://b23.tv:${server.port}/broken"
            assertEquals(
                failedFallbackInput,
                YtDlpEngine.expandBilibiliShortUrl(failedFallbackInput, loopbackClient)
            )

            // 2. YtDlpEngine.download with stub shortUrlResolver + YT_RESOLVE log verification
            val context = mockk<android.content.Context>(relaxed = true)
            val logs = mutableListOf<String>()
            val capturedCmdUrls = mutableListOf<String>()
            val engine = YtDlpEngine(
                context = context,
                logger = { _, msg -> synchronized(logs) { logs.add(msg) } },
                shortUrlResolver = { url, _ ->
                    if (url.contains("fail")) throw IOException("Network error")
                    "https://www.bilibili.com/en/video/BV1XFypz2EbJ/?buvid=abc&p=1&share_source=COPY"
                },
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    capturedCmdUrls.add(cmd.last())
                    val outIdx = cmd.indexOf("-o")
                    assertTrue(outIdx >= 0 && outIdx + 1 < cmd.size)
                    val stagingDir = File(cmd[outIdx + 1]).parentFile!!
                    val outFile = File(stagingDir, "bili.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                    callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                versionProvider = { "2026.11.25" }
            )

            engine.download(
                taskId = "bili_short_ok",
                originalUrl = "https://bili2233.cn/DBUP0HL",
                stagingDir = File(tmpDir, "ok")
            ) {}

            assertEquals("https://www.bilibili.com/video/BV1XFypz2EbJ?p=1", capturedCmdUrls.last())
            assertTrue(
                "Expected YT_RESOLVE log with canonicalized URL, got: $logs",
                logs.any {
                    it.contains("Canonicalized yt-dlp URL") &&
                        it.contains("https://www.bilibili.com/video/BV1XFypz2EbJ?p=1")
                }
            )

            // 3. YtDlpEngine.download falls back cleanly to original URL if short-link expansion fails
            engine.download(
                taskId = "bili_short_fail",
                originalUrl = "https://b23.tv/fail123",
                stagingDir = File(tmpDir, "fail")
            ) {}
            assertEquals("https://b23.tv/fail123", capturedCmdUrls.last())
        } finally {
            server.shutdown()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `yt-dlp fast-path JSON parser accepts single audio and dual Bilibili DASH while rejecting HLS, fragments, live, and playlists`() {
        // 1. Single-stream audio (top-level format object)
        val audioJson = """
            {
              "id": "track01",
              "title": "Demo: Song / Mix?",
              "ext": "m4a",
              "protocol": "https",
              "url": "https://cdn.example.com/audio.m4a",
              "vcodec": "none",
              "acodec": "mp4a.40.2",
              "filesize": 1048576,
              "cookies": "session=abc123",
              "http_headers": {
                "User-Agent": "TestUA/1.0",
                "Referer": "https://www.bilibili.com/"
              }
            }
        """.trimIndent()
        val parsedAudio = YtDlpEngine.parseFastPathJson(audioJson)
        assertTrue(parsedAudio is YtDlpJsonParseResult.Eligible)
        val audioPlan = (parsedAudio as YtDlpJsonParseResult.Eligible).plan
        assertEquals("Demo: Song / Mix?", audioPlan.title)
        assertEquals(1, audioPlan.streams.size)
        assertEquals("m4a", audioPlan.streams[0].ext)
        assertEquals("https", audioPlan.streams[0].protocol)
        assertEquals("TestUA/1.0", audioPlan.streams[0].headers["User-Agent"])
        assertEquals("https://www.bilibili.com/", audioPlan.streams[0].headers["Referer"])
        assertEquals("session=abc123", audioPlan.streams[0].headers["Cookie"])
        assertEquals("m4a", YtDlpEngine.resolveFinalExtension(audioPlan.streams, "bestaudio"))

        // 2. Dual-stream Bilibili DASH (100026+30280, https+https) + automatic Referer/Origin on Bilibili CDN
        val biliDashNoHeaderJson = """
            {
              "id": "BV1xx411c7mD",
              "title": "Bilibili 1080P Auto Header",
              "requested_formats": [
                {
                  "format_id": "100026",
                  "ext": "m4s",
                  "protocol": "https",
                  "url": "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/video.m4s",
                  "vcodec": "avc1.640028",
                  "acodec": "none"
                },
                {
                  "format_id": "30280",
                  "ext": "m4s",
                  "protocol": "https",
                  "url": "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/audio.m4s",
                  "vcodec": "none",
                  "acodec": "mp4a.40.2"
                }
              ]
            }
        """.trimIndent()
        val parsedAutoHdr = YtDlpEngine.parseFastPathJson(biliDashNoHeaderJson) as YtDlpJsonParseResult.Eligible
        assertEquals("https://www.bilibili.com/", parsedAutoHdr.plan.streams[0].headers["Referer"])
        assertEquals("https://www.bilibili.com", parsedAutoHdr.plan.streams[0].headers["Origin"])
        assertNotNull(parsedAutoHdr.plan.streams[0].headers["User-Agent"])

        val biliDashJson = """
            {
              "id": "BV1xx411c7mD",
              "title": "Bilibili 1080P Test",
              "format_id": "100026+30280",
              "requested_formats": [
                {
                  "format_id": "100026",
                  "ext": "m4s",
                  "protocol": "https",
                  "url": "https://upos-sz.example.com/video.m4s",
                  "vcodec": "avc1.640028",
                  "acodec": "none",
                  "http_headers": {
                    "User-Agent": "BiliAgent/2.0",
                    "Referer": "https://www.bilibili.com/video/BV1xx411c7mD"
                  }
                },
                {
                  "format_id": "30280",
                  "ext": "m4s",
                  "protocol": "https",
                  "url": "https://upos-sz.example.com/audio.m4s",
                  "vcodec": "none",
                  "acodec": "mp4a.40.2",
                  "http_headers": {
                    "User-Agent": "BiliAgent/2.0",
                    "Referer": "https://www.bilibili.com/video/BV1xx411c7mD"
                  }
                }
              ]
            }
        """.trimIndent()
        val parsedDash = YtDlpEngine.parseFastPathJson(biliDashJson)
        assertTrue(parsedDash is YtDlpJsonParseResult.Eligible)
        val dashPlan = (parsedDash as YtDlpJsonParseResult.Eligible).plan
        assertEquals(2, dashPlan.streams.size)
        assertEquals("mp4", YtDlpEngine.resolveFinalExtension(dashPlan.streams))

        // Non-MP4 codecs (VP9 + Opus) select mkv
        val webmDashJson = """
            {
              "title": "WebM Video",
              "requested_formats": [
                {"ext": "webm", "protocol": "https", "url": "https://cdn.example.com/v.webm", "vcodec": "vp9", "acodec": "none"},
                {"ext": "webm", "protocol": "https", "url": "https://cdn.example.com/a.webm", "vcodec": "none", "acodec": "opus"}
              ]
            }
        """.trimIndent()
        val parsedWebm = YtDlpEngine.parseFastPathJson(webmDashJson) as YtDlpJsonParseResult.Eligible
        assertEquals("mkv", YtDlpEngine.resolveFinalExtension(parsedWebm.plan.streams))

        // 3. Rejections: HLS, fragmented, live, playlist
        val hlsJson = """{"title": "HLS", "ext": "mp4", "protocol": "m3u8_native", "url": "https://cdn.example.com/index.m3u8"}"""
        assertTrue(YtDlpEngine.parseFastPathJson(hlsJson) is YtDlpJsonParseResult.Ineligible)

        val fragmentedJson = """
            {
              "title": "Fragmented",
              "ext": "mp4",
              "protocol": "https",
              "url": "https://cdn.example.com/base",
              "fragments": [{"path": "seg1.m4s"}]
            }
        """.trimIndent()
        assertTrue(YtDlpEngine.parseFastPathJson(fragmentedJson) is YtDlpJsonParseResult.Ineligible)

        val liveJson = """{"title": "Live", "is_live": true, "ext": "mp4", "protocol": "https", "url": "https://cdn.example.com/live.mp4"}"""
        assertTrue(YtDlpEngine.parseFastPathJson(liveJson) is YtDlpJsonParseResult.Ineligible)

        val playlistJson = """
            {
              "title": "Playlist",
              "entries": [{"id": "1", "url": "https://cdn.example.com/1.mp4"}]
            }
        """.trimIndent()
        assertTrue(YtDlpEngine.parseFastPathJson(playlistJson) is YtDlpJsonParseResult.Ineligible)
    }

    @Test
    fun `yt-dlp fast-path forwards headers into SegmentedDownloadEngine, aggregates monotonic progress, remuxes, and cleans temp files`() = runTest {
        val videoPayload = ByteArray(1024 * 1024) { ((it * 13) and 0xFF).toByte() }
        val audioPayload = ByteArray(256 * 1024) { ((it * 29) and 0xFF).toByte() }
        val capturedHeaders = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        val capturedCookies = CopyOnWriteArrayList<String?>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val payload = when (request.path) {
                    "/video.m4s" -> videoPayload
                    "/audio.m4s" -> audioPayload
                    else -> return MockResponse().setResponseCode(404)
                }
                capturedHeaders.add(
                    Triple(
                        request.path.orEmpty(),
                        request.getHeader("Referer"),
                        request.getHeader("User-Agent")
                    )
                )
                capturedCookies.add(request.getHeader("Cookie"))

                val rangeHeader = request.getHeader("Range")
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val parts = rangeHeader.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                    val slice = payload.copyOfRange(start, end + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .setBody(Buffer().write(slice))
                }
                return MockResponse().setResponseCode(200).setBody(Buffer().write(payload))
            }
        }
        server.start()

        val tmpDir = Files.createTempDirectory("ghost_yt_fastpath_2stream").toFile()
        try {
            val jsonOut = """
                {
                  "id": "BV1fastpath",
                  "title": "Fast: Path/Test",
                  "cookies": "SESSDATA=ghost123",
                  "requested_formats": [
                    {
                      "format_id": "100026",
                      "ext": "m4s",
                      "protocol": "https",
                      "url": "${server.url("/video.m4s")}",
                      "vcodec": "avc1.640028",
                      "acodec": "none",
                      "http_headers": {
                        "Referer": "https://www.bilibili.com/video/BV1fastpath",
                        "User-Agent": "FastPathUA/1.0"
                      }
                    },
                    {
                      "format_id": "30280",
                      "ext": "m4s",
                      "protocol": "https",
                      "url": "${server.url("/audio.m4s")}",
                      "vcodec": "none",
                      "acodec": "mp4a.40.2",
                      "http_headers": {
                        "Referer": "https://www.bilibili.com/video/BV1fastpath",
                        "User-Agent": "FastPathUA/1.0"
                      }
                    }
                  ]
                }
            """.trimIndent()

            val executedCmds = mutableListOf<List<String>>()
            val remuxInvocations = mutableListOf<List<String>>()
            val discoveredTitles = mutableListOf<String>()
            val snapshots = mutableListOf<DownloadProgressSnapshot>()
            var started = false

            val context = mockk<android.content.Context>(relaxed = true)
            val segEngine = SegmentedDownloadEngine(OkHttpClient(), backoffDelayFn = {})
            val engine = YtDlpEngine(
                context = context,
                segmentedEngine = segEngine,
                requestExecutor = { req, _, _ ->
                    val cmd = req.buildCommand()
                    executedCmds.add(cmd)
                    YtDlpExecResult(out = jsonOut, err = "", exitCode = 0)
                },
                ffmpegRemuxer = { args ->
                    remuxInvocations.add(args)
                    val outPath = args.last()
                    val vBytes = File(args[args.indexOf("-i") + 1]).readBytes()
                    val aBytes = File(args[args.lastIndexOf("-i") + 1]).readBytes()
                    File(outPath).writeBytes(vBytes + aBytes)
                    YtDlpRemuxResult(success = true)
                },
                versionProvider = { "2026.11.25" }
            )

            val result = engine.download(
                taskId = "fast_2stream",
                originalUrl = "https://www.bilibili.com/video/BV1fastpath",
                stagingDir = tmpDir,
                threadCount = 0, // Auto -> defaults to 8 in fast path
                selectedQualityId = "1080p",
                onTitleDiscovered = { discoveredTitles.add(it) },
                onDownloadStarted = { started = true }
            ) { snap ->
                synchronized(snapshots) { snapshots.add(snap) }
            }

            // Only --dump-single-json ran; no native fallback and no --downloader
            assertEquals(1, executedCmds.size)
            val jsonCmd = executedCmds[0]
            assertTrue(jsonCmd.contains("--dump-single-json"))
            assertTrue(jsonCmd.contains("--no-warnings"))
            assertTrue(jsonCmd.contains("--ignore-config"))
            assertFalse(jsonCmd.contains("--downloader"))

            assertTrue(started)
            assertEquals(listOf("Fast_ Path_Test.mp4"), discoveredTitles)
            assertTrue(capturedHeaders.any { it.first == "/video.m4s" && it.second == "https://www.bilibili.com/video/BV1fastpath" && it.third == "FastPathUA/1.0" })
            assertTrue(capturedHeaders.any { it.first == "/audio.m4s" && it.second == "https://www.bilibili.com/video/BV1fastpath" && it.third == "FastPathUA/1.0" })
            assertTrue(capturedCookies.all { it == "SESSDATA=ghost123" })

            // Remuxer called with -y -i <video> -i <audio> -c copy -movflags +faststart <output.mp4>
            assertEquals(1, remuxInvocations.size)
            val remuxArgs = remuxInvocations[0]
            assertEquals("-y", remuxArgs[0])
            assertEquals("-c", remuxArgs[5])
            assertEquals("copy", remuxArgs[6])
            assertTrue(remuxArgs.contains("-movflags"))
            assertTrue(remuxArgs.contains("+faststart"))
            assertTrue(remuxArgs.last().endsWith("Fast_ Path_Test.mp4"))

            // Monotonic progress across 2 streams
            assertTrue(snapshots.size >= 2)
            var prevDownloaded = -1L
            var prevRatio = -1.0
            for (snap in snapshots) {
                assertTrue("downloadedBytes went backwards: $prevDownloaded -> ${snap.downloadedBytes}", snap.downloadedBytes >= prevDownloaded)
                if (snap.totalBytes > 0L) {
                    val ratio = snap.downloadedBytes.toDouble() / snap.totalBytes.toDouble()
                    assertTrue("progress ratio went backwards: $prevRatio -> $ratio", ratio + 1e-9 >= prevRatio)
                    prevRatio = ratio
                }
                prevDownloaded = snap.downloadedBytes
            }
            val expectedTotal = (videoPayload.size + audioPayload.size).toLong()
            assertEquals(expectedTotal, snapshots.last().downloadedBytes)
            assertEquals(expectedTotal, snapshots.last().totalBytes)

            // Temp stream_* files deleted; final file present
            assertEquals("Fast_ Path_Test.mp4", result.primaryFile.name)
            assertArrayEquals(videoPayload + audioPayload, result.primaryFile.readBytes())
            assertFalse(File(tmpDir, "stream_0.m4s").exists())
            assertFalse(File(tmpDir, "stream_1.m4s").exists())
        } finally {
            tmpDir.deleteRecursively()
            server.shutdown()
        }
    }

    @Test
    fun `yt-dlp fast-path falls back cleanly to native yt-dlp on ineligible formats or segmented failure without throwing`() = runTest {
        val tmpDir = Files.createTempDirectory("ghost_yt_fallback_test").toFile()
        try {
            val context = mockk<android.content.Context>(relaxed = true)
            val segEngine = SegmentedDownloadEngine(OkHttpClient(), backoffDelayFn = {})

            // 1. Ineligible HLS JSON -> falls back to native yt-dlp
            val hlsLogs = mutableListOf<String>()
            val hlsExecCmds = mutableListOf<List<String>>()
            val hlsEngine = YtDlpEngine(
                context = context,
                segmentedEngine = segEngine,
                logger = { _, msg -> synchronized(hlsLogs) { hlsLogs.add(msg) } },
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    hlsExecCmds.add(cmd)
                    if (cmd.contains("--dump-single-json")) {
                        YtDlpExecResult(
                            out = """{"title":"HLS Clip","ext":"mp4","protocol":"m3u8_native","url":"https://cdn.example.com/live.m3u8"}""",
                            err = "",
                            exitCode = 0
                        )
                    } else {
                        val outIdx = cmd.indexOf("-o")
                        val stage = File(cmd[outIdx + 1]).parentFile!!
                        val outFile = File(stage, "HLS Clip.mp4").apply { writeBytes(byteArrayOf(7, 8, 9)) }
                        callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                        YtDlpExecResult(out = "", err = "", exitCode = 0)
                    }
                },
                versionProvider = { "2026.11.25" }
            )

            val hlsFallbackRes = hlsEngine.download(
                taskId = "fallback_hls",
                originalUrl = "https://www.youtube.com/watch?v=hls123",
                stagingDir = File(tmpDir, "hls")
            ) {}
            assertEquals(2, hlsExecCmds.size)
            assertTrue(hlsExecCmds[0].contains("--dump-single-json"))
            assertFalse(hlsExecCmds[1].contains("--dump-single-json"))
            assertEquals("HLS Clip.mp4", hlsFallbackRes.primaryFile.name)
            assertTrue(hlsLogs.any { it.contains("WARNING:") && it.contains("falling back to native yt-dlp") })

            // 2. SegmentedDownloadEngine failure (HTTP 403 on chunk download) -> cleans temp files & falls back to native yt-dlp
            val failServer = MockWebServer()
            failServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.getHeader("Range") == "bytes=0-0") {
                        MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Range", "bytes 0-0/65536")
                            .setBody(Buffer().writeByte(1))
                    } else {
                        MockResponse().setResponseCode(403)
                    }
                }
            }
            failServer.start()
            try {
                val segFailLogs = mutableListOf<String>()
                val segFailCmds = mutableListOf<List<String>>()
                val segFailStage = File(tmpDir, "seg_fail")
                val segFailEngine = YtDlpEngine(
                    context = context,
                    segmentedEngine = segEngine,
                    logger = { _, msg -> synchronized(segFailLogs) { segFailLogs.add(msg) } },
                    requestExecutor = { req, _, callback ->
                        val cmd = req.buildCommand()
                        segFailCmds.add(cmd)
                        if (cmd.contains("--dump-single-json")) {
                            YtDlpExecResult(
                                out = """{"title":"Fail Clip","ext":"mp4","protocol":"https","url":"${failServer.url("/video.mp4")}"}""",
                                err = "",
                                exitCode = 0
                            )
                        } else {
                            assertFalse(
                                "Expected partial stream_0 temp file cleaned before fallback",
                                File(segFailStage, "stream_0.mp4").exists()
                            )
                            val outFile = File(segFailStage, "Fail Clip.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
                            callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                            YtDlpExecResult(out = "", err = "", exitCode = 0)
                        }
                    },
                    versionProvider = { "2026.11.25" }
                )

                val segFallbackRes = segFailEngine.download(
                    taskId = "fallback_seg",
                    originalUrl = "https://www.bilibili.com/video/BV1fail",
                    stagingDir = segFailStage
                ) {}
                assertEquals(2, segFailCmds.size)
                assertEquals("Fail Clip.mp4", segFallbackRes.primaryFile.name)
                assertFalse(File(segFailStage, "stream_0.mp4").exists())
                assertTrue(segFailLogs.any { it.contains("WARNING:") && it.contains("falling back to native yt-dlp") })
            } finally {
                failServer.shutdown()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `folder target and audio URI selection handle converted and deleted tasks reliably`() {
        val tmpRoot = Files.createTempDirectory("ghost_folder_helper").toFile()
        try {
            val downloadVideosDir = File(tmpRoot, "Download/vert-dl/Videos").apply { mkdirs() }
            val convertedDir = File(tmpRoot, "Download/vert-dl/Converted").apply { mkdirs() }
            val compressedDir = File(tmpRoot, "Download/vert-dl/Compressed").apply { mkdirs() }

            val existingVideo = File(downloadVideosDir, "clip.mp4").apply { writeText("video") }
            val convertedAudio = File(convertedDir, "clip.m4a").apply { writeText("audio") }
            val existingZip = File(compressedDir, "bundle.zip").apply { writeText("zip") }

            // 1. Existing file with custom SAF tree URI preserves customTreeUri
            val customSafTask = DownloadTaskEntity(
                id = "t1",
                originalUrl = "https://example.com/clip.mp4",
                fileName = "clip.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = existingVideo.absolutePath,
                protocolMetadataJson = """{"customFolderUri":"content://com.android.externalstorage.documents/tree/primary%3ADownload%2FCustom"}"""
            )
            val customTarget = MediaStoreHelper.resolveTaskFolderTarget(customSafTask, storageRoot = tmpRoot)
            assertEquals("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FCustom", customTarget.customTreeUri)
            assertEquals("Download/vert-dl/Videos", customTarget.relativePath)

            // 2. Video converted to audio and original video removed -> opens Download/vert-dl/Converted
            val deletedVideoFile = File(downloadVideosDir, "removed_video.mp4")
            val convertedOnlyTask = DownloadTaskEntity(
                id = "t2",
                originalUrl = "https://example.com/removed_video.mp4",
                fileName = "removed_video.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = deletedVideoFile.absolutePath,
                convertedAudioPath = convertedAudio.absolutePath,
                exportedUrisJson = """["content://media/external/downloads/10","content://media/external/audio/media/42"]"""
            )
            val convertedTarget = MediaStoreHelper.resolveTaskFolderTarget(convertedOnlyTask, storageRoot = tmpRoot)
            assertNull(convertedTarget.customTreeUri)
            assertEquals("Download/vert-dl/Converted", convertedTarget.relativePath)
            assertEquals(convertedDir.absolutePath, convertedTarget.fallbackDir?.absolutePath)

            val audioCandidates = MediaStoreHelper.selectAudioUriCandidates(
                MediaStoreHelper.parseExportedUris(convertedOnlyTask.exportedUrisJson),
                convertedAudio
            )
            assertEquals(listOf("content://media/external/audio/media/42"), audioCandidates)

            // 3. Video deleted from disk (no conversion) -> still resolves Download/vert-dl/Videos
            val deletedVideoTask = DownloadTaskEntity(
                id = "t3",
                originalUrl = "https://example.com/deleted.mp4",
                fileName = "deleted.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = deletedVideoFile.absolutePath
            )
            val deletedTarget = MediaStoreHelper.resolveTaskFolderTarget(deletedVideoTask, storageRoot = tmpRoot)
            assertEquals("Download/vert-dl/Videos", deletedTarget.relativePath)
            assertEquals("primary:Download/vert-dl", MediaStoreHelper.buildPrimaryExternalDocumentId("Download/vert-dl"))

            // 4. Scoped Android/data and Android/obb paths fall back to category-specific public vert-dl folders
            val appPrivateVideoDir = File(tmpRoot, "Android/data/com.vertdl.downloader/files/Download/vert-dl/Videos").apply { mkdirs() }
            val appPrivateCompressedDir = File(tmpRoot, "Android/data/com.vertdl.downloader/files/Download/vert-dl/Compressed").apply { mkdirs() }
            val appPrivateAudioDir = File(tmpRoot, "android/data/com.vertdl.downloader/files/Download/vert-dl/Converted").apply { mkdirs() }
            val appPrivateObbDir = File(tmpRoot, "Android/obb/com.vertdl.downloader").apply { mkdirs() }
            assertNull(MediaStoreHelper.extractRelativePathFromFile(appPrivateVideoDir, storageRoot = tmpRoot))
            assertNull(MediaStoreHelper.extractRelativePathFromFile(appPrivateAudioDir, storageRoot = tmpRoot))
            assertNull(MediaStoreHelper.extractRelativePathFromFile(appPrivateObbDir, storageRoot = tmpRoot))

            val appPrivateVideo = File(appPrivateVideoDir, "private.mp4").apply { writeText("video") }
            val appPrivateVideoTask = DownloadTaskEntity(
                id = "t4",
                originalUrl = "https://example.com/private.mp4",
                fileName = "private.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = appPrivateVideo.absolutePath
            )
            val appPrivateVideoTarget = MediaStoreHelper.resolveTaskFolderTarget(appPrivateVideoTask, storageRoot = tmpRoot)
            assertEquals("Download/vert-dl/Videos", appPrivateVideoTarget.relativePath)

            val appPrivateZip = File(appPrivateCompressedDir, "pack.zip").apply { writeText("zip") }
            val appPrivateZipTask = DownloadTaskEntity(
                id = "t4b",
                originalUrl = "https://example.com/pack.zip",
                fileName = "pack.zip",
                status = DownloadStatus.COMPLETED,
                outputFilePath = appPrivateZip.absolutePath
            )
            val appPrivateZipTarget = MediaStoreHelper.resolveTaskFolderTarget(appPrivateZipTask, storageRoot = tmpRoot)
            assertEquals("Download/vert-dl/Compressed", appPrivateZipTarget.relativePath)

            val publicZipTask = DownloadTaskEntity(
                id = "t4c",
                originalUrl = "https://example.com/bundle.zip",
                fileName = "bundle.zip",
                status = DownloadStatus.COMPLETED,
                outputFilePath = existingZip.absolutePath
            )
            assertEquals("Download/vert-dl/Compressed", MediaStoreHelper.resolveTaskFolderTarget(publicZipTask, storageRoot = tmpRoot).relativePath)

            val appPrivateAudio = File(appPrivateAudioDir, "private.m4a").apply { writeText("audio") }
            val appPrivateConvertedTask = DownloadTaskEntity(
                id = "t5",
                originalUrl = "https://example.com/private.mp4",
                fileName = "private.mp4",
                status = DownloadStatus.COMPLETED,
                outputFilePath = File(appPrivateVideoDir, "missing.mp4").absolutePath,
                convertedAudioPath = appPrivateAudio.absolutePath
            )
            val appPrivateAudioTarget = MediaStoreHelper.resolveTaskFolderTarget(appPrivateConvertedTask, storageRoot = tmpRoot)
            assertEquals(MediaStoreHelper.DEFAULT_AUDIO_RELATIVE_PATH, appPrivateAudioTarget.relativePath)
            assertEquals("Download/vert-dl/Converted", appPrivateAudioTarget.relativePath)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `segmented engine uses HTTP 1_1 worker client for range downloads and falls back to H2 client on 403 and 421`() = runTest {
        val payload = ByteArray(1536 * 1024) { ((it * 33) and 0xFF).toByte() }
        val recordedAddressProtocols = CopyOnWriteArrayList<List<Protocol>>()

        val h2CapableClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .addNetworkInterceptor(object : Interceptor {
                override fun intercept(chain: Interceptor.Chain): Response {
                    val addressProtocols = chain.connection()?.route()?.address?.protocols.orEmpty()
                    recordedAddressProtocols.add(addressProtocols)
                    val taggedReq = chain.request().newBuilder()
                        .header("X-Worker-Protocols", addressProtocols.joinToString(",") { it.toString() })
                        .build()
                    return chain.proceed(taggedReq)
                }
            })
            .build()

        // 1. Healthy host: multi-segment range download uses HTTP_1_1-only worker client
        val normalServer = MockWebServer()
        normalServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                val start = range[0].toInt()
                val end = range[1].toInt().coerceAtMost(payload.lastIndex)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                    .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
            }
        }
        normalServer.start()

        val tmpDir = Files.createTempDirectory("ghost_h1_fallback_test").toFile()
        try {
            val outNormal = File(tmpDir, "normal.bin")
            val engine = SegmentedDownloadEngine(h2CapableClient, backoffDelayFn = {})
            engine.download(
                directUrl = normalServer.url("/normal.bin").toString(),
                headers = emptyMap(),
                outputFile = outNormal,
                totalBytes = payload.size.toLong(),
                supportsRange = true,
                threadCount = 0,
                existingChunks = emptyList()
            ) {}

            assertArrayEquals(payload, outNormal.readBytes())
            assertTrue(recordedAddressProtocols.isNotEmpty())
            assertTrue(recordedAddressProtocols.all { it == listOf(Protocol.HTTP_1_1) })
            assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), h2CapableClient.protocols)

            // 2. Strict H2 host rejecting HTTP/1.1 with 403 or 421 falls back to original H2-capable client
            for (rejectCode in listOf(403, 421)) {
                recordedAddressProtocols.clear()
                val h2OnlyServer = MockWebServer()
                h2OnlyServer.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val workerProtos = request.getHeader("X-Worker-Protocols").orEmpty()
                        if (!workerProtos.contains("h2")) {
                            return MockResponse().setResponseCode(rejectCode)
                        }
                        val range = request.getHeader("Range")!!.removePrefix("bytes=").split("-")
                        val start = range[0].toInt()
                        val end = range[1].toInt().coerceAtMost(payload.lastIndex)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                            .setBody(Buffer().write(payload.copyOfRange(start, end + 1)))
                    }
                }
                h2OnlyServer.start()
                try {
                    val outFallback = File(tmpDir, "fallback_$rejectCode.bin")
                    engine.download(
                        directUrl = h2OnlyServer.url("/strict_$rejectCode.bin").toString(),
                        headers = emptyMap(),
                        outputFile = outFallback,
                        totalBytes = payload.size.toLong(),
                        supportsRange = true,
                        threadCount = 4,
                        existingChunks = emptyList()
                    ) {}

                    assertArrayEquals(payload, outFallback.readBytes())
                    assertTrue(recordedAddressProtocols.any { it == listOf(Protocol.HTTP_1_1) })
                    assertTrue(recordedAddressProtocols.any { it == listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) })
                    assertEquals(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1), recordedAddressProtocols.last())
                } finally {
                    h2OnlyServer.shutdown()
                }
            }
        } finally {
            normalServer.shutdown()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `sliding window speed tracker smooths samples over 3 seconds and final snapshot reports zero`() = runTest {
        val tracker = SlidingWindowSpeedTracker(windowMs = 3000L)
        assertEquals(0L, tracker.recordAndCompute(0L, 0L))
        assertEquals(1_000_000L, tracker.recordAndCompute(400L, 400_000L))
        assertEquals(1_500_000L, tracker.recordAndCompute(800L, 1_200_000L))
        // A momentary 400 ms stall stays smoothed over the active window instead of dropping to 0
        assertEquals(1_000_000L, tracker.recordAndCompute(1200L, 1_200_000L))
        // At 3200 ms, sample (0, 0) is older than 3000 ms and pruned; oldest remaining is (400, 400_000)
        assertEquals(1_000_000L, tracker.recordAndCompute(3200L, 3_200_000L))
        // At 3600 ms, (400, 400_000) is pruned; oldest remaining is (800, 1_200_000)
        assertEquals(714_285L, tracker.recordAndCompute(3600L, 3_200_000L))

        val payload = ByteArray(1024 * 1024) { ((it * 7) and 0xFF).toByte() }
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        server.start()

        val tmpDir = Files.createTempDirectory("ghost_speed_zero_test").toFile()
        try {
            val outFile = File(tmpDir, "single.bin")
            val snapshots = CopyOnWriteArrayList<DownloadProgressSnapshot>()
            val engine = SegmentedDownloadEngine(OkHttpClient())
            engine.download(
                directUrl = server.url("/single.bin").toString(),
                headers = emptyMap(),
                outputFile = outFile,
                totalBytes = -1L,
                supportsRange = false,
                threadCount = 1,
                existingChunks = emptyList()
            ) { snap -> snapshots.add(snap) }

            assertArrayEquals(payload, outFile.readBytes())
            assertTrue(snapshots.isNotEmpty())
            assertEquals(0L, snapshots.last().speedBytesPerSec)
        } finally {
            server.shutdown()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `yt-dlp fast-path client strips BrowserHeaderInterceptor, prefers IPv4 DNS, and falls back on JSON timeout`() = runTest {
        val context = mockk<android.content.Context>(relaxed = true)
        val browserClient = BrowserHttpProfile.createBrowserOkHttpClient()
        val segEngine = SegmentedDownloadEngine(browserClient, backoffDelayFn = {})
        val engine = YtDlpEngine(
            context = context,
            httpClient = browserClient,
            segmentedEngine = segEngine
        )

        val fastClient = engine.buildFastPathHttpClient(proxyUrl = null, httpClientOverride = browserClient)
        assertFalse(fastClient.interceptors.any { it is com.vertdl.downloader.engine.network.BrowserHeaderInterceptor })
        assertFalse(fastClient.dns == Dns.SYSTEM)

        val tmpDir = Files.createTempDirectory("ghost_yt_json_timeout_fallback").toFile()
        try {
            val timeoutGate = CountDownLatch(1)
            val cmds = CopyOnWriteArrayList<List<String>>()
            val fallbackEngine = YtDlpEngine(
                context = context,
                resolutionTimeoutMs = 80L,
                segmentedEngine = segEngine,
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    cmds.add(cmd)
                    if (cmd.contains("--dump-single-json")) {
                        timeoutGate.await(5, TimeUnit.SECONDS)
                        YtDlpExecResult(out = "", err = "", exitCode = 1)
                    } else {
                        val outIdx = cmd.indexOf("-o")
                        val stage = File(cmd[outIdx + 1]).parentFile!!
                        val outFile = File(stage, "Recovered Bilibili.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
                        callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                        YtDlpExecResult(out = "", err = "", exitCode = 0)
                    }
                },
                processDestroyer = {
                    timeoutGate.countDown()
                    true
                },
                versionProvider = { "2026.11.25" }
            )

            val res = fallbackEngine.download(
                taskId = "bili_timeout_fallback",
                originalUrl = "https://www.bilibili.com/video/BV1XFypz2EbJ",
                stagingDir = tmpDir
            ) {}

            assertEquals(2, cmds.size)
            assertTrue(cmds[0].contains("--dump-single-json"))
            assertFalse(cmds[1].contains("--dump-single-json"))
            assertEquals("Recovered Bilibili.mp4", res.primaryFile.name)
            assertEquals(1, res.mediaFiles.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `single video yt-dlp native run excludes intermediate stream files and returns strictly one media file`() = runTest {
        val context = mockk<android.content.Context>(relaxed = true)
        val tmpDir = Files.createTempDirectory("vertdl_bili_single_output").toFile()
        try {
            val engine = YtDlpEngine(
                context = context,
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    val outIdx = cmd.indexOf("-o")
                    val stage = File(cmd[outIdx + 1]).parentFile!!
                    // Simulate leftover intermediate DASH/format files alongside the final merged MP4
                    File(stage, "Bilibili Demo.f30080.mp4").writeBytes(ByteArray(4096) { 1 })
                    File(stage, "Bilibili Demo.f30280.m4a").writeBytes(ByteArray(1024) { 2 })
                    File(stage, "stream_0.m4s").writeBytes(ByteArray(2048) { 3 })
                    val merged = File(stage, "Bilibili Demo.mp4").apply {
                        writeBytes(ByteArray(6000) { 4 })
                    }
                    callback(100f, 0L, "[Merger] Merging formats into \"${merged.absolutePath}\"")
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                versionProvider = { "2026.11.25" }
            )

            val res = engine.download(
                taskId = "bili_single_no_dup",
                originalUrl = "https://www.bilibili.com/video/BV1XFypz2EbJ",
                stagingDir = tmpDir,
                downloadPlaylist = false
            ) {}

            assertEquals("Bilibili Demo.mp4", res.primaryFile.name)
            assertEquals(1, res.mediaFiles.size)
            assertEquals("Bilibili Demo.mp4", res.mediaFiles.single().name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `social video URLs from Facebook, Instagram, YouTube Shorts, and TikTok are detected as YTDLP`() {
        val resolver = LinkResolver(OkHttpClient())
        val platformCases = listOf(
            Triple("https://www.youtube.com/shorts/dQw4w9WgXcQ?si=abc", "YouTube Shorts", "YouTube Short"),
            Triple("https://m.youtube.com/shorts/dQw4w9WgXcQ?feature=share", "YouTube Shorts", "YouTube Short"),
            Triple("https://www.youtube.com/reel/dQw4w9WgXcQ", "YouTube Shorts", "YouTube Short"),
            Triple("https://www.tiktok.com/@creator/video/7123456789012345678", "TikTok", "TikTok Video"),
            Triple("https://vt.tiktok.com/ZS2abc123/", "TikTok", "TikTok Video"),
            Triple("https://vm.tiktok.com/ZM6xyz123/", "TikTok", "TikTok Video"),
            Triple("https://m.tiktok.com/v/7123456789012345678.html", "TikTok", "TikTok Video"),
            Triple("https://www.tiktok.com/t/ZT8abc123/", "TikTok", "TikTok Video"),
            Triple("https://www.tiktokv.com/share/video/7123456789012345678/", "TikTok", "TikTok Video"),
            Triple("https://www.instagram.com/reel/C9abc123XYZ/?igsh=MTIzNA==", "Instagram", "Instagram Reel"),
            Triple("https://www.instagram.com/reels/C9abc123XYZ/", "Instagram", "Instagram Reel"),
            Triple("https://www.instagram.com/share/reel/BA12345/", "Instagram", "Instagram Reel"),
            Triple("https://www.instagram.com/p/C9abc123XYZ/", "Instagram", "Instagram Video"),
            Triple("https://instagr.am/reel/C9abc123XYZ/", "Instagram", "Instagram Reel"),
            Triple("https://www.facebook.com/reel/123456789012345", "Facebook", "Facebook Reel"),
            Triple("https://www.facebook.com/share/r/1AbCdEfGh/?mibextid=wwXIfr", "Facebook", "Facebook Reel"),
            Triple("https://m.facebook.com/watch/?v=123456789012345", "Facebook", "Facebook Video"),
            Triple("https://fb.watch/u1234abcd/", "Facebook", "Facebook Video"),
            Triple("https://web.facebook.com/page/videos/123456789012345/", "Facebook", "Facebook Video")
        )

        platformCases.forEach { (url, expectedPlatform, expectedPlaceholder) ->
            assertTrue("Expected isYtDlpUrl true for $url", LinkResolver.isYtDlpUrl(url))
            assertEquals("Expected YTDLP sourceType for $url", SourceType.YTDLP, resolver.detectSourceType(url))
            assertEquals("Expected BatchUrlParser YTDLP for $url", SourceType.YTDLP, BatchUrlParser.detectSourceType(url))
            assertEquals("Expected platform label for $url", expectedPlatform, LinkResolver.detectVideoPlatformLabel(url))
            assertEquals("Expected placeholder title for $url", expectedPlaceholder, YtDlpEngine.placeholderTitleForUrl(url))
            assertTrue("Expected clipboard detector hit for $url", ClipboardLinkDetector.isLikelyDownloadLink(url))
            assertFalse("AdBlocker should not block $url", AdBlocker.shouldBlock(url, isMainFrame = true))
        }

        // Spoofed domains and direct CDN video URLs must NOT be misclassified as YTDLP
        val nonYtDlpUrls = listOf(
            "https://evil-tiktok.com/video.mp4",
            "https://evil-instagram.com/reel/123",
            "https://evil-facebook.com/watch/?v=123",
            "https://google.com/?q=tiktok.com",
            "https://video.xx.fbcdn.net/v/t42.1790-2/clip_n.mp4",
            "https://scontent.cdninstagram.com/v/t50.2886-16/reel.mp4",
            "https://v16-webapp-prime.tiktokcdn.com/video/tos/clip.mp4"
        )
        nonYtDlpUrls.forEach { url ->
            assertFalse("Expected isYtDlpUrl false for $url", LinkResolver.isYtDlpUrl(url))
            assertEquals(SourceType.DIRECT, resolver.detectSourceType(url))
        }
    }

    @Test
    fun `normalizeYtDlpUrl and stripPlaylistParams canonicalize Shorts, TikTok, Instagram, and Facebook URLs`() {
        assertEquals(
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            YtDlpEngine.normalizeYtDlpUrl("https://m.youtube.com/shorts/dQw4w9WgXcQ?si=abc123&feature=share")
        )
        assertEquals(
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            YtDlpEngine.normalizeYtDlpUrl("https://www.youtube.com/reel/dQw4w9WgXcQ/?si=xyz")
        )
        assertEquals(
            "https://www.youtube.com/shorts/dQw4w9WgXcQ?t=12",
            YtDlpEngine.stripPlaylistParamsForSingleVideo("https://www.youtube.com/shorts/dQw4w9WgXcQ?list=PL999&index=3&t=12&pp=abc")
        )
        assertEquals(
            "https://www.tiktok.com/@creator/video/7123456789012345678",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://m.tiktok.com/@creator/video/7123456789012345678?_t=8abc&_r=1&is_from_webapp=1&sender_device=pc&utm_source=copy"
            )
        )
        assertEquals(
            "https://www.instagram.com/reel/C9abc123XYZ/?img_index=2",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://instagr.am/reels/C9abc123XYZ/?igsh=MTIzNA==&utm_source=ig_web_copy_link&img_index=2"
            )
        )
        assertEquals(
            "https://www.facebook.com/reel/123456789012345?v=123456789012345",
            YtDlpEngine.normalizeYtDlpUrl(
                "https://m.facebook.com/reels/123456789012345?mibextid=wwXIfr&rdid=abc&fbclid=xyz&v=123456789012345&__cft__[0]=secret"
            )
        )
    }

    @Test
    fun `expandShortUrl expands TikTok and Facebook short links and blocks login-wall redirects`() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/ZS2tiktok/" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader(
                            "Location",
                            "https://www.tiktok.com/@creator/video/7123456789012345678?_t=abc&is_from_webapp=1"
                        )
                    "/fbwatch123/" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader(
                            "Location",
                            "https://m.facebook.com/reel/987654321/?mibextid=wwXIfr"
                        )
                    "/share/reel/IGLOGIN/" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader(
                            "Location",
                            "https://www.instagram.com/accounts/login/?next=/reel/C9abc123XYZ/"
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val loopbackDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            }
            val loopbackClient = OkHttpClient.Builder().dns(loopbackDns).build()
            val port = server.port

            val tiktokExpanded = YtDlpEngine.expandShortUrl("http://vt.tiktok.com:$port/ZS2tiktok/", loopbackClient)
            assertEquals(
                "https://www.tiktok.com/@creator/video/7123456789012345678",
                YtDlpEngine.normalizeYtDlpUrl(tiktokExpanded)
            )

            val fbExpanded = YtDlpEngine.expandShortUrl("http://fb.watch:$port/fbwatch123/", loopbackClient)
            assertEquals(
                "https://www.facebook.com/reel/987654321/",
                YtDlpEngine.normalizeYtDlpUrl(fbExpanded)
            )

            val igShareUrl = "http://www.instagram.com:$port/share/reel/IGLOGIN/"
            val igExpanded = YtDlpEngine.expandShortUrl(igShareUrl, loopbackClient)
            assertEquals(igShareUrl, igExpanded)
            assertTrue(YtDlpEngine.isLoginOrBlockedRedirect("https://www.instagram.com/accounts/login/?next=/reel/123"))
            assertTrue(YtDlpEngine.isLoginOrBlockedRedirect("https://www.facebook.com/login.php?next=foo"))
            assertTrue(
                YtDlpEngine.isExpandableShortUrl(
                    "https://www.facebook.com/share/r/1AbCdEfGh/?mibextid=wwXIfr&__cft__[0]=abc"
                )
            )
            assertEquals(
                "Facebook Reel",
                YtDlpEngine.placeholderTitleForUrl(
                    "https://www.facebook.com/reel/1234567890/?__cft__[0]=abc"
                )
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `yt-dlp forwards cookies via temporary Netscape file, cleans up, sets social headers, and formats auth errors`() = runTest {
        val context = mockk<android.content.Context>(relaxed = true)
        val tmpDir = Files.createTempDirectory("vertdl_social_cookies_test").toFile()
        try {
            val observedCommands = CopyOnWriteArrayList<List<String>>()
            var cookieFileContentDuringExec: String? = null
            var cookieFileRef: File? = null

            val engine = YtDlpEngine(
                context = context,
                requestExecutor = { req, _, callback ->
                    val cmd = req.buildCommand()
                    observedCommands.add(cmd)
                    val cookiesIdx = cmd.indexOf("--cookies")
                    if (cookiesIdx >= 0 && cookiesIdx + 1 < cmd.size) {
                        val cf = File(cmd[cookiesIdx + 1])
                        cookieFileRef = cf
                        if (cf.exists()) {
                            cookieFileContentDuringExec = cf.readText()
                        }
                    }
                    val outIdx = cmd.indexOf("-o")
                    val stage = File(cmd[outIdx + 1]).parentFile!!
                    val outFile = File(stage, "Instagram Reel Demo.mp4").apply {
                        writeBytes(ByteArray(2048) { 7 })
                    }
                    callback(100f, 0L, "[download] Destination: ${outFile.absolutePath}")
                    YtDlpExecResult(out = "", err = "", exitCode = 0)
                },
                versionProvider = { "2026.12.01" }
            )

            val result = engine.download(
                taskId = "ig_cookie_test",
                originalUrl = "https://www.instagram.com/reels/C9abc123XYZ/?igsh=abc",
                stagingDir = tmpDir,
                customHeaders = mapOf("Cookie" to "sessionid=tok_123; csrftoken=csrf_456")
            ) {}

            assertEquals(1, observedCommands.size)
            assertTrue(observedCommands[0].contains("--cookies"))
            assertTrue(observedCommands[0].contains("https://www.instagram.com/reel/C9abc123XYZ/"))
            assertNotNull(cookieFileContentDuringExec)
            assertTrue(cookieFileContentDuringExec!!.contains("# Netscape HTTP Cookie File"))
            assertTrue(cookieFileContentDuringExec!!.contains(".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\ttok_123"))
            assertTrue(cookieFileContentDuringExec!!.contains(".instagram.com\tTRUE\t/\tTRUE\t0\tcsrftoken\tcsrf_456"))
            // Cookie file must be deleted after execution and never returned as media/subtitle
            assertNotNull(cookieFileRef)
            assertFalse("Temporary cookie file should be cleaned up", cookieFileRef!!.exists())
            assertEquals("Instagram Reel Demo.mp4", result.primaryFile.name)
            assertEquals(1, result.mediaFiles.size)
            assertTrue(result.subtitleFiles.isEmpty())

            // Fast-path JSON adds default social Referer and supports TikTok bytevc1 codec in MP4
            val tiktokJson = """
                {
                  "title": "Cool TikTok",
                  "webpage_url": "https://www.tiktok.com/@creator/video/7123456",
                  "protocol": "https",
                  "ext": "mp4",
                  "vcodec": "bytevc1",
                  "acodec": "mp4a.40.2",
                  "url": "https://v16-webapp.tiktokcdn.com/video/tos/clip.mp4"
                }
            """.trimIndent()
            val parsedTikTok = YtDlpEngine.parseFastPathJson(tiktokJson, "https://www.tiktok.com/@creator/video/7123456")
            assertTrue(parsedTikTok is YtDlpJsonParseResult.Eligible)
            val stream = (parsedTikTok as YtDlpJsonParseResult.Eligible).plan.streams.single()
            assertEquals("https://www.tiktok.com/", stream.headers["Referer"])
            assertTrue(YtDlpEngine.isStreamMp4Compatible(stream))

            // Login/rate-limit yt-dlp errors give actionable Browser tab sign-in guidance
            val authErr = LinkResolutionException(
                FailureCategory.RESOLVER_FAILED,
                "yt-dlp",
                "yt-dlp (2026.12.01): ERROR: [Instagram] C9abc: Requested content is not available, rate-limit reached or login required."
            )
            val formatted = DownloadErrorFormatter.format(authErr).toDisplayMessage()
            assertTrue(formatted.contains("Browser tab"))
            assertTrue(formatted.contains("Grab Current Page"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
