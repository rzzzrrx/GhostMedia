package com.ghostmedia.downloader

import android.app.Application
import com.ghostmedia.downloader.data.db.AppDatabase
import com.ghostmedia.downloader.data.settings.AppSettings
import com.ghostmedia.downloader.data.settings.SettingsRepository
import com.ghostmedia.downloader.engine.DownloadOrchestrator
import com.ghostmedia.downloader.engine.download.SegmentedDownloadEngine
import com.ghostmedia.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.ghostmedia.downloader.engine.network.BrowserHttpProfile
import com.ghostmedia.downloader.engine.network.ProxyAutoDetector
import com.ghostmedia.downloader.engine.network.ProxyClientFactory
import com.ghostmedia.downloader.engine.protocol.FtpDownloadEngine
import com.ghostmedia.downloader.engine.protocol.HlsDashDownloader
import com.ghostmedia.downloader.engine.protocol.YtDlpEngine
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class GhostMediaApp : Application() {

    lateinit var httpClient: OkHttpClient
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var proxyAutoDetector: ProxyAutoDetector
        private set

    lateinit var proxyClientFactory: ProxyClientFactory
        private set

    lateinit var orchestrator: DownloadOrchestrator
        private set

    @Volatile
    private var cachedUserAgent: String = AppSettings.DEFAULT_USER_AGENT
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        settingsRepository = SettingsRepository(this)
        appScope.launch {
            settingsRepository.settings.collect { settings ->
                cachedUserAgent = settings.userAgent
            }
        }

        httpClient = BrowserHttpProfile.createBrowserOkHttpClient(
            connectTimeoutSec = 25L,
            readTimeoutSec = 45L,
            userAgentProvider = { cachedUserAgent }
        )
        proxyAutoDetector = ProxyAutoDetector.forAndroidContext(this)
        proxyClientFactory = ProxyClientFactory(httpClient, proxyAutoDetector)

        val db = AppDatabase.getInstance(this)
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
            ytDlpEngine = ytDlpEngine,
            proxyClientFactory = proxyClientFactory,
            proxyAutoDetector = proxyAutoDetector
        )
    }
}
