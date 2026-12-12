package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.LxSyncMode
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LxSyncListCodecTest {

    private fun song(
        id: String,
        source: MusicPlatform,
        altId: String? = null,
    ) = Song(
        id = id,
        title = "歌$id",
        artist = "歌手",
        album = "专辑",
        coverUrl = "https://example.com/c.jpg",
        durationMs = 269_000,
        source = source,
        platformAltId = altId,
    )

    private val snapshot = LibrarySnapshot(
        favorites = listOf(song("34720827", MusicPlatform.NETEASE)),
        playlists = listOf(
            UserPlaylist(
                id = "userlist_1",
                name = "夜跑",
                createdAt = 1L,
                songs = listOf(
                    song("0039MnYb0qxYhV", MusicPlatform.QQ, altId = "107192078"),
                    song("abcdef0123456789abcdef0123456789", MusicPlatform.KUGOU, altId = "98765"),
                    song("228908", MusicPlatform.KUWO),
                    // LX 不认的平台：出站跳过计数，不冒充
                    song("BV1xx411c7mD", MusicPlatform.BILIBILI),
                ),
            ),
        ),
    )

    @Test
    fun `encode then decode round-trips the four LX platforms`() {
        val encoded = LxSyncListCodec.encode(snapshot)
        assertEquals(4, encoded.songCount)
        assertEquals(1, encoded.skippedUnsupportedCount)

        val decoded = LxSyncListCodec.decode(encoded.json)
        assertEquals(listOf("34720827"), decoded.favorites.map { it.id })
        val playlist = decoded.playlists.single()
        assertEquals("夜跑", playlist.name)
        assertEquals(
            listOf(
                MusicPlatform.QQ to "0039MnYb0qxYhV",
                MusicPlatform.KUGOU to "abcdef0123456789abcdef0123456789",
                MusicPlatform.KUWO to "228908",
            ),
            playlist.songs.map { it.source to it.id },
        )
        // 第二种 id 形态随行：QQ 数字 songid / 酷狗 album_audio_id
        assertEquals("107192078", playlist.songs[0].platformAltId)
        assertEquals("98765", playlist.songs[1].platformAltId)
        assertEquals(269_000L, playlist.songs[0].durationMs)
    }

    @Test
    fun `empty remote list data is a valid state, not an error`() {
        val decoded = LxSyncListCodec.decode(
            """{"defaultList":[],"loveList":[],"tempList":[],"userList":[]}""",
        )
        assertEquals(0, decoded.totalSongCount)
    }

    @Test
    fun `applyRemote honours mode direction`() {
        val remote = LxSyncListCodec.decode(LxSyncListCodec.encode(snapshot).json)
        val current = LibrarySnapshot(
            favorites = listOf(song("999", MusicPlatform.NETEASE)),
        )

        // 取消 / 本机覆盖方向：本机数据不动
        assertEquals(
            current,
            LxSyncListCodec.applyRemote(current, remote, LxSyncMode.CANCEL),
        )
        assertEquals(
            current,
            LxSyncListCodec.applyRemote(
                current, remote, LxSyncMode.OVERWRITE_LOCAL_REMOTE_FULL,
            ),
        )

        // 合并：收藏取并集，本机已有的不丢
        val merged = LxSyncListCodec.applyRemote(
            current, remote, LxSyncMode.MERGE_REMOTE_LOCAL, nowMs = 2L,
        )
        assertEquals(setOf("999", "34720827"), merged.favorites.map { it.id }.toSet())
        assertEquals(1, merged.playlists.size)

        // 完全以服务器为准：整表替换
        val replaced = LxSyncListCodec.applyRemote(
            current, remote, LxSyncMode.OVERWRITE_REMOTE_LOCAL_FULL, nowMs = 2L,
        )
        assertEquals(listOf("34720827"), replaced.favorites.map { it.id })
        assertTrue(replaced.playlists.single().songs.size == 3)
    }
}
