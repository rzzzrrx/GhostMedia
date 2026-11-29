package com.ghostmedia.downloader.engine.network

import android.content.Context
import android.net.ConnectivityManager
import com.ghostmedia.downloader.data.model.ProxyConfig
import com.ghostmedia.downloader.data.model.ProxyType
import com.ghostmedia.downloader.data.model.TaskProxyMode
import com.ghostmedia.downloader.data.settings.AppSettings
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.channels.SocketChannel
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

data class ProxyDetectionResult(
    val config: ProxyConfig,
    val source: String
)

object ProxyUriParser {

    /**
     * Parses proxy strings such as:
     * - `socks5://user:pass@127.0.0.1:1080`
     * - `https://proxy.example.com:8443`
     * - `http://127.0.0.1:8080`
     * - `127.0.0.1:7890` or `[::1]:1080` (uses [defaultType])
     */
    fun parseProxyString(raw: String, defaultType: ProxyType = ProxyType.HTTP): ProxyConfig? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val withScheme = if (trimmed.contains("://")) {
            trimmed
        } else {
            val scheme = when (defaultType) {
                ProxyType.SOCKS5 -> "socks5"
                ProxyType.HTTPS -> "https"
                else -> "http"
            }
            "$scheme://$trimmed"
        }

        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        val type = when (scheme) {
            "socks", "socks5", "socks5h", "socks4", "socks4a" -> ProxyType.SOCKS5
            "https" -> ProxyType.HTTPS
            "http" -> ProxyType.HTTP
            else -> return null
        }

        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.trim().orEmpty()
        val port = uri.port
        if (host.isBlank() || port !in 1..65535) return null

        val userInfo = uri.rawUserInfo
        val (username, password) = if (!userInfo.isNullOrEmpty()) {
            val sep = userInfo.indexOf(':')
            if (sep >= 0) {
                decodeComponent(userInfo.substring(0, sep)) to decodeComponent(userInfo.substring(sep + 1))
            } else {
                decodeComponent(userInfo) to ""
            }
        } else {
            "" to ""
        }

        return ProxyConfig(
            type = type,
            host = host,
            port = port,
            username = username,
            password = password
        )
    }

    private fun decodeComponent(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}

/**
 * Resolves system, environment, and local loopback proxies (SOCKS5 / HTTP / HTTPS).
 */
