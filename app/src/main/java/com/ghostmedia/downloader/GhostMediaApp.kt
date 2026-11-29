package com.ghostmedia.downloader

import android.app.Application
import com.ghostmedia.downloader.data.db.AppDatabase
import com.ghostmedia.downloader.data.settings.SettingsRepository
import com.ghostmedia.downloader.engine.DownloadOrchestrator
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import com.ghostmedia.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.ghostmedia.downloader.engine.protocol.FtpDownloadEngine
import com.ghostmedia.downloader.engine.protocol.HlsDashDownloader
import com.ghostmedia.downloader.engine.protocol.YtDlpEngine
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class GhostMediaApp : Application() {

    lateinit var httpClient: OkHttpClient
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var orchestrator: DownloadOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()

        httpClient = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        val db = AppDatabase.getInstance(this)
        settingsRepository = SettingsRepository(this)
        val segmentedEngine = SegmentedDownloadEngine(httpClient)
        val ftpEngine = FtpDownloadEngine()
        val hlsDashDownloader = HlsDashDownloader(httpClient, segmentedEngine)
        val ytDlpEngine = YtDlpEngine(this, httpClient, segmentedEngine)

        orchestrator = DownloadOrchestrator(
            context = this,
            dao = db.downloadDao(),
            settingsRepository = settingsRepository,
            linkResolver = LinkResolver(httpClient, ytDlpEngine = ytDlpEngine, ftpEngine = ftpEngine),
            downloadEngine = segmentedEngine,
            ffmpegConverter = FfmpegAudioConverter(),
            hlsDashDownloader = hlsDashDownloader,
            ftpEngine = ftpEngine,
            ytDlpEngine = ytDlpEngine
        )
    }
}
