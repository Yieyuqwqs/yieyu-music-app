package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteSortSelectionTest {

    // 收藏列表「新的在前」：c 最新、a 最旧
    private val a = Song(id = "1", title = "Beta", artist = "Zed", durationMs = 100_000)
    private val b = Song(id = "2", title = "alpha", artist = "Amy", durationMs = 300_000)
    private val c = Song(id = "3", title = "Gamma", artist = "Amy", durationMs = 0)
    private val favorites = listOf(c, b, a)

    @Test
    fun recentFirstKeepsCollectionOrder_oldestReverses() {
        assertEquals(
            favorites,
            FavoriteSortLogic.sort(favorites, FavoriteSortMode.RECENT_FIRST),
        )
        assertEquals(
            favorites.reversed(),
            FavoriteSortLogic.sort(favorites, FavoriteSortMode.OLDEST_FIRST),
        )
    }

    @Test
    fun titleSortCaseInsensitive() {
        val sorted = FavoriteSortLogic.sort(favorites, FavoriteSortMode.TITLE)
        assertEquals(listOf(b, a, c), sorted)
    }

    @Test
    fun artistSortThenTitle() {
        val sorted = FavoriteSortLogic.sort(favorites, FavoriteSortMode.ARTIST)
        // Amy 的两首按歌名 alpha < Gamma，Zed 最后
        assertEquals(listOf(b, c, a), sorted)
    }

    @Test
    fun playCountSortUsesRealCounts_noRecordCountsAsZero() {
        val counts = mapOf(a.id to 5, b.id to 5)
        val sorted = FavoriteSortLogic.sort(
            favorites,
            FavoriteSortMode.PLAY_COUNT,
        ) { counts[it.id] ?: 0 }
        // 同次数保持收藏顺序（b 在 a 前），无记录的 c 垫底
        assertEquals(listOf(b, a, c), sorted)
    }

    @Test
    fun durationSortLongestFirst_unknownLast() {
        val sorted = FavoriteSortLogic.sort(favorites, FavoriteSortMode.DURATION)
        assertEquals(listOf(b, a, c), sorted)
    }

    @Test
    fun fromNameUnknownFallsBackToRecent() {
        assertEquals(
            FavoriteSortMode.RECENT_FIRST,
            FavoriteSortMode.fromName("NOPE"),
        )
        assertEquals(
            FavoriteSortMode.TITLE,
            FavoriteSortMode.fromName(FavoriteSortMode.TITLE.name),
        )
    }

    @Test
    fun selectionTogglePruneAndOrder() {
        var selected = SongSelection.toggle(emptySet(), a)
        selected = SongSelection.toggle(selected, c)
        assertEquals(2, selected.size)
        selected = SongSelection.toggle(selected, a)
        assertEquals(setOf(SongSelection.keyOf(c)), selected)

        // 列表里删掉 c 后，选中集自动失效，不对幽灵歌曲动手
        val pruned = SongSelection.prune(selected, listOf(a, b))
        assertTrue(pruned.isEmpty())

        val all = SongSelection.selectAll(favorites)
        assertEquals(
            favorites,
            SongSelection.selectedSongs(favorites, all),
        )
    }

    @Test
    fun selectionKeyDistinguishesPlatforms() {
        val sameIdOtherPlatform = a.copy(source = MusicPlatform.QQ)
        assertTrue(
            SongSelection.keyOf(a) != SongSelection.keyOf(sameIdOtherPlatform),
        )
    }
}
