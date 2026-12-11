package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossSourceFinderTest {

    private fun song(
        source: MusicPlatform,
        id: String,
        title: String = "晴天",
        artist: String = "周杰伦",
        durationMs: Long = 269_000L,
    ) = Song(id = id, title = title, artist = artist, durationMs = durationMs, source = source)

    @Test
    fun find_searchesOtherSearchablePlatformsOnly() = runBlocking {
        val searched = mutableListOf<MusicPlatform>()
        val finder = CrossSourceFinder { platform, _ ->
            searched += platform
            listOf(song(platform, "x-${platform.name}"))
        }
        val result = finder.find(song(MusicPlatform.QQ, "mid1"))
        // 原平台不搜，未接入搜索的平台（番茄）不搜
        assertTrue(MusicPlatform.QQ !in searched)
        assertTrue(MusicPlatform.FANQIE !in searched)
        assertEquals(searched.toSet(), result.searchedPlatforms.toSet())
        assertTrue(result.candidates.isNotEmpty())
        assertTrue(result.candidates.none { it.song.source == MusicPlatform.QQ })
    }

    @Test
    fun find_onePlatformFails_othersStillReturn() = runBlocking {
        val finder = CrossSourceFinder { platform, _ ->
            if (platform == MusicPlatform.NETEASE) throw IllegalStateException("boom")
            listOf(song(platform, "x-${platform.name}"))
        }
        val result = finder.find(song(MusicPlatform.FANQIE, "book1", durationMs = 0L))
        assertEquals(listOf(MusicPlatform.NETEASE), result.failedPlatforms)
        assertTrue(result.candidates.isNotEmpty())
    }

    @Test
    fun find_keywordUsesTitleAndFirstArtist() {
        assertEquals(
            "晴天 周杰伦",
            CrossSourceFinder.keywordOf(song(MusicPlatform.QQ, "1", artist = "周杰伦/费玉清")),
        )
        assertEquals(
            "晴天",
            CrossSourceFinder.keywordOf(song(MusicPlatform.QQ, "1", artist = "群星")),
        )
    }

    @Test
    fun platformOrder_bilibiliLastDegradedAfterFull() {
        val order = CrossSourceFinder.platformOrder(MusicPlatform.FANQIE)
        assertEquals(MusicPlatform.BILIBILI, order.last())
        val qqIndex = order.indexOf(MusicPlatform.QQ)
        val kuwoIndex = order.indexOf(MusicPlatform.KUWO)
        assertTrue(kuwoIndex in 0 until qqIndex)
    }
}
