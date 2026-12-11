package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRestoreTest {

    private fun song(id: String, source: MusicPlatform = MusicPlatform.NETEASE) =
        Song(id = id, title = "歌$id", artist = "歌手", source = source)

    @Test
    fun resolveIndex_storedIndexMatchesKey_keepsThatCopy() {
        // 同一首歌在队列里出现两次：保住用户当时那一份，不拉回第一份
        val queue = listOf(song("1"), song("2"), song("1"))
        val index = PlaybackRestore.resolveIndex(queue, storedIndex = 2, currentKey = "NETEASE|1")
        assertEquals(2, index)
    }

    @Test
    fun resolveIndex_indexShiftedByDroppedRecords_findsNearestMatch() {
        // 解码丢弃脏记录后下标错位：靠当前曲键重新定位
        val queue = listOf(song("1"), song("2"), song("3"), song("2"))
        val index = PlaybackRestore.resolveIndex(queue, storedIndex = 3, currentKey = "NETEASE|3")
        assertEquals(2, index)
    }

    @Test
    fun resolveIndex_keyMissingOrUnknown_fallsBackToClampedIndex() {
        val queue = listOf(song("1"), song("2"))
        assertEquals(1, PlaybackRestore.resolveIndex(queue, storedIndex = 99, currentKey = null))
        assertEquals(0, PlaybackRestore.resolveIndex(queue, storedIndex = -5, currentKey = ""))
        assertEquals(1, PlaybackRestore.resolveIndex(queue, storedIndex = 1, currentKey = "QQ|不存在"))
    }

    @Test
    fun resolveIndex_emptyQueue_returnsMinusOne() {
        assertEquals(-1, PlaybackRestore.resolveIndex(emptyList(), storedIndex = 0, currentKey = "NETEASE|1"))
    }

    @Test
    fun resolveIndex_sameIdDifferentPlatform_distinguishes() {
        val queue = listOf(song("1", MusicPlatform.NETEASE), song("1", MusicPlatform.QQ))
        val index = PlaybackRestore.resolveIndex(queue, storedIndex = 0, currentKey = "QQ|1")
        assertEquals(1, index)
    }

    @Test
    fun sanitizePosition_normalPosition_unchanged() {
        assertEquals(60_000L, PlaybackRestore.sanitizePosition(60_000L, durationMs = 212_000L))
    }

    @Test
    fun sanitizePosition_atOrBeyondEnd_leavesEndGuard() {
        val duration = 212_000L
        val expected = duration - PlaybackRestore.END_GUARD_MS
        assertEquals(expected, PlaybackRestore.sanitizePosition(duration, duration))
        assertEquals(expected, PlaybackRestore.sanitizePosition(duration * 10, duration))
    }

    @Test
    fun sanitizePosition_dirtyValues_clamped() {
        assertEquals(0L, PlaybackRestore.sanitizePosition(-1L, durationMs = 212_000L))
        assertEquals(
            PlaybackRestore.MAX_POSITION_MS,
            PlaybackRestore.sanitizePosition(Long.MAX_VALUE, durationMs = 0L),
        )
        // 时长比曲尾留白还短：归零从头播，不给负数
        assertEquals(0L, PlaybackRestore.sanitizePosition(500L, durationMs = 800L))
    }

    @Test
    fun shouldAutoPlay_requiresSettingAndWasPlaying() {
        assertTrue(PlaybackRestore.shouldAutoPlay(autoPlayOnStart = true, wasPlaying = true))
        assertFalse(PlaybackRestore.shouldAutoPlay(autoPlayOnStart = true, wasPlaying = false))
        assertFalse(PlaybackRestore.shouldAutoPlay(autoPlayOnStart = false, wasPlaying = true))
        assertFalse(PlaybackRestore.shouldAutoPlay(autoPlayOnStart = false, wasPlaying = false))
    }

    /** 序列化往返后仍能定位当前曲：快照键与解码队列对得上 */
    @Test
    fun roundTrip_snapshotKeyLocatesCurrentSong() {
        val queue = listOf(
            song("1", MusicPlatform.QQ),
            song("2", MusicPlatform.KUGOU),
            song("1", MusicPlatform.QQ),
        )
        val decoded = PlaybackCodec.decodeQueue(PlaybackCodec.encodeQueue(queue))
        val key = PlaybackRestore.keyOf(queue[2])
        assertEquals(2, PlaybackRestore.resolveIndex(decoded, storedIndex = 2, currentKey = key))
    }
}
