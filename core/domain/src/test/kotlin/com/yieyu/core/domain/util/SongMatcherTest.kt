package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongMatcherTest {

    private fun song(
        title: String,
        artist: String,
        durationMs: Long = 240_000L,
        source: MusicPlatform = MusicPlatform.NETEASE,
        id: String = "1",
    ) = Song(id = id, title = title, artist = artist, durationMs = durationMs, source = source)

    @Test
    fun exactMatch_highConfidence() {
        val target = song("爱我的人和我爱的人", "游鸿明")
        val candidate = song(
            "爱我的人和我爱的人", "游鸿明",
            durationMs = 241_500L, source = MusicPlatform.KUWO, id = "2",
        )
        val result = SongMatcher.assess(target, candidate)
        assertEquals(MatchConfidence.HIGH, result?.confidence)
        assertTrue(result!!.autoAcceptable)
        assertEquals(1_500L, result.durationDiffMs)
    }

    @Test
    fun normalization_caseSpacePunctuationFullwidth() {
        val target = song("Hello World！", "Adele")
        val candidate = song(
            "hello  world", "ADELE",
            durationMs = 240_000L, source = MusicPlatform.QQ, id = "2",
        )
        assertEquals(
            MatchConfidence.HIGH,
            SongMatcher.assess(target, candidate)?.confidence,
        )
    }

    @Test
    fun sameTitleDifferentArtist_rejected() {
        // 同名异曲：歌手无交集直接否决
        val target = song("光年之外", "邓紫棋")
        val candidate = song("光年之外", "某网络歌手", source = MusicPlatform.KUGOU, id = "2")
        assertNull(SongMatcher.assess(target, candidate))
    }

    @Test
    fun liveVersion_rejected() {
        val target = song("晴天", "周杰伦")
        val live = song("晴天 (Live)", "周杰伦", source = MusicPlatform.KUWO, id = "2")
        assertNull(SongMatcher.assess(target, live))
        // 两边都是 Live 且时长接近才算同版本
        val liveTarget = song("晴天（现场版）", "周杰伦")
        assertEquals(
            MatchConfidence.HIGH,
            SongMatcher.assess(liveTarget, live)?.confidence,
        )
    }

    @Test
    fun remixAndInstrumental_rejected() {
        val target = song("起风了", "买辣椒也用券")
        assertNull(
            SongMatcher.assess(
                target,
                song("起风了 (DJ版)", "买辣椒也用券", source = MusicPlatform.KUGOU, id = "2"),
            ),
        )
        assertNull(
            SongMatcher.assess(
                target,
                song("起风了（伴奏）", "买辣椒也用券", source = MusicPlatform.KUWO, id = "3"),
            ),
        )
    }

    @Test
    fun remaster_treatedAsSameRecording() {
        val target = song("一个人的天荒地老", "张宇")
        val candidate = song(
            "一个人的天荒地老 (Remastered)", "张宇",
            source = MusicPlatform.KUWO, id = "2",
        )
        assertEquals(
            MatchConfidence.HIGH,
            SongMatcher.assess(target, candidate)?.confidence,
        )
    }

    @Test
    fun featInTitle_artistStillMatches() {
        val target = song("Love The Way You Lie (feat. Rihanna)", "Eminem")
        val candidate = song(
            "Love The Way You Lie", "Eminem/Rihanna",
            source = MusicPlatform.QQ, id = "2",
        )
        assertEquals(
            MatchConfidence.HIGH,
            SongMatcher.assess(target, candidate)?.confidence,
        )
    }

    @Test
    fun originalSingerBracket_countsAsArtist() {
        // 番茄分享常见形态：《你好毒（原唱 张学友）》—世纪金曲
        val target = song(
            "你好毒(原唱 张学友)", "世纪金曲",
            durationMs = 0L, source = MusicPlatform.FANQIE, id = "9",
        )
        val candidate = song("你好毒", "张学友", source = MusicPlatform.NETEASE, id = "2")
        val result = SongMatcher.assess(target, candidate)
        // 歌手靠原唱信息对上，只剩缺时长降级 → 可自动换源
        assertEquals(listOf(MatchDowngrade.MISSING_DURATION), result?.downgrades)
        assertTrue(result!!.autoAcceptable)
    }

    @Test
    fun durationGapLarge_rejected() {
        val target = song("长歌", "歌手", durationMs = 240_000L)
        val candidate = song(
            "长歌", "歌手", durationMs = 300_000L,
            source = MusicPlatform.KUWO, id = "2",
        )
        assertNull(SongMatcher.assess(target, candidate))
    }

    @Test
    fun durationGapMedium_downgradedNotAuto() {
        val target = song("歌", "歌手", durationMs = 240_000L)
        val candidate = song(
            "歌", "歌手", durationMs = 245_000L,
            source = MusicPlatform.KUWO, id = "2",
        )
        val result = SongMatcher.assess(target, candidate)
        assertEquals(MatchConfidence.MEDIUM, result?.confidence)
        assertEquals(listOf(MatchDowngrade.DURATION_GAP), result?.downgrades)
        assertFalse(result!!.autoAcceptable)
    }

    @Test
    fun missingDuration_mediumButAutoAcceptable() {
        // 番茄导入曲目无时长：歌名+歌手全对时允许自动换源，标注未校验
        val target = song(
            "爱我的人和我爱的人", "游鸿明",
            durationMs = 0L, source = MusicPlatform.FANQIE, id = "9",
        )
        val candidate = song("爱我的人和我爱的人", "游鸿明", source = MusicPlatform.KUWO, id = "2")
        val result = SongMatcher.assess(target, candidate)
        assertEquals(MatchConfidence.MEDIUM, result?.confidence)
        assertTrue(result!!.autoAcceptable)
        assertTrue(result.label.contains("未校验时长"))
    }

    @Test
    fun unknownArtist_downgradedNotAuto() {
        val target = song("歌", "群星")
        val candidate = song("歌", "某歌手", source = MusicPlatform.KUWO, id = "2")
        val result = SongMatcher.assess(target, candidate)
        assertEquals(listOf(MatchDowngrade.UNKNOWN_ARTIST), result?.downgrades)
        assertFalse(result!!.autoAcceptable)
    }

    @Test
    fun versionQualifierOneSide_downgradedNotAuto() {
        val target = song("不渡（烟嗓版）", "桑耶", durationMs = 0L, source = MusicPlatform.FANQIE, id = "9")
        val candidate = song("不渡", "桑耶", source = MusicPlatform.KUWO, id = "2")
        val result = SongMatcher.assess(target, candidate)
        assertTrue(result!!.downgrades.contains(MatchDowngrade.VERSION_QUALIFIER))
        assertFalse(result.autoAcceptable)
    }

    @Test
    fun sameSongSamePlatform_notCandidate() {
        val target = song("歌", "歌手")
        assertNull(SongMatcher.assess(target, target.copy()))
    }

    @Test
    fun rank_ordersHighFirstAndDedupes() {
        val target = song("歌", "歌手", durationMs = 240_000L)
        val medium = song(
            "歌", "歌手", durationMs = 245_000L,
            source = MusicPlatform.KUGOU, id = "3",
        )
        val high = song(
            "歌", "歌手", durationMs = 240_500L,
            source = MusicPlatform.KUWO, id = "2",
        )
        val ranked = SongMatcher.rank(target, listOf(medium, high, high.copy()))
        assertEquals(2, ranked.size)
        assertEquals(MusicPlatform.KUWO, ranked[0].song.source)
        assertEquals(MusicPlatform.KUGOU, ranked[1].song.source)
    }

    @Test
    fun durationHighCap_minMaxTable() {
        // HIGH 上限 = min(max(3s, 1.5%), 5s) 边界表
        fun confidence(baseMs: Long, diffMs: Long): MatchConfidence? =
            SongMatcher.assess(
                song("歌", "歌手", durationMs = baseMs),
                song(
                    "歌", "歌手", durationMs = baseMs + diffMs,
                    source = MusicPlatform.KUWO, id = "2",
                ),
            )?.confidence
        // 短歌：3s 地板
        assertEquals(MatchConfidence.HIGH, confidence(100_000L, 3_000L))
        assertEquals(MatchConfidence.MEDIUM, confidence(100_000L, 3_001L))
        // 中长：1.5%（240s -> 3.6s）
        assertEquals(MatchConfidence.HIGH, confidence(240_000L, 3_600L))
        assertEquals(MatchConfidence.MEDIUM, confidence(240_000L, 3_601L))
        // 长歌：5s 封顶，1.5% 的 9s 不再算 HIGH（旧口径会放行）
        assertEquals(MatchConfidence.HIGH, confidence(600_000L, 5_000L))
        assertEquals(MatchConfidence.MEDIUM, confidence(600_000L, 5_001L))
        assertEquals(MatchConfidence.MEDIUM, confidence(600_000L, 9_000L))
        // 弱容差不变：600s 的 3% = 18s 内 MEDIUM，超出否决
        assertEquals(MatchConfidence.MEDIUM, confidence(600_000L, 18_000L))
        assertNull(confidence(600_000L, 18_001L))
    }
}
