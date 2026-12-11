package com.yieyu.core.player.data

import com.yieyu.core.domain.model.SongAudioFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempoKeyCacheCodecTest {

    private fun features(
        bpm: Float? = 128f,
        bpmConfidence: Float = 0.82f,
        keyPc: Int? = 0,
        keyMinor: Boolean = false,
        keyConfidence: Float = 0.76f,
        analyzedSeconds: Float = 45f,
    ) = SongAudioFeatures(
        bpm = bpm,
        bpmConfidence = bpmConfidence,
        keyPc = keyPc,
        keyMinor = keyMinor,
        keyConfidence = keyConfidence,
        energy = 0.6f,
        analyzedSeconds = analyzedSeconds,
    )

    @Test
    fun roundTrip_preservesFeaturesAndSongKey() {
        val entries = linkedMapOf(
            "NETEASE|12345" to features(),
            "QQ|abc|def" to features(bpm = null, keyPc = 9, keyMinor = true),
        )
        val decoded = TempoKeyCacheCodec.decode(TempoKeyCacheCodec.encode(entries))
        assertEquals(entries.keys, decoded.keys)
        val first = decoded.getValue("NETEASE|12345")
        assertEquals(128f, first.bpm!!, 0.001f)
        assertEquals(0, first.keyPc)
        assertFalse(first.keyMinor)
        val second = decoded.getValue("QQ|abc|def")
        assertEquals(null, second.bpm)
        assertEquals(9, second.keyPc)
        assertTrue(second.keyMinor)
    }

    @Test
    fun decode_garbageAndOldVersion_dropped() {
        val raw = listOf(
            "not a cache line",
            "",
            // 算法版本 0（旧口径）：丢弃自动重算
            "NETEASE|1|120.000|0.900|0|0|0.900|0.500|60.000|0",
            "NETEASE|2|120.000|0.900|0|0|0.900|0.500|60.000|" +
                SongAudioFeatures.CURRENT_ALGORITHM_VERSION,
        ).joinToString("\n")
        val decoded = TempoKeyCacheCodec.decode(raw)
        assertEquals(setOf("NETEASE|2"), decoded.keys)
    }

    @Test
    fun decode_nullOrBlank_empty() {
        assertTrue(TempoKeyCacheCodec.decode(null).isEmpty())
        assertTrue(TempoKeyCacheCodec.decode("  \n ").isEmpty())
    }

    @Test
    fun isCacheable_requiresDurationAndConfidence() {
        assertTrue(TempoKeyCacheCodec.isCacheable(features()))
        // 分析太短不落盘，下次继续测
        assertFalse(
            TempoKeyCacheCodec.isCacheable(features(analyzedSeconds = 10f)),
        )
        // BPM/调性都低置信不落盘，免得误判钉死
        assertFalse(
            TempoKeyCacheCodec.isCacheable(
                features(bpmConfidence = 0.2f, keyConfidence = 0.2f),
            ),
        )
        // 只有一个过线也够（纯器乐可能测不出调性）
        assertTrue(
            TempoKeyCacheCodec.isCacheable(
                features(keyPc = null, keyConfidence = 0f),
            ),
        )
    }
}
