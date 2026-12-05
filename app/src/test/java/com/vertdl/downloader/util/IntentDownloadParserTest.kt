package com.vertdl.downloader.util

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IntentDownloadParserTest {

    @Test
    fun `parse returns null for null intent`() {
        assertNull(IntentDownloadParser.parse(null))
    }

    @Test
    fun `parse extracts url and headers from ACTION_VIEW intent`() {
        val headersBundle = mockk<Bundle> {
            every { keySet() } returns setOf("Authorization")
            every { getString("Authorization") } returns "Bearer token123"
        }
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_VIEW
            every { dataString } returns "https://example.com/video.mp4"
            every { getBundleExtra("com.android.browser.headers") } returns headersBundle
            every { getStringExtra("Referer") } returns "https://example.com/page"
            every { getStringExtra("referer") } returns null
            every { getStringExtra("Cookie") } returns null
            every { getStringExtra("cookies") } returns "sid=abc"
            every { getStringExtra("User-Agent") } returns null
            every { getStringExtra("user_agent") } returns "CustomAgent/1.0"
            every { getStringExtra("filename") } returns "my_video.mp4"
            every { getStringExtra("extra_filename") } returns null
            every { getStringExtra(Intent.EXTRA_TITLE) } returns null
        }

        val parsed = IntentDownloadParser.parse(intent)
        assertEquals("https://example.com/video.mp4", parsed?.url)
        assertEquals("my_video.mp4", parsed?.suggestedFileName)
        assertEquals(
            mapOf(
                "Authorization" to "Bearer token123",
                "Referer" to "https://example.com/page",
                "Cookie" to "sid=abc",
                "User-Agent" to "CustomAgent/1.0"
            ),
            parsed?.headers
        )
    }

    @Test
    fun `parse extracts url from ACTION_SEND text`() {
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_SEND
            every { getStringExtra(Intent.EXTRA_TEXT) } returns "Check this out: https://mega.nz/file/abc#key"
            every { getBundleExtra("com.android.browser.headers") } returns null
            every { getStringExtra("Referer") } returns null
            every { getStringExtra("referer") } returns null
            every { getStringExtra("Cookie") } returns null
            every { getStringExtra("cookies") } returns null
            every { getStringExtra("User-Agent") } returns null
            every { getStringExtra("user_agent") } returns null
            every { getStringExtra("filename") } returns null
            every { getStringExtra("extra_filename") } returns null
            every { getStringExtra(Intent.EXTRA_TITLE) } returns null
        }

        val parsed = IntentDownloadParser.parse(intent)
        assertEquals("https://mega.nz/file/abc#key", parsed?.url)
        assertNull(parsed?.suggestedFileName)
    }

    @Test
    fun `parse extracts clean bilibili url from ACTION_SEND share text`() {
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_SEND
            every { getStringExtra(Intent.EXTRA_TEXT) } returns "【标题】https://b23.tv/BV1v7yGzsEVi【哔哩哔哩】"
            every { getBundleExtra("com.android.browser.headers") } returns null
            every { getStringExtra("Referer") } returns null
            every { getStringExtra("referer") } returns null
            every { getStringExtra("Cookie") } returns null
            every { getStringExtra("cookies") } returns null
            every { getStringExtra("User-Agent") } returns null
            every { getStringExtra("user_agent") } returns null
            every { getStringExtra("filename") } returns null
            every { getStringExtra("extra_filename") } returns null
            every { getStringExtra(Intent.EXTRA_TITLE) } returns null
        }

        val parsed = IntentDownloadParser.parse(intent)
        assertEquals("https://b23.tv/BV1v7yGzsEVi", parsed?.url)
    }

    @Test
    fun `parse extracts clean social reel and tiktok urls from ACTION_SEND share text`() {
        val samples = listOf(
            "Check out this TikTok! https://vt.tiktok.com/ZS2abc123/ #fyp" to "https://vt.tiktok.com/ZS2abc123/",
            "Watch this reel: https://www.instagram.com/reel/C9abc123XYZ/?igsh=MTIzNA==" to "https://www.instagram.com/reel/C9abc123XYZ/?igsh=MTIzNA==",
            "Facebook reel https://www.facebook.com/share/r/1AbCdEfGh/?mibextid=wwXIfr" to "https://www.facebook.com/share/r/1AbCdEfGh/?mibextid=wwXIfr",
            "Cool short https://youtube.com/shorts/dQw4w9WgXcQ?si=abc123" to "https://youtube.com/shorts/dQw4w9WgXcQ?si=abc123"
        )
        samples.forEach { (shareText, expectedUrl) ->
            val intent = mockk<Intent>(relaxed = true) {
                every { action } returns Intent.ACTION_SEND
                every { getStringExtra(Intent.EXTRA_TEXT) } returns shareText
                every { getBundleExtra("com.android.browser.headers") } returns null
                every { getStringExtra("Referer") } returns null
                every { getStringExtra("referer") } returns null
                every { getStringExtra("Cookie") } returns null
                every { getStringExtra("cookies") } returns null
                every { getStringExtra("User-Agent") } returns null
                every { getStringExtra("user_agent") } returns null
                every { getStringExtra("filename") } returns null
                every { getStringExtra("extra_filename") } returns null
                every { getStringExtra(Intent.EXTRA_TITLE) } returns null
            }
            val parsed = IntentDownloadParser.parse(intent)
            assertEquals("Failed for share text: $shareText", expectedUrl, parsed?.url)
        }
    }

    @Test
    fun `parse returns null when no http url is present`() {
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_SEND
            every { getStringExtra(Intent.EXTRA_TEXT) } returns "no link here"
        }

        assertNull(IntentDownloadParser.parse(intent))
    }
}
