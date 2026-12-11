package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MoodRadioTest {

    private fun song(id: String, artist: String = "歌手$id") = Song(
        id = id,
        title = "歌$id",
        artist = artist,
        source = MusicPlatform.NETEASE,
    )

    private fun features(
        bpm: Float? = 128f,
        bpmConfidence: Float = 0.9f,
        keyPc: Int? = 0,
        keyMinor: Boolean = false,
        keyConfidence: Float = 0.9f,
        energy: Float = 0.8f,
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

    @Test
    fun build_noAnalysis_honestEmpty() {
        val pool = listOf(song("1"), song("2"))
        val result = MoodRadio.build(Mood.BRIGHT, pool, emptyMap())
        assertTrue(result.tracks.isEmpty())
        assertFalse(result.hasAnalysis)
        assertEquals(0, result.analyzedCount)
        assertEquals(2, result.poolCount)
    }

    @Test
    fun build_lowConfidence_excluded() {
        val pool = listOf(song("1"))
        val weak = features(bpmConfidence = 0.1f, keyConfidence = 0.1f)
        val result = MoodRadio.build(
            Mood.BRIGHT, pool,
            mapOf(MoodRadio.featureKey(pool[0]) to weak),
        )
        assertTrue(result.tracks.isEmpty())
        assertEquals(0, result.analyzedCount)
    }

    @Test
    fun build_shortAnalysis_excluded() {
        val pool = listOf(song("1"))
        val short = features(analyzedSeconds = 5f)
        val result = MoodRadio.build(
            Mood.ENERGETIC, pool,
            mapOf(MoodRadio.featureKey(pool[0]) to short),
        )
        assertTrue(result.tracks.isEmpty())
    }

    @Test
    fun score_energeticPrefersFastLoudMajor() {
        val fast = features(bpm = 150f, energy = 0.9f, keyMinor = false)
        val slow = features(bpm = 65f, energy = 0.15f, keyMinor = true)
        assertTrue(
            MoodRadio.score(Mood.ENERGETIC, fast) >
                MoodRadio.score(Mood.ENERGETIC, slow),
        )
        assertTrue(
            MoodRadio.score(Mood.CALM, slow) >
                MoodRadio.score(Mood.CALM, fast),
        )
    }

    @Test
    fun score_nightCompanionPrefersMinor() {
        val minor = features(bpm = 80f, energy = 0.3f, keyMinor = true)
        val major = features(bpm = 80f, energy = 0.3f, keyMinor = false)
        assertTrue(
            MoodRadio.score(Mood.NIGHT_COMPANION, minor) >
                MoodRadio.score(Mood.NIGHT_COMPANION, major),
        )
    }

    @Test
    fun build_ranksBestFirstAndReportsCounts() {
        val pool = listOf(song("slow"), song("fast"), song("unknown"))
        val table = mapOf(
            MoodRadio.featureKey(pool[0]) to
                features(bpm = 65f, energy = 0.15f, keyMinor = true),
            MoodRadio.featureKey(pool[1]) to
                features(bpm = 150f, energy = 0.9f, keyMinor = false),
        )
        val result = MoodRadio.build(
            Mood.ENERGETIC, pool, table, random = Random(1),
        )
        assertEquals(2, result.analyzedCount)
        assertEquals(3, result.poolCount)
        assertEquals("fast", result.tracks.first().song.id)
        assertTrue(result.tracks.first().reason.contains("150 BPM"))
    }

    @Test
    fun build_bpmOnlyRoute_usableWithoutKey() {
        val pool = listOf(song("1"))
        val bpmOnly = features(keyPc = null, keyConfidence = 0f)
        assertTrue(MoodRadio.isUsable(bpmOnly))
        val result = MoodRadio.build(
            Mood.ENERGETIC, pool,
            mapOf(MoodRadio.featureKey(pool[0]) to bpmOnly),
        )
        assertEquals(1, result.tracks.size)
        // 没调性就不写调性，不编造
        assertFalse(result.tracks[0].reason.contains("调"))
    }

    @Test
    fun spreadArtists_noSameArtistAdjacentWhenPossible() {
        fun track(id: String, artist: String) = MoodTrack(
            song(id, artist), features(), 0.5f, "",
        )
        // A 占 3/5 恰好可零连排（A B A C A）；旧测试数据 A×3+B×1
        // 占比过半，数学上不可能不连排，故补一首 C 构成可排情形，
        // 断言强度不变。
        val spread = MoodRadio.spreadArtists(
            listOf(
                track("1", "A"), track("2", "A"),
                track("3", "B"), track("4", "A"),
                track("5", "C"),
            ),
        )
        assertEquals(5, spread.size)
        for (i in 1 until spread.size) {
            assertTrue(spread[i].song.artist != spread[i - 1].song.artist)
        }
        // 贪心陷阱：B A A A C 用「挑最靠前的不同歌手」会排成
        // B A C A A 连排，必须零连排
        val trap = MoodRadio.spreadArtists(
            listOf(
                track("1", "B"), track("2", "A"), track("3", "A"),
                track("4", "A"), track("5", "C"),
            ),
        )
        assertEquals(5, trap.size)
        for (i in 1 until trap.size) {
            assertTrue(trap[i].song.artist != trap[i - 1].song.artist)
        }
    }

    @Test
    fun spreadArtists_majorityArtist_minimalAdjacencyNoLoss() {
        fun track(id: String, artist: String) = MoodTrack(
            song(id, artist), features(), 0.5f, "",
        )
        // A×3+B×1 占比过半，连排不可避免：不丢歌且连排压到最少（一处）
        val spread = MoodRadio.spreadArtists(
            listOf(
                track("1", "A"), track("2", "A"),
                track("3", "B"), track("4", "A"),
            ),
        )
        assertEquals(4, spread.size)
        assertEquals(setOf("1", "2", "3", "4"), spread.map { it.song.id }.toSet())
        val adjacencies = (1 until spread.size).count {
            spread[it].song.artist == spread[it - 1].song.artist
        }
        assertEquals(1, adjacencies)
    }
}
