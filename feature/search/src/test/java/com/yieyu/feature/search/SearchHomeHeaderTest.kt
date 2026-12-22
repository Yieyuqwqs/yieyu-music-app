package com.yieyu.feature.search

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 问候头显隐：没输入没搜过才占屏，打字/出结果/搜过无结果都收起让位给结果区，
 * 不然固定头把结果挤到看不见歌名（2026-12-22 夜雨真机报告）。 */
class SearchHomeHeaderTest {

    @Test
    fun idle_showsHeader() {
        assertTrue(SearchUiState().showHomeHeader)
    }

    @Test
    fun typing_hidesHeader() {
        assertFalse(SearchUiState(keyword = "山").showHomeHeader)
    }

    @Test
    fun results_hidesHeader() {
        val song = Song(
            id = "1",
            title = "山丘",
            artist = "李宗盛",
            source = MusicPlatform.NETEASE,
        )
        assertFalse(
            SearchUiState(
                keyword = "山丘",
                searchedKeyword = "山丘",
                hasSearched = true,
                songs = listOf(song),
            ).showHomeHeader,
        )
    }

    @Test
    fun searchedEmpty_hidesHeader_clearedShowsAgain() {
        assertFalse(
            SearchUiState(keyword = "山丘", hasSearched = true).showHomeHeader,
        )
        // 清空关键词后 reducer 把 hasSearched/结果一并清掉，回到 idle 态
        assertTrue(SearchUiState(keyword = "").showHomeHeader)
    }
}
