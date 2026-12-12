package com.yieyu.core.network.download

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadNameTemplate
import com.yieyu.core.domain.repository.DownloadRulesSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载规则的单测。
 *
 * 这些规则一旦错了，后果都是"用户看得见"的：文件名里带斜杠会创建失败、
 * 同曲不同音质互相覆盖、重启后任务永远卡在"下载中"。
 */
class DownloadRulesTest {

    private fun song(id: String) = Song(
        id = id,
        title = "歌$id",
        artist = "歌手",
        durationMs = 1000L,
    )

    private fun task(songId: String, quality: AudioQuality = AudioQuality.HIGH, state: DownloadState = DownloadState.QUEUED) =
        DownloadTask(
            id = DownloadRules.taskId(songId, quality),
            song = song(songId),
            quality = quality,
            state = state,
        )

    @Test
    fun taskId_includesQualitySoTwoQualitiesDoNotOverwrite() {
        val high = DownloadRules.taskId("42", AudioQuality.HIGH)
        val lossless = DownloadRules.taskId("42", AudioQuality.FLAC)
        assertTrue(high != lossless)
        assertTrue(high.startsWith("42@"))
    }

    @Test
    fun sanitize_replacesIllegalCharsAndCollapsesSpaces() {
        val cleaned = DownloadRules.sanitize("A/B\\C:D*E?F\"G<H>I|J")
        assertFalse(cleaned.contains('/'))
        assertFalse(cleaned.contains('\\'))
        assertFalse(cleaned.contains(':'))
        assertEquals("A B C D E F G H I J", cleaned)
    }

    @Test
    fun sanitize_trimsAndCapsLength() {
        val long = "字".repeat(200)
        assertEquals(DownloadRules.MAX_NAME_LENGTH, DownloadRules.sanitize(long).length)
        assertEquals("未命名", DownloadRules.sanitize("   "))
        // 结尾的点在部分文件系统上会导致创建失败
        assertEquals("歌名", DownloadRules.sanitize("歌名..."))
    }

    @Test
    fun extensionOf_readsUrlAndFallsBackToMp3() {
        assertEquals("flac", DownloadRules.extensionOf("http://m8.music.126.net/a/b.flac?auth=x"))
        assertEquals("mp3", DownloadRules.extensionOf("http://m8.music.126.net/a/b.mp3#x"))
        assertEquals("mp3", DownloadRules.extensionOf("http://m8.music.126.net/a/b"))
        assertEquals("mp3", DownloadRules.extensionOf(null))
        // 陌生后缀按 mp3，不要造出个"x.zip"
        assertEquals("mp3", DownloadRules.extensionOf("http://x/y.zip"))
    }

    @Test
    fun fileName_joinsArtistAndTitle() {
        assertEquals("歌手 - 歌名.mp3", DownloadRules.fileName("歌名", "歌手", "http://x/a.mp3"))
        assertEquals("歌名.mp3", DownloadRules.fileName("歌名", "", "http://x/a.mp3"))
        // 标题里的斜杠必须被清掉，否则目录里会出现不存在的子路径
        assertEquals("AC DC - Back In Black.mp3", DownloadRules.fileName("Back/In\\Black", "AC/DC", "http://x/a.mp3"))
    }

    @Test
    fun fileName_templatesKeepUniqueSuffix() {
        val s = song("42").copy(title = "歌名", album = "专辑")
        fun name(template: DownloadNameTemplate) =
            DownloadRules.fileName(s, AudioQuality.HIGH, "http://x/a.flac", template)
        assertTrue(name(DownloadNameTemplate.ARTIST_TITLE).startsWith("歌手 - 歌名 ["))
        assertTrue(name(DownloadNameTemplate.TITLE_ARTIST).startsWith("歌名 - 歌手 ["))
        assertTrue(name(DownloadNameTemplate.TITLE_ONLY).startsWith("歌名 ["))
        assertTrue(name(DownloadNameTemplate.ALBUM_ARTIST_TITLE).startsWith("专辑 - 歌手 - 歌名 ["))
        // 无专辑时不留空段；唯一后缀与扩展名恒在
        val noAlbum = DownloadRules.fileName(
            s.copy(album = null), AudioQuality.HIGH, "http://x/a.flac",
            DownloadNameTemplate.ALBUM_ARTIST_TITLE,
        )
        assertTrue(noAlbum.startsWith("歌手 - 歌名 ["))
        assertTrue(noAlbum.endsWith(".flac"))
        // 并发钳制 1..3，脏值不进引擎
        assertEquals(1, DownloadRulesSettings(maxConcurrent = 0).normalized().maxConcurrent)
        assertEquals(3, DownloadRulesSettings(maxConcurrent = 99).normalized().maxConcurrent)
    }

    @Test
    fun mimeFor_mapsKnownExtensions() {
        assertEquals("audio/mpeg", DownloadRules.mimeFor("a.mp3"))
        assertEquals("audio/flac", DownloadRules.mimeFor("a.flac"))
        assertEquals("audio/mp4", DownloadRules.mimeFor("a.m4a"))
        assertEquals("application/octet-stream", DownloadRules.mimeFor("a.xyz"))
    }

    @Test
    fun progressOf_handlesUnknownTotalAndClamps() {
        assertEquals(0f, DownloadRules.progressOf(100L, 0L), 0.0001f)
        assertEquals(0.5f, DownloadRules.progressOf(50L, 100L), 0.0001f)
        assertEquals(1f, DownloadRules.progressOf(300L, 100L), 0.0001f)
    }

    @Test
    fun shouldEnqueue_skipsSameSongAndQualityOnly() {
        val existing = listOf(task("7", AudioQuality.HIGH))
        assertFalse(DownloadRules.shouldEnqueue(existing, "7", AudioQuality.HIGH))
        // 换个音质是另一个文件，应该允许
        assertTrue(DownloadRules.shouldEnqueue(existing, "7", AudioQuality.FLAC))
        assertTrue(DownloadRules.shouldEnqueue(existing, "8", AudioQuality.HIGH))
    }

    @Test
    fun normalizeAfterRestart_marksRunningAsPaused() {
        val tasks = listOf(
            task("1", state = DownloadState.RUNNING),
            task("2", state = DownloadState.DONE),
            task("3", state = DownloadState.QUEUED),
        )
        val normalized = DownloadRules.normalizeAfterRestart(tasks)
        assertEquals(DownloadState.PAUSED, normalized[0].state)
        assertEquals(DownloadState.DONE, normalized[1].state)
        assertEquals(DownloadState.QUEUED, normalized[2].state)
    }

    @Test
    fun task_progressAndActiveFollowState() {
        val running = task("1", state = DownloadState.RUNNING).copy(bytesDownloaded = 25L, totalBytes = 100L)
        assertEquals(0.25f, running.progress, 0.0001f)
        assertTrue(running.isActive)

        val done = task("2", state = DownloadState.DONE)
        assertFalse(done.isActive)
        assertEquals(0f, done.progress, 0.0001f)
    }
}