class ProxyAutoDetector(
    private val systemPropertyGetter: (String) -> String? = System::getProperty,
    private val envGetter: (String) -> String? = System::getenv,
    private val androidSystemProxyProvider: (() -> ProxyConfig?)? = null,
    private val localProbePorts: List<Pair<Int, ProxyType>> = DEFAULT_LOCAL_PORTS,
    private val portProber: (String, Int, ProxyType) -> ProxyType? = ::probeLocalProxyProtocol
) {
    fun detect(probeLocalhost: Boolean = true): ProxyDetectionResult {
        androidSystemProxyProvider?.invoke()?.takeIf { it.isExplicitProxy }?.let { cfg ->
            return ProxyDetectionResult(cfg, "Android System Proxy (${cfg.toDisplayLabel()})")
        }

        detectFromSystemProperties()?.let { (cfg, source) ->
            return ProxyDetectionResult(cfg, source)
        }

        detectFromEnvironment()?.let { (cfg, source) ->
            return ProxyDetectionResult(cfg, source)
        }

        if (probeLocalhost) {
            for ((port, hint) in localProbePorts) {
                val detectedType = portProber("127.0.0.1", port, hint)
                if (detectedType != null) {
                    val cfg = ProxyConfig(type = detectedType, host = "127.0.0.1", port = port)
                    return ProxyDetectionResult(cfg, "Localhost Probe (${cfg.toDisplayLabel()})")
                }
            }
        }

        return ProxyDetectionResult(ProxyConfig(type = ProxyType.NONE), "Direct (No active proxy detected)")
    }

    fun resolveEffectiveProxy(
        globalProxy: ProxyConfig,
        taskMode: TaskProxyMode = TaskProxyMode.USE_GLOBAL,
        taskCustomProxy: ProxyConfig? = null,
        probeLocalhostOnAuto: Boolean = true
    ): ProxyConfig {
        val selected = when (taskMode) {
            TaskProxyMode.DIRECT -> return ProxyConfig(type = ProxyType.NONE)
            TaskProxyMode.CUSTOM -> taskCustomProxy ?: ProxyConfig(type = ProxyType.NONE)
            TaskProxyMode.USE_GLOBAL -> globalProxy
        }
        return when {
            selected.type == ProxyType.AUTO -> detect(probeLocalhost = probeLocalhostOnAuto).config
            selected.isExplicitProxy -> selected
            else -> ProxyConfig(type = ProxyType.NONE)
        }
    }

    private fun detectFromSystemProperties(): Pair<ProxyConfig, String>? {
        val socksHost = systemPropertyGetter("socksProxyHost")?.trim().orEmpty()
        if (socksHost.isNotEmpty()) {
            val port = systemPropertyGetter("socksProxyPort")?.trim()?.toIntOrNull() ?: 1080
            if (port in 1..65535) {
                val user = systemPropertyGetter("java.net.socks.username").orEmpty()
                val pass = systemPropertyGetter("java.net.socks.password").orEmpty()
                return ProxyConfig(ProxyType.SOCKS5, socksHost, port, user, pass) to "JVM Property (socksProxyHost)"
            }
        }

        val httpsHost = systemPropertyGetter("https.proxyHost")?.trim().orEmpty()
        if (httpsHost.isNotEmpty()) {
            val port = systemPropertyGetter("https.proxyPort")?.trim()?.toIntOrNull() ?: 8080
            if (port in 1..65535) {
                return ProxyConfig(ProxyType.HTTP, httpsHost, port) to "JVM Property (https.proxyHost)"
            }
        }

        val httpHost = systemPropertyGetter("http.proxyHost")?.trim().orEmpty()
        if (httpHost.isNotEmpty()) {
            val port = systemPropertyGetter("http.proxyPort")?.trim()?.toIntOrNull() ?: 8080
            if (port in 1..65535) {
                return ProxyConfig(ProxyType.HTTP, httpHost, port) to "JVM Property (http.proxyHost)"
            }
        }

        return null
    }

    private fun detectFromEnvironment(): Pair<ProxyConfig, String>? {
        val keys = listOf(
            "ALL_PROXY", "all_proxy",
            "SOCKS5_PROXY", "socks5_proxy",
            "SOCKS_PROXY", "socks_proxy",
            "HTTPS_PROXY", "https_proxy",
            "HTTP_PROXY", "http_proxy"
        )
        for (key in keys) {
            val raw = envGetter(key)?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val defaultType = if (key.contains("socks", ignoreCase = true)) ProxyType.SOCKS5 else ProxyType.HTTP
            val parsed = ProxyUriParser.parseProxyString(raw, defaultType = defaultType)
            if (parsed != null && parsed.isExplicitProxy) {
                return parsed to "Env ($key)"
            }
        }
        return null
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 160

        val DEFAULT_LOCAL_PORTS: List<Pair<Int, ProxyType>> = listOf(
            10808 to ProxyType.SOCKS5, // v2rayNG SOCKS5
            10809 to ProxyType.HTTP,   // v2rayNG HTTP
            7890 to ProxyType.HTTP,    // Clash / Mihomo mixed
            7891 to ProxyType.SOCKS5,  // Clash SOCKS5
            1080 to ProxyType.SOCKS5,  // Standard SOCKS5
            9050 to ProxyType.SOCKS5,  // Tor / Orbot SOCKS5
            8118 to ProxyType.HTTP,    // Privoxy / Orbot HTTP
            8080 to ProxyType.HTTP,    // Standard HTTP proxy
            8888 to ProxyType.HTTP     // Local debugging / HTTP proxy
        )

        fun forAndroidContext(context: Context): ProxyAutoDetector {
            val appCtx = context.applicationContext
            return ProxyAutoDetector(
                androidSystemProxyProvider = { readAndroidSystemProxy(appCtx) }
            )
        }

        fun readAndroidSystemProxy(context: Context): ProxyConfig? {
            return runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return null
                val info = cm.defaultProxy ?: return null
                val host = info.host?.trim().orEmpty()
                val port = info.port
                if (host.isNotBlank() && port in 1..65535) {
                    ProxyConfig(type = ProxyType.HTTP, host = host, port = port)
                } else {
                    null
                }
            }.getOrNull()
        }

        /**
         * Probes [host]:[port] to verify a local proxy listener is active and identify its protocol
         * (SOCKS5 greeting `0x05 0x01 0x00` vs HTTP `OPTIONS/CONNECT` vs TLS/HTTPS proxy).
         */
        fun probeLocalProxyProtocol(host: String, port: Int, hint: ProxyType = ProxyType.SOCKS5): ProxyType? {
            // 1. Check TCP reachability + SOCKS5 greeting
            val socksMatched = runCatching {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
                    sock.soTimeout = PROBE_TIMEOUT_MS
                    val out = sock.getOutputStream()
                    out.write(byteArrayOf(0x05, 0x01, 0x00))
                    out.flush()
                    val inp = sock.getInputStream()
                    val b0 = inp.read()
                    val b1 = inp.read()
                    b0 == 0x05 && b1 != -1
                }
            }.getOrDefault(false)
            if (socksMatched) return ProxyType.SOCKS5

            // 2. Check plaintext HTTP proxy
            val httpMatched = runCatching {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
                    sock.soTimeout = PROBE_TIMEOUT_MS
                    val out = sock.getOutputStream()
                    out.write("OPTIONS http://localhost/ HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    val buf = ByteArray(16)
                    val read = sock.getInputStream().read(buf)
                    read > 5 && String(buf, 0, read, Charsets.US_ASCII).startsWith("HTTP/")
                }
            }.getOrDefault(false)
            if (httpMatched) return ProxyType.HTTP

            // 3. Check HTTPS proxy if hinted
            if (hint == ProxyType.HTTPS) {
                val httpsMatched = runCatching {
                    val factory = SSLContext.getDefault().socketFactory
                    Socket().use { raw ->
                        raw.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
                        raw.soTimeout = PROBE_TIMEOUT_MS
                        (factory.createSocket(raw, host, port, true) as SSLSocket).use { ssl ->
                            ssl.startHandshake()
                            true
                        }
                    }
                }.getOrDefault(false)
                if (httpsMatched) return ProxyType.HTTPS
            }

            return null
        }
    }
}

