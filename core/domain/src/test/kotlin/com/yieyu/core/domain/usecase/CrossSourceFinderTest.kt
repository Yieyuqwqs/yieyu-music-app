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

    @Test
    fun find_autoTakesFivePerPlatform_manualUntruncated() = runBlocking {
        // 每平台 8 条同曲候选：自动只看前 5 条/平台，手动不截
        val finder = CrossSourceFinder { platform, _ ->
            (1..8).map { song(platform, "x-${platform.name}-$it") }
        }
        val target = song(MusicPlatform.FANQIE, "book1")
        val auto = finder.find(target, auto = true)
        val manual = finder.find(target)
        val autoPerPlatform = auto.candidates
            .groupingBy { it.song.source }.eachCount()
        assertTrue(autoPerPlatform.values.all { it <= 5 })
        assertTrue(
            auto.candidates.none { it.song.id.endsWith("-6") },
        )
        // 手动候选总数受 MAX_CANDIDATES 封顶，但单平台可超过 5 条进榜靠排名：
        // 同档同时长差时平台权重靠前的酷我占满前列，其第 6 条之后仍在手动结果里（自动则被每平台截断挡住）
        assertTrue(manual.candidates.any {
            it.song.source == MusicPlatform.KUWO &&
                it.song.id == "x-KUWO-6"
        })
        assertEquals(
            CrossSourceFinder.MAX_CANDIDATES, manual.candidates.size,
        )
    }

    @Test
    fun candidateWeight_kuwoFirst_qqOnlyWithDuration() {
        assertEquals(0, CrossSourceFinder.candidateWeight(
            song(MusicPlatform.KUWO, "1")))
        assertEquals(1, CrossSourceFinder.candidateWeight(
            song(MusicPlatform.QQ, "1")))
        assertEquals(3, CrossSourceFinder.candidateWeight(
            song(MusicPlatform.QQ, "1", durationMs = 0L)))
        assertEquals(2, CrossSourceFinder.candidateWeight(
            song(MusicPlatform.NETEASE, "1")))
        assertEquals(4, CrossSourceFinder.candidateWeight(
            song(MusicPlatform.BILIBILI, "1")))
    }

    @Test
    fun find_equalCandidates_kuwoBeforeQqWithDuration() = runBlocking {
        val finder = CrossSourceFinder { platform, _ ->
            listOf(song(platform, "x-${platform.name}"))
        }
        val result = finder.find(song(MusicPlatform.FANQIE, "book1"))
        val sources = result.candidates.map { it.song.source }
        // 同档同时长差：酷我第一，有时长的 QQ 第二，哔哩最后
        assertEquals(MusicPlatform.KUWO, sources.first())
        assertEquals(MusicPlatform.QQ, sources[1])
        assertEquals(MusicPlatform.BILIBILI, sources.last())
    }

    @Test
    fun platformOrder_kuwoFirst() {
        val order = CrossSourceFinder.platformOrder(MusicPlatform.FANQIE)
        assertEquals(MusicPlatform.KUWO, order.first())
        assertEquals(MusicPlatform.BILIBILI, order.last())
    }
}
