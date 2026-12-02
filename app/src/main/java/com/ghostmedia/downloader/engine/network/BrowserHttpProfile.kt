package com.ghostmedia.downloader.engine.network

import com.ghostmedia.downloader.data.model.ProxyConfig
import com.ghostmedia.downloader.data.settings.AppSettings
import okhttp3.CipherSuite
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.TlsVersion
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Pure OkHttp + JSSE browser TLS & HTTP profile emulation (Chrome 131 on Android).
 *
 * Emulates Chrome's TLS 1.3/1.2 cipher suite selection & ordering, ALPN (`h2`, `http/1.1`),
 * and standard Chrome mobile headers without modifying explicit caller headers or interfering
 * with OkHttp's transparent gzip decoding.
 */
object BrowserHttpProfile {

    val CHROME_PROTOCOLS: List<String> = listOf("TLSv1.3", "TLSv1.2")

    val CHROME_ALPN_PROTOCOLS: List<String> = listOf("h2", "http/1.1")

    /**
     * Chrome/BoringSSL cipher suite preference order across TLS 1.3 and TLS 1.2.
     */
    val CHROME_CIPHER_SUITES: List<CipherSuite> = listOf(
        // TLS 1.3
        CipherSuite.TLS_AES_128_GCM_SHA256,
        CipherSuite.TLS_AES_256_GCM_SHA384,
        CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
        // TLS 1.2 ECDHE
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
        // TLS 1.2 RSA fallback
        CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_RSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA
    )

    val CHROME_CIPHER_NAMES: List<String> = CHROME_CIPHER_SUITES.map { it.javaName }

    fun buildChromeConnectionSpec(): ConnectionSpec {
        return ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
            .cipherSuites(*CHROME_CIPHER_SUITES.toTypedArray())
            .build()
    }

    fun systemDefaultTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val managers = tmf.trustManagers
        return managers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("No default X509TrustManager found")
    }

    fun createBrowserOkHttpClient(
        connectTimeoutSec: Long = 25L,
        readTimeoutSec: Long = 45L,
        proxyConfig: ProxyConfig? = null,
        userAgentProvider: () -> String = { AppSettings.DEFAULT_USER_AGENT }
    ): OkHttpClient {
        val trustManager = systemDefaultTrustManager()
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }
        val socketFactory = BrowserTlsSocketFactory(sslContext.socketFactory)
        val chromeSpec = buildChromeConnectionSpec()
        val dispatcher = Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 32
        }

        val builder = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionSpecs(listOf(chromeSpec, ConnectionSpec.CLEARTEXT))
            .sslSocketFactory(socketFactory, trustManager)
            .addInterceptor(BrowserHeaderInterceptor(userAgentProvider))

        if (proxyConfig != null) {
            ProxySupport.applyProxyToOkHttpBuilder(
                builder = builder,
                proxyConfig = proxyConfig,
                proxyTrustManager = trustManager,
                proxySslSocketFactory = socketFactory
            )
        }
        return builder.build()
    }
}

/**
 * Wraps an [SSLSocketFactory] to enforce Chrome's TLS protocol versions, exact cipher suite
 * ordering, and ALPN protocol list (`h2`, `http/1.1`) on every created [SSLSocket].
 */
class BrowserTlsSocketFactory(
    private val delegate: SSLSocketFactory
) : SSLSocketFactory() {

    override fun getDefaultCipherSuites(): Array<String> =
        orderSupportedCiphers(delegate.defaultCipherSuites)

    override fun getSupportedCipherSuites(): Array<String> =
        orderSupportedCiphers(delegate.supportedCipherSuites)

    override fun createSocket(): Socket = configure(delegate.createSocket())

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        configure(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        configure(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        configure(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int
    ): Socket = configure(delegate.createSocket(address, port, localAddress, localPort))

    internal fun configure(socket: Socket): Socket {
        if (socket is SSLSocket) {
            val orderedProtocols = BrowserHttpProfile.CHROME_PROTOCOLS
                .filter { it in socket.supportedProtocols }
            if (orderedProtocols.isNotEmpty()) {
                socket.enabledProtocols = orderedProtocols.toTypedArray()
            }

            val orderedCiphers = orderSupportedCiphers(socket.supportedCipherSuites)
            if (orderedCiphers.isNotEmpty()) {
                socket.enabledCipherSuites = orderedCiphers
            }

            // Configure ALPN ("h2", "http/1.1") via reflection so it works on JVM 17 and Android API 26-35
            // without triggering Android Lint NewApi errors on minSdk 26.
            runCatching {
                val params = socket.sslParameters
                val setter = params.javaClass.getMethod("setApplicationProtocols", Array<String>::class.java)
                setter.invoke(params, BrowserHttpProfile.CHROME_ALPN_PROTOCOLS.toTypedArray())
                socket.sslParameters = params
            }
        }
        return socket
    }

    companion object {
        fun orderSupportedCiphers(supported: Array<String>): Array<String> {
            val supportedSet = supported.toHashSet()
            val preferred = BrowserHttpProfile.CHROME_CIPHER_NAMES.filter { it in supportedSet }
            return if (preferred.isNotEmpty()) preferred.toTypedArray() else supported
        }
    }
}

/**
 * Adds standard Chrome Mobile HTTP headers if not already supplied by the caller.
 * Deliberately leaves `Accept-Encoding` unset so OkHttp retains transparent gzip handling.
 */
class BrowserHeaderInterceptor(
    private val userAgentProvider: () -> String = { AppSettings.DEFAULT_USER_AGENT }
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val builder = original.newBuilder()

        if (original.header("User-Agent") == null) {
            builder.header("User-Agent", userAgentProvider())
        }
        if (original.header("Accept") == null) {
            builder.header(
                "Accept",
                if (original.header("Range") != null) {
                    "*/*"
                } else {
                    "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
                }
            )
        }
        if (original.header("Accept-Language") == null) {
            builder.header("Accept-Language", "en-US,en;q=0.9")
        }
        if (original.header("Sec-CH-UA") == null) {
            builder.header(
                "Sec-CH-UA",
                "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\""
            )
        }
        if (original.header("Sec-CH-UA-Mobile") == null) {
            builder.header("Sec-CH-UA-Mobile", "?1")
        }
        if (original.header("Sec-CH-UA-Platform") == null) {
            builder.header("Sec-CH-UA-Platform", "\"Android\"")
        }
        if (original.header("Sec-Fetch-Dest") == null) {
            builder.header("Sec-Fetch-Dest", "empty")
        }
        if (original.header("Sec-Fetch-Mode") == null) {
            builder.header("Sec-Fetch-Mode", "cors")
        }
        if (original.header("Sec-Fetch-Site") == null) {
            builder.header("Sec-Fetch-Site", "cross-site")
        }

        return chain.proceed(builder.build())
    }
}
