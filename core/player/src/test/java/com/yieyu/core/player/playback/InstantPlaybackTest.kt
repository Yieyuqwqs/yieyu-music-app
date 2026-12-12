package com.yieyu.core.player.playback

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstantPlaybackTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = id, artist = "a", source = source)

    // ---- 缓冲策略不变量：以后调参调出「攒几秒才出声」，这里先红 ----

    @Test
    fun `buffer durations keep instant-start ordering`() {
        val p = PlaybackBufferPolicy
        assertTrue(p.BUFFER_FOR_PLAYBACK_MS > 0)
        assertTrue(p.BUFFER_FOR_PLAYBACK_MS <= p.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)
        assertTrue(p.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS <= p.MIN_BUFFER_MS)
        assertTrue(p.MIN_BUFFER_MS <= p.MAX_BUFFER_MS)
    }

    @Test
    fun `first playback buffer stays in sub-second instant range`() {
        // 秒播量级：500..1000ms 媒体时长。默认 2500 是视频口径，
        // 回到那个量级等于把点歌延迟又加回去。
        assertTrue(PlaybackBufferPolicy.BUFFER_FOR_PLAYBACK_MS in 500..1_000)
        // 预下载封顶不超默认 50s：切歌浪费的流量要有界
        assertTrue(PlaybackBufferPolicy.MAX_BUFFER_MS <= 50_000)
    }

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
