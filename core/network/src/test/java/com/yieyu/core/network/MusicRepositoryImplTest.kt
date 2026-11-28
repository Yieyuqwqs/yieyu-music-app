package com.yieyu.core.network

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 仓储层：歌词优先走 C 解析器，失败回落 Kotlin 解析 */
class MusicRepositoryImplTest {

    private val rawLrc = "[00:01.00]第一句\n[00:03.00]第二句"

    private fun api(
        lyricCode: Int = 0,
        lyricRaw: String? = rawLrc,
    ): MusicApiService = object : MusicApiService {
        override suspend fun search(keyword: String, page: Int, pageSize: Int) =
            SearchResponseEntity(code = 0)

        override suspend fun getPlayUrl(songId: String, quality: String) =
            PlayUrlResponseEntity(code = 0, url = "https://cdn/a.mp3")

        override suspend fun getLyric(songId: String) =
            LyricResponseEntity(code = lyricCode, message = "boom", raw = lyricRaw)
    }

    @Test
    fun getLyric_usesInjectedParser() = runBlocking {
        val fromNative = Lyric(listOf(LyricLine(0L, "来自C解析器")))
        val repository = MusicRepositoryImpl(api(), LyricParser { fromNative })

        val lyric = repository.getLyric("1")

        assertEquals(1, lyric.lines.size)
        assertEquals("来自C解析器", lyric.lines[0].text)
    }

    @Test
    fun getLyric_fallsBackToKotlinParser_whenNativeReturnsEmpty() = runBlocking {
        val repository = MusicRepositoryImpl(api(), LyricParser { Lyric.EMPTY })

        val lyric = repository.getLyric("1")

        assertEquals(2, lyric.lines.size)
        assertEquals("第一句", lyric.lines[0].text)
        assertEquals(1_000L, lyric.lines[0].timeMs)
    }

    @Test
    fun getPlayUrl_mapsUrlAndQuality() = runBlocking {
        val repository = MusicRepositoryImpl(api(), LyricParser { Lyric.EMPTY })

        val playUrl = repository.getPlayUrl("1", AudioQuality.LOSSLESS)

        assertEquals("https://cdn/a.mp3", playUrl.url)
        assertEquals(AudioQuality.LOSSLESS, playUrl.quality)
    }

    @Test
    fun errorCode_throwsApiException() = runBlocking {
        val repository = MusicRepositoryImpl(api(lyricCode = 500), LyricParser { Lyric.EMPTY })

        val result = runCatching { repository.getLyric("1") }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ApiException)
    }

    @Test
    fun search_mapsEmptyList() = runBlocking {
        val repository = MusicRepositoryImpl(api(), LyricParser { Lyric.EMPTY })
        assertTrue(repository.search("夜").isEmpty())
    }
}
