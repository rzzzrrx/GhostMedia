package com.vertdl.downloader

import android.app.Application
import android.util.Log
import com.vertdl.downloader.data.db.AppDatabase
import com.vertdl.downloader.data.settings.AppSettings
import com.vertdl.downloader.data.settings.SettingsRepository
import com.vertdl.downloader.engine.DownloadOrchestrator
import com.vertdl.downloader.engine.download.SegmentedDownloadEngine
import com.vertdl.downloader.engine.ffmpeg.FfmpegAudioConverter
import com.vertdl.downloader.engine.network.BrowserHttpProfile
import com.vertdl.downloader.engine.network.ProxyAutoDetector
import com.vertdl.downloader.engine.network.ProxyClientFactory
import com.vertdl.downloader.engine.protocol.FtpDownloadEngine
import com.vertdl.downloader.engine.protocol.HlsDashDownloader
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class VertDlApp : Application() {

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

    private val ytDlpInitMutex = Mutex()
    @Volatile
    private var ytDlpInitialized = false

    @Volatile
    private var cachedUserAgent: String = AppSettings.DEFAULT_USER_AGENT
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun ensureYtDlpReady() {
        if (ytDlpInitialized) return
        ytDlpInitMutex.withLock {
            if (ytDlpInitialized) return
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(this@VertDlApp)
                FFmpeg.getInstance().init(this@VertDlApp)
            }
            ytDlpInitialized = true
            val ver = runCatching { YoutubeDL.getInstance().version(this@VertDlApp) }.getOrNull()
            Log.d(
                YtDlpEngine.LOG_TAG,
                "Initialized YoutubeDL + FFmpeg (version=${ver ?: "bundled"})"
            )
        }
    }

    override fun onCreate() {
        super.onCreate()

        appScope.launch {
            runCatching { ensureYtDlpReady() }.onFailure { t ->
                Log.e(YtDlpEngine.LOG_TAG, "Initial YoutubeDL / FFmpeg init failed; will retry on demand", t)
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
            readyInitializer = ::ensureYtDlpReady,
            httpClient = httpClient,
            segmentedEngine = segmentedEngine,
            cookieProvider = { url -> YtDlpEngine.collectWebViewCookiesForUrl(url) }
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
