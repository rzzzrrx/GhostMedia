package com.vertdl.downloader.data.settings

import com.vertdl.downloader.data.db.DownloadConverters
import com.vertdl.downloader.data.model.AudioFormat
import com.vertdl.downloader.data.model.DownloadCategory
import com.vertdl.downloader.data.model.ProtocolDownloadConfig
import com.vertdl.downloader.data.model.ThemeMode
import com.vertdl.downloader.engine.EnqueueOptions
import com.vertdl.downloader.engine.resolver.LinkResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class FolderSettingsUnitTest {

    @Test
    fun `AppSettings lastFolderFor returns per-category folder URI`() {
        val settings = AppSettings(
            lastVideoFolderUri = "content://tree/videos",
            lastMusicFolderUri = "content://tree/music",
            lastCompressedFolderUri = "content://tree/compressed",
            lastOtherFolderUri = "content://tree/docs"
        )

        assertEquals("content://tree/videos", settings.lastFolderFor(DownloadCategory.VIDEOS))
        assertEquals("content://tree/music", settings.lastFolderFor(DownloadCategory.MUSICS))
        assertEquals("content://tree/compressed", settings.lastFolderFor(DownloadCategory.COMPRESSED))
        assertEquals("content://tree/docs", settings.lastFolderFor(DownloadCategory.OTHERS))
    }

    @Test
    fun `AppSettings defaults to autoConvert off, M4A audio format, System theme, and null folders`() {
        val settings = AppSettings()

        assertFalse(settings.defaultAutoConvert)
        assertFalse(EnqueueOptions(url = "https://www.bilibili.com/video/BV1xx411c7mD").autoConvertToAudio)
        assertEquals(ThemeMode.SYSTEM, settings.themeMode)
        assertEquals(AudioFormat.M4A, settings.defaultAudioFormat)
        assertFalse(AudioFormat.entries.any { it.name == "COPY" })
        assertEquals(AudioFormat.M4A, DownloadConverters().toAudioFormat("COPY"))
        assertNull(settings.lastFolderFor(DownloadCategory.VIDEOS))
        assertNull(settings.lastFolderFor(DownloadCategory.MUSICS))
        assertNull(settings.lastFolderFor(DownloadCategory.COMPRESSED))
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
    fun `LinkResolver classifyCategory maps video music compressed and other files`() {
        assertEquals(DownloadCategory.VIDEOS, LinkResolver.classifyCategory("movie.mp4", "video/mp4"))
        assertEquals(DownloadCategory.MUSICS, LinkResolver.classifyCategory("song.mp3", "audio/mpeg"))
        assertEquals(DownloadCategory.COMPRESSED, LinkResolver.classifyCategory("archive.zip", "application/zip"))
        assertEquals(DownloadCategory.COMPRESSED, LinkResolver.classifyCategory("bundle.7z", null))
        assertEquals(DownloadCategory.COMPRESSED, LinkResolver.classifyCategory("backup.tar.gz", null))
        assertEquals(DownloadCategory.OTHERS, LinkResolver.classifyCategory("report.pdf", "application/pdf"))
    }
}
