package com.yieyu.core.domain

import com.yieyu.core.domain.util.AudioTagCodec
import com.yieyu.core.domain.util.AudioTagFormat
import com.yieyu.core.domain.util.AudioTags
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AudioTagsTest {

    private val fakeAudio = ByteArray(4096) { (it % 251).toByte() }
    private val jpegCover = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        1, 2, 3, 4, 5, 6, 7, 8,
    )

    /** 用 codec 自己生成一个带标签的 MP3 头 + 假音频，作为往返测试的源 */
    private fun mp3WithTags(tags: AudioTags, withCover: Boolean = false): ByteArray {
        val bare = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0) +
            fakeAudio
        val inspection = AudioTagCodec.inspect(bare, bare.size.toLong())
        assertEquals(AudioTagFormat.MP3_ID3, inspection.format)
        val header = AudioTagCodec.buildHeader(
            inspection = inspection,
            originalHeader = bare,
            newTags = tags,
            cover = if (withCover) {
                AudioTagCodec.CoverAction.Replace(jpegCover)
            } else {
                AudioTagCodec.CoverAction.Remove
            },
        )
        return header + bare
    }

    @Test
    fun mp3_roundTrip_preservesAudioAndTags() {
        val tags = AudioTags(
            title = "夜曲", artist = "周杰伦", album = "十一月的萧邦",
            year = "2005", genre = "流行", track = "1/12",
        )
        val file = mp3WithTags(tags, withCover = true)
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        assertEquals(AudioTagFormat.MP3_ID3, inspection.format)
        assertEquals(tags, inspection.tags)
        assertArrayEquals(jpegCover, inspection.coverBytes)
        assertEquals("image/jpeg", inspection.coverMime)
        // 音频部分原样保留（帧同步头 + 假音频）
        val audio = file.copyOfRange(inspection.audioOffset.toInt(), file.size)
        assertEquals(4 + fakeAudio.size, audio.size)
        assertArrayEquals(
            fakeAudio,
            audio.copyOfRange(4, audio.size),
        )
    }

    @Test
    fun mp3_editTitle_keepsCoverAndUnknownFrames() {
        // 先造一个带 USLT（歌词）未知帧的文件：手动拼 ID3
        val body = ByteArrayOutputStream()
        fun frame(id: String, payload: ByteArray) {
            body.write(id.toByteArray(Charsets.US_ASCII))
            for (shift in 24 downTo 0 step 8) body.write(payload.size shr shift)
            body.write(0); body.write(0)
            body.write(payload)
        }
        frame("TIT2", byteArrayOf(3) + "旧标题".toByteArray(Charsets.UTF_8))
        frame("USLT", byteArrayOf(3) + "eng\u0000歌词内容".toByteArray(Charsets.UTF_8))
        val bodyBytes = body.toByteArray()
        val header = ByteArrayOutputStream()
        header.write("ID3".toByteArray(Charsets.US_ASCII))
        header.write(3); header.write(0); header.write(0)
        for (shift in 21 downTo 0 step 7) {
            header.write((bodyBytes.size shr shift) and 0x7F)
        }
        header.write(bodyBytes)
        val file = header.toByteArray() + fakeAudio

        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        assertEquals("旧标题", inspection.tags.title)
        val newHeader = AudioTagCodec.buildHeader(
            inspection = inspection,
            originalHeader = file,
            newTags = inspection.tags.copy(title = "新标题"),
            cover = AudioTagCodec.CoverAction.Keep,
        )
        val newFile = newHeader +
            file.copyOfRange(inspection.audioOffset.toInt(), file.size)
        val reinspection = AudioTagCodec.inspect(newFile, newFile.size.toLong())
        assertEquals("新标题", reinspection.tags.title)
        // 未知帧 USLT 还在新头部里
        assertTrue(
            String(newHeader, Charsets.ISO_8859_1).contains("USLT"),
        )
    }

    @Test
    fun mp3_removeCover_clearsApic() {
        val file = mp3WithTags(AudioTags(title = "x"), withCover = true)
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        assertNotNull(inspection.coverBytes)
        val newHeader = AudioTagCodec.buildHeader(
            inspection, file, inspection.tags, AudioTagCodec.CoverAction.Remove,
        )
        val newFile = newHeader +
            file.copyOfRange(inspection.audioOffset.toInt(), file.size)
        assertNull(
            AudioTagCodec.inspect(newFile, newFile.size.toLong()).coverBytes,
        )
    }

    // ----------------------------------------------------------------- FLAC

    /** 手工拼一个最小 FLAC：STREAMINFO + VORBIS + PADDING(尾) + 假音频 */
    private fun flacWithTags(entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        fun block(type: Int, data: ByteArray, isLast: Boolean) {
            out.write(type or if (isLast) 0x80 else 0)
            out.write(data.size shr 16)
            out.write(data.size shr 8)
            out.write(data.size)
            out.write(data)
        }
        block(0, ByteArray(34) { it.toByte() }, isLast = false) // STREAMINFO
        val vorbis = ByteArrayOutputStream()
        fun u32le(value: Int) {
            for (i in 0..3) vorbis.write(value shr (8 * i))
        }
        val vendor = "test".toByteArray(Charsets.UTF_8)
        u32le(vendor.size); vorbis.write(vendor)
        u32le(entries.size)
        for ((key, value) in entries) {
            val bytes = "$key=$value".toByteArray(Charsets.UTF_8)
            u32le(bytes.size); vorbis.write(bytes)
        }
        block(4, vorbis.toByteArray(), isLast = false)
        block(1, ByteArray(64), isLast = true) // PADDING
        out.write(fakeAudio)
        return out.toByteArray()
    }

    @Test
    fun flac_roundTrip_preservesAudioUnknownEntriesAndStreamInfo() {
        val file = flacWithTags(
            listOf(
                "TITLE" to "旧歌名",
                "ARTIST" to "歌手",
                "REPLAYGAIN_TRACK_GAIN" to "-3.00 dB",
            ),
        )
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        assertEquals(AudioTagFormat.FLAC, inspection.format)
        assertEquals("旧歌名", inspection.tags.title)

        val newTags = inspection.tags.copy(
            title = "新歌名", album = "专辑", year = "2024", track = "3",
        )
        val newHeader = AudioTagCodec.buildHeader(
            inspection = inspection,
            originalHeader = file,
            newTags = newTags,
            cover = AudioTagCodec.CoverAction.Replace(jpegCover),
        )
        val newFile = newHeader +
            file.copyOfRange(inspection.audioOffset.toInt(), file.size)
        val reinspection = AudioTagCodec.inspect(newFile, newFile.size.toLong())
        assertEquals(newTags.cleaned(), reinspection.tags)
        assertArrayEquals(jpegCover, reinspection.coverBytes)
        // 未知 Vorbis 条目保留
        assertTrue(
            String(newHeader, Charsets.UTF_8).contains("REPLAYGAIN_TRACK_GAIN"),
        )
        // 音频原样
        assertArrayEquals(
            fakeAudio,
            newFile.copyOfRange(reinspection.audioOffset.toInt(), newFile.size),
        )
        // STREAMINFO 仍是第一块且内容未动
        assertEquals(0, newHeader[4].toInt() and 0x7F)
        assertArrayEquals(
            ByteArray(34) { it.toByte() },
            newHeader.copyOfRange(8, 8 + 34),
        )
    }

    @Test
    fun flac_brokenBlocks_unsupported() {
        val broken = "fLaC".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0x00, 0x7F, 0x7F, 0x7F) + ByteArray(32)
        val inspection = AudioTagCodec.inspect(broken, broken.size.toLong())
        assertFalse(inspection.writable)
        assertNotNull(inspection.unsupportedReason)
    }

    // ------------------------------------------------------------- 不支持格式

    @Test
    fun unsupportedFormats_haveHonestReasons() {
        val ogg = "OggS".toByteArray(Charsets.US_ASCII) + ByteArray(64)
        val m4a = ByteArray(4) + "ftypM4A ".toByteArray(Charsets.US_ASCII) +
            ByteArray(64)
        val wav = "RIFF".toByteArray(Charsets.US_ASCII) + ByteArray(64)
        for (file in listOf(ogg, m4a, wav)) {
            val inspection = AudioTagCodec.inspect(file, file.size.toLong())
            assertEquals(AudioTagFormat.UNSUPPORTED, inspection.format)
            assertFalse(inspection.unsupportedReason.isNullOrBlank())
        }
    }

    @Test
    fun mp3_id3v22_unsupported_notMisparsed() {
        val header = ByteArrayOutputStream()
        header.write("ID3".toByteArray(Charsets.US_ASCII))
        header.write(2); header.write(0); header.write(0)
        repeat(4) { header.write(0) }
        val file = header.toByteArray() + fakeAudio
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        assertFalse(inspection.writable)
    }

    @Test
    fun mp3_footerFlag_audioOffsetIncludesFooter() {
        val file = mp3WithTags(AudioTags(title = "x"))
        // 手工给现有标签加 footer 标志 + 10 字节 footer，音频应在其后
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        val tagEnd = inspection.audioOffset.toInt()
        val withFooter = file.copyOf()
        withFooter[5] = 0x10
        val rebuilt = withFooter.copyOfRange(0, tagEnd) +
            ByteArray(10) { 0x33 } +
            withFooter.copyOfRange(tagEnd, withFooter.size)
        val reinspected = AudioTagCodec.inspect(rebuilt, rebuilt.size.toLong())
        assertEquals(inspection.audioOffset + 10L, reinspected.audioOffset)
        assertEquals("x", reinspected.tags.title)
    }

    @Test
    fun validation_yearAndTrack() {
        assertNull(AudioTags(year = "2024", track = "3/12").validate())
        assertNull(AudioTags().validate())
        assertNotNull(AudioTags(year = "24").validate())
        assertNotNull(AudioTags(year = "abcd").validate())
        assertNotNull(AudioTags(track = "0").validate())
        assertNotNull(AudioTags(track = "a/b").validate())
    }

    @Test
    fun buildHeader_rejectsBadCoverAndBadTags() {
        val file = mp3WithTags(AudioTags(title = "x"))
        val inspection = AudioTagCodec.inspect(file, file.size.toLong())
        try {
            AudioTagCodec.buildHeader(
                inspection, file, inspection.tags,
                AudioTagCodec.CoverAction.Replace(byteArrayOf(1, 2, 3)),
            )
            fail("非图片封面应被拒绝")
        } catch (expected: IllegalArgumentException) {
            // 预期
        }
        try {
            AudioTagCodec.buildHeader(
                inspection, file, AudioTags(year = "99"),
                AudioTagCodec.CoverAction.Keep,
            )
            fail("非法年份应被拒绝")
        } catch (expected: IllegalArgumentException) {
            // 预期
        }
    }
}