/**
 * Prevents local DNS resolution when tunneling through SOCKS5 so the proxy resolves target hostnames
 * remotely (SOCKS5 ATYP = 0x03).
 */
internal object ProxyPassThroughDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val ipv4 = ProxySocketUtils.parseIpv4OrNull(hostname)
        val addrBytes = ipv4 ?: byteArrayOf(0, 0, 0, 0)
        return listOf(InetAddress.getByAddress(hostname, addrBytes))
    }
}

internal object ProxySocketUtils {
    fun parseIpv4OrNull(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val num = parts[i].toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    fun readExact(inp: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = inp.read(buf, offset, count - offset)
            if (n < 0) throw IOException("Unexpected EOF during proxy handshake")
            offset += n
        }
        return buf
    }
}

/**
 * Pure-Kotlin RFC 1928 / RFC 1929 SOCKS5 [SocketFactory] supporting optional per-task credentials
 * and remote domain name resolution (`ATYP = 0x03`) without mutating global `Authenticator`.
 */
class Socks5SocketFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String = "",
    private val password: String = ""
) : SocketFactory() {

    override fun createSocket(): Socket =
        Socks5Socket(proxyHost, proxyPort, username, password)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress.createUnresolved(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress.createUnresolved(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

internal open class DelegatingSocket(
    protected val delegate: Socket = Socket()
) : Socket() {
    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)
    override fun close() = delegate.close()
    override fun getChannel(): SocketChannel? = delegate.channel
    override fun getInetAddress(): InetAddress? = delegate.inetAddress
    override fun getInputStream(): InputStream = delegate.getInputStream()
    override fun getKeepAlive(): Boolean = delegate.keepAlive
    override fun getLocalAddress(): InetAddress = delegate.localAddress
    override fun getLocalPort(): Int = delegate.localPort
    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress
    override fun getOOBInline(): Boolean = delegate.oobInline
    override fun getOutputStream(): OutputStream = delegate.getOutputStream()
    override fun getPort(): Int = delegate.port
    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress
    override fun getReuseAddress(): Boolean = delegate.reuseAddress
    override fun getSendBufferSize(): Int = delegate.sendBufferSize
    override fun getSoLinger(): Int = delegate.soLinger
    override fun getSoTimeout(): Int = delegate.soTimeout
    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
    override fun getTrafficClass(): Int = delegate.trafficClass
    override fun isBound(): Boolean = delegate.isBound
    override fun isClosed(): Boolean = delegate.isClosed
    override fun isConnected(): Boolean = delegate.isConnected
    override fun isInputShutdown(): Boolean = delegate.isInputShutdown
    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
    override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)
    override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
    override fun setOOBInline(on: Boolean) { delegate.oobInline = on }
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        delegate.setPerformancePreferences(connectionTime, latency, bandwidth)
    override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
    override fun setReuseAddress(on: Boolean) { delegate.reuseAddress = on }
    override fun setSendBufferSize(size: Int) { delegate.sendBufferSize = size }
    override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)
    override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
    override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
    override fun setTrafficClass(tc: Int) { delegate.trafficClass = tc }
    override fun shutdownInput() = delegate.shutdownInput()
    override fun shutdownOutput() = delegate.shutdownOutput()
    override fun toString(): String = "DelegatingSocket($delegate)"
}

