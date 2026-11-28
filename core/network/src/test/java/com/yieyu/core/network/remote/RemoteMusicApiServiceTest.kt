package com.yieyu.core.network.remote

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自建 API 的字段兼容与映射（不联网，用假实现） */
class RemoteMusicApiServiceTest {

    private val settings = object : MusicSourceSettings {
        override fun platform(): MusicPlatform = MusicPlatform.QQ
        override fun update(platform: MusicPlatform) = Unit
    }

    private fun service(api: RemoteApiService) = RemoteMusicApiService(api, settings)

    @Test
    fun search_mapsTopLevelSongs() = runBlocking {
        val result = service(FakeApi()).search("夜航星", 1, 6)
        assertEquals(1, result.songs.size)
        assertEquals("1", result.songs[0].id)
        assertEquals("夜航星", result.songs[0].name)
        assertEquals("示例歌手", result.songs[0].artists.first().name)
        assertEquals("https://cover/1.jpg", result.songs[0].album?.coverUrl)
        assertEquals(212_000L, result.songs[0].durationMs)
    }

    @Test
    fun search_mapsDataSongsShape() = runBlocking {
        val api = object : FakeApi() {
            override suspend fun search(keyword: String, page: Int, pageSize: Int, source: String) =
                RemoteSearchResponse(
                    data = RemoteSearchData(
                        total = 1,
                        songs = listOf(RemoteSong(songId = "9", title = "嵌套形状", duration = 90)),
                    ),
                )
        }
        val result = service(api).search("x", 1, 6)
        assertEquals("9", result.songs[0].id)
        assertEquals("嵌套形状", result.songs[0].name)
        assertEquals(90_000L, result.songs[0].durationMs)
    }

    @Test
    fun playUrl_prefersTopLevelUrlAndKeepsHeaders() = runBlocking {
        val result = service(FakeApi()).getPlayUrl("1", "lossless")
        assertEquals(0, result.code)
        assertEquals("https://cdn/a.flac", result.url)
        assertEquals("https://music.163.com/", result.headers["Referer"])
    }

    @Test
    fun playUrl_blank_returnsError() = runBlocking {
        val api = object : FakeApi() {
            override suspend fun playUrl(songId: String, quality: String, source: String) =
                RemoteUrlResponse(code = 0, url = null, message = "无版权")
        }
        val result = service(api).getPlayUrl("1", "standard")
        assertEquals(404, result.code)
        assertEquals("无版权", result.message)
    }

    @Test
    fun lyric_mapsLrc() = runBlocking {
        val result = service(FakeApi()).getLyric("1")
        assertEquals(0, result.code)
        assertTrue(result.raw.orEmpty().contains("[00:01.00]"))
    }

    @Test
    fun suggestions_dedupesAndCaps() = runBlocking {
        val api = object : FakeApi() {
            override suspend fun suggest(keyword: String, source: String) =
                RemoteSuggestResponse(suggestions = listOf("a", "a", "b", "", "c"))
        }
        assertEquals(listOf("a", "b", "c"), service(api).suggestions("x"))
    }

    private open class FakeApi : RemoteApiService {
        override suspend fun search(keyword: String, page: Int, pageSize: Int, source: String) =
            RemoteSearchResponse(
                code = 0,
                total = 1,
                songs = listOf(
                    RemoteSong(
                        id = "1",
                        name = "夜航星",
                        artists = listOf("示例歌手"),
                        album = "示例专辑",
                        cover = "https://cover/1.jpg",
                        durationMs = 212_000L,
                    ),
                ),
            )

        override suspend fun playUrl(songId: String, quality: String, source: String) =
            RemoteUrlResponse(
                code = 0,
                url = "https://cdn/a.flac",
                quality = quality,
                headers = mapOf("Referer" to "https://music.163.com/"),
            )

        override suspend fun lyric(songId: String, source: String) =
            RemoteLyricResponse(code = 0, lrc = "[00:01.00]第一句")

        override suspend fun suggest(keyword: String, source: String) =
            RemoteSuggestResponse(suggestions = listOf("夜航星"))
    }
}
