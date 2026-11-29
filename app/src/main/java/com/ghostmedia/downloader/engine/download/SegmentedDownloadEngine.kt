package com.ghostmedia.downloader.engine.download

import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.engine.resolver.MegaCrypto
import com.ghostmedia.downloader.engine.resolver.hexToBytes
import kotlinx.coroutines.CancellationException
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

data class DownloadProgressSnapshot(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val chunks: List<ChunkSegment>
)

/**
 * IDM / Ghost-Downloader-3 inspired zero-merge multi-connection segmented downloader:
 * - Pre-allocates a single target file (`RandomAccessFile.setLength`).
 * - Multiple worker coroutines write directly to their byte offsets (zero post-download merge).
 * - Dynamic work-stealing splits the largest remaining active chunk when a worker finishes early.
 * - Optional streaming AES-128-CTR decryption at arbitrary chunk offsets for Mega.nz files.
 */
class SegmentedDownloadEngine(
    private val httpClient: OkHttpClient
) {
    companion object {
        const val MIN_SPLIT_BYTES = 512L * 1024L      // 512 KB minimum file size for splitting
        const val MIN_STEAL_BYTES = 512L * 1024L      // 512 KB minimum remaining to steal half
        const val BLOCK_ALIGN_BYTES = 4096L           // 4 KB aligned (also multiple of 16 for AES-CTR)
        const val BUFFER_SIZE = 64 * 1024             // 64 KB socket read buffer
        private const val PROGRESS_INTERVAL_MS = 400L

        /**
         * Creates initial byte-range segments aligned to [BLOCK_ALIGN_BYTES] for clean disk I/O
         * and AES-CTR block boundaries.
         */
        fun createInitialChunks(totalBytes: Long, requestedThreads: Int): List<ChunkSegment> {
            if (totalBytes <= 0L) return emptyList()
            val threads = requestedThreads.coerceIn(1, 16)
            if (threads == 1 || totalBytes < MIN_SPLIT_BYTES) {
                return listOf(ChunkSegment(id = 0, startByte = 0L, endByte = totalBytes - 1L))
            }

            val rawChunkSize = totalBytes / threads
            val alignedChunkSize = ((rawChunkSize / BLOCK_ALIGN_BYTES).coerceAtLeast(1L)) * BLOCK_ALIGN_BYTES

            val chunks = mutableListOf<ChunkSegment>()
            var start = 0L
            var id = 0
            while (start < totalBytes && id < threads) {
                val end = if (id == threads - 1) {
                    totalBytes - 1L
                } else {
                    (start + alignedChunkSize - 1L).coerceAtMost(totalBytes - 1L)
                }
                chunks += ChunkSegment(id = id, startByte = start, endByte = end)
                start = end + 1L
                id++
            }
            return chunks
        }

        /**
         * Attempts to split the largest incomplete chunk in [chunks] in half so a free worker can
         * help finish it (work-stealing, eliminating the IDM "99% slow tail" problem).
         * Returns the newly created stolen [ChunkSegment], or null if no chunk is large enough.
         */
        fun tryStealChunk(chunks: MutableList<ChunkSegment>): ChunkSegment? {
            val victimIdx = chunks.indices
                .filter { !chunks[it].isComplete && chunks[it].remainingBytes >= MIN_STEAL_BYTES }
                .maxByOrNull { chunks[it].remainingBytes }
                ?: return null

            val victim = chunks[victimIdx]
            val half = victim.remainingBytes / 2L
            val rawMid = victim.currentOffset + half
            val alignedMid = ((rawMid + BLOCK_ALIGN_BYTES - 1L) / BLOCK_ALIGN_BYTES) * BLOCK_ALIGN_BYTES
            if (alignedMid <= victim.currentOffset || alignedMid > victim.endByte - 16L) {
                return null
            }

            val newId = (chunks.maxOfOrNull { it.id } ?: 0) + 1
            val stolen = ChunkSegment(
                id = newId,
                startByte = alignedMid,
                endByte = victim.endByte,
                currentOffset = alignedMid,
                active = true
            )
            chunks[victimIdx] = victim.copy(endByte = alignedMid - 1L)
            chunks.add(stolen)
            return stolen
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
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = coroutineScope {
        outputFile.parentFile?.mkdirs()

        val megaKey = megaKeyHex?.hexToBytes()
        val megaNonce = megaNonceHex?.hexToBytes()

        if (!supportsRange || totalBytes <= 0L) {
            downloadSingleStream(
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

        val chunkList = (if (existingChunks.isNotEmpty() && existingChunks.sumOf { it.totalLength } == totalBytes) {
            existingChunks.map { it.copy(active = false) }
        } else {
            createInitialChunks(totalBytes, threadCount)
        }).toMutableList()

        val chunkMutex = Mutex()
        val sessionBytes = AtomicLong(0L)
        val effectiveWorkers = threadCount.coerceIn(1, 16)
        val perWorkerLimitBps = if (speedLimitKbPerSec > 0) {
            (speedLimitKbPerSec * 1024L) / effectiveWorkers
        } else {
            0L
        }

        val monitorJob: Job = launchProgressMonitor(
            totalBytes = totalBytes,
            chunkMutex = chunkMutex,
            chunkList = chunkList,
            sessionBytes = sessionBytes,
            onProgress = onProgress
        )

        try {
            val workerJobs = (0 until effectiveWorkers).map {
                launch(Dispatchers.IO) {
                    runWorkerLoop(
                        directUrl = directUrl,
                        headers = headers,
                        outputFile = outputFile,
                        chunkMutex = chunkMutex,
                        chunkList = chunkList,
                        sessionBytes = sessionBytes,
                        megaKey = megaKey,
                        megaNonce = megaNonce,
                        perWorkerLimitBps = perWorkerLimitBps
                    )
                }
            }
            workerJobs.forEach { it.join() }

            // Emit final 100% snapshot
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
        } finally {
            monitorJob.cancel()
        }
    }

    private suspend fun runWorkerLoop(
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        sessionBytes: AtomicLong,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        perWorkerLimitBps: Long
    ) {
        while (true) {
            val assigned = chunkMutex.withLock {
                val idleIndex = chunkList.indexOfFirst { !it.isComplete && !it.active }
                if (idleIndex >= 0) {
                    val c = chunkList[idleIndex].copy(active = true)
                    chunkList[idleIndex] = c
                    c
                } else {
                    tryStealChunk(chunkList)
                }
            } ?: break

            try {
                var attempt = 0
                val maxRetries = 3
                while (true) {
                    try {
                        val currentState = chunkMutex.withLock {
                            chunkList.firstOrNull { it.id == assigned.id } ?: assigned
                        }
                        if (currentState.isComplete) break
                        downloadChunk(
                            directUrl = directUrl,
                            headers = headers,
                            outputFile = outputFile,
                            initialChunk = currentState,
                            chunkMutex = chunkMutex,
                            chunkList = chunkList,
                            sessionBytes = sessionBytes,
                            megaKey = megaKey,
                            megaNonce = megaNonce,
                            perWorkerLimitBps = perWorkerLimitBps
                        )
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ioe: IOException) {
                        attempt++
                        if (attempt > maxRetries) throw ioe
                        delay(800L * attempt)
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    chunkMutex.withLock {
                        val idx = chunkList.indexOfFirst { it.id == assigned.id }
                        if (idx >= 0) {
                            chunkList[idx] = chunkList[idx].copy(active = false)
                        }
                    }
                }
            }
        }
    }

    private suspend fun downloadChunk(
        directUrl: String,
        headers: Map<String, String>,
        outputFile: File,
        initialChunk: ChunkSegment,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        sessionBytes: AtomicLong,
        megaKey: ByteArray?,
        megaNonce: ByteArray?,
        perWorkerLimitBps: Long
    ) {
        var cursor = initialChunk.currentOffset
        val req = Request.Builder()
            .url(directUrl)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=$cursor-${initialChunk.endByte}")
            .get()
            .build()

        val call = httpClient.newCall(req)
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
                if (!resp.isSuccessful && resp.code != 206) {
                    throw IOException("HTTP ${resp.code} on chunk ${initialChunk.id}")
                }
                val stream = resp.body?.byteStream()
                    ?: throw IOException("Empty body on chunk ${initialChunk.id}")

                val buffer = ByteArray(BUFFER_SIZE)
                var windowStartNs = System.nanoTime()
                var windowBytes = 0L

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

                        decryptor?.decryptInPlace(buffer, read)
                        raf.write(buffer, 0, read)
                        cursor += read
                        sessionBytes.addAndGet(read.toLong())

                        chunkMutex.withLock {
                            val idx = chunkList.indexOfFirst { it.id == initialChunk.id }
                            if (idx >= 0) {
                                chunkList[idx] = chunkList[idx].copy(currentOffset = cursor)
                            }
                        }

                        if (perWorkerLimitBps > 0L) {
                            windowBytes += read
                            val elapsedMs = (System.nanoTime() - windowStartNs) / 1_000_000L
                            val expectedMs = (windowBytes * 1000L) / perWorkerLimitBps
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
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } finally {
            cancelHook?.dispose()
        }
    }

    private suspend fun downloadSingleStream(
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

        val call = httpClient.newCall(req)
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
                    throw IOException("HTTP ${resp.code} while downloading")
                }
                val total = knownTotalBytes.takeIf { it > 0L }
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L
                val stream = resp.body?.byteStream() ?: throw IOException("Empty response body")

                val buffer = ByteArray(BUFFER_SIZE)
                var downloaded = 0L
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L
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
                            val speed = (bytesSinceTick * 1000L) / elapsed.coerceAtLeast(1L)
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

    private fun CoroutineScope.launchProgressMonitor(
        totalBytes: Long,
        chunkMutex: Mutex,
        chunkList: MutableList<ChunkSegment>,
        sessionBytes: AtomicLong,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ): Job = launch(Dispatchers.Default) {
        var lastSessionBytes = 0L
        var lastTimeMs = System.currentTimeMillis()

        while (isActive) {
            delay(PROGRESS_INTERVAL_MS)
            val now = System.currentTimeMillis()
            val currentSessionBytes = sessionBytes.get()
            val deltaBytes = (currentSessionBytes - lastSessionBytes).coerceAtLeast(0L)
            val deltaMs = (now - lastTimeMs).coerceAtLeast(1L)
            val speed = (deltaBytes * 1000L) / deltaMs
            lastSessionBytes = currentSessionBytes
            lastTimeMs = now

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
