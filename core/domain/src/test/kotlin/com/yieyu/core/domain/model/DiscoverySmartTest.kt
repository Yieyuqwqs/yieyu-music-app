package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C 线发现与歌单智能纯逻辑单测：每项功能至少一条判定边界。 */
class DiscoverySmartTest {

    private fun song(
        id: String,
        title: String = "歌$id",
        artist: String = "歌手",
        source: MusicPlatform = MusicPlatform.NETEASE,
        durationMs: Long = 200_000,
    ) = Song(id = id, title = title, artist = artist, source = source, durationMs = durationMs)

    private fun features(
        bpm: Float? = 170f,
        bpmConfidence: Float = 0.9f,
        keyPc: Int? = 0,
        keyMinor: Boolean = false,
        keyConfidence: Float = 0.9f,
        energy: Float = 0.7f,
        analyzedSeconds: Float = 60f,
    ) = SongAudioFeatures(
        bpm = bpm,
        bpmConfidence = bpmConfidence,
        keyPc = keyPc,
        keyMinor = keyMinor,
        keyConfidence = keyConfidence,
        energy = energy,
        analyzedSeconds = analyzedSeconds,
    )

    // ---------------------------------------------------------- 歌词片段

    @Test
    fun lyricFragment_matchesLineIgnoringPunctuation() {
        val lyric = Lyric(
            listOf(
                LyricLine(0, "天青色等烟雨，而我在等你"),
                LyricLine(1000, "炊烟袅袅升起"),
            ),
        )
        assertEquals(
            "天青色等烟雨，而我在等你",
            LyricFragment.matchedLine("天青色等烟雨而我在等你", lyric),
        )
        assertNull(LyricFragment.matchedLine("月色被打捞起", lyric))
        // 太短不搜：全网都是，分不清
        assertFalse(LyricFragment.isSearchable("我爱你"))
        assertTrue(LyricFragment.isSearchable("天青色等烟雨"))
    }

    @Test
    fun lyricFragment_crossLineConcatDoesNotCountAsHit() {
        val lyric = Lyric(
            listOf(LyricLine(0, "天青色等烟雨"), LyricLine(1000, "而我在等你")),
        )
        assertNull(LyricFragment.matchedLine("烟雨而我在等", lyric))
    }

    // ---------------------------------------------------------- 配速歌单

    @Test
    fun pacePlaylist_onlyAnalyzedAndHalfTempoLabeled() {
        val full = song("1")
        val half = song("2")
        val unanalyzed = song("3")
        val lowConfidence = song("4")
        val offPace = song("5")
        val pool = listOf(full, half, unanalyzed, lowConfidence, offPace)
        val table = mapOf(
            MoodRadio.featureKey(full) to features(bpm = 168f),
            MoodRadio.featureKey(half) to features(bpm = 85f),
            MoodRadio.featureKey(lowConfidence) to
                features(bpm = 170f, bpmConfidence = 0.2f),
            MoodRadio.featureKey(offPace) to features(bpm = 120f),
        )
        val result = PacePlaylist.build(170, 6, pool, table)
        // 按步频差升序：半拍 85×2=170 差 0 在前，全拍 168 差 2 在后
        assertEquals(listOf("2", "1"), result.tracks.map { it.song.id })
        assertTrue(result.tracks[0].halfTempo)
        assertFalse(result.tracks[1].halfTempo)
        assertTrue(result.tracks[0].reason.contains("半拍"))
        // 覆盖率如实：5 首里 3 首分析过线（低置信不算）
        assertEquals(3, result.analyzedCount)
        assertEquals(5, result.poolCount)
        assertEquals(60, result.coveragePercent)
    }

    @Test
    fun pacePlaylist_noAnalysisReturnsEmptyWithZeroCoverage() {
        val result = PacePlaylist.build(170, 6, listOf(song("1")), emptyMap())
        assertTrue(result.tracks.isEmpty())
        assertEquals(0, result.coveragePercent)
    }

    // ---------------------------------------------------------- 时间胶囊

    @Test
    fun capsule_createValidationAndUnlock() {
        val now = 1_000_000L
        assertNull(
            TimeCapsules.create("a", " ", "", listOf(song("1")), now + 1000, now),
        )
        assertNull(
            TimeCapsules.create("a", "名字", "", emptyList(), now + 1000, now),
        )
        assertNull(
            TimeCapsules.create("a", "名字", "", listOf(song("1")), now - 1, now),
        )
        val capsule = TimeCapsules.create(
            "a", "给未来的我", "一句话",
            listOf(song("1"), song("1"), song("2")),
            unlockAtMs = now + 30 * TimeCapsule.DAY_MS,
            nowMs = now,
        )
        assertNotNull(capsule)
        assertEquals(2, capsule!!.songs.size)
        assertFalse(capsule.isUnlocked(now))
        assertEquals(30L, capsule.daysRemaining(now))
        assertTrue(capsule.isUnlocked(now + 30 * TimeCapsule.DAY_MS))
        assertEquals(
            listOf(capsule),
            TimeCapsules.dueForReminder(
                listOf(capsule), now + 30 * TimeCapsule.DAY_MS,
            ),
        )
        assertTrue(
            TimeCapsules.dueForReminder(
                listOf(capsule.copy(notified = true)),
                now + 30 * TimeCapsule.DAY_MS,
            ).isEmpty(),
        )
    }

