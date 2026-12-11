package com.yieyu.core.player.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * DSD 容器解析单测：合成 DSF/DFF 文件钉住头解析、时长、标签与
 * 损坏文件报错（不崩）。字节布局按 DSF/DSDIFF 规范手写。
 */
class DsdFormatTest {

    // ------------------------------------------------------------ DSF 合成

    private fun buildDsf(
        sampleRate: Int = 2_822_400,
        channels: Int = 2,
        bitsPerSample: Int = 1,
        seconds: Double = 1.0,
        id3: ByteArray? = null,
    ): ByteArray {
        val sampleCount = (sampleRate * seconds).toLong()
        val blockSize = 4096
        val dataBytesPerChannel = sampleCount / 8
        // 数据区按块组填充
        val groups = (dataBytesPerChannel + blockSize - 1) / blockSize
        val dataLength = groups * blockSize * channels
        val metadataOffset = if (id3 != null) 92L + dataLength else 0L
        val total = 92L + dataLength + (id3?.size ?: 0)
        val buffer = ByteBuffer.allocate(total.toInt())
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("DSD ".toByteArray(Charsets.US_ASCII))
        buffer.putLong(28L)
        buffer.putLong(total)
        buffer.putLong(metadataOffset)
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putLong(52L)
        buffer.putInt(1) // formatVersion
        buffer.putInt(0) // formatId = raw DSD
        buffer.putInt(if (channels == 2) 2 else channels) // channelType
        buffer.putInt(channels)
        buffer.putInt(sampleRate)
        buffer.putInt(bitsPerSample)
        buffer.putLong(sampleCount)
        buffer.putInt(blockSize)
        buffer.putInt(0) // reserved
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putLong(dataLength + 12L)
        // 数据区填静音图样
        repeat(dataLength.toInt()) { buffer.put(0xAA.toByte()) }
        id3?.let { buffer.put(it) }
        return buffer.array()
    }

    private fun buildId3(title: String, artist: String): ByteArray {
        fun textFrame(id: String, text: String): ByteArray {
            val payload = byteArrayOf(3) + text.toByteArray(Charsets.UTF_8)
            val frame = ByteBuffer.allocate(10 + payload.size)
            frame.put(id.toByteArray(Charsets.US_ASCII))
            frame.putInt(payload.size) // v2.3 帧长普通大端
            frame.putShort(0)
            frame.put(payload)
            return frame.array()
        }
        val body = textFrame("TIT2", title) + textFrame("TPE1", artist)
        val header = ByteBuffer.allocate(10)
        header.put("ID3".toByteArray(Charsets.US_ASCII))
        header.put(3) // v2.3
        header.put(0)
        header.put(0)
        // synchsafe 长度
        header.put(((body.size shr 21) and 0x7F).toByte())
        header.put(((body.size shr 14) and 0x7F).toByte())
        header.put(((body.size shr 7) and 0x7F).toByte())
        header.put((body.size and 0x7F).toByte())
        return header.array() + body
    }

    @Test
    fun dsf_parsesHeaderAndDuration() {
        val bytes = buildDsf(sampleRate = 5_644_800, seconds = 2.0)
        val info = DsdFormat.parseDsf(bytes, bytes.size.toLong())
        assertEquals(DsdContainer.DSF, info.container)
        assertEquals(128, info.generation)
        assertEquals(2, info.channelCount)
        assertTrue(info.lsbFirst)
        assertEquals(92L, info.dataOffset)
        assertEquals(2000L, info.durationMs)
        assertEquals(352_800, info.dopCarrierRate)
        assertEquals(32, info.decimation)
    }

    @Test
    fun dsf_dataLengthKeepsWholeBlockGroups() {
        // 1 秒 DSD64 立体声：每声道 352800 字节，需 87 个块组（向上取整），
        // 数据长度必须是完整块组，否则尾组右声道会被截掉
        val bytes = buildDsf(seconds = 1.0)
        val info = DsdFormat.parseDsf(bytes, bytes.size.toLong())
        val groups = (352_800L + 4096L - 1L) / 4096L
        assertEquals(groups * 4096L * 2L, info.dataLength)
        assertEquals(1000L, info.durationMs)
    }

    @Test
    fun dsf_msbFirstAndMono() {
        val bytes = buildDsf(channels = 1, bitsPerSample = 8)
        val info = DsdFormat.parseDsf(bytes, bytes.size.toLong())
        assertEquals(1, info.channelCount)
        assertTrue(!info.lsbFirst)
    }

    @Test
    fun dsf_probeReadsTrailingId3() {
        val bytes = buildDsf(id3 = buildId3("夜雨之歌", "某歌手"))
        val file = File.createTempFile("dsd-test", ".dsf")
        try {
            file.writeBytes(bytes)
            val (info, tags) = file.inputStream().channel.use { channel ->
                DsdFormat.probe(channel)
            }
            assertEquals(64, info.generation)
            assertEquals("夜雨之歌", tags.title)
            assertEquals("某歌手", tags.artist)
        } finally {
            file.delete()
        }
    }

