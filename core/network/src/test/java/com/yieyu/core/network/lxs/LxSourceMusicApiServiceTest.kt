package com.yieyu.core.network.lxs

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网关适配层的不变量（不联网，用假 gateway）。
 * 每个用例都对应一个「老项目踩过的坑」，改这里之前先看测试名。
 */
class LxSourceMusicApiServiceTest {

    private val settings = object : MusicSourceSettings {
        override fun platform(): MusicPlatform = MusicPlatform.NETEASE
        override fun update(platform: MusicPlatform) = Unit
    }

    private fun service(gateway: LxSourceGateway) = LxSourceMusicApiService(gateway, settings)

    private open class FakeGateway : LxSourceGateway {
        override suspend fun sourceTable() =
            LxSourceTable("1.1.17", mapOf("wy" to listOf("128k", "320k", "flac")))
        override suspend fun search(platform: MusicPlatform, keyword: String, page: Int, pageSize: Int) =
            emptyList<LxSong>() to 0
        override suspend fun playUrl(platform: MusicPlatform, songId: String, quality: AudioQuality) =
            LxUrlResult("https://cdn/a.mp3", quality, null)
        override suspend fun lyric(platform: MusicPlatform, songId: String): String? = null
        override suspend fun cover(platform: MusicPlatform, songId: String): String? = null
        override suspend fun verifyKey(): Boolean = true
    }

    // ---- 搜索 ----

    @Test
    fun search_mapsGatewaySongToEntity() = runBlocking {
        val gateway = object : FakeGateway() {
            override suspend fun search(platform: MusicPlatform, keyword: String, page: Int, pageSize: Int) =
                listOf(
                    LxSong(
                        id = "1431292823",
                        name = "夜航星",
                        artist = "蔡明希（不才）/三体宇宙",
                        album = "我的三体",
                        cover = "https://p1.music.126.net/x.jpg",
                        durationMs = 303_701,
                    ),
                ) to 301
        }

        val result = service(gateway).search("夜航星", 1, 20)

        assertEquals(0, result.code)
        assertEquals(301, result.total)
        assertEquals(1, result.songs.size)
        assertEquals("1431292823", result.songs[0].id)
        assertEquals(2, result.songs[0].artists.size)
        assertEquals("蔡明希（不才）", result.songs[0].artists[0].name)
        assertEquals("我的三体", result.songs[0].album?.name)
        assertEquals("https://p1.music.126.net/x.jpg", result.songs[0].album?.coverUrl)
        assertEquals(303_701L, result.songs[0].durationMs)
    }

    @Test
    fun search_surfacesGatewayMessageInsteadOfSwallowingIt() = runBlocking {
        // 老项目的 bug：403 被探测层当成「不是这个网关」，用户只看到「没有可用音源」
        val gateway = object : FakeGateway() {
            override suspend fun search(
                platform: MusicPlatform,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): Pair<List<LxSong>, Int> = throw LxError(403, "密钥验证失败")
        }

        val result = service(gateway).search("夜航星", 1, 20)

        assertEquals(403, result.code)
        assertEquals("密钥验证失败", result.message)
        assertTrue(result.songs.isEmpty())
    }

    // ---- 取流 ----

    @Test
    fun playUrl_reportsActualQualityWhenGatewayDowngrades() = runBlocking {
        val gateway = object : FakeGateway() {
            override suspend fun playUrl(platform: MusicPlatform, songId: String, quality: AudioQuality) =
                LxUrlResult("https://cdn/a.mp3", AudioQuality.HIGH, 1_900_000_000_000L)
        }

        val result = service(gateway).getPlayUrl("1431292823", AudioQuality.FLAC.apiValue)

        assertEquals(0, result.code)
        assertEquals("https://cdn/a.mp3", result.url)
        assertEquals(AudioQuality.HIGH.apiValue, result.quality)
        assertEquals(1_900_000_000_000L, result.expiresAt)
    }

    @Test
    fun playUrl_mapsUnauthorizedToVisibleError() = runBlocking {
        val gateway = object : FakeGateway() {
            override suspend fun playUrl(platform: MusicPlatform, songId: String, quality: AudioQuality): LxUrlResult =
                throw LxError(403, "密钥验证失败")
        }

        val result = service(gateway).getPlayUrl("1", AudioQuality.HIGH.apiValue)

        assertEquals(403, result.code)
        assertTrue(result.message!!.contains("密钥"))
    }

    // ---- 歌词 ----

    @Test
    fun lyric_returnsNotFoundWhenGatewayHasNothing() = runBlocking {
        val gateway = object : FakeGateway() {
            override suspend fun lyric(platform: MusicPlatform, songId: String) = null
        }

        val result = service(gateway).getLyric("1")

        assertEquals(404, result.code)
        assertEquals(null, result.raw)
    }

    @Test
    fun lyric_passesRawLrcThrough() = runBlocking {
        val gateway = object : FakeGateway() {
            override suspend fun lyric(platform: MusicPlatform, songId: String) = "[00:01.00]第一句"
        }

        val result = service(gateway).getLyric("1")

        assertEquals(0, result.code)
        assertEquals("[00:01.00]第一句", result.raw)
    }
}
