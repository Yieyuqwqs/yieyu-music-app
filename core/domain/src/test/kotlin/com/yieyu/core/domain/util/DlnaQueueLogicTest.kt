package com.yieyu.core.domain.util

import com.yieyu.core.domain.util.DlnaProtocol.TransportState
import com.yieyu.core.domain.util.DlnaQueueLogic.AdvanceDecision
import com.yieyu.core.domain.util.DlnaQueueLogic.CastPlayMode
import com.yieyu.core.domain.util.DlnaQueueLogic.RemoteSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaQueueLogicTest {

    @Test
    fun nextIndex_modes() {
        assertEquals(2, DlnaQueueLogic.nextIndex(1, 3, CastPlayMode.SEQUENCE))
        assertNull(DlnaQueueLogic.nextIndex(2, 3, CastPlayMode.SEQUENCE))
        assertEquals(0, DlnaQueueLogic.nextIndex(2, 3, CastPlayMode.LIST_LOOP))
        assertEquals(2, DlnaQueueLogic.nextIndex(2, 3, CastPlayMode.SINGLE_LOOP))
        // 随机候选撞当前曲顺延一首
        assertEquals(
            2,
            DlnaQueueLogic.nextIndex(1, 3, CastPlayMode.SHUFFLE, shuffleCandidate = 1),
        )
        assertNull(DlnaQueueLogic.nextIndex(0, 0, CastPlayMode.LIST_LOOP))
    }

    private fun sample(
        state: TransportState,
        positionMs: Long = -1L,
        durationMs: Long = -1L,
        trackAgeMs: Long = DlnaQueueLogic.MIN_TRACK_AGE_MS + 1_000L,
    ) = RemoteSample(state, positionMs, durationMs, trackAgeMs)

    @Test
    fun endDetector_stoppedBeforeEverPlayingDoesNotAdvance() {
        val detector = DlnaQueueLogic.EndDetector()
        // 刚投出去渲染器先回 STOPPED/NO_MEDIA：没见过 PLAYING 不许跳曲
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.STOPPED)),
        )
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.NO_MEDIA)),
        )
    }

    @Test
    fun endDetector_playingThenStoppedAdvancesOnceOnly() {
        val detector = DlnaQueueLogic.EndDetector()
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.PLAYING, 10_000L, 200_000L)),
        )
        assertEquals(
            AdvanceDecision.ADVANCE,
            detector.onSample(sample(TransportState.STOPPED)),
        )
        // 闩锁：同一首重复采样不重复跳曲
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.STOPPED)),
        )
        detector.reset()
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.STOPPED)),
        )
    }

    @Test
    fun endDetector_pausedNeverAdvancesAndYoungTrackProtected() {
        val detector = DlnaQueueLogic.EndDetector()
        // 保护期内见过 PLAYING 又 STOPPED（渲染器起播抖动）不跳
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(
                sample(TransportState.PLAYING, trackAgeMs = 1_000L),
            ),
        )
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(
                sample(TransportState.STOPPED, trackAgeMs = 2_000L),
            ),
        )
        // 用户在电视上暂停：永远不抢着跳下一首
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.PAUSED, 199_000L, 200_000L)),
        )
    }

    @Test
    fun endDetector_positionAtEndAdvances() {
        val detector = DlnaQueueLogic.EndDetector()
        detector.onSample(sample(TransportState.PLAYING, 100_000L, 200_000L))
        assertEquals(
            AdvanceDecision.WAIT,
            detector.onSample(sample(TransportState.PLAYING, 190_000L, 200_000L)),
        )
        // 个别渲染器播完停在 PLAYING：进度贴到末尾兜底判定
        assertEquals(
            AdvanceDecision.ADVANCE,
            detector.onSample(sample(TransportState.PLAYING, 199_500L, 200_000L)),
        )
    }

    @Test
    fun pollInterval_sparserFarFromEndAndWhenPaused() {
        val far = DlnaQueueLogic.pollIntervalMs(
            TransportState.PLAYING, positionMs = 0L, durationMs = 300_000L,
        )
        val near = DlnaQueueLogic.pollIntervalMs(
            TransportState.PLAYING, positionMs = 295_000L, durationMs = 300_000L,
        )
        val paused = DlnaQueueLogic.pollIntervalMs(
            TransportState.PAUSED, positionMs = 295_000L, durationMs = 300_000L,
        )
        assertTrue(far > near)
        assertTrue(paused > far)
    }

    @Test
    fun castWarning_localBlockedHeadersAndFormatCaution() {
        val local = DlnaQueueLogic.castWarning("content://media/1", false)
        assertTrue(local.blockedReason!!.contains("本地文件"))

        val flac = DlnaQueueLogic.castWarning(
            "https://cdn.example/a.flac?token=x",
            hasHeaders = true,
        )
        assertNull(flac.blockedReason)
        assertTrue(flac.caution!!.contains("防盗链"))
        assertTrue(flac.caution!!.contains("FLAC"))

        val plain = DlnaQueueLogic.castWarning(
            "https://cdn.example/a.mp3",
            hasHeaders = false,
        )
        assertNull(plain.blockedReason)
        assertNull(plain.caution)
    }

    @Test
    fun handoffNote_statesPositionAndError() {
        val note = DlnaQueueLogic.handoffNote(
            title = "歌",
            positionMs = 65_000L,
            sampleAgeMs = 4_000L,
            resumeLocal = true,
        )
        assertTrue(note.contains("1:05"))
        assertTrue(note.contains("误差约 ±5 秒"))
        val noPosition = DlnaQueueLogic.handoffNote("歌", -1L, 0L, resumeLocal = false)
        assertTrue(noPosition.contains("没给进度"))
        assertTrue(noPosition.contains("保持暂停"))
    }
}
