package com.ghostmedia.downloader.engine.download

import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.engine.resolver.MegaCrypto
import com.ghostmedia.downloader.engine.resolver.hexToBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ProtocolException
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class DownloadProgressSnapshot(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val chunks: List<ChunkSegment>
)

data class BandwidthChunkPlan(
    val targetThreads: Int,
    val chunkSizeBytes: Long,
    val chunks: List<ChunkSegment>
)

/**
 * Rolling EWMA bandwidth estimator shared across downloads so the engine can size chunks
 * and initial concurrency without redundant probing when recent throughput is already known.
 */
class BandwidthEstimator(
    private val alpha: Double = 0.35
) {
    private val lock = Any()
    private var ewmaBytesPerSec: Double = 0.0

    fun currentBps(): Long = synchronized(lock) { ewmaBytesPerSec.toLong() }

    fun recordSample(bytes: Long, elapsedNs: Long): Long {
        if (bytes < MIN_SAMPLE_BYTES || elapsedNs < MIN_SAMPLE_ELAPSED_NS) {
            return currentBps()
        }
        val sampleBps = (bytes.toDouble() * 1_000_000_000.0) / elapsedNs.toDouble()
        synchronized(lock) {
            ewmaBytesPerSec = if (ewmaBytesPerSec <= 0.0) {
                sampleBps
            } else {
                alpha * sampleBps + (1.0 - alpha) * ewmaBytesPerSec
            }
            return ewmaBytesPerSec.toLong()
        }
    }

    companion object {
        private const val MIN_SAMPLE_BYTES = 32L * 1024L
        private const val MIN_SAMPLE_ELAPSED_NS = 100_000L // 0.1 ms
    }
}

data class HostProfile(
    val host: String,
    val ewmaBps: Long = 0L,
    val rateLimited: Boolean = false,
    val learnedMaxThreads: Int = SegmentedDownloadEngine.AUTO_MAX_THREADS,
    val lastUpdatedMs: Long = 0L
)

/**
 * Tracks per-host throughput and rate-limit behavior so Auto thread selection starts low on
 * rate-limiting hosts (e.g. Bunkr or hosts returning 429/503/rate-limit headers) while allowing
 * fast CDNs to scale up as long as throughput keeps climbing.
 */
class HostProfileTracker(
    private val alpha: Double = 0.4
) {
    private val profiles = ConcurrentHashMap<String, HostProfile>()

    fun profileFor(host: String?): HostProfile? {
        val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return profiles[normalized]
    }

    fun isRateLimited(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        return isKnownRateLimitedHost(normalized) || (profiles[normalized]?.rateLimited == true)
    }

    fun recordProbe(
        host: String?,
        bps: Long,
        rateLimited: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        profiles.compute(normalized) { _, existing ->
            val prevBps = existing?.ewmaBps ?: 0L
            val nextBps = when {
                bps <= 0L -> prevBps
                prevBps <= 0L -> bps
                else -> (alpha * bps + (1.0 - alpha) * prevBps).toLong()
            }
            val wasLimited = (existing?.rateLimited == true) || rateLimited || isKnownRateLimitedHost(normalized)
            val maxCap = existing?.learnedMaxThreads ?: if (wasLimited) {
                SegmentedDownloadEngine.AUTO_RATE_LIMITED_MAX_THREADS
            } else {
                SegmentedDownloadEngine.AUTO_MAX_THREADS
            }
            HostProfile(
                host = normalized,
                ewmaBps = nextBps,
                rateLimited = wasLimited,
                learnedMaxThreads = maxCap,
                lastUpdatedMs = nowMs
            )
        }
    }

    fun recordSample(host: String?, bps: Long, nowMs: Long = System.currentTimeMillis()) {
        if (bps <= 0L) return
        val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        profiles.compute(normalized) { _, existing ->
            val prevBps = existing?.ewmaBps ?: 0L
            val nextBps = if (prevBps <= 0L) bps else (alpha * bps + (1.0 - alpha) * prevBps).toLong()
            val wasLimited = (existing?.rateLimited == true) || isKnownRateLimitedHost(normalized)
            HostProfile(
                host = normalized,
                ewmaBps = nextBps,
                rateLimited = wasLimited,
                learnedMaxThreads = existing?.learnedMaxThreads ?: if (wasLimited) {
                    SegmentedDownloadEngine.AUTO_RATE_LIMITED_MAX_THREADS
                } else {
                    SegmentedDownloadEngine.AUTO_MAX_THREADS
                },
                lastUpdatedMs = nowMs
            )
        }
    }

    fun recordThrottle(host: String?, reducedThreads: Int, nowMs: Long = System.currentTimeMillis()) {
        val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        val clamped = reducedThreads.coerceIn(1, SegmentedDownloadEngine.AUTO_MAX_THREADS)
        profiles.compute(normalized) { _, existing ->
            val prevCap = existing?.learnedMaxThreads ?: SegmentedDownloadEngine.AUTO_MAX_THREADS
            HostProfile(
                host = normalized,
                ewmaBps = existing?.ewmaBps ?: 0L,
                rateLimited = true,
                learnedMaxThreads = minOf(prevCap, clamped),
                lastUpdatedMs = nowMs
            )
        }
    }

    companion object {
        private val RATE_LIMITED_HOST_TOKENS = listOf(
            "bunkr",
            "bunkrr",
            "cyberdrop",
            "pixeldrain",
            "1fichier",
            "rapidgator",
            "nitroflare",
            "krakenfiles",
            "bilivideo"
        )

        fun extractHost(url: String): String? =
            runCatching { URI(url).host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } }.getOrNull()

        fun isKnownRateLimitedHost(host: String?): Boolean {
            val normalized = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
            return RATE_LIMITED_HOST_TOKENS.any { token -> normalized.contains(token) }
        }

        fun hasRateLimitHeaders(headers: Headers): Boolean {
            val remaining = headers["X-RateLimit-Remaining"] ?: headers["RateLimit-Remaining"]
            if (remaining?.trim()?.toIntOrNull()?.let { it <= 5 } == true) return true

            val limit = headers["X-RateLimit-Limit"] ?: headers["RateLimit-Limit"]
            if (limit?.trim()?.toIntOrNull()?.let { it <= 10 } == true) return true

            if (!headers["Retry-After"].isNullOrBlank()) return true
            return false
        }
    }
}

internal class ChunkHttpException(
    val statusCode: Int,
    val retryAfterMs: Long?,
    message: String
) : IOException(message) {
    val isRateLimited: Boolean get() = statusCode == 429
    val isThrottled: Boolean get() = statusCode == 429 || statusCode == 503 || statusCode == 420 || statusCode == 509
    val isRetryable: Boolean get() = isThrottled || statusCode == 408 || statusCode >= 500
}

/**
 * Computes smoothed transfer speed (bytes/sec) over a sliding [windowMs] window from
 * `(timestampMs, totalSessionBytes)` samples.
 */
