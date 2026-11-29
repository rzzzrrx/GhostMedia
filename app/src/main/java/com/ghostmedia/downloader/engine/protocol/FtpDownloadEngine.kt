package com.ghostmedia.downloader.engine.protocol

import com.ghostmedia.downloader.data.model.ChunkSegment
import com.ghostmedia.downloader.data.model.ProxyConfig
import com.ghostmedia.downloader.engine.download.DownloadProgressSnapshot
import com.ghostmedia.downloader.engine.network.ProxySupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

data class FtpTarget(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val remotePath: String,
    val fileName: String
)

/**
 * Lightweight zero-dependency FTP client supporting PASV binary transfers, SIZE probing,
 * and REST offset resume directly into the target file.
 */
class FtpDownloadEngine {

    companion object {
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 30_000
        private val PASV_REGEX = Regex("""\((\d+),(\d+),(\d+),(\d+),(\d+),(\d+)\)""")

        fun parseFtpUrl(url: String): FtpTarget {
            val uri = URI(url.trim())
            if (!uri.scheme.equals("ftp", ignoreCase = true)) {
                throw IOException("Not an FTP URL: $url")
            }
            val host = uri.host ?: throw IOException("Missing FTP host")
            val port = if (uri.port > 0) uri.port else 21
            val userInfo = uri.userInfo
            val username = userInfo?.substringBefore(':')?.ifBlank { "anonymous" } ?: "anonymous"
            val password = if (userInfo != null && userInfo.contains(':')) {
                userInfo.substringAfter(':')
            } else {
                "ghostmedia@local"
            }
            val rawPath = uri.rawPath?.takeIf { it.isNotBlank() } ?: throw IOException("Missing FTP file path")
            val fileName = rawPath.substringAfterLast('/').ifBlank { "ftp_download.bin" }
            return FtpTarget(
                host = host,
                port = port,
                username = username,
                password = password,
                remotePath = rawPath,
                fileName = fileName
            )
        }

        fun parsePasvEndpoint(pasvReply: String): Pair<String, Int>? {
            val match = PASV_REGEX.find(pasvReply) ?: return null
            val ip = "${match.groupValues[1]}.${match.groupValues[2]}.${match.groupValues[3]}.${match.groupValues[4]}"
            val p1 = match.groupValues[5].toInt()
            val p2 = match.groupValues[6].toInt()
            return ip to ((p1 shl 8) or p2)
        }
    }

