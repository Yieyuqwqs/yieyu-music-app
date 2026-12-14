package com.yieyu.core.network

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.model.SongEntity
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
        override suspend fun search(keyword: String, page: Int, pageSize: Int, platform: MusicPlatform) =
            SearchResponseEntity(
                code = 0,
                songs = listOf(
                    SongEntity(
                        id = "100",
                        name = "夜曲",
                        album = AlbumEntity(name = "十一月的萧邦"),
                    ),
                ),
            )

        override suspend fun getPlayUrl(songId: String, quality: String, source: MusicPlatform) =
            PlayUrlResponseEntity(code = 0, url = "https://cdn/a.mp3")

        override suspend fun getLyric(song: Song) =
            LyricResponseEntity(code = lyricCode, message = "boom", raw = lyricRaw)
    }

    private fun sourceSettings(platform: MusicPlatform): MusicSourceSettings =
        object : MusicSourceSettings {
            override fun platform(): MusicPlatform = platform
            override fun update(platform: MusicPlatform) = Unit
        }

    private fun repository(
        api: MusicApiService = api(),
        parser: LyricParser = LyricParser { Lyric.EMPTY },
        platform: MusicPlatform = MusicPlatform.NETEASE,
    ) = MusicRepositoryImpl(api, parser, sourceSettings(platform))

    @Test
    fun getLyric_usesInjectedParser() = runBlocking {
        val fromNative = Lyric(listOf(LyricLine(0L, "来自C解析器")))
        val lyric = repository(parser = LyricParser { fromNative }).getLyric("1")

        assertEquals(1, lyric.lines.size)
        assertEquals("来自C解析器", lyric.lines[0].text)
    }

    @Test
    fun getLyric_fallsBackToKotlinParser_whenNativeReturnsEmpty() = runBlocking {
        val lyric = repository().getLyric("1")

        assertEquals(2, lyric.lines.size)
        assertEquals("第一句", lyric.lines[0].text)
        assertEquals(1_000L, lyric.lines[0].timeMs)
    }

    @Test
    fun getLyric_noOwnLyricFallsToCrossPlatformSameSong() = runBlocking {
        // 哔哩无歌词接口：严格同曲匹配到网易云版本取词
        val api = object : MusicApiService {
            override suspend fun search(
                keyword: String, page: Int, pageSize: Int, platform: MusicPlatform,
            ) = SearchResponseEntity(
                code = 0,
                songs = if (platform == MusicPlatform.NETEASE) {
                    listOf(
                        SongEntity(
                            id = "100", name = "夜曲",
                            artists = listOf(com.yieyu.core.network.model.ArtistEntity(name = "周杰伦")),
                        ),
                    )
                } else {
                    emptyList()
                },
            )

            override suspend fun getPlayUrl(
                songId: String, quality: String, source: MusicPlatform,
            ) = PlayUrlResponseEntity(code = 0, url = "https://cdn/a.mp3")

            override suspend fun getLyric(song: Song) =
                if (song.source == MusicPlatform.NETEASE) {
                    LyricResponseEntity(code = 0, raw = rawLrc)
                } else {
                    LyricResponseEntity(code = 404, message = "暂无歌词")
                }
        }
        val song = Song(
            id = "BV1", title = "夜曲", artist = "周杰伦",
            source = MusicPlatform.BILIBILI,
        )
        val lyric = repository(api = api).getLyric(song)
        assertEquals(2, lyric.lines.size)
        assertEquals("第一句", lyric.lines[0].text)
    }

    @Test
    fun getPlayUrl_mapsUrlAndQuality() = runBlocking {
        val playUrl = repository().getPlayUrl("1", AudioQuality.FLAC)

        assertEquals("https://cdn/a.mp3", playUrl.url)
        assertEquals(AudioQuality.FLAC, playUrl.quality)
    }

    @Test
    fun errorCode_throwsApiException() = runBlocking {
        val result = runCatching { repository(api = api(lyricCode = 500)).getLyric("1") }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ApiException)
    }

    /** P0 回归：搜索时用哪个平台，每首歌就必须被打上那个平台。否则切平台后队列会用错平台的 id 去取链。 */
    @Test
    fun search_tagsEverySongWithSearchPlatform() = runBlocking {
        val songs = repository(platform = MusicPlatform.QQ).search("夜")

        assertEquals(1, songs.size)
        assertEquals(MusicPlatform.QQ, songs[0].source)
    }

    @Test
    fun search_withDefaultPlatform_hasNoSongs() = runBlocking {
        val emptyApi = object : MusicApiService {
            override suspend fun search(keyword: String, page: Int, pageSize: Int, platform: MusicPlatform) =
                SearchResponseEntity(code = 0)

            override suspend fun getPlayUrl(songId: String, quality: String, source: MusicPlatform) =
                PlayUrlResponseEntity(code = 0)

            override suspend fun getLyric(song: Song) = LyricResponseEntity(code = 0)
        }
        assertTrue(repository(api = emptyApi).search("夜").isEmpty())
    }

    @Test
    fun getLyric_lineOnlyOwn_borrowsWordsFromCrossPlatform() = runBlocking {
        // QQ 只有行级、网易同歌有 YRC 逐字：借字后行文本/时间仍是 QQ 的
        val api = object : MusicApiService {
            override suspend fun search(
                keyword: String, page: Int, pageSize: Int, platform: MusicPlatform,
            ) = SearchResponseEntity(
                code = 0,
                songs = if (platform == MusicPlatform.NETEASE) {
                    listOf(
                        SongEntity(
                            id = "26598946", name = "山丘",
                            artists = listOf(com.yieyu.core.network.model.ArtistEntity(name = "李宗盛")),
                        ),
                    )
                } else {
                    emptyList()
                },
            )

            override suspend fun getPlayUrl(
                songId: String, quality: String, source: MusicPlatform,
            ) = PlayUrlResponseEntity(code = 0, url = "https://cdn/a.mp3")

            override suspend fun getLyric(song: Song) = when (song.source) {
                MusicPlatform.QQ -> LyricResponseEntity(
                    code = 0,
                    raw = "[00:19.65]想说却还没说的还很多\n[00:29.73]攒着是因为想写成歌",
                )
                else -> LyricResponseEntity(
                    code = 0,
                    wordRaw = "[19370,6480](19370,460,0)想(19830,270,0)说(20100,340,0)却" +
                        "(20440,450,0)还(20890,290,0)没(21180,370,0)说(21550,2610,0)的 " +
                        "(24160,400,0)还(24560,320,0)很(24880,970,0)多\n" +
                        "[29450,3130](29450,340,0)攒(29790,230,0)着(30020,170,0)是(30190,210,0)因" +
                        "(30400,420,0)为(30820,290,0)想(31110,290,0)写(31400,230,0)成(31630,950,0)歌",
                    wordFormat = "YRC",
                )
            }
        }
        val song = Song(
            id = "003ryaYw2nWz55", title = "山丘", artist = "李宗盛",
            source = MusicPlatform.QQ,
        )
        val lyric = repository(api = api).getLyric(song)
        assertEquals(2, lyric.lines.size)
        assertEquals("想说却还没说的还很多", lyric.lines[0].text)
        assertEquals(10, lyric.lines[0].words.size)
        assertEquals(19_650L, lyric.lines[0].words[0].startMs)
        assertEquals(460L, lyric.lines[0].words[0].durationMs)
    }
}
