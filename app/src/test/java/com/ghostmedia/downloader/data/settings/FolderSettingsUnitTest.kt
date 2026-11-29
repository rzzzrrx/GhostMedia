package com.ghostmedia.downloader.data.settings

import com.ghostmedia.downloader.data.model.DownloadCategory
import com.ghostmedia.downloader.data.model.ProtocolDownloadConfig
import com.ghostmedia.downloader.engine.resolver.LinkResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderSettingsUnitTest {

    @Test
    fun `AppSettings lastFolderFor returns per-category folder URI`() {
        val settings = AppSettings(
            lastVideoFolderUri = "content://tree/videos",
            lastMusicFolderUri = "content://tree/music",
            lastOtherFolderUri = "content://tree/docs"
        )

        assertEquals("content://tree/videos", settings.lastFolderFor(DownloadCategory.VIDEOS))
        assertEquals("content://tree/music", settings.lastFolderFor(DownloadCategory.MUSICS))
        assertEquals("content://tree/docs", settings.lastFolderFor(DownloadCategory.OTHERS))
    }

    @Test
    fun `AppSettings lastFolderFor defaults to null`() {
        val settings = AppSettings()

        assertNull(settings.lastFolderFor(DownloadCategory.VIDEOS))
        assertNull(settings.lastFolderFor(DownloadCategory.MUSICS))
        assertNull(settings.lastFolderFor(DownloadCategory.OTHERS))
    }

    @Test
    fun `ProtocolDownloadConfig preserves customFolderUri through JSON`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val config = ProtocolDownloadConfig(customFolderUri = "content://tree/primary%3ADownload%2FCustom")
        val encoded = json.encodeToString(config)
        val decoded = json.decodeFromString<ProtocolDownloadConfig>(encoded)

        assertEquals("content://tree/primary%3ADownload%2FCustom", decoded.customFolderUri)
    }

    @Test
    fun `LinkResolver classifyCategory maps video music and other files`() {
        assertEquals(DownloadCategory.VIDEOS, LinkResolver.classifyCategory("movie.mp4", "video/mp4"))
        assertEquals(DownloadCategory.MUSICS, LinkResolver.classifyCategory("song.mp3", "audio/mpeg"))
        assertEquals(DownloadCategory.OTHERS, LinkResolver.classifyCategory("report.pdf", "application/pdf"))
    }
}
