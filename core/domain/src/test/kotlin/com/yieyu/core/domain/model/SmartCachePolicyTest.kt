package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartCachePolicyTest {

    private fun stat(id: String, plays: Int, listenedMs: Long = plays * 60_000L) =
        SongPlayStat(
            song = Song(id = id, title = "歌$id", artist = "歌手"),
            playCount = plays,
            listenedMs = listenedMs,
            lastPlayedAt = plays.toLong(),
        )

    @Test
    fun candidates_onlyFrequentNotCachedNotLocal() {
        val stats = ListeningStatsSnapshot(
            songs = listOf(
                stat("hot", SmartCacheSmartCacheNetworkPolicy.MIN_PLAY_COUNT + 2),
                stat("warm", SmartCacheSmartCacheNetworkPolicy.MIN_PLAY_COUNT),
                stat("cold", SmartCacheSmartCacheNetworkPolicy.MIN_PLAY_COUNT - 1),
                stat("cached", SmartCacheSmartCacheNetworkPolicy.MIN_PLAY_COUNT + 5),
                SongPlayStat(
                    song = Song(id = "local:content://x", title = "本地", artist = "甲"),
                    playCount = 99,
                    listenedMs = 99_000L,
                    lastPlayedAt = 99L,
                ),
            ),
        )
        val result = SmartCacheSmartCacheNetworkPolicy.candidates(
            stats,
            cachedKeys = setOf("${MusicPlatform.NETEASE.name}|cached"),
        )
        assertEquals(listOf("hot", "warm"), result.map { it.id })
    }

    @Test
    fun candidates_cappedPerRound() {
        val stats = ListeningStatsSnapshot(
            songs = (1..30).map { stat("s$it", SmartCacheSmartCacheNetworkPolicy.MIN_PLAY_COUNT + it) },
        )
        val result = SmartCacheSmartCacheNetworkPolicy.candidates(stats, cachedKeys = emptySet())
        assertEquals(SmartCacheSmartCacheNetworkPolicy.MAX_PER_ROUND, result.size)
        // 次数多的在前
        assertEquals("s30", result.first().id)
    }

    @Test
    fun networkPolicy_wifiOnlyBlocksMetered() {
        assertTrue(SmartCacheSmartCacheNetworkPolicy.networkAllowed(SmartCacheNetworkPolicy.WIFI_ONLY, online = true, metered = false))
        assertFalse(SmartCacheSmartCacheNetworkPolicy.networkAllowed(SmartCacheNetworkPolicy.WIFI_ONLY, online = true, metered = true))
        assertTrue(SmartCacheSmartCacheNetworkPolicy.networkAllowed(SmartCacheNetworkPolicy.ANY, online = true, metered = true))
        assertFalse(SmartCacheSmartCacheNetworkPolicy.networkAllowed(SmartCacheNetworkPolicy.ANY, online = false, metered = false))
        assertNull(SmartCacheSmartCacheNetworkPolicy.networkBlockReason(SmartCacheNetworkPolicy.WIFI_ONLY, true, false))
        assertTrue(
            SmartCacheSmartCacheNetworkPolicy.networkBlockReason(SmartCacheNetworkPolicy.WIFI_ONLY, true, true)!!
                .contains("移动数据"),
        )
        assertTrue(
            SmartCacheSmartCacheNetworkPolicy.networkBlockReason(SmartCacheNetworkPolicy.ANY, false, false)!!
                .contains("无网络"),
        )
    }

    private fun entry(id: String, sizeMb: Long, lastUsed: Long) = SmartCacheEntry(
        song = Song(id = id, title = id, artist = "甲"),
        quality = AudioQuality.HIGH,
        sizeBytes = sizeMb * 1024L * 1024L,
        cachedAtMs = lastUsed,
        lastUsedAtMs = lastUsed,
    )

    @Test
    fun eviction_oldestFirstUntilUnderLimit() {
        val entries = listOf(
            entry("new", 100, lastUsed = 300),
            entry("old", 100, lastUsed = 100),
            entry("mid", 100, lastUsed = 200),
        )
        val limit = 150L * 1024L * 1024L
        val plan = SmartCacheSmartCacheNetworkPolicy.evictionPlan(entries, limit)
        // 总 300MB → 淘汰最旧两首剩 100MB，不动最近听的
        assertEquals(listOf("old", "mid"), plan.map { it.song.id })
        // 没超限不淘汰；不限（0）不淘汰
        assertTrue(SmartCacheSmartCacheNetworkPolicy.evictionPlan(entries, Long.MAX_VALUE).isEmpty())
        assertTrue(SmartCacheSmartCacheNetworkPolicy.evictionPlan(entries, 0L).isEmpty())
    }

    @Test
    fun preferCached_onlyWhenQualityNotLower() {
        assertTrue(SmartCacheSmartCacheNetworkPolicy.preferCached(AudioQuality.HIGH, AudioQuality.HIGH))
        assertTrue(SmartCacheSmartCacheNetworkPolicy.preferCached(AudioQuality.HIGH, AudioQuality.STANDARD))
        assertFalse(SmartCacheSmartCacheNetworkPolicy.preferCached(AudioQuality.HIGH, AudioQuality.FLAC))
        assertFalse(SmartCacheSmartCacheNetworkPolicy.preferCached(AudioQuality.STANDARD, AudioQuality.HIGH))
    }

    @Test
    fun settings_sanitizeClampsToOptions() {
        val sanitized = SmartCacheSettings.sanitize(
            SmartCacheSettings(limitMb = 700, quality = AudioQuality.FLAC),
        )
        assertTrue(sanitized.limitMb in SmartCacheSettings.LIMIT_OPTIONS_MB)
        assertEquals(AudioQuality.HIGH, sanitized.quality)
        assertEquals(
            sanitized.limitMb.toLong() * 1024L * 1024L,
            sanitized.limitBytes,
        )
    }

    @Test
    fun indexCodec_roundTripAndSkipsBadLines() {
        val entries = listOf(
            SmartCacheEntry(
                song = Song(
                    id = "1", title = "歌\t名\\带符号", artist = "甲/乙",
                    album = "专辑", coverUrl = "https://c.jpg",
                    durationMs = 123_000L, artistId = "9", albumId = "8",
                    source = MusicPlatform.QQ,
                ),
                quality = AudioQuality.HIGH,
                sizeBytes = 8_000_000L,
                cachedAtMs = 111L,
                lastUsedAtMs = 222L,
            ),
        )
        val text = SmartCacheIndexCodec.encode(entries) + "\n坏行没有字段\n"
        val decoded = SmartCacheIndexCodec.decode(text)
        assertEquals(1, decoded.size)
        assertEquals(entries[0].song, decoded[0].song)
        assertEquals(entries[0].sizeBytes, decoded[0].sizeBytes)
        assertEquals(entries[0].lastUsedAtMs, decoded[0].lastUsedAtMs)
        assertTrue(SmartCacheIndexCodec.decode("").isEmpty())
    }
}