internal class SlidingWindowSpeedTracker(
    private val windowMs: Long = SegmentedDownloadEngine.SPEED_WINDOW_MS
) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun recordAndCompute(nowMs: Long, totalSessionBytes: Long): Long {
        samples.addLast(nowMs to totalSessionBytes)
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) {
            samples.removeFirst()
        }
        val (oldestMs, oldestBytes) = samples.first()
        val deltaBytes = (totalSessionBytes - oldestBytes).coerceAtLeast(0L)
        val deltaMs = (nowMs - oldestMs).coerceAtLeast(1L)
        return (deltaBytes * 1000L) / deltaMs
    }
}

/**
 * IDM / Ghost-Downloader-3 inspired zero-merge multi-connection segmented downloader:
 * - Pre-allocates a single target file (`RandomAccessFile.setLength`).
 * - Multiple worker coroutines write directly to their byte offsets (zero post-download merge).
 * - Auto bandwidth detection probes initial throughput on larger files (zero wasted bytes) or uses
 *   EWMA bandwidth history to size chunks and initial thread concurrency.
 * - Dynamic thread allocation: proactively splits faster active segments when spare thread capacity
 *   exists, performs work-stealing on large/fast remaining chunks, and scales worker concurrency
 *   down on explicit HTTP throttling (429/503/420/509) or sustained throughput degradation.
 * - Per-chunk isolated retries (exponential backoff 1s, 2s, 4s, 8s, 16s up to 5 retries) respecting
 *   `Retry-After` without failing healthy sibling chunks.
 * - Optional streaming AES-128-CTR decryption at arbitrary chunk offsets for Mega.nz files.
 */
