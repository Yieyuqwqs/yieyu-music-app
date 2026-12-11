package com.yieyu.core.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderAudioTest {

    @Test
    fun level_silenceAndFullScale() {
        val silence = RecorderAudio.levelOf(ShortArray(100), 100)
        assertEquals(RecorderAudio.METER_FLOOR_DB, silence.peakDb, 0f)
        assertEquals(0f, silence.meterFraction, 0f)
        assertFalse(silence.clipping)

        val full = RecorderAudio.levelOf(shortArrayOf(Short.MAX_VALUE), 1)
        assertTrue(full.peakDb > -0.1f)
        assertTrue(full.clipping)
        assertEquals(1f, full.meterFraction, 0.01f)
    }

    @Test
    fun level_halfScaleIsMinus6Db() {
        val level = RecorderAudio.levelOf(shortArrayOf(16384, -16384), 2)
        assertEquals(-6.02f, level.peakDb, 0.05f)
        assertEquals(-6.02f, level.rmsDb, 0.05f)
    }

    @Test
    fun peakDecay_fallsSlowlyRisesInstantly() {
        assertEquals(-10f, RecorderAudio.decayPeak(-10f, -40f, 0f), 0f)
        assertEquals(-11.5f, RecorderAudio.decayPeak(-10f, -40f), 0f)
        assertEquals(-5f, RecorderAudio.decayPeak(-10f, -5f), 0f)
    }

    @Test
    fun wavHeader_fieldsAndDuration() {
        val header = RecorderAudio.wavHeader(48_000, 2, dataBytes = 192_000L)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        // 48k 双声道 16bit：192000 字节 = 1 秒
        assertEquals(1000L, RecorderAudio.wavDurationMs(header, 44L + 192_000L))
        assertNull(RecorderAudio.wavDurationMs(ByteArray(44), 1000L))
    }

    @Test
    fun wavSizePatches_littleEndian() {
        val patches = RecorderAudio.wavSizePatches(1000L)
        assertEquals(4, patches[0].first)
        assertEquals(40, patches[1].first)
        // data 尺寸 1000 = 0x3E8 小端
        assertEquals(0xE8.toByte(), patches[1].second[0])
        assertEquals(0x03.toByte(), patches[1].second[1])
    }

    @Test
    fun fileNameAndElapsed() {
        assertEquals(
            "录音_20261212_013045.flac",
            RecorderAudio.recordingFileName("20261212_013045", RecordingFormat.FLAC),
        )
        assertEquals("0:00", RecorderAudio.formatElapsed(0L))
        assertEquals("1:23", RecorderAudio.formatElapsed(83_000L))
        assertEquals("1:02:03", RecorderAudio.formatElapsed(3_723_000L))
    }
}
