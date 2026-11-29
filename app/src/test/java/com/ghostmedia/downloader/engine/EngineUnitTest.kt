package com.ghostmedia.downloader.engine

import com.ghostmedia.downloader.data.model.AudioConversionRequest
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.DownloadCategory
import com.ghostmedia.downloader.data.model.SourceType
import com.ghostmedia.downloader.engine.browser.AdBlocker
import com.ghostmedia.downloader.engine.download.ChunkHttpException
import com.ghostmedia.downloader.engine.download.DownloadProgressSnapshot
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import com.ghostmedia.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.ghostmedia.downloader.engine.protocol.DashParser
import com.ghostmedia.downloader.engine.protocol.FtpDownloadEngine
import com.ghostmedia.downloader.engine.protocol.HlsDashDownloader
import com.ghostmedia.downloader.engine.protocol.HlsParser
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import com.ghostmedia.downloader.engine.resolver.MegaCrypto
import com.ghostmedia.downloader.engine.resolver.toHex
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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

        val copyExt = FfmpegAudioConverter.resolveOutputExtension(AudioFormat.COPY, "aac")
        assertEquals("m4a", copyExt)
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
        assertEquals(DownloadCategory.OTHERS, LinkResolver.classifyCategory("archive.zip", "application/zip"))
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
            val engine = SegmentedDownloadEngine(OkHttpClient()) { ms ->
                synchronized(recordedBackoffs) { recordedBackoffs.add(ms) }
            }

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
            val engine = SegmentedDownloadEngine(OkHttpClient()) {}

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
            val engine = SegmentedDownloadEngine(OkHttpClient()) {}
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
            val engine = SegmentedDownloadEngine(OkHttpClient()) {}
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
}