internal class Socks5Socket(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String,
    private val password: String
) : DelegatingSocket(Socket()) {

    private var remoteAddr: InetSocketAddress? = null

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as? InetSocketAddress
            ?: throw IOException("Unsupported SocketAddress for SOCKS5: $endpoint")
        remoteAddr = target
        val targetHost = target.hostString?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing target host for SOCKS5 connection")
        val targetPort = target.port

        val savedTimeout = delegate.soTimeout
        delegate.connect(InetSocketAddress(proxyHost, proxyPort), timeout)
        delegate.soTimeout = if (timeout > 0) timeout else 20_000

        try {
            performSocks5Handshake(
                inp = delegate.getInputStream(),
                out = delegate.getOutputStream(),
                targetHost = targetHost,
                targetPort = targetPort,
                username = username,
                password = password
            )
        } catch (e: Exception) {
            runCatching { delegate.close() }
            if (e is IOException) throw e
            throw IOException("SOCKS5 handshake failed: ${e.message}", e)
        } finally {
            runCatching { delegate.soTimeout = savedTimeout }
        }
    }

    override fun getInetAddress(): InetAddress? = remoteAddr?.address ?: super.getInetAddress()
    override fun getPort(): Int = remoteAddr?.port ?: super.getPort()
    override fun getRemoteSocketAddress(): SocketAddress? = remoteAddr ?: super.getRemoteSocketAddress()

    companion object {
        fun performSocks5Handshake(
            inp: InputStream,
            out: OutputStream,
            targetHost: String,
            targetPort: Int,
            username: String = "",
            password: String = ""
        ) {
            val hasAuth = username.isNotEmpty() || password.isNotEmpty()
            val methods = if (hasAuth) {
                byteArrayOf(0x05, 0x02, 0x00, 0x02)
            } else {
                byteArrayOf(0x05, 0x01, 0x00)
            }
            out.write(methods)
            out.flush()

            val greetingReply = ProxySocketUtils.readExact(inp, 2)
            if (greetingReply[0].toInt() != 0x05) {
                throw IOException("Invalid SOCKS version in reply: ${greetingReply[0].toInt() and 0xFF}")
            }
            val selectedMethod = greetingReply[1].toInt() and 0xFF
            when (selectedMethod) {
                0x00 -> Unit
                0x02 -> {
                    if (!hasAuth) throw IOException("SOCKS5 proxy requires authentication")
                    val uBytes = username.toByteArray(Charsets.UTF_8)
                    val pBytes = password.toByteArray(Charsets.UTF_8)
                    if (uBytes.size > 255 || pBytes.size > 255) {
                        throw IOException("SOCKS5 username/password exceeds 255 bytes")
                    }
                    val authPacket = ByteArray(3 + uBytes.size + pBytes.size)
                    authPacket[0] = 0x01
                    authPacket[1] = uBytes.size.toByte()
                    System.arraycopy(uBytes, 0, authPacket, 2, uBytes.size)
                    authPacket[2 + uBytes.size] = pBytes.size.toByte()
                    System.arraycopy(pBytes, 0, authPacket, 3 + uBytes.size, pBytes.size)
                    out.write(authPacket)
                    out.flush()

                    val authReply = ProxySocketUtils.readExact(inp, 2)
                    if (authReply[1].toInt() != 0x00) {
                        throw IOException("SOCKS5 username/password rejected (status=${authReply[1].toInt() and 0xFF})")
                    }
                }
                0xFF -> throw IOException("SOCKS5 proxy rejected all authentication methods")
                else -> throw IOException("Unsupported SOCKS5 auth method: $selectedMethod")
            }

            val ipv4 = ProxySocketUtils.parseIpv4OrNull(targetHost)
            val req = if (ipv4 != null) {
                byteArrayOf(
                    0x05, 0x01, 0x00, 0x01,
                    ipv4[0], ipv4[1], ipv4[2], ipv4[3],
                    ((targetPort ushr 8) and 0xFF).toByte(),
                    (targetPort and 0xFF).toByte()
                )
            } else {
                val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
                if (hostBytes.size > 255) throw IOException("Target hostname too long for SOCKS5")
                ByteArray(7 + hostBytes.size).apply {
                    this[0] = 0x05
                    this[1] = 0x01 // CONNECT
                    this[2] = 0x00
                    this[3] = 0x03 // DOMAINNAME
                    this[4] = hostBytes.size.toByte()
                    System.arraycopy(hostBytes, 0, this, 5, hostBytes.size)
                    this[5 + hostBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
                    this[6 + hostBytes.size] = (targetPort and 0xFF).toByte()
                }
            }
            out.write(req)
            out.flush()

            val connectHead = ProxySocketUtils.readExact(inp, 4)
            if (connectHead[0].toInt() != 0x05) {
                throw IOException("Invalid SOCKS5 connect reply version")
            }
            val rep = connectHead[1].toInt() and 0xFF
            if (rep != 0x00) {
                throw IOException("SOCKS5 CONNECT failed with code $rep")
            }
            when (val atyp = connectHead[3].toInt() and 0xFF) {
                0x01 -> ProxySocketUtils.readExact(inp, 4 + 2)
                0x03 -> {
                    val len = ProxySocketUtils.readExact(inp, 1)[0].toInt() and 0xFF
                    ProxySocketUtils.readExact(inp, len + 2)
                }
                0x04 -> ProxySocketUtils.readExact(inp, 16 + 2)
                else -> throw IOException("Unsupported SOCKS5 reply address type: $atyp")
            }
        }
    }
}