    @Test
    fun dsf_corruptThrowsWithReason() {
        assertDsdFails { DsdFormat.parseDsf(ByteArray(92), 92L) }
        val badRate = buildDsf(sampleRate = 44_100)
        assertDsdFails { DsdFormat.parseDsf(badRate, badRate.size.toLong()) }
    }

    // ------------------------------------------------------------ DFF 合成

    private fun dffChunk(id: String, payload: ByteArray): ByteArray {
        val pad = payload.size and 1
        val buffer = ByteBuffer.allocate(12 + payload.size + pad)
        buffer.put(id.toByteArray(Charsets.US_ASCII))
        buffer.putLong(payload.size.toLong())
        buffer.put(payload)
        if (pad == 1) buffer.put(0)
        return buffer.array()
    }

    private fun buildDff(
        sampleRate: Int = 2_822_400,
        channels: Int = 2,
        compression: String = "DSD ",
        seconds: Double = 1.0,
        withDiin: Boolean = false,
    ): ByteArray {
        val fsPayload = ByteBuffer.allocate(4).putInt(sampleRate).array()
        val chnlPayload = ByteBuffer.allocate(2 + channels * 4)
            .putShort(channels.toShort())
            .apply {
                repeat(channels) { put("SLFT".toByteArray(Charsets.US_ASCII)) }
            }
            .array()
        val cmprPayload = compression.toByteArray(Charsets.US_ASCII) +
            ByteBuffer.allocate(1).put(0).array() // count=0 的压缩名
        val prop = dffChunk(
            "PROP",
            "SND ".toByteArray(Charsets.US_ASCII) +
                dffChunk("FS  ", fsPayload) +
                dffChunk("CHNL", chnlPayload) +
                dffChunk("CMPR", cmprPayload),
        )
        val dataLength = (sampleRate * seconds).toLong() / 8 * channels
        val data = dffChunk("DSD ", ByteArray(dataLength.toInt()) { 0xAA.toByte() })
        val diin = if (withDiin) {
            fun nativeTag(id: String, text: String): ByteArray {
                val textBytes = text.toByteArray(Charsets.UTF_8)
                val payload = ByteBuffer.allocate(4 + textBytes.size)
                    .putInt(textBytes.size).put(textBytes).array()
                return dffChunk(id, payload)
            }
            dffChunk(
                "DIIN",
                nativeTag("DITI", "DFF 标题") + nativeTag("DIAR", "DFF 歌手"),
            )
        } else {
            ByteArray(0)
        }
        val body = dffChunk("FVER", ByteBuffer.allocate(4).putInt(0x01050000).array()) +
            prop + data + diin
        // FRM8 头 16 字节：id(4)+u64 size(8)+formType(4)
        val header = ByteBuffer.allocate(16)
        header.put("FRM8".toByteArray(Charsets.US_ASCII))
        header.putLong((4 + body.size).toLong())
        header.put("DSD ".toByteArray(Charsets.US_ASCII))
        return header.array() + body
    }

    private fun parseDffBytes(bytes: ByteArray): Pair<DsdStreamInfo, DsdTags> =
        DsdFormat.parseDff(bytes.size.toLong()) { offset, length ->
            val start = offset.toInt().coerceIn(0, bytes.size)
            val end = (start + length).coerceAtMost(bytes.size)
            bytes.copyOfRange(start, end)
        }

    @Test
    fun dff_parsesHeaderAndDuration() {
        val bytes = buildDff(sampleRate = 11_289_600, seconds = 0.5)
        val (info, _) = parseDffBytes(bytes)
        assertEquals(DsdContainer.DFF, info.container)
        assertEquals(256, info.generation)
        assertEquals(2, info.channelCount)
        assertTrue(!info.lsbFirst)
        assertEquals(500L, info.durationMs)
        assertEquals(64, info.decimation)
    }

    @Test
    fun dff_readsDiinNativeTags() {
        val bytes = buildDff(withDiin = true)
        val (_, tags) = parseDffBytes(bytes)
        assertEquals("DFF 标题", tags.title)
        assertEquals("DFF 歌手", tags.artist)
    }

    @Test
    fun dff_dstCompressionRejectedHonestly() {
        val bytes = buildDff(compression = "DST ")
        assertDsdFails { parseDffBytes(bytes) }
    }

    @Test
    fun sniff_andExtension() {
        assertEquals(DsdContainer.DSF, DsdFormat.sniff(buildDsf()))
        assertEquals(DsdContainer.DFF, DsdFormat.sniff(buildDff()))
        assertEquals(null, DsdFormat.sniff("fLaC....".toByteArray()))
        assertTrue(DsdFormat.isDsdExtension("song.DSF"))
        assertTrue(DsdFormat.isDsdExtension("content://x/song.dff?y=1"))
        assertTrue(!DsdFormat.isDsdExtension("song.flac"))
    }

    private fun assertDsdFails(block: () -> Unit) {
        try {
            block()
            fail("应抛 DsdFormatException")
        } catch (expected: DsdFormatException) {
            assertTrue(expected.message?.isNotBlank() == true)
        }
    }
}
