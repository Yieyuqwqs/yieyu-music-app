package com.yieyu.feature.search

import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 搜索结果滚动保留键：平台/类型/已搜词任一不同就是另一份列表，位置不串。 */
class SearchScrollKeyTest {

    @Test
    fun sameResult_sameKey() {
        assertEquals(
            searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.SONG, "山丘"),
            searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.SONG, "山丘"),
        )
    }

    @Test
    fun platformKindOrKeywordChange_differentKey() {
        val base = searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.SONG, "山丘")
        assertNotEquals(
            base,
            searchResultsScrollKey(MusicPlatform.QQ, SearchKind.SONG, "山丘"),
        )
        assertNotEquals(
            base,
            searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.ALBUM, "山丘"),
        )
        assertNotEquals(
            base,
            searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.SONG, "成都"),
        )
    }

    @Test
    fun keywordTrimmed_blankKeywordStillKeyedByPlatformAndKind() {
        assertEquals(
            searchResultsScrollKey(MusicPlatform.KUGOU, SearchKind.ARTIST, "李宗盛"),
            searchResultsScrollKey(MusicPlatform.KUGOU, SearchKind.ARTIST, " 李宗盛 "),
        )
        assertNotEquals(
            searchResultsScrollKey(MusicPlatform.NETEASE, SearchKind.SONG, ""),
            searchResultsScrollKey(MusicPlatform.QQ, SearchKind.SONG, ""),
        )
    }
}
