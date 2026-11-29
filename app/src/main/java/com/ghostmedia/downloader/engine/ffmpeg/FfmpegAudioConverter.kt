package com.ghostmedia.downloader.engine.ffmpeg

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.ghostmedia.downloader.data.model.AudioConversionRequest
import com.ghostmedia.downloader.data.model.AudioFormat
import com.ghostmedia.downloader.data.model.MediaProbeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume

class FfmpegAudioConverter {

    suspend fun probeMedia(inputPath: String): MediaProbeInfo? = withContext(Dispatchers.IO) {
        val session = FFprobeKit.getMediaInformation(inputPath)
        val info = session.mediaInformation ?: return@withContext null

        val durationMs = ((info.duration?.toDoubleOrNull() ?: 0.0) * 1000.0).toLong()
        val streams = info.streams.orEmpty()
        val videoStream = streams.firstOrNull { it.type == "video" }
        val audioStream = streams.firstOrNull { it.type == "audio" }

        MediaProbeInfo(
            durationMs = durationMs,
            videoCodec = videoStream?.codec,
            audioCodec = audioStream?.codec,
            audioSampleRate = audioStream?.sampleRate?.toIntOrNull(),
            audioChannels = audioStream?.allProperties?.optInt("channels", 0)?.takeIf { it > 0 },
            bitrateBps = info.bitrate?.toLongOrNull()
        )
    }

    suspend fun convertToAudio(
        request: AudioConversionRequest,
        onProgress: (progress: Float, statusText: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val inputFile = File(request.inputPath)
        if (!inputFile.exists() || inputFile.length() == 0L) {
            return@withContext Result.failure(IOException("Input file not found or empty: ${request.inputPath}"))
        }

        // Reuse already-probed metadata when available instead of probing the file twice
        val probe = request.knownProbeInfo ?: probeMedia(request.inputPath)
        if (probe != null && probe.audioCodec == null) {
            return@withContext Result.failure(IOException("Input media contains no audio stream"))
        }

        val resolvedExtension = resolveOutputExtension(request.format, probe?.audioCodec)
        val outputDir = File(request.outputDir).apply { mkdirs() }
        val outputFile = uniqueOutputFile(outputDir, request.outputBaseName, resolvedExtension)

        val args = buildFfmpegArgs(request, outputFile.absolutePath, probe?.audioCodec)
        val durationMs = probe?.durationMs ?: 0L

        onProgress(0.01f, "Starting FFmpeg (${request.format.label})...")

        val session: FFmpegSession = suspendCancellableCoroutine { cont ->
            val runningSession = FFmpegKit.executeWithArgumentsAsync(
                args.toTypedArray(),
                { completedSession ->
                    if (cont.isActive) {
                        cont.resume(completedSession)
                    }
                },
                { /* log callback intentionally quiet; full logs available via session.allLogsAsString */ },
                { statistics ->
                    val timeMs = statistics.time
                    val pct = if (durationMs > 0L) {
                        (timeMs.toFloat() / durationMs.toFloat()).coerceIn(0.01f, 0.99f)
                    } else {
                        0.5f
                    }
                    val speedStr = if (statistics.speed > 0) "%.1fx".format(statistics.speed) else "..."
                    val bitrateStr = if (statistics.bitrate > 0) "${statistics.bitrate.toInt()} kbps" else ""
                    val msg = buildString {
                        append("${(pct * 100).toInt()}%")
                        if (bitrateStr.isNotEmpty()) append(" • $bitrateStr")
                        append(" • $speedStr")
                    }
                    onProgress(pct, msg)
                }
            )
            cont.invokeOnCancellation {
                runningSession.cancel()
            }
        }

        val returnCode = session.returnCode
        if (ReturnCode.isSuccess(returnCode) && outputFile.exists() && outputFile.length() > 0L) {
            if (request.deleteOriginalVideo && outputFile.absolutePath != inputFile.absolutePath) {
                runCatching { inputFile.delete() }
            }
            onProgress(1.0f, "Converted to ${outputFile.name}")
            Result.success(outputFile)
        } else {
            runCatching { if (outputFile.exists()) outputFile.delete() }
            val tailLog = session.allLogsAsString
                ?.lineSequence()
                ?.filter { it.isNotBlank() }
                ?.toList()
                ?.takeLast(4)
                ?.joinToString(" | ")
                ?: "Unknown FFmpeg error (code=${returnCode?.value})"
            Result.failure(IOException("FFmpeg failed: $tailLog"))
        }
    }

    companion object {
        fun resolveOutputExtension(format: AudioFormat, sourceAudioCodec: String?): String {
            if (format != AudioFormat.COPY) return format.extension
            return when (sourceAudioCodec?.lowercase()) {
                "aac" -> "m4a"
                "mp3" -> "mp3"
                "opus" -> "opus"
                "vorbis" -> "ogg"
                "flac" -> "flac"
                else -> "mka"
            }
        }

        fun canStreamCopy(format: AudioFormat, sourceAudioCodec: String?): Boolean {
            if (format == AudioFormat.COPY) return true
            val codec = sourceAudioCodec?.lowercase()?.trim() ?: return false
            return when (format) {
                AudioFormat.M4A -> codec == "aac"
                AudioFormat.MP3 -> codec == "mp3" || codec == "mp3float"
                AudioFormat.OPUS -> codec == "opus"
                AudioFormat.FLAC -> codec == "flac"
                AudioFormat.WAV -> codec == "pcm_s16le"
                AudioFormat.COPY -> true
            }
        }

        fun buildFfmpegArgs(
            request: AudioConversionRequest,
            outputPath: String,
            sourceAudioCodec: String? = null
        ): List<String> {
            val args = mutableListOf(
                "-y",
                "-threads", "0",
                "-i", request.inputPath,
                "-vn",
                "-sn",
                "-dn"
            )

            if (canStreamCopy(request.format, sourceAudioCodec)) {
                args += listOf("-c:a", "copy")
            } else {
                when (request.format) {
                    AudioFormat.MP3 -> {
                        args += listOf("-c:a", "libmp3lame", "-b:a", "${request.bitrateKbps}k", "-id3v2_version", "3")
                    }
                    AudioFormat.M4A -> {
                        args += listOf("-c:a", "aac", "-b:a", "${request.bitrateKbps}k")
                    }
                    AudioFormat.OPUS -> {
                        args += listOf("-c:a", "libopus", "-b:a", "${request.bitrateKbps}k", "-vbr", "on")
                    }
                    AudioFormat.FLAC -> {
                        args += listOf("-c:a", "flac", "-compression_level", "1")
                    }
                    AudioFormat.WAV -> {
                        args += listOf("-c:a", "pcm_s16le")
                    }
                    AudioFormat.COPY -> {
                        args += listOf("-c:a", "copy")
                    }
                }
            }

            args += outputPath
            return args
        }

        private fun uniqueOutputFile(dir: File, baseName: String, ext: String): File {
            val safeBase = baseName.ifBlank { "audio_${System.currentTimeMillis()}" }
            var candidate = File(dir, "$safeBase.$ext")
            var index = 1
            while (candidate.exists()) {
                candidate = File(dir, "${safeBase}_$index.$ext")
                index++
            }
            return candidate
        }
    }
}