    @Test
    fun capsule_codecRoundTripWithEscapesAndDirtyInput() {
        val capsule = TimeCapsule(
            id = "id-1",
            name = "名字\t带制表",
            note = "备注\n换行\\反斜杠",
            createdAtMs = 100,
            unlockAtMs = 200,
            songs = listOf(
                song("1", title = "歌\t名", artist = "歌手\n甲")
                    .copy(album = "专辑", coverUrl = "https://x/y.jpg"),
                song("2", source = MusicPlatform.QQ),
            ),
            notified = true,
        )
        val decoded = TimeCapsuleCodec.decode(TimeCapsuleCodec.encode(listOf(capsule)))
        assertEquals(1, decoded.size)
        assertEquals(capsule.name, decoded[0].name)
        assertEquals(capsule.note, decoded[0].note)
        assertEquals(capsule.songs, decoded[0].songs)
        assertTrue(decoded[0].notified)
        // 脏数据整只丢、不崩
        assertTrue(TimeCapsuleCodec.decode("garbage\nC\tbroken").isEmpty())
        assertTrue(TimeCapsuleCodec.decode(null).isEmpty())
        assertTrue(TimeCapsuleCodec.decode("").isEmpty())
    }

    // ---------------------------------------------------------- 失效替换

    @Test
    fun deadRepair_replaceEverywhereKeepsPositionAndDedupes() {
        val old = song("1", source = MusicPlatform.QQ)
        val replacement = song("9", source = MusicPlatform.KUWO)
        val other = song("2")
        val snapshot = LibrarySnapshot(
            favorites = listOf(other, old),
            playlists = listOf(
                UserPlaylist(
                    id = "p1", name = "单", createdAt = 0,
                    songs = listOf(old, other, replacement),
                ),
                UserPlaylist(
                    id = "p2", name = "单2", createdAt = 0,
                    songs = listOf(other),
                ),
            ),
            recents = listOf(PlayRecord(old, 123)),
        )
        val (next, replaced) =
            DeadSongRepair.replaceEverywhere(snapshot, old, replacement)
        assertEquals(2, replaced)
        // 收藏：原地替换保位置
        assertEquals(listOf("2", "9"), next.favorites.map { it.id })
        // 歌单已有新版：只删旧版不重复插入
        assertEquals(listOf("2", "9"), next.playlists[0].songs.map { it.id })
        assertEquals(listOf("2"), next.playlists[1].songs.map { it.id })
        // 最近播放是历史，不改写
        assertEquals(old, next.recents[0].song)
        // 同歌替换是无操作
        val (same, count) = DeadSongRepair.replaceEverywhere(snapshot, old, old)
        assertEquals(0, count)
        assertEquals(snapshot, same)
    }

    @Test
    fun deadRepair_precheckSkipsLocalAndFanqie() {
        assertEquals(
            SongHealth.SKIPPED_LOCAL,
            DeadSongRepair.precheck(song("1"), isLocal = true),
        )
        assertEquals(
            SongHealth.SKIPPED_CROSS_SOURCE,
            DeadSongRepair.precheck(
                song("1", source = MusicPlatform.FANQIE), isLocal = false,
            ),
        )
        assertNull(DeadSongRepair.precheck(song("1"), isLocal = false))
    }

    // ---------------------------------------------------------- 智能续播

    @Test
    fun smartRadio_sameArtistAndFeatureClosenessWithReasons() {
        val seed = song("seed", artist = "周杰伦")
        val sameArtist = song("1", artist = "周杰伦")
        val closeFeatures = song("2", artist = "别人")
        val unrelated = song("3", artist = "路人")
        val pool = listOf(seed, sameArtist, closeFeatures, unrelated)
        val table = mapOf(
            MoodRadio.featureKey(seed) to features(),
            MoodRadio.featureKey(closeFeatures) to
                features(bpm = 172f, energy = 0.72f),
            // unrelated 没分析数据且不同歌手：没有依据，必须排除
        )
        val result = SmartRadio.build(seed, pool, table)
        assertTrue(result.seedAnalyzed)
        assertEquals(
            setOf("1", "2"), result.tracks.map { it.song.id }.toSet(),
        )
        assertTrue(
            result.tracks.first { it.song.id == "1" }.reason.contains("同歌手"),
        )
        assertTrue(
            result.tracks.first { it.song.id == "2" }.reason.contains("BPM"),
        )
    }

    @Test
    fun smartRadio_noBasisReturnsEmptyNotRandom() {
        val seed = song("seed", artist = "甲")
        val pool = listOf(seed, song("1", artist = "乙"), song("2", artist = "丙"))
        val result = SmartRadio.build(seed, pool, emptyMap())
        assertFalse(result.seedAnalyzed)
        assertTrue(result.tracks.isEmpty())
    }

    @Test
    fun smartRadio_excludesQueueAndSeed() {
        val seed = song("seed", artist = "甲")
        val inQueue = song("1", artist = "甲")
        val fresh = song("2", artist = "甲")
        val result = SmartRadio.build(
            seed,
            listOf(seed, inQueue, fresh),
            emptyMap(),
            exclude = setOf(inQueue.source.name to inQueue.id),
        )
        assertEquals(listOf("2"), result.tracks.map { it.song.id })
    }

    @Test
    fun smartRadio_fifthsDistanceRelativeMinorIsZero() {
        // C 大调 (0) 与 A 小调 (9) 是相对大小调，距离 0
        assertEquals(0, SmartRadio.fifthsDistance(0, false, 9, true))
        // C 与 G 相邻五度，距离 1
        assertEquals(1, SmartRadio.fifthsDistance(0, false, 7, false))
        // C 与 F# 三全音，距离 6
        assertEquals(6, SmartRadio.fifthsDistance(0, false, 6, false))
    }
}
