package com.ghostmedia.downloader.engine.browser

import java.net.URI

/**
 * Lightweight, zero-overhead ad & popunder blocker for the in-app WebView browser.
 */
object AdBlocker {

    private val AD_DOMAINS = hashSetOf(
        // Google & major ad exchanges
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "google-analytics.com",
        "googletagmanager.com",
        "googletagservices.com",
        "adnxs.com",
        "amazon-adsystem.com",
        "criteo.com",
        "criteo.net",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "casalemedia.com",
        "indexww.com",
        "bidswitch.net",
        "33across.com",
        "smartadserver.com",
        "sharethrough.com",
        "spotxchange.com",
        "teads.tv",
        "adroll.com",
        "adform.net",
        "zedo.com",
        "yieldmo.com",
        "triplelift.com",
        "advertising.com",
        "adsrvr.org",
        "rlcdn.com",
        "demdex.net",
        "krxd.net",
        "bluekai.com",

        // Native / popunder / file-hoster ad networks
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propellerclick.com",
        "adsterra.com",
        "highperformanceformat.com",
        "topcreativeformat.com",
        "exoclick.com",
        "exosrv.com",
        "realsrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "trafficfactory.biz",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "revcontent.com",
        "clickadu.com",
        "hilltopads.net",
        "monetag.com",
        "onclkds.com",
        "acscdn.com",
        "admaven.com",
        "ad-maven.com",
        "tsyndicate.com",
        "pushame.com",
        "onclickalgo.com",
        "alwingulla.com",
        "richpush.co",
        "galaksion.com",
        "adcash.com",
        "a-ads.com",
        "coinzilla.com",
        "bitmedia.io",
        "mediavine.com",
        "adthrive.com",
        "ezoic.net",
        "yandexadexchange.net",

        // Trackers & telemetry
        "scorecardresearch.com",
        "quantserve.com",
        "adsafeprotected.com",
        "moatads.com",
        "chartbeat.com",
        "hotjar.com",
        "mixpanel.com",
        "amplitude.com",
        "branch.io",
        "app.link",
        "adjust.com",
        "appsflyer.com",
        "ads-twitter.com",
        "connect.facebook.net",

        // Mobile ad SDKs
        "applovin.com",
        "unityads.unity3d.com",
        "vungle.com",
        "inmobi.com",
        "chartboost.com",
        "ironsrc.com",
        "startappservice.com"
    )

    private val AD_PATH_MARKERS = listOf(
        "/pagead/",
        "/ads/banner",
        "/popunder",
        "/adserver",
        "/vast.xml",
        "/prebid",
        "googlesyndication",
        "doubleclick"
    )

    const val COSMETIC_ADBLOCK_JS = """
        (function() {
            if (window.__ghostAdBlockInjected) return;
            window.__ghostAdBlockInjected = true;
            window.open = function() { return null; };
            var style = document.createElement('style');
            style.textContent = [
                'ins.adsbygoogle',
                '[id*="google_ads"]',
                '[class*="adsbygoogle"]',
                '[id*="popunder"]',
                '[class*="ad-banner"]',
                '[class*="ad-container"]',
                '[data-ad-slot]'
            ].join(',') + ' { display: none !important; visibility: hidden !important; height: 0 !important; }';
            (document.head || document.documentElement).appendChild(style);
        })();
    """

    fun extractHost(url: String): String? {
        return runCatching {
            URI(url).host?.lowercase()?.removePrefix("www.")
        }.getOrNull()
    }

    /**
     * Checks whether [host] matches any known ad/tracker domain or subdomain in O(labels).
     */
    fun isAdHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        var candidate = host.lowercase()
        while (candidate.contains('.')) {
            if (AD_DOMAINS.contains(candidate)) return true
            candidate = candidate.substringAfter('.')
        }
        return false
    }

    fun shouldBlock(url: String, isMainFrame: Boolean): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("about:")) {
            return false
        }
        val host = extractHost(url) ?: return false
        if (isAdHost(host)) return true

        if (!isMainFrame) {
            if (host.startsWith("ads.") || host.startsWith("ad.") || host.startsWith("adserver.") || host.startsWith("track.")) {
                return true
            }
            if (AD_PATH_MARKERS.any { lower.contains(it) }) {
                return true
            }
        }
        return false
    }
}
