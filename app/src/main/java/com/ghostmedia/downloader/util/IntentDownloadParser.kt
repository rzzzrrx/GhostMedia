package com.ghostmedia.downloader.util

import android.content.Intent

data class ParsedDownloadIntent(
    val url: String,
    val headers: Map<String, String>,
    val suggestedFileName: String?
)

object IntentDownloadParser {

    private val urlRegex = Regex("""https?://\S+""")

    fun parse(intent: Intent?): ParsedDownloadIntent? {
        if (intent == null) return null
        val extracted = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        } ?: return null

        val url = urlRegex.find(extracted)?.value ?: return null
        val headers = extractHeaders(intent)
        val suggestedName = intent.getStringExtra("filename")
            ?: intent.getStringExtra("extra_filename")
            ?: intent.getStringExtra(Intent.EXTRA_TITLE)

        return ParsedDownloadIntent(
            url = url,
            headers = headers,
            suggestedFileName = suggestedName?.takeIf { it.isNotBlank() }
        )
    }

    fun extractHeaders(intent: Intent): Map<String, String> = buildMap {
        intent.getBundleExtra("com.android.browser.headers")?.let { bundle ->
            for (key in bundle.keySet()) {
                bundle.getString(key)?.let { value -> put(key, value) }
            }
        }
        intent.getStringExtra("Referer")?.let { put("Referer", it) }
        intent.getStringExtra("referer")?.let { put("Referer", it) }
        intent.getStringExtra("Cookie")?.let { put("Cookie", it) }
        intent.getStringExtra("cookies")?.let { put("Cookie", it) }
        intent.getStringExtra("User-Agent")?.let { put("User-Agent", it) }
        intent.getStringExtra("user_agent")?.let { put("User-Agent", it) }
    }
}