    suspend fun probeSize(url: String, proxyConfig: ProxyConfig? = null): Long = withContext(Dispatchers.IO) {
        val target = parseFtpUrl(url)
        ProxySupport.openTunneledSocket(
            targetHost = target.host,
            targetPort = target.port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            proxyConfig = proxyConfig
        ).use { ctrl ->
            val reader = BufferedReader(InputStreamReader(ctrl.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(ctrl.getOutputStream()))

            expectCode(reader, 220)
            login(writer, reader, target)
            sendCommand(writer, "TYPE I")
            expectCode(reader, 200)
            sendCommand(writer, "SIZE ${target.remotePath}")
            val sizeReply = readReply(reader)
            sendCommand(writer, "QUIT")
            if (sizeReply.first == 213) {
                sizeReply.second.trim().toLongOrNull() ?: -1L
            } else {
                -1L
            }
        }
    }

    suspend fun download(
        url: String,
        outputFile: File,
        resumeOffset: Long,
        proxyConfig: ProxyConfig? = null,
        onProgress: suspend (DownloadProgressSnapshot) -> Unit
    ) = withContext(Dispatchers.IO) {
        val target = parseFtpUrl(url)
        outputFile.parentFile?.mkdirs()

        ProxySupport.openTunneledSocket(
            targetHost = target.host,
            targetPort = target.port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            proxyConfig = proxyConfig
        ).use { ctrl ->
            val reader = BufferedReader(InputStreamReader(ctrl.getInputStream()))
            val writer = BufferedWriter(OutputStreamWriter(ctrl.getOutputStream()))

            expectCode(reader, 220)
            login(writer, reader, target)
            sendCommand(writer, "TYPE I")
            expectCode(reader, 200)

            sendCommand(writer, "SIZE ${target.remotePath}")
            val sizeReply = readReply(reader)
            val totalBytes = if (sizeReply.first == 213) sizeReply.second.trim().toLongOrNull() ?: -1L else -1L

            sendCommand(writer, "PASV")
            val pasvReply = readReply(reader)
            if (pasvReply.first != 227) {
                throw IOException("FTP PASV failed (${pasvReply.first} ${pasvReply.second})")
            }
            val (dataHost, dataPort) = parsePasvEndpoint(pasvReply.second)
                ?: throw IOException("Could not parse FTP PASV response: ${pasvReply.second}")

            var startOffset = resumeOffset.coerceAtLeast(0L)
            if (startOffset > 0L) {
                sendCommand(writer, "REST $startOffset")
                val restReply = readReply(reader)
                if (restReply.first != 350) {
                    startOffset = 0L
                }
            }

            ProxySupport.openTunneledSocket(
                targetHost = dataHost,
                targetPort = dataPort,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                proxyConfig = proxyConfig
            ).use { dataSock ->

                sendCommand(writer, "RETR ${target.remotePath}")
                val retrReply = readReply(reader)
                if (retrReply.first !in listOf(125, 150)) {
                    throw IOException("FTP RETR failed (${retrReply.first} ${retrReply.second})")
                }

                val buffer = ByteArray(64 * 1024)
                var downloaded = startOffset
                var lastTickMs = System.currentTimeMillis()
                var bytesSinceTick = 0L

                try {
                    RandomAccessFile(outputFile, "rw").use { raf ->
                        if (totalBytes > 0L && raf.length() != totalBytes) {
                            raf.setLength(totalBytes)
                        }
                        raf.seek(startOffset)

                        val inp = dataSock.getInputStream()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = inp.read(buffer)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            downloaded += read
                            bytesSinceTick += read

                            val now = System.currentTimeMillis()
                            val elapsed = now - lastTickMs
                            if (elapsed >= 400L) {
                                val speed = (bytesSinceTick * 1000L) / elapsed.coerceAtLeast(1L)
                                val chunk = if (totalBytes > 0L) {
                                    listOf(ChunkSegment(0, 0L, totalBytes - 1L, downloaded, active = true))
                                } else emptyList()
                                onProgress(DownloadProgressSnapshot(downloaded, totalBytes, speed, chunk))
                                lastTickMs = now
                                bytesSinceTick = 0L
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    runCatching { dataSock.close() }
                    throw ce
                }
            }

            val finalTotal = if (totalBytes > 0L) totalBytes else outputFile.length()
            val finalChunk = if (finalTotal > 0L) {
                listOf(ChunkSegment(0, 0L, finalTotal - 1L, outputFile.length(), active = false))
            } else emptyList()
            onProgress(DownloadProgressSnapshot(outputFile.length(), finalTotal, 0L, finalChunk))
            runCatching { sendCommand(writer, "QUIT") }
        }
    }

    private fun login(writer: BufferedWriter, reader: BufferedReader, target: FtpTarget) {
        sendCommand(writer, "USER ${target.username}")
        val userReply = readReply(reader)
        if (userReply.first == 230) return
        if (userReply.first != 331) {
            throw IOException("FTP USER rejected (${userReply.first} ${userReply.second})")
        }
        sendCommand(writer, "PASS ${target.password}")
        expectCode(reader, 230)
    }

    private fun sendCommand(writer: BufferedWriter, cmd: String) {
        writer.write("$cmd\r\n")
        writer.flush()
    }

    private fun expectCode(reader: BufferedReader, expected: Int) {
        val (code, msg) = readReply(reader)
        if (code != expected) {
            throw IOException("FTP error $code: $msg (expected $expected)")
        }
    }

    private fun readReply(reader: BufferedReader): Pair<Int, String> {
        val firstLine = reader.readLine() ?: throw IOException("FTP server closed control connection")
        val code = firstLine.take(3).toIntOrNull() ?: throw IOException("Malformed FTP reply: $firstLine")
        val sb = StringBuilder(firstLine.drop(4))
        if (firstLine.length >= 4 && firstLine[3] == '-') {
            while (true) {
                val line = reader.readLine() ?: break
                sb.append('\n').append(line)
                if (line.startsWith("$code ")) break
            }
        }
        return code to sb.toString()
    }
}