class SegmentedDownloadEngine(
    private val httpClient: OkHttpClient,
    private val backoffDelayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val bandwidthEstimator: BandwidthEstimator = BandwidthEstimator(),
    private val autoBandwidthProbeThresholdBytes: Long = AUTO_BANDWIDTH_PROBE_MIN_BYTES,
    private val hostProfileTracker: HostProfileTracker = HostProfileTracker()
) {
    companion object {
        const val AUTO_THREADS = 0
        const val AUTO_MAX_THREADS = 8
        const val AUTO_INITIAL_MAX_THREADS = 8
        const val AUTO_RATE_LIMITED_INITIAL_THREADS = 2
        const val AUTO_RATE_LIMITED_MAX_THREADS = 6
        const val AUTO_MODE_PROBE_MIN_BYTES = 1024L * 1024L
        const val MIN_SPLIT_BYTES = 512L * 1024L          // 512 KB minimum file size for splitting
        const val MIN_STEAL_BYTES = 512L * 1024L          // 512 KB minimum remaining to steal half
        const val MIN_FAST_SPLIT_BYTES = 1024L * 1024L    // 1 MB minimum remaining to proactively split a fast segment
        const val MIN_BANDWIDTH_CHUNK_BYTES = 512L * 1024L
        const val MAX_BANDWIDTH_CHUNK_BYTES = 16L * 1024L * 1024L
        const val AUTO_BANDWIDTH_PROBE_MIN_BYTES = 4L * 1024L * 1024L
        const val PROBE_CHUNK_BYTES = 512L * 1024L
        const val MAX_PLANNED_CHUNKS = 64
        const val TARGET_CHUNK_DURATION_SEC = 3L
        const val THROTTLE_COOLDOWN_MS = 5000L
        const val BLOCK_ALIGN_BYTES = 4096L               // 4 KB aligned (also multiple of 16 for AES-CTR)
        const val BUFFER_SIZE = 64 * 1024                 // 64 KB socket read buffer
        const val MAX_CHUNK_RETRIES = 5
        const val BASE_BACKOFF_MS = 1000L
        internal const val SPEED_WINDOW_MS = 3000L
        private const val PROGRESS_INTERVAL_MS = 400L
        private const val CHUNK_SPEED_WINDOW_NS = 150_000_000L
        private const val SCALE_EVAL_TICKS = 2
        private const val SCALE_CLIMB_NUMERATOR = 108L
        private const val SCALE_CLIMB_DENOMINATOR = 100L
        private val HTTP1_FALLBACK_STATUS_CODES = setOf(403, 421, 426, 505)

        internal fun shouldFallbackFromHttp1ToH2(ioe: IOException): Boolean {
            if (ioe is ChunkHttpException) {
                return ioe.statusCode in HTTP1_FALLBACK_STATUS_CODES
            }
            var current: Throwable? = ioe
            while (current != null) {
                if (current is ProtocolException) return true
                current = current.cause
            }
            return false
        }

        /**
         * Computes exponential backoff (`1s, 2s, 4s, 8s, 16s`) for retry [attempt] (1-based),
         * honoring [retryAfterMs] whenever it is larger.
         */
        fun computeBackoffMs(attempt: Int, retryAfterMs: Long? = null): Long {
            val shift = (attempt - 1).coerceIn(0, 4)
            val expMs = BASE_BACKOFF_MS shl shift
            return maxOf(expMs, retryAfterMs ?: 0L)
        }

        /**
         * Parses an HTTP `Retry-After` header (either integer seconds or RFC-1123 HTTP date).
         */
        fun parseRetryAfterMs(headerValue: String?, nowMs: Long = System.currentTimeMillis()): Long? {
            val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            raw.toLongOrNull()?.let { seconds ->
                return (seconds * 1000L).coerceAtLeast(0L)
            }
            return runCatching {
                val targetMs = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
                (targetMs - nowMs).coerceAtLeast(0L)
            }.getOrNull()
        }

        internal fun alignDown(value: Long): Long =
            (value / BLOCK_ALIGN_BYTES) * BLOCK_ALIGN_BYTES

        internal fun alignUp(value: Long): Long =
            ((value + BLOCK_ALIGN_BYTES - 1L) / BLOCK_ALIGN_BYTES) * BLOCK_ALIGN_BYTES

        /**
         * Creates initial byte-range segments aligned to [BLOCK_ALIGN_BYTES] for clean disk I/O
         * and AES-CTR block boundaries.
         */
        fun createInitialChunks(
            totalBytes: Long,
            requestedThreads: Int,
            startOffset: Long = 0L,
            startingId: Int = 0
        ): List<ChunkSegment> {
            val remaining = totalBytes - startOffset
            if (remaining <= 0L) return emptyList()
            val threads = requestedThreads.coerceIn(1, 16)
            if (threads == 1 || remaining < MIN_SPLIT_BYTES) {
                return listOf(ChunkSegment(id = startingId, startByte = startOffset, endByte = totalBytes - 1L))
            }

            val rawChunkSize = remaining / threads
            val alignedChunkSize = alignDown(rawChunkSize).coerceAtLeast(BLOCK_ALIGN_BYTES)

            val chunks = mutableListOf<ChunkSegment>()
            var start = startOffset
            var idx = 0
            while (start < totalBytes && idx < threads) {
                val end = if (idx == threads - 1) {
                    totalBytes - 1L
                } else {
                    (start + alignedChunkSize - 1L).coerceAtMost(totalBytes - 1L)
                }
                chunks += ChunkSegment(id = startingId + idx, startByte = start, endByte = end)
                start = end + 1L
                idx++
            }
            return chunks
        }

        /**
         * Sizes initial chunks and selects target thread concurrency from measured [bandwidthBytesPerSec].
         * Creates at most [targetThreads] initial chunks (1..[maxThreads], capped at 16) when
         * remaining bytes permit, letting [tryStealChunk] and [trySplitFastestSegment] handle
         * dynamic fine-grained splitting without pre-slicing dozens of small requests.
         */
        fun planChunksForBandwidth(
            totalBytes: Long,
            maxThreads: Int,
            bandwidthBytesPerSec: Long,
            startOffset: Long = 0L,
            startingId: Int = 0
        ): BandwidthChunkPlan {
            val remaining = totalBytes - startOffset
            if (remaining <= 0L) {
                return BandwidthChunkPlan(targetThreads = 1, chunkSizeBytes = 0L, chunks = emptyList())
            }
            val clampedMax = maxThreads.coerceIn(1, 16)
            if (clampedMax == 1 || remaining < MIN_SPLIT_BYTES) {
                val chunks = createInitialChunks(totalBytes, 1, startOffset, startingId)
                return BandwidthChunkPlan(targetThreads = 1, chunkSizeBytes = remaining, chunks = chunks)
            }

            val maxBySize = (remaining / MIN_SPLIT_BYTES).toInt().coerceAtLeast(1)
            val recommendedByBw = if (bandwidthBytesPerSec <= 0L) {
                clampedMax
            } else {
                when {
                    bandwidthBytesPerSec < 256L * 1024L -> 2
                    bandwidthBytesPerSec < 1024L * 1024L -> 4
                    bandwidthBytesPerSec < 5L * 1024L * 1024L -> 8
                    else -> clampedMax
                }
            }
            val targetThreads = minOf(clampedMax, recommendedByBw, maxBySize).coerceAtLeast(1)
            val chunks = createInitialChunks(totalBytes, targetThreads, startOffset, startingId)

            return BandwidthChunkPlan(
                targetThreads = chunks.size.coerceAtLeast(1),
                chunkSizeBytes = chunks.firstOrNull()?.totalLength ?: remaining,
                chunks = chunks
            )
        }

        /**
         * Attempts to split the largest incomplete chunk in [chunks] in half so a free worker can
         * help finish it (work-stealing, eliminating the IDM "99% slow tail" problem).
         * Returns the newly created stolen [ChunkSegment], or null if no chunk is large enough.
         */
        fun tryStealChunk(chunks: MutableList<ChunkSegment>): ChunkSegment? =
            tryStealChunk(chunks, emptyMap())

        /**
         * Work-stealing variant that prioritizes faster large chunks when [chunkSpeedsBps] is known,
         * while still stealing any single remaining slow-tail chunk with >= [MIN_STEAL_BYTES].
         */
        fun tryStealChunk(
            chunks: MutableList<ChunkSegment>,
            chunkSpeedsBps: Map<Int, Long>
        ): ChunkSegment? {
            val candidates = chunks.indices.filter {
                !chunks[it].isComplete && chunks[it].remainingBytes >= MIN_STEAL_BYTES
            }
            if (candidates.isEmpty()) return null

            val victimIdx = if (chunkSpeedsBps.isEmpty()) {
                candidates.maxByOrNull { chunks[it].remainingBytes }
            } else {
                candidates.maxWithOrNull(
                    compareBy<Int> { idx ->
                        val c = chunks[idx]
                        val speed = chunkSpeedsBps[c.id] ?: 0L
                        // Prefer active fast segments with substantial remaining work
                        if (c.active && speed > 0L) speed else 0L
                    }.thenBy { chunks[it].remainingBytes }
                )
            } ?: return null

            return splitChunkAtHalf(chunks, victimIdx, markNewActive = true)
        }

        /**
         * Proactively splits the fastest active segment in [chunks] (with at least [minRemainingBytes]
         * remaining) into an idle second-half [ChunkSegment] so a scaled-up worker can download it
         * concurrently.
         */
        fun trySplitFastestSegment(
            chunks: MutableList<ChunkSegment>,
            chunkSpeedsBps: Map<Int, Long>,
            minRemainingBytes: Long = MIN_FAST_SPLIT_BYTES,
            excludedIds: Set<Int> = emptySet()
        ): ChunkSegment? {
            val activeFastCandidates = chunks.indices.filter {
                val c = chunks[it]
                !c.isComplete && c.active && c.id !in excludedIds && c.remainingBytes >= minRemainingBytes
            }
            val candidates = activeFastCandidates.ifEmpty {
                chunks.indices.filter {
                    val c = chunks[it]
                    !c.isComplete && c.id !in excludedIds && c.remainingBytes >= minRemainingBytes
                }
            }
            if (candidates.isEmpty()) return null

            val victimIdx = candidates.maxWithOrNull(
                compareBy<Int> { chunkSpeedsBps[chunks[it].id] ?: 0L }
                    .thenBy { chunks[it].remainingBytes }
            ) ?: return null

            return splitChunkAtHalf(chunks, victimIdx, markNewActive = false)
        }

        private fun splitChunkAtHalf(
            chunks: MutableList<ChunkSegment>,
            victimIdx: Int,
            markNewActive: Boolean
        ): ChunkSegment? {
            val victim = chunks[victimIdx]
            val half = victim.remainingBytes / 2L
            val rawMid = victim.currentOffset + half
            val alignedMid = alignUp(rawMid)
            if (alignedMid <= victim.currentOffset || alignedMid > victim.endByte - 16L) {
                return null
            }

            val newId = (chunks.maxOfOrNull { it.id } ?: 0) + 1
            val created = ChunkSegment(
                id = newId,
                startByte = alignedMid,
                endByte = victim.endByte,
                currentOffset = alignedMid,
                active = markNewActive
            )
            chunks[victimIdx] = victim.copy(endByte = alignedMid - 1L)
            chunks.add(created)
            return created
        }
    }

    suspend fun download(
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        totalBytes: Long,
        supportsRange: Boolean,
        threadCount: Int,
        existingChunks: List<ChunkSegment>,
        megaKeyHex: String? = null,
        megaNonceHex: String? = null,
        speedLimitKbPerSec: Int = 0,
        initialBandwidthBps: Long = 0L,
        httpClientOverride: OkHttpClient? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = coroutineScope {
        val activeClient = httpClientOverride ?: httpClient
        outputFile.parentFile?.mkdirs()

        val megaKey = megaKeyHex?.hexToBytes()
        val megaNonce = megaNonceHex?.hexToBytes()

        if (!supportsRange || totalBytes <= 0L) {
            downloadSingleStream(
                activeClient = activeClient,
                directUrl = directUrl,
                headers = headers,
                outputFile = outputFile,
                knownTotalBytes = totalBytes,
                megaKey = megaKey,
                megaNonce = megaNonce,
                speedLimitKbPerSec = speedLimitKbPerSec,
                onProgress = onProgress
            )
            return@coroutineScope
        }

        // Pre-allocate exact target size (Zero-Merge architecture)
        RandomAccessFile(outputFile, "rw").use { raf ->
            if (raf.length() != totalBytes) {
                raf.setLength(totalBytes)
            }
        }

        val isAutoMode = threadCount <= 0
        val host = HostProfileTracker.extractHost(directUrl)
        val hostProfile = hostProfileTracker.profileFor(host)
        val knownHostRateLimited = hostProfileTracker.isRateLimited(host)
        val maxWorkers = if (isAutoMode) AUTO_MAX_THREADS else threadCount.coerceIn(1, 16)
        val effectiveProbeThreshold = if (isAutoMode) {
            minOf(autoBandwidthProbeThresholdBytes, AUTO_MODE_PROBE_MIN_BYTES)
        } else {
            autoBandwidthProbeThresholdBytes
        }

        // Multi-segment range downloads use dedicated HTTP/1.1 connections per worker so requests
        // do not coalesce onto a single HTTP/2 TCP socket, with seamless H2 fallback on strict hosts.
        val useHttp1Workers = supportsRange &&
            totalBytes > MIN_SPLIT_BYTES &&
            activeClient.protocols != listOf(Protocol.HTTP_1_1)
        val http1WorkerClient = if (useHttp1Workers) {
            activeClient.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .build()
        } else {
            null
        }
        val fallbackToH2 = AtomicBoolean(false)
        val workerClientSelector: () -> Pair<OkHttpClient, Boolean> = {
            val h1 = http1WorkerClient
            if (h1 != null && !fallbackToH2.get()) {
                h1 to false
            } else {
                activeClient to true
            }
        }
        val onHttp1Fallback: () -> Unit = { fallbackToH2.set(true) }

        val chunkMutex = Mutex()
        val sessionBytes = AtomicLong(0L)
        val chunkSpeedsBps = ConcurrentHashMap<Int, Long>()
        val deferredChunkIds = mutableSetOf<Int>()
        val chunkErrors = mutableMapOf<Int, IOException>()
        val parkedSignals = mutableListOf<CompletableDeferred<Unit>>()
        val rateLimitHits = AtomicInteger(0)
        val throttleCooldownUntilMs = AtomicLong(0L)

        val knownBps = if (isAutoMode) {
            if (initialBandwidthBps > 0L) initialBandwidthBps else (hostProfile?.ewmaBps ?: 0L)
        } else {
            when {
                initialBandwidthBps > 0L -> initialBandwidthBps
                bandwidthEstimator.currentBps() > 0L -> bandwidthEstimator.currentBps()
                else -> 0L
            }
        }

        val chunkList = mutableListOf<ChunkSegment>()
        var initialWorkerTarget = maxWorkers
        var adaptiveCap = maxWorkers

        val hasValidResume = existingChunks.isNotEmpty() && existingChunks.sumOf { it.totalLength } == totalBytes
        if (hasValidResume) {
            chunkList.addAll(existingChunks.map { it.copy(active = false) })
            if (isAutoMode) {
                val hintBps = knownBps.takeIf { it > 0L } ?: bandwidthEstimator.currentBps()
                if (knownHostRateLimited) {
                    adaptiveCap = minOf(maxWorkers, hostProfile?.learnedMaxThreads ?: AUTO_RATE_LIMITED_MAX_THREADS)
                    initialWorkerTarget = minOf(AUTO_RATE_LIMITED_INITIAL_THREADS, adaptiveCap)
                } else if (hintBps > 0L) {
                    val hintPlan = planChunksForBandwidth(totalBytes, maxWorkers, hintBps)
                    initialWorkerTarget = hintPlan.targetThreads.coerceIn(1, minOf(maxWorkers, AUTO_INITIAL_MAX_THREADS))
                } else {
                    initialWorkerTarget = minOf(4, maxWorkers)
                }
            } else if (knownBps > 0L) {
                val hintPlan = planChunksForBandwidth(totalBytes, maxWorkers, knownBps)
                initialWorkerTarget = hintPlan.targetThreads.coerceIn(1, maxWorkers)
            }
        } else if (knownBps > 0L) {
            val plan = planChunksForBandwidth(totalBytes, maxWorkers, knownBps)
            chunkList.addAll(plan.chunks)
            initialWorkerTarget = if (isAutoMode && knownHostRateLimited) {
                adaptiveCap = minOf(maxWorkers, hostProfile?.learnedMaxThreads ?: AUTO_RATE_LIMITED_MAX_THREADS)
                minOf(AUTO_RATE_LIMITED_INITIAL_THREADS, adaptiveCap, chunkList.size.coerceAtLeast(1))
            } else if (isAutoMode) {
                plan.targetThreads.coerceIn(1, minOf(maxWorkers, AUTO_INITIAL_MAX_THREADS))
            } else {
                plan.targetThreads.coerceIn(1, maxWorkers)
            }
        } else if (totalBytes >= effectiveProbeThreshold && maxWorkers > 1) {
            // Auto bandwidth & host detection: fetch initial 512 KB chunk directly into offset 0 (zero waste),
            // inspect rate-limit headers, measure throughput, and size remaining chunks + initial concurrency.
            val probeEnd = (PROBE_CHUNK_BYTES - 1L).coerceAtMost(totalBytes - 1L)
            val probeChunk = ChunkSegment(id = 0, startByte = 0L, endByte = probeEnd, active = true)
            chunkList.add(probeChunk)
            val targetConcurrencyPlaceholder = AtomicInteger(1)
            val adaptiveCapPlaceholder = AtomicInteger(maxWorkers)
            val perWorkerLimitBps = if (speedLimitKbPerSec > 0) (speedLimitKbPerSec * 1024L) else 0L
            var probeSawRateLimitHeaders = false

            val probeStartNs = System.nanoTime()
            downloadChunkWithRetry(
                workerClientSelector = workerClientSelector,
                onHttp1Fallback = onHttp1Fallback,
                directUrl = directUrl,
                headers = headers,
                outputFile = outputFile,
                assigned = probeChunk,
                chunkMutex = chunkMutex,
                chunkList = chunkList,
                deferredChunkIds = deferredChunkIds,
                chunkErrors = chunkErrors,
                chunkSpeedsBps = chunkSpeedsBps,
                targetConcurrency = targetConcurrencyPlaceholder,
                adaptiveMaxWorkers = adaptiveCapPlaceholder,
                rateLimitHits = rateLimitHits,
                throttleCooldownUntilMs = throttleCooldownUntilMs,
                sessionBytes = sessionBytes,
                host = host,
                megaKey = megaKey,
                megaNonce = megaNonce,
                perWorkerLimitBps = perWorkerLimitBps,
                onResponseHeaders = { respHeaders ->
                    if (HostProfileTracker.hasRateLimitHeaders(respHeaders)) {
                        probeSawRateLimitHeaders = true
                    }
                },
                onChunkStateChanged = { }
            )
            val probeElapsedNs = (System.nanoTime() - probeStartNs).coerceAtLeast(1L)
            val probeBytes = chunkMutex.withLock {
                chunkList[0] = chunkList[0].copy(active = false)
                chunkList[0].downloadedBytes
            }
            val firstError = chunkMutex.withLock {
                if (!chunkList[0].isComplete) chunkErrors[0] else null
            }
            if (firstError != null) {
                throw firstError
            }
            val measuredBps = bandwidthEstimator.recordSample(probeBytes, probeElapsedNs)
                .takeIf { it > 0L }
                ?: ((probeBytes * 1_000_000_000L) / probeElapsedNs).coerceAtLeast(1L)

            val detectedRateLimited = knownHostRateLimited || probeSawRateLimitHeaders || rateLimitHits.get() > 0
            hostProfileTracker.recordProbe(host, measuredBps, detectedRateLimited)

            val remainingStart = probeEnd + 1L
            if (remainingStart < totalBytes) {
                val plan = planChunksForBandwidth(
                    totalBytes = totalBytes,
                    maxThreads = maxWorkers,
                    bandwidthBytesPerSec = measuredBps,
                    startOffset = remainingStart,
                    startingId = 1
                )
                chunkList.addAll(plan.chunks)
                if (isAutoMode && detectedRateLimited) {
                    adaptiveCap = if (rateLimitHits.get() > 0) {
                        minOf(2, maxWorkers)
                    } else {
                        minOf(maxWorkers, hostProfile?.learnedMaxThreads ?: AUTO_RATE_LIMITED_MAX_THREADS)
                    }
                    initialWorkerTarget = if (rateLimitHits.get() > 0) {
                        1
                    } else {
                        minOf(AUTO_RATE_LIMITED_INITIAL_THREADS, adaptiveCap, plan.targetThreads)
                    }
                } else if (isAutoMode) {
                    initialWorkerTarget = plan.targetThreads.coerceIn(1, minOf(maxWorkers, AUTO_INITIAL_MAX_THREADS))
                } else {
                    initialWorkerTarget = if (rateLimitHits.get() >= 2) {
                        1
                    } else {
                        plan.targetThreads.coerceIn(1, maxWorkers)
                    }
                }
            }
        } else {
            val initCount = if (isAutoMode) {
                if (knownHostRateLimited) minOf(AUTO_RATE_LIMITED_INITIAL_THREADS, maxWorkers) else minOf(4, maxWorkers)
            } else {
                maxWorkers
            }
            chunkList.addAll(createInitialChunks(totalBytes, initCount))
            initialWorkerTarget = chunkList.size.coerceIn(1, maxWorkers)
        }

        val adaptiveMaxWorkers = AtomicInteger(adaptiveCap.coerceIn(1, maxWorkers))
        val targetConcurrency = AtomicInteger(initialWorkerTarget.coerceIn(1, adaptiveMaxWorkers.get()))

        fun wakeParkedWorkersLocked() {
            if (parkedSignals.isNotEmpty()) {
                val toWake = parkedSignals.toList()
                parkedSignals.clear()
                toWake.forEach { it.complete(Unit) }
            }
        }

        val monitorJob: Job = launchDynamicMonitor(
            totalBytes = totalBytes,
            maxWorkers = maxWorkers,
            host = host,
            chunkMutex = chunkMutex,
            chunkList = chunkList,
            deferredChunkIds = deferredChunkIds,
            chunkSpeedsBps = chunkSpeedsBps,
            targetConcurrency = targetConcurrency,
            adaptiveMaxWorkers = adaptiveMaxWorkers,
            throttleCooldownUntilMs = throttleCooldownUntilMs,
            sessionBytes = sessionBytes,
            wakeParkedWorkersLocked = ::wakeParkedWorkersLocked,
            onProgress = onProgress
        )

        var emittedFinal = false
        try {
            val workerJobs = (0 until maxWorkers).map { workerIdx ->
                launch(Dispatchers.IO) {
                    runWorkerLoop(
                        workerClientSelector = workerClientSelector,
                        onHttp1Fallback = onHttp1Fallback,
                        workerIndex = workerIdx,
                        directUrl = directUrl,
                        headers = headers,
                        outputFile = outputFile,
                        chunkMutex = chunkMutex,
                        chunkList = chunkList,
                        deferredChunkIds = deferredChunkIds,
                        chunkErrors = chunkErrors,
                        chunkSpeedsBps = chunkSpeedsBps,
                        parkedSignals = parkedSignals,
                        targetConcurrency = targetConcurrency,
                        adaptiveMaxWorkers = adaptiveMaxWorkers,
                        rateLimitHits = rateLimitHits,
                        throttleCooldownUntilMs = throttleCooldownUntilMs,
                        sessionBytes = sessionBytes,
                        host = host,
                        megaKey = megaKey,
                        megaNonce = megaNonce,
                        speedLimitKbPerSec = speedLimitKbPerSec,
                        wakeParkedWorkersLocked = ::wakeParkedWorkersLocked
                    )
                }
            }
            workerJobs.forEach { it.join() }

            // Solo recovery pass for any chunk(s) deferred after exhausting retries alongside siblings
            val hasDeferred = chunkMutex.withLock { deferredChunkIds.isNotEmpty() }
            if (hasDeferred) {
                chunkMutex.withLock { deferredChunkIds.clear() }
                targetConcurrency.set(1)
                withContext(Dispatchers.IO) {
                    runWorkerLoop(
                        workerClientSelector = workerClientSelector,
                        onHttp1Fallback = onHttp1Fallback,
                        workerIndex = 0,
                        directUrl = directUrl,
                        headers = headers,
                        outputFile = outputFile,
                        chunkMutex = chunkMutex,
                        chunkList = chunkList,
                        deferredChunkIds = deferredChunkIds,
                        chunkErrors = chunkErrors,
                        chunkSpeedsBps = chunkSpeedsBps,
                        parkedSignals = parkedSignals,
                        targetConcurrency = targetConcurrency,
                        adaptiveMaxWorkers = adaptiveMaxWorkers,
                        rateLimitHits = rateLimitHits,
                        throttleCooldownUntilMs = throttleCooldownUntilMs,
                        sessionBytes = sessionBytes,
                        host = host,
                        megaKey = megaKey,
                        megaNonce = megaNonce,
                        speedLimitKbPerSec = speedLimitKbPerSec,
                        wakeParkedWorkersLocked = ::wakeParkedWorkersLocked
                    )
                }
            }

            // Emit latest snapshot (persists all completed chunk progress even if one chunk failed)
            val finalSnapshot = chunkMutex.withLock {
                val downloaded = chunkList.sumOf { it.downloadedBytes }
                DownloadProgressSnapshot(
                    downloadedBytes = downloaded,
                    totalBytes = totalBytes,
                    speedBytesPerSec = 0L,
                    chunks = chunkList.map { it.copy(active = false) }
                )
            }
            onProgress(finalSnapshot)
            emittedFinal = true

            val firstUnresolvedError = chunkMutex.withLock {
                val incompleteId = chunkList.firstOrNull { !it.isComplete }?.id
                if (incompleteId != null) {
                    chunkErrors[incompleteId] ?: IOException("Chunk $incompleteId did not finish")
                } else {
                    null
                }
            }
            if (firstUnresolvedError != null) {
                throw firstUnresolvedError
            }
        } finally {
            monitorJob.cancel()
            withContext(NonCancellable) {
                chunkMutex.withLock { wakeParkedWorkersLocked() }
                if (!emittedFinal) {
                    val snapshot = chunkMutex.withLock {
                        val downloaded = chunkList.sumOf { it.downloadedBytes }
                        DownloadProgressSnapshot(
                            downloadedBytes = downloaded,
                            totalBytes = totalBytes,
                            speedBytesPerSec = 0L,
                            chunks = chunkList.map { it.copy(active = false) }
                        )
                    }
                    onProgress(snapshot)
                }
            }
        }
    }

    private suspend fun runWorkerLoop(
        workerClientSelector: () -> Pair<OkHttpClient, Boolean>,
        onHttp1Fallback: () -> Unit,
        workerIndex: Int,
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        deferredChunkIds: MutableSet<Int>,
        chunkErrors: MutableMap<Int, IOException>,
        chunkSpeedsBps: ConcurrentHashMap<Int, Long>,
        parkedSignals: MutableList<CompletableDeferred<Unit>>,
        targetConcurrency: AtomicInteger,
        adaptiveMaxWorkers: AtomicInteger,
        rateLimitHits: AtomicInteger,
        throttleCooldownUntilMs: AtomicLong,
        sessionBytes: AtomicLong,
        host: String?,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        speedLimitKbPerSec: Int,
        wakeParkedWorkersLocked: () -> Unit
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            var waitSignal: CompletableDeferred<Unit>? = null

            val assigned: ChunkSegment? = chunkMutex.withLock {
                val allDoneOrDeferred = chunkList.all { it.isComplete || it.id in deferredChunkIds }
                if (allDoneOrDeferred) {
                    null
                } else if (workerIndex >= targetConcurrency.get()) {
                    waitSignal = CompletableDeferred<Unit>().also { parkedSignals.add(it) }
                    null
                } else {
                    val idleIndex = chunkList.indexOfFirst {
                        !it.isComplete && !it.active && it.id !in deferredChunkIds
                    }
                    if (idleIndex >= 0) {
                        val c = chunkList[idleIndex].copy(active = true)
                        chunkList[idleIndex] = c
                        c
                    } else {
                        tryStealChunk(chunkList, chunkSpeedsBps) ?: run {
                            waitSignal = CompletableDeferred<Unit>().also { parkedSignals.add(it) }
                            null
                        }
                    }
                }
            }

            if (waitSignal != null) {
                waitSignal!!.await()
                continue
            }
            val chunk = assigned ?: break

            val perWorkerLimitBps = if (speedLimitKbPerSec > 0) {
                val activeCap = targetConcurrency.get().coerceAtLeast(1)
                (speedLimitKbPerSec * 1024L) / activeCap
            } else {
                0L
            }

            try {
                downloadChunkWithRetry(
                    workerClientSelector = workerClientSelector,
                    onHttp1Fallback = onHttp1Fallback,
                    directUrl = directUrl,
                    headers = headers,
                    outputFile = outputFile,
                    assigned = chunk,
                    chunkMutex = chunkMutex,
                    chunkList = chunkList,
                    deferredChunkIds = deferredChunkIds,
                    chunkErrors = chunkErrors,
                    chunkSpeedsBps = chunkSpeedsBps,
                    targetConcurrency = targetConcurrency,
                    adaptiveMaxWorkers = adaptiveMaxWorkers,
                    rateLimitHits = rateLimitHits,
                    throttleCooldownUntilMs = throttleCooldownUntilMs,
                    sessionBytes = sessionBytes,
                    host = host,
                    megaKey = megaKey,
                    megaNonce = megaNonce,
                    perWorkerLimitBps = perWorkerLimitBps,
                    onChunkStateChanged = {
                        chunkMutex.withLock { wakeParkedWorkersLocked() }
                    }
                )
            } finally {
                withContext(NonCancellable) {
                    chunkSpeedsBps.remove(chunk.id)
                    chunkMutex.withLock {
                        val idx = chunkList.indexOfFirst { it.id == chunk.id }
                        if (idx >= 0) {
                            chunkList[idx] = chunkList[idx].copy(active = false)
                        }
                        wakeParkedWorkersLocked()
                    }
                }
            }
        }
    }

    private suspend fun downloadChunkWithRetry(
        workerClientSelector: () -> Pair<OkHttpClient, Boolean>,
        onHttp1Fallback: () -> Unit,
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        assigned: ChunkSegment,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        deferredChunkIds: MutableSet<Int>,
        chunkErrors: MutableMap<Int, IOException>,
        chunkSpeedsBps: ConcurrentHashMap<Int, Long>,
        targetConcurrency: AtomicInteger,
        adaptiveMaxWorkers: AtomicInteger,
        rateLimitHits: AtomicInteger,
        throttleCooldownUntilMs: AtomicLong,
        sessionBytes: AtomicLong,
        host: String?,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        perWorkerLimitBps: Long,
        onResponseHeaders: ((Headers) -> Unit)? = null,
        onChunkStateChanged: suspend () -> Unit
    ) {
        var attempt = 0
        while (true) {
            val (clientForAttempt, isFallbackClient) = workerClientSelector()
            try {
                val currentState = chunkMutex.withLock {
                    chunkList.firstOrNull { it.id == assigned.id } ?: assigned
                }
                if (currentState.isComplete) {
                    chunkMutex.withLock { chunkErrors.remove(assigned.id) }
                    return
                }
                downloadChunk(
                    activeClient = clientForAttempt,
                    directUrl = directUrl,
                    headers = headers,
                    outputFile = outputFile,
                    initialChunk = currentState,
                    chunkMutex = chunkMutex,
                    chunkList = chunkList,
                    chunkSpeedsBps = chunkSpeedsBps,
                    sessionBytes = sessionBytes,
                    megaKey = megaKey,
                    megaNonce = megaNonce,
                    perWorkerLimitBps = perWorkerLimitBps,
                    onResponseHeaders = onResponseHeaders
                )
                chunkMutex.withLock { chunkErrors.remove(assigned.id) }
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (ioe: IOException) {
                if (!isFallbackClient && shouldFallbackFromHttp1ToH2(ioe)) {
                    onHttp1Fallback()
                    continue
                }
                val isNonRetryableHttp = ioe is ChunkHttpException && !ioe.isRetryable
                if (ioe is ChunkHttpException && ioe.isThrottled) {
                    val cooldownMs = maxOf(THROTTLE_COOLDOWN_MS, ioe.retryAfterMs ?: 0L)
                    throttleCooldownUntilMs.set(System.currentTimeMillis() + cooldownMs)
                    rateLimitHits.incrementAndGet()
                    val reduced = targetConcurrency.updateAndGet { cur ->
                        if (cur > 1) (cur / 2).coerceAtLeast(1) else 1
                    }
                    adaptiveMaxWorkers.updateAndGet { cap -> minOf(cap, reduced) }
                    hostProfileTracker.recordThrottle(host, reduced)
                }

                attempt++
                if (isNonRetryableHttp || attempt > MAX_CHUNK_RETRIES) {
                    // Defer this bad chunk instead of throwing and cancelling healthy sibling chunks
                    chunkMutex.withLock {
                        deferredChunkIds.add(assigned.id)
                        chunkErrors[assigned.id] = ioe
                    }
                    onChunkStateChanged()
                    return
                }

                val retryAfterMs = (ioe as? ChunkHttpException)?.retryAfterMs
                val waitMs = computeBackoffMs(attempt, retryAfterMs)
                backoffDelayFn(waitMs)
            }
        }
    }

    private suspend fun downloadChunk(
        activeClient: OkHttpClient,
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        initialChunk: ChunkSegment,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        chunkSpeedsBps: ConcurrentHashMap<Int, Long>,
        sessionBytes: AtomicLong,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        perWorkerLimitBps: Long,
        onResponseHeaders: ((Headers) -> Unit)? = null
    ) {
        var cursor = initialChunk.currentOffset
        val req = Request.Builder()
            .url(directUrl)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=$cursor-${initialChunk.endByte}")
            .get()
            .build()

        val call = activeClient.newCall(req)
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val decryptor = if (megaKey != null && megaNonce != null) {
            MegaCrypto.createStreamDecryptor(megaKey, megaNonce, cursor)
        } else {
            null
        }

        try {
            call.execute().use { resp ->
                onResponseHeaders?.invoke(resp.headers)
                if (!resp.isSuccessful && resp.code != 206) {
                    val retryAfterMs = parseRetryAfterMs(resp.header("Retry-After"))
                    throw ChunkHttpException(
                        statusCode = resp.code,
                        retryAfterMs = retryAfterMs,
                        message = "HTTP ${resp.code} on chunk ${initialChunk.id}"
                    )
                }
                val stream = resp.body?.byteStream()
                    ?: throw IOException("Empty body on chunk ${initialChunk.id}")

                val buffer = ByteArray(BUFFER_SIZE)
                var limitWindowStartNs = System.nanoTime()
                var limitWindowBytes = 0L
                var speedWindowStartNs = System.nanoTime()
                var speedWindowBytes = 0L

                RandomAccessFile(outputFile, "rw").use { raf ->
                    raf.seek(cursor)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val currentEnd = chunkMutex.withLock {
                            chunkList.firstOrNull { it.id == initialChunk.id }?.endByte ?: initialChunk.endByte
                        }
                        val remainingAllowed = currentEnd - cursor + 1L
                        if (remainingAllowed <= 0L) break

                        val toRead = minOf(buffer.size.toLong(), remainingAllowed).toInt()
                        val read = stream.read(buffer, 0, toRead)
                        if (read == -1) break

                        // Guard against concurrent split shrinking endByte while stream.read was blocked
                        val writeCount = chunkMutex.withLock {
                            val latestEnd = chunkList.firstOrNull { it.id == initialChunk.id }?.endByte ?: initialChunk.endByte
                            val maxWritable = (latestEnd - cursor + 1L).coerceAtLeast(0L)
                            minOf(read.toLong(), maxWritable).toInt()
                        }
                        if (writeCount <= 0) break

                        decryptor?.decryptInPlace(buffer, writeCount)
                        raf.write(buffer, 0, writeCount)
                        cursor += writeCount
                        sessionBytes.addAndGet(writeCount.toLong())

                        chunkMutex.withLock {
                            val idx = chunkList.indexOfFirst { it.id == initialChunk.id }
                            if (idx >= 0) {
                                chunkList[idx] = chunkList[idx].copy(currentOffset = cursor)
                            }
                        }

                        speedWindowBytes += writeCount
                        val nowNs = System.nanoTime()
                        val speedElapsedNs = nowNs - speedWindowStartNs
                        if (speedElapsedNs >= CHUNK_SPEED_WINDOW_NS) {
                            val instantBps = (speedWindowBytes * 1_000_000_000L) / speedElapsedNs.coerceAtLeast(1L)
                            val prev = chunkSpeedsBps[initialChunk.id]
                            val smoothed = if (prev == null || prev <= 0L) instantBps else (prev * 6 + instantBps * 4) / 10
                            chunkSpeedsBps[initialChunk.id] = smoothed
                            speedWindowStartNs = nowNs
                            speedWindowBytes = 0L
                        }

                        if (perWorkerLimitBps > 0L) {
                            limitWindowBytes += writeCount
                            val elapsedMs = (System.nanoTime() - limitWindowStartNs) / 1_000_000L
                            val expectedMs = (limitWindowBytes * 1000L) / perWorkerLimitBps
                            if (expectedMs > elapsedMs) {
                                delay(expectedMs - elapsedMs)
                            }
                            if (elapsedMs > 1000L) {
                                limitWindowStartNs = System.nanoTime()
                                limitWindowBytes = 0L
                            }
                        }
                    }
                }

                // Detect premature EOF ("unexpected end of stream") before the chunk's endByte
                val finalEnd = chunkMutex.withLock {
                    chunkList.firstOrNull { it.id == initialChunk.id }?.endByte ?: initialChunk.endByte
                }
                if (cursor <= finalEnd) {
                    throw IOException(
                        "Unexpected end of stream on chunk ${initialChunk.id} at offset $cursor (expected end $finalEnd)"
                    )
                }
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } finally {
            cancelHook?.dispose()
        }
    }

    private suspend fun downloadSingleStream(
        activeClient: OkHttpClient,
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        knownTotalBytes: Long,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        speedLimitKbPerSec: Int,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) {
        var attempt = 0
        while (true) {
            try {
                executeSingleStreamAttempt(
                    activeClient = activeClient,
                    directUrl = directUrl,
                    headers = headers,
                    outputFile = outputFile,
                    knownTotalBytes = knownTotalBytes,
                    megaKey = megaKey,
                    megaNonce = megaNonce,
                    speedLimitKbPerSec = speedLimitKbPerSec,
                    onProgress = onProgress
                )
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (ioe: IOException) {
                val isNonRetryable = ioe is ChunkHttpException && !ioe.isRetryable
                attempt++
                if (isNonRetryable || attempt > MAX_CHUNK_RETRIES) throw ioe
                val retryAfterMs = (ioe as? ChunkHttpException)?.retryAfterMs
                backoffDelayFn(computeBackoffMs(attempt, retryAfterMs))
            }
        }
    }

    private suspend fun executeSingleStreamAttempt(
        activeClient: OkHttpClient,
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        knownTotalBytes: Long,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        speedLimitKbPerSec: Int,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) {
        val req = Request.Builder()
            .url(directUrl)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()

        val call = activeClient.newCall(req)
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val decryptor = if (megaKey != null && megaNonce != null) {
            MegaCrypto.createStreamDecryptor(megaKey, megaNonce, 0L)
        } else {
            null
        }

        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val retryAfterMs = parseRetryAfterMs(resp.header("Retry-After"))
                    throw ChunkHttpException(
                        statusCode = resp.code,
                        retryAfterMs = retryAfterMs,
                        message = "HTTP ${resp.code} while downloading"
                    )
                }
                val total = knownTotalBytes.takeIf { it > 0L }
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L
                val stream = resp.body?.byteStream() ?: throw IOException("Empty response body")

                val buffer = ByteArray(BUFFER_SIZE)
                var downloaded = 0L
                val startMs = System.currentTimeMillis()
                var lastTickMs = startMs
                var bytesSinceTick = 0L
                val speedTracker = SlidingWindowSpeedTracker().apply { recordAndCompute(startMs, 0L) }
                val limitBps = speedLimitKbPerSec * 1024L
                var windowStartNs = System.nanoTime()
                var windowBytes = 0L

                RandomAccessFile(outputFile, "rw").use { raf ->
                    raf.setLength(0L)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read == -1) break
                        decryptor?.decryptInPlace(buffer, read)
                        raf.write(buffer, 0, read)
                        downloaded += read
                        bytesSinceTick += read

                        val now = System.currentTimeMillis()
                        val elapsed = now - lastTickMs
                        if (elapsed >= PROGRESS_INTERVAL_MS) {
                            val speed = speedTracker.recordAndCompute(now, downloaded)
                            bandwidthEstimator.recordSample(bytesSinceTick, elapsed * 1_000_000L)
                            val chunk = if (total > 0L) {
                                listOf(ChunkSegment(0, 0L, total - 1L, downloaded, active = true))
                            } else {
                                emptyList()
                            }
                            onProgress(DownloadProgressSnapshot(downloaded, total, speed, chunk))
                            lastTickMs = now
                            bytesSinceTick = 0L
                        }

                        if (limitBps > 0L) {
                            windowBytes += read
                            val elapsedMs = (System.nanoTime() - windowStartNs) / 1_000_000L
                            val expectedMs = (windowBytes * 1000L) / limitBps
                            if (expectedMs > elapsedMs) {
                                delay(expectedMs - elapsedMs)
                            }
                            if (elapsedMs > 1000L) {
                                windowStartNs = System.nanoTime()
                                windowBytes = 0L
                            }
                        }
                    }
                }

                if (total > 0L && downloaded < total) {
                    throw IOException("Unexpected end of stream: received $downloaded of $total bytes")
                }

                val finalChunk = if (total > 0L) {
                    listOf(ChunkSegment(0, 0L, total - 1L, downloaded, active = false))
                } else {
                    emptyList()
                }
                onProgress(DownloadProgressSnapshot(downloaded, total.coerceAtLeast(downloaded), 0L, finalChunk))
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } finally {
            cancelHook?.dispose()
        }
    }

    private fun CoroutineScope.launchDynamicMonitor(
        totalBytes: Long,
        maxWorkers: Int,
        host: String?,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        deferredChunkIds: Set<Int>,
        chunkSpeedsBps: ConcurrentHashMap<Int, Long>,
        targetConcurrency: AtomicInteger,
        adaptiveMaxWorkers: AtomicInteger,
        throttleCooldownUntilMs: AtomicLong,
        sessionBytes: AtomicLong,
        wakeParkedWorkersLocked: () -> Unit,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ): Job = launch(Dispatchers.Default) {
        var lastSessionBytes = 0L
        var lastTimeMs = System.currentTimeMillis()
        val speedTracker = SlidingWindowSpeedTracker().apply { recordAndCompute(lastTimeMs, 0L) }
        var baselineSpeedBps = 0L
        var baselineWorkers = targetConcurrency.get()
        var peakSpeedBps = 0L
        var ticksSinceLastScale = 0
        var degradationTicks = 0
        var scaleUpHalted = false
        var triedClimb = false

        while (isActive) {
            delay(PROGRESS_INTERVAL_MS)
            val now = System.currentTimeMillis()
            val currentSessionBytes = sessionBytes.get()
            val deltaBytes = (currentSessionBytes - lastSessionBytes).coerceAtLeast(0L)
            val deltaMs = (now - lastTimeMs).coerceAtLeast(1L)
            val speed = speedTracker.recordAndCompute(now, currentSessionBytes)
            lastSessionBytes = currentSessionBytes
            lastTimeMs = now

            if (deltaBytes > 0L) {
                val estBps = bandwidthEstimator.recordSample(deltaBytes, deltaMs * 1_000_000L)
                hostProfileTracker.recordSample(host, speed.coerceAtLeast(estBps))
            }
            if (speed > peakSpeedBps) {
                peakSpeedBps = speed
            }

            val currentWorkers = targetConcurrency.get()
            val maxAllowed = adaptiveMaxWorkers.get().coerceIn(1, maxWorkers)

            if (now >= throttleCooldownUntilMs.get() && speed > 0L) {
                ticksSinceLastScale++

                val degraded = (currentWorkers > baselineWorkers && baselineSpeedBps > 0L && speed < (baselineSpeedBps * 75L) / 100L) ||
                    (currentWorkers > 2 && peakSpeedBps > 0L && speed < (peakSpeedBps * 45L) / 100L)

                if (degraded) {
                    // Server/network degraded after adding threads or under soft throttling -> scale back down
                    degradationTicks++
                    if (degradationTicks >= 2) {
                        val reduced = targetConcurrency.updateAndGet { cur -> (cur - 1).coerceAtLeast(1) }
                        adaptiveMaxWorkers.updateAndGet { cap -> minOf(cap, reduced) }
                        throttleCooldownUntilMs.set(now + THROTTLE_COOLDOWN_MS)
                        baselineSpeedBps = 0L
                        degradationTicks = 0
                        ticksSinceLastScale = 0
                        scaleUpHalted = true
                    }
                } else {
                    degradationTicks = 0

                    if (ticksSinceLastScale >= SCALE_EVAL_TICKS) {
                        if (baselineSpeedBps == 0L) {
                            baselineSpeedBps = speed
                            baselineWorkers = currentWorkers
                        }

                        val speedClimbed = !triedClimb ||
                            (baselineSpeedBps > 0L && speed >= (baselineSpeedBps * SCALE_CLIMB_NUMERATOR) / SCALE_CLIMB_DENOMINATOR)

                        if (!speedClimbed) {
                            scaleUpHalted = true
                        }

                        if (!scaleUpHalted && currentWorkers < maxAllowed) {
                            chunkMutex.withLock {
                                val hasIdleChunk = chunkList.any { !it.isComplete && !it.active && it.id !in deferredChunkIds }
                                val splitChunk = if (!hasIdleChunk) {
                                    trySplitFastestSegment(chunkList, chunkSpeedsBps, excludedIds = deferredChunkIds)
                                } else {
                                    null
                                }
                                if (hasIdleChunk || splitChunk != null) {
                                    baselineSpeedBps = speed
                                    baselineWorkers = currentWorkers
                                    targetConcurrency.updateAndGet { cur -> (cur + 1).coerceAtMost(maxAllowed) }
                                    wakeParkedWorkersLocked()
                                    ticksSinceLastScale = 0
                                    triedClimb = true
                                }
                            }
                        }
                    }
                }
            }

            val snapshot = chunkMutex.withLock {
                val totalDownloaded = chunkList.sumOf { it.downloadedBytes }
                DownloadProgressSnapshot(
                    downloadedBytes = totalDownloaded,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speed,
                    chunks = chunkList.toList()
                )
            }
            onProgress(snapshot)
        }
    }
}