/**
 * [SocketFactory] that wraps connections to an HTTPS proxy in TLS (`SSLSocket`) so OkHttp
 * communicates with the forward proxy over an encrypted TLS channel.
 */
class HttpsProxySocketFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val proxySslSocketFactory: SSLSocketFactory
) : SocketFactory() {

    override fun createSocket(): Socket =
        TlsProxySocket(proxyHost, proxyPort, proxySslSocketFactory)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

internal class TlsProxySocket(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val sslSocketFactory: SSLSocketFactory
) : Socket() {

    private var rawTcp = Socket()
    @Volatile
    private var sslSocket: SSLSocket? = null

    private fun active(): Socket = sslSocket ?: rawTcp

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val savedSoTimeout = rawTcp.soTimeout
        rawTcp.connect(endpoint, timeout)
        if (savedSoTimeout > 0) {
            rawTcp.soTimeout = savedSoTimeout
        }
        val wrapped = sslSocketFactory.createSocket(rawTcp, proxyHost, proxyPort, true) as SSLSocket
        wrapped.startHandshake()
        sslSocket = wrapped
    }

    override fun bind(bindpoint: SocketAddress?) = active().bind(bindpoint)
    override fun close() = active().close()
    override fun getChannel(): SocketChannel? = active().channel
    override fun getInetAddress(): InetAddress? = active().inetAddress
    override fun getInputStream(): InputStream = active().getInputStream()
    override fun getKeepAlive(): Boolean = active().keepAlive
    override fun getLocalAddress(): InetAddress = active().localAddress
    override fun getLocalPort(): Int = active().localPort
    override fun getLocalSocketAddress(): SocketAddress? = active().localSocketAddress
    override fun getOOBInline(): Boolean = active().oobInline
    override fun getOutputStream(): OutputStream = active().getOutputStream()
    override fun getPort(): Int = active().port
    override fun getReceiveBufferSize(): Int = active().receiveBufferSize
    override fun getRemoteSocketAddress(): SocketAddress? = active().remoteSocketAddress
    override fun getReuseAddress(): Boolean = active().reuseAddress
    override fun getSendBufferSize(): Int = active().sendBufferSize
    override fun getSoLinger(): Int = active().soLinger
    override fun getSoTimeout(): Int = active().soTimeout
    override fun getTcpNoDelay(): Boolean = active().tcpNoDelay
    override fun getTrafficClass(): Int = active().trafficClass
    override fun isBound(): Boolean = active().isBound
    override fun isClosed(): Boolean = active().isClosed
    override fun isConnected(): Boolean = active().isConnected
    override fun isInputShutdown(): Boolean = active().isInputShutdown
    override fun isOutputShutdown(): Boolean = active().isOutputShutdown
    override fun sendUrgentData(data: Int) = active().sendUrgentData(data)
    override fun setKeepAlive(on: Boolean) { active().keepAlive = on }
    override fun setOOBInline(on: Boolean) { active().oobInline = on }
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        active().setPerformancePreferences(connectionTime, latency, bandwidth)
    override fun setReceiveBufferSize(size: Int) { active().receiveBufferSize = size }
    override fun setReuseAddress(on: Boolean) { active().reuseAddress = on }
    override fun setSendBufferSize(size: Int) { active().sendBufferSize = size }
    override fun setSoLinger(on: Boolean, linger: Int) = active().setSoLinger(on, linger)
    override fun setSoTimeout(timeout: Int) { active().soTimeout = timeout }
    override fun setTcpNoDelay(on: Boolean) { active().tcpNoDelay = on }
    override fun setTrafficClass(tc: Int) { active().trafficClass = tc }
    override fun shutdownInput() = active().shutdownInput()
    override fun shutdownOutput() = active().shutdownOutput()
}

