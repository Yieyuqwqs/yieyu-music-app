package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimilarArtistsTest {

    private fun song(id: String, artist: String) =
        Song(id = id, title = "歌$id", artist = artist)

    @Test
    fun derive_ranksCollaboratorsAndExcludesSelf() {
        val songs = listOf(
            song("1", "周杰伦/蔡依林"),
            song("2", "周杰伦/蔡依林"),
            song("3", "周杰伦/费玉清"),
            song("4", "周杰伦"),
        )
        val result = SimilarArtists.derive(
            selfId = "6452",
            selfName = "周杰伦",
            songs = songs,
            source = MusicPlatform.NETEASE,
            refsOf = SimilarArtists::refsFromArtistString,
        )
        assertEquals(listOf("蔡依林", "费玉清"), result.map { it.name })
        assertEquals("合作 2 首", result[0].relation)
        assertEquals(MusicPlatform.NETEASE, result[0].source)
    }

    @Test
    fun derive_keepsPlatformIdsAndMergesNameOnlyRefs() {
        val songs = listOf(song("1", "甲/乙"), song("2", "甲/乙"), song("3", "甲/乙"))
        val refs = listOf(
            listOf(SimilarArtists.Ref("1", "甲"), SimilarArtists.Ref(null, "乙")),
            listOf(SimilarArtists.Ref("1", "甲"), SimilarArtists.Ref("2", "乙")),
            listOf(SimilarArtists.Ref("1", "甲"), SimilarArtists.Ref("2", "乙")),
        )
        var index = 0
        val result = SimilarArtists.derive(
            selfId = "1",
            selfName = "甲",
            songs = songs,
            source = MusicPlatform.NETEASE,
            refsOf = { refs[index++] },
        )
        // 名字引用与 id 引用是两个键：第一次合作单独计，后两次合并计
        assertTrue(result.all { it.name == "乙" })
        assertEquals("2", result.first().id)
        assertEquals("合作 2 首", result.first().relation)
    }

    @Test
    fun derive_emptyWhenNoCollaborators() {
        val result = SimilarArtists.derive(
            selfId = null,
            selfName = "独唱歌手",
            songs = listOf(song("1", "独唱歌手")),
            source = MusicPlatform.KUWO,
            refsOf = SimilarArtists::refsFromArtistString,
        )
        assertTrue(result.isEmpty())
    }
}
