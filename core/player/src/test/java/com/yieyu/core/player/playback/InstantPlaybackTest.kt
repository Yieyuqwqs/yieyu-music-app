package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstantPlaybackTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = id, artist = "a", source = source)

    // ---- 投机预解析节流口径：限流根因修后一律停发 ----

    @Test
    fun `speculative prefetch is disabled to avoid gateway rate limit`() {
        // 点歌前预解析把网关打限流、真点反而放不出声：任何网络
        // 条件下上限恒 0，点歌才解析（旧版一次一请求口径）。
        assertEquals(0, PrefetchPolicy.candidateLimit(meteredNetwork = false, dataSaverEnabled = false))
        assertEquals(0, PrefetchPolicy.candidateLimit(meteredNetwork = false, dataSaverEnabled = true))
        assertEquals(0, PrefetchPolicy.candidateLimit(meteredNetwork = true, dataSaverEnabled = false))
        assertEquals(0, PrefetchPolicy.candidateLimit(meteredNetwork = true, dataSaverEnabled = true))
        val songs = listOf(song("1"), song("2", MusicPlatform.QQ))
        assertTrue(
            PrefetchPolicy.selectCandidates(songs, meteredNetwork = false, dataSaverEnabled = false).isEmpty(),
        )
    }
}