object ProxySupport {

    fun applyProxyToOkHttpBuilder(
        builder: OkHttpClient.Builder,
        proxyConfig: ProxyConfig?,
        proxyTrustManager: X509TrustManager? = null,
        proxySslSocketFactory: SSLSocketFactory? = null
    ): OkHttpClient.Builder {
        val cfg = proxyConfig ?: ProxyConfig(type = ProxyType.NONE)
        when (cfg.type) {
            ProxyType.NONE, ProxyType.AUTO -> {
                builder.proxy(Proxy.NO_PROXY)
            }
            ProxyType.HTTP -> {
                if (!cfg.isExplicitProxy) return builder.proxy(Proxy.NO_PROXY)
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(cfg.host, cfg.port)))
                applyHttpProxyAuth(builder, cfg)
            }
            ProxyType.HTTPS -> {
                if (!cfg.isExplicitProxy) return builder.proxy(Proxy.NO_PROXY)
                val sslFactory = proxySslSocketFactory ?: run {
                    val tm = proxyTrustManager ?: BrowserHttpProfile.systemDefaultTrustManager()
                    SSLContext.getInstance("TLS").apply {
                        init(null, arrayOf(tm), null)
                    }.socketFactory
                }
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(cfg.host, cfg.port)))
                builder.socketFactory(HttpsProxySocketFactory(cfg.host, cfg.port, sslFactory))
                applyHttpProxyAuth(builder, cfg)
            }
            ProxyType.SOCKS5 -> {
                if (!cfg.isExplicitProxy) return builder.proxy(Proxy.NO_PROXY)
                builder.proxy(Proxy.NO_PROXY)
                builder.dns(ProxyPassThroughDns)
                builder.socketFactory(
                    Socks5SocketFactory(
                        proxyHost = cfg.host,
                        proxyPort = cfg.port,
                        username = cfg.username,
                        password = cfg.password
                    )
                )
            }
        }
        return builder
    }

    private fun applyHttpProxyAuth(builder: OkHttpClient.Builder, cfg: ProxyConfig) {
        if (cfg.username.isNotBlank() || cfg.password.isNotBlank()) {
            val credential = Credentials.basic(cfg.username, cfg.password)
            builder.proxyAuthenticator(
                Authenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", credential)
                            .build()
                    }
                }
            )
        }
    }

    /**
     * Opens a raw TCP socket to [targetHost]:[targetPort], tunneling via [proxyConfig] when enabled.
     * Used by non-OkHttp engines such as [com.ghostmedia.downloader.engine.protocol.FtpDownloadEngine].
     */
    fun openTunneledSocket(
        targetHost: String,
        targetPort: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        proxyConfig: ProxyConfig?,
        proxySslSocketFactory: SSLSocketFactory? = null
    ): Socket {
        if (proxyConfig == null || !proxyConfig.isExplicitProxy) {
            return Socket().apply {
                connect(InetSocketAddress(targetHost, targetPort), connectTimeoutMs)
                soTimeout = readTimeoutMs
            }
        }

        return when (proxyConfig.type) {
            ProxyType.SOCKS5 -> {
                Socks5SocketFactory(
                    proxyHost = proxyConfig.host,
                    proxyPort = proxyConfig.port,
                    username = proxyConfig.username,
                    password = proxyConfig.password
                ).createSocket().apply {
                    soTimeout = readTimeoutMs
                    connect(InetSocketAddress.createUnresolved(targetHost, targetPort), connectTimeoutMs)
                    soTimeout = readTimeoutMs
                }
            }
            ProxyType.HTTP, ProxyType.HTTPS -> {
                val baseSocket = if (proxyConfig.type == ProxyType.HTTPS) {
                    val factory = proxySslSocketFactory ?: SSLContext.getDefault().socketFactory
                    val raw = Socket().apply {
                        connect(InetSocketAddress(proxyConfig.host, proxyConfig.port), connectTimeoutMs)
                        soTimeout = readTimeoutMs
                    }
                    (factory.createSocket(raw, proxyConfig.host, proxyConfig.port, true) as SSLSocket).apply {
                        startHandshake()
                    }
                } else {
                    Socket().apply {
                        connect(InetSocketAddress(proxyConfig.host, proxyConfig.port), connectTimeoutMs)
                        soTimeout = readTimeoutMs
                    }
                }

                try {
                    performHttpConnectTunnel(
                        socket = baseSocket,
                        targetHost = targetHost,
                        targetPort = targetPort,
                        username = proxyConfig.username,
                        password = proxyConfig.password
                    )
                    baseSocket
                } catch (e: Exception) {
                    runCatching { baseSocket.close() }
                    if (e is IOException) throw e
                    throw IOException("HTTP proxy CONNECT tunnel failed: ${e.message}", e)
                }
            }
            ProxyType.NONE, ProxyType.AUTO -> {
                Socket().apply {
                    connect(InetSocketAddress(targetHost, targetPort), connectTimeoutMs)
                    soTimeout = readTimeoutMs
                }
            }
        }
    }

    private fun performHttpConnectTunnel(
        socket: Socket,
        targetHost: String,
        targetPort: Int,
        username: String,
        password: String
    ) {
        val hostHeader = if (targetHost.contains(':')) "[$targetHost]:$targetPort" else "$targetHost:$targetPort"
        val req = buildString {
            append("CONNECT $hostHeader HTTP/1.1\r\n")
            append("Host: $hostHeader\r\n")
            if (username.isNotBlank() || password.isNotBlank()) {
                val token = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
                append("Proxy-Authorization: Basic $token\r\n")
            }
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val inp = BufferedInputStream(socket.getInputStream())
        val statusLine = readAsciiLine(inp) ?: throw IOException("Proxy closed connection during CONNECT")
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed HTTP proxy CONNECT response: $statusLine")
        if (code !in 200..299) {
            throw IOException("Proxy rejected CONNECT $hostHeader ($statusLine)")
        }
        while (true) {
            val line = readAsciiLine(inp) ?: break
            if (line.isEmpty()) break
        }
    }

    private fun readAsciiLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }
}

