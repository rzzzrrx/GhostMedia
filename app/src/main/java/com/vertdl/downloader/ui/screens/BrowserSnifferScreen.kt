package com.vertdl.downloader.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.vertdl.downloader.engine.browser.AdBlocker
import com.vertdl.downloader.engine.protocol.YtDlpEngine
import com.vertdl.downloader.engine.resolver.LinkResolver
import com.vertdl.downloader.ui.SniffedLink
import java.io.ByteArrayInputStream

private val SNIFF_EXTENSIONS = setOf(
    "mp4", "mkv", "webm", "mov", "avi", "flv", "ts", "m4v",
    "m3u8", "mpd",
    "mp3", "m4a", "opus", "flac", "wav", "zip", "rar", "7z"
)

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserSnifferScreen(
    sniffedLinks: List<SniffedLink>,
    onSniffedLink: (SniffedLink) -> Unit,
    onClearSniffed: () -> Unit,
    onGrabUrl: (url: String, headers: Map<String, String>) -> Unit
) {
    var addressText by remember { mutableStateOf("https://gofile.io/") }
    var loadProgress by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var showSniffSheet by remember { mutableStateOf(false) }
    var adBlockEnabled by remember { mutableStateOf(true) }
    var blockedCount by remember { mutableIntStateOf(0) }

    fun navigateTo(raw: String) {
        val trimmed = raw.trim()
        val url = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=${trimmed.replace(" ", "+")}"
        }
        addressText = url
        webViewRef?.loadUrl(url)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Address bar + navigation controls
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { webViewRef?.goBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                        IconButton(onClick = { webViewRef?.goForward() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward")
                        }
                        OutlinedTextField(
                            value = addressText,
                            onValueChange = { addressText = it },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = { navigateTo(addressText) }),
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("Enter URL or media link") }
                        )
                        IconButton(onClick = { webViewRef?.reload() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload")
                        }
                    }

                    // Quick source shortcuts + AdBlock toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = adBlockEnabled,
                            onClick = {
                                adBlockEnabled = !adBlockEnabled
                                webViewRef?.reload()
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Shield,
                                    contentDescription = "AdBlock",
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(if (adBlockEnabled) "AdBlock ($blockedCount)" else "AdBlock OFF")
                            }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://m.youtube.com/shorts") },
                            label = { Text("YT Shorts") }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://www.tiktok.com/") },
                            label = { Text("TikTok") }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://www.instagram.com/reels/") },
                            label = { Text("Instagram") }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://m.facebook.com/reel/") },
                            label = { Text("Facebook") }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://gofile.io/") },
                            label = { Text("GoFile.io") }
                        )
                        AssistChip(
                            onClick = { navigateTo("https://mega.nz/") },
                            label = { Text("Mega.nz") }
                        )
                        if (addressText.contains("mega.nz/file/", ignoreCase = true) ||
                            addressText.contains("gofile.io/d/", ignoreCase = true) ||
                            LinkResolver.isYtDlpUrl(addressText)
                        ) {
                            val platformLabel = LinkResolver.detectVideoPlatformLabel(addressText)
                            AssistChip(
                                onClick = {
                                    val targetUrl = webViewRef?.url?.takeIf { it.isNotBlank() } ?: addressText
                                    val cookie = YtDlpEngine.collectWebViewCookiesForUrl(targetUrl)
                                    val ua = webViewRef?.settings?.userAgentString
                                    val pageHeaders = buildMap {
                                        if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                                        if (!ua.isNullOrBlank()) put("User-Agent", ua)
                                        if (targetUrl.startsWith("http", ignoreCase = true)) put("Referer", targetUrl)
                                    }
                                    onGrabUrl(targetUrl, pageHeaders)
                                },
                                leadingIcon = { Icon(Icons.Default.Download, null) },
                                label = { Text(platformLabel?.let { "Grab $it" } ?: "Grab Current Page") }
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)
                }
            }

            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = true
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportMultipleWindows(false)
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                if (!url.isNullOrBlank()) {
                                    addressText = url
                                }
                            }

                            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                super.doUpdateVisitedHistory(view, url, isReload)
                                if (!url.isNullOrBlank() && url.startsWith("http", ignoreCase = true)) {
                                    addressText = url
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (adBlockEnabled) {
                                    view?.evaluateJavascript(AdBlocker.COSMETIC_ADBLOCK_JS, null)
                                }
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val targetUrl = request?.url?.toString() ?: return false
                                if (adBlockEnabled) {
                                    if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) {
                                        blockedCount++
                                        return true
                                    }
                                    if (AdBlocker.shouldBlock(targetUrl, isMainFrame = request.isForMainFrame)) {
                                        blockedCount++
                                        return true
                                    }
                                }
                                return false
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val reqUrl = request?.url?.toString()
                                if (!reqUrl.isNullOrBlank()) {
                                    if (adBlockEnabled && AdBlocker.shouldBlock(reqUrl, isMainFrame = request.isForMainFrame)) {
                                        blockedCount++
                                        return WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            ByteArrayInputStream(ByteArray(0))
                                        )
                                    }
                                    if (isSniffableMediaUrl(reqUrl)) {
                                        val cookie = runCatching {
                                            CookieManager.getInstance().getCookie(reqUrl)
                                        }.getOrNull()
                                        val headers = buildMap {
                                            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                                            request.requestHeaders?.get("Referer")?.let { put("Referer", it) }
                                            request.requestHeaders?.get("User-Agent")?.let { put("User-Agent", it) }
                                        }
                                        val name = LinkResolver.extractFileName(null, reqUrl, null)
                                        onSniffedLink(
                                            SniffedLink(
                                                url = reqUrl,
                                                fileName = name,
                                                mimeType = LinkResolver.guessMimeFromFileName(name),
                                                headers = headers
                                            )
                                        )
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }
                        }

                        setDownloadListener(
                            DownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                                val cookie = runCatching {
                                    CookieManager.getInstance().getCookie(url)
                                }.getOrNull()
                                val headers = buildMap {
                                    if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                                    if (!userAgent.isNullOrBlank()) put("User-Agent", userAgent)
                                }
                                val name = LinkResolver.extractFileName(contentDisposition, url, mimetype)
                                onSniffedLink(
                                    SniffedLink(
                                        url = url,
                                        fileName = name,
                                        mimeType = mimetype,
                                        headers = headers
                                    )
                                )
                                onGrabUrl(url, headers)
                            }
                        )

                        loadUrl(addressText)
                        webViewRef = this
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        }

        // Calm floating media sniffer button
        ExtendedFloatingActionButton(
            onClick = { showSniffSheet = true },
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(16.dp),
            icon = {
                BadgedBox(
                    badge = {
                        if (sniffedLinks.isNotEmpty()) {
                            Badge { Text("${sniffedLinks.size}") }
                        }
                    }
                ) {
                    Icon(Icons.Default.Radar, contentDescription = "Sniffed Media")
                }
            },
            text = { Text("Sniffed") },
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(16.dp)
        )
    }

    if (showSniffSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSniffSheet = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Captured Media Links (${sniffedLinks.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (sniffedLinks.isNotEmpty()) {
                        TextButton(onClick = onClearSniffed) {
                            Text("Clear")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (sniffedLinks.isEmpty()) {
                    Text(
                        text = "Browse YouTube Shorts, TikTok, Instagram, Facebook, Mega, or GoFile. Tap Grab above for reels/videos, or pick detected streams here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 28.dp)
                    )
                } else {
                    LazyColumn(modifier = Modifier.height(340.dp)) {
                        items(sniffedLinks, key = { it.url }) { item ->
                            ListItem(
                                headlineContent = {
                                    Text(
                                        item.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        item.url,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                trailingContent = {
                                    Icon(Icons.Default.Download, contentDescription = "Grab")
                                },
                                modifier = Modifier.clickable {
                                    showSniffSheet = false
                                    onGrabUrl(item.url, item.headers)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun isSniffableMediaUrl(url: String): Boolean {
    val clean = url.substringBefore('?').substringBefore('#').lowercase()
    val ext = clean.substringAfterLast('.', "")
    return ext in SNIFF_EXTENSIONS ||
        url.contains("gofile.io/download", ignoreCase = true)
}
