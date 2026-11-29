package com.ghostmedia.downloader

import android.app.Application
import com.ghostmedia.downloader.data.db.AppDatabase
import com.ghostmedia.downloader.data.settings.SettingsRepository
import com.ghostmedia.downloader.engine.DownloadOrchestrator
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import com.ghostmedia.downloader.engine.ffmpeg.FfmpegAudioConverter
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
        orchestrator = DownloadOrchestrator(
            context = this,
            dao = db.downloadDao(),
            settingsRepository = settingsRepository,
            linkResolver = LinkResolver(httpClient),
            downloadEngine = SegmentedDownloadEngine(httpClient),
            ffmpegConverter = FfmpegAudioConverter()
        )
    }
}