/**
 * Caches and provides [OkHttpClient] instances derived from a base client (preserving shared
 * [okhttp3.ConnectionPool], TLS profile, and header interceptors) for any [ProxyConfig].
 */
class ProxyClientFactory(
    private val baseClient: OkHttpClient,
    private val autoDetector: ProxyAutoDetector = ProxyAutoDetector()
) {
    private val cache = ConcurrentHashMap<ProxyConfig, OkHttpClient>()

    fun clientFor(
        proxyConfig: ProxyConfig?,
        probeLocalhostOnAuto: Boolean = true
    ): OkHttpClient {
        val resolved = when {
            proxyConfig == null || proxyConfig.type == ProxyType.NONE -> ProxyConfig(type = ProxyType.NONE)
            proxyConfig.type == ProxyType.AUTO -> autoDetector.detect(probeLocalhost = probeLocalhostOnAuto).config
            proxyConfig.isExplicitProxy -> proxyConfig
            else -> ProxyConfig(type = ProxyType.NONE)
        }
        if (resolved.type == ProxyType.NONE) {
            return cache.getOrPut(resolved) {
                baseClient.newBuilder()
                    .proxy(Proxy.NO_PROXY)
                    .build()
            }
        }
        return cache.getOrPut(resolved) {
            val builder = baseClient.newBuilder()
            ProxySupport.applyProxyToOkHttpBuilder(builder, resolved)
            builder.build()
        }
    }

    fun resolveConfig(
        globalProxy: ProxyConfig,
        taskMode: TaskProxyMode = TaskProxyMode.USE_GLOBAL,
        taskCustomProxy: ProxyConfig? = null,
        probeLocalhostOnAuto: Boolean = true
    ): ProxyConfig = autoDetector.resolveEffectiveProxy(
        globalProxy = globalProxy,
        taskMode = taskMode,
        taskCustomProxy = taskCustomProxy,
        probeLocalhostOnAuto = probeLocalhostOnAuto
    )
}
