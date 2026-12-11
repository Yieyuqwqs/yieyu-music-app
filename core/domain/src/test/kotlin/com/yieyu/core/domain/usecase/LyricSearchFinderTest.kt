package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 歌词搜歌单测：校验通过/不通过/没法校验三态严格区分。 */
class LyricSearchFinderTest {

    private fun song(id: String, source: MusicPlatform) = Song(
        id = id, title = "歌$id", artist = "歌手", source = source,
    )

    @Test
    fun find_verifiedUnverifiedAndRejectedAreSeparated() = runBlocking {
        val neteaseHit = song("1", MusicPlatform.NETEASE)
        val neteaseMiss = song("2", MusicPlatform.NETEASE)
        val kuwoNoLyric = song("3", MusicPlatform.KUWO)
        val finder = LyricSearchFinder(
            searchByLyric = { platform, _ ->
                when (platform) {
                    MusicPlatform.NETEASE -> listOf(neteaseHit, neteaseMiss)
                    MusicPlatform.KUWO -> listOf(kuwoNoLyric)
                    MusicPlatform.QQ -> throw RuntimeException("接口挂了")
                    else -> emptyList()
                }
            },
            lyricOf = { song ->
                when (song.id) {
                    "1" -> Lyric(listOf(LyricLine(0, "天青色等烟雨，而我在等你")))
                    "2" -> Lyric(listOf(LyricLine(0, "完全不相干的一句")))
                    else -> null
                }
            },
        )
        val result = finder.find("天青色等烟雨")
        // 校验通过：附命中行与来源
        assertEquals(1, result.verified.size)
        assertEquals("1", result.verified[0].song.id)
        assertTrue(result.verified[0].verified)
        assertEquals("网易云音乐", result.verified[0].sourceLabel)
        // 有歌词但片段不在里面：丢弃，不进任何一区
        assertTrue(result.unverified.none { it.song.id == "2" })
        // 取不到歌词：未校验区，不冒充命中
        assertEquals(listOf("3"), result.unverified.map { it.song.id })
        assertTrue(!result.unverified[0].verified)
        // 失败平台如实回报；番茄不可搜索不参与
        assertEquals(listOf(MusicPlatform.QQ), result.failedPlatforms)
        assertTrue(MusicPlatform.FANQIE !in result.searchedPlatforms)
        assertEquals(MusicPlatform.NETEASE, result.searchedPlatforms.first())
    }

    @Test
    fun find_tooShortFragmentSearchesNothing() = runBlocking {
        var searched = false
        val finder = LyricSearchFinder(
            searchByLyric = { _, _ ->
                searched = true
                emptyList()
            },
            lyricOf = { null },
        )
        val result = finder.find("我爱你")
        assertTrue(!searched)
        assertTrue(result.verified.isEmpty())
        assertTrue(result.searchedPlatforms.isEmpty())
    }

    @Test
    fun platformOrder_neteaseFirstBilibiliLast() {
        val order = LyricSearchFinder.platformOrder()
        assertEquals(MusicPlatform.NETEASE, order.first())
        assertEquals(MusicPlatform.BILIBILI, order.last())
        assertTrue(order.all { it.searchable })
    }
}
