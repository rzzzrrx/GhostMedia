package com.ghostmedia.downloader

import android.app.Application
import android.util.Log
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
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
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

    val ytDlpReady = CompletableDeferred<Unit>()

    @Volatile
    private var cachedUserAgent: String = AppSettings.DEFAULT_USER_AGENT
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()

        appScope.launch {
            try {
                YoutubeDL.getInstance().init(this@GhostMediaApp)
                FFmpeg.getInstance().init(this@GhostMediaApp)
                ytDlpReady.complete(Unit)
                val ver = runCatching { YoutubeDL.getInstance().version(this@GhostMediaApp) }.getOrNull()
                Log.d(YtDlpEngine.LOG_TAG, "Initialized YoutubeDL + FFmpeg (version=${ver ?: "bundled"})")
            } catch (t: Throwable) {
                Log.e(YtDlpEngine.LOG_TAG, "Failed to initialize YoutubeDL / FFmpeg", t)
                ytDlpReady.completeExceptionally(t)
            }
        }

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
        val ytDlpEngine = YtDlpEngine(
            context = this,
            readyDeferred = ytDlpReady
        )

        orchestrator = DownloadOrchestrator(
            context = this,
            dao = db.downloadDao(),
            settingsRepository = settingsRepository,
            linkResolver = LinkResolver(httpClient, ftpEngine = ftpEngine),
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
