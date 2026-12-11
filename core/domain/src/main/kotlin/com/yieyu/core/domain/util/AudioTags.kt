package com.yieyu.core.domain.util

import java.io.ByteArrayOutputStream

/**
 * 音频文件标签（元数据）读写：纯字节逻辑，domain 单测钉住。
 *
 * 支持范围如实划界——只写自己能完整解析并重建头部的格式：
 * - MP3：ID3v2（读 2.3/2.4，写 2.3 + UTF-16，兼容性最好）；
 * - FLAC：Vorbis Comment + PICTURE 元数据块；
 * - 其余（M4A/AAC、OGG/Opus、WAV、APE、DSF…）只识别不写，
 *   [TagInspection.unsupportedReason] 给出人话原因，UI 如实展示，
 *   绝不往不认识的格式里硬塞字节把文件写坏。
 *
 * 模型：执行层读文件头部一段字节（上限见 [MAX_HEADER_BYTES]）交给
 * [AudioTagCodec.inspect]，拿到格式、音频数据偏移与现有标签；
 * 编辑后 [AudioTagCodec.buildHeader] 生成新头部，执行层把
 * 「新头部 + 原文件 [TagInspection.audioOffset] 之后的全部字节」
 * 流式写到临时文件、校验后再决定写回原文件还是导出副本。
 * 未知 ID3 帧 / FLAC 块 / Vorbis 条目一律保留——编辑标题不该
 * 把歌词帧、ReplayGain 等别人写的东西弄丢。
 */

data class AudioTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    /** 四位年份文本，空 = 未设置 */
    val year: String = "",
    val genre: String = "",
    /** 音轨号文本，允许 "3" 或 "3/12"，空 = 未设置 */
    val track: String = "",
) {
    /** 校验并清洗：返回清洗后的标签；不合法返回 null 并由 [validate] 给原因 */
    fun cleaned(): AudioTags = copy(
        title = title.trim().take(MAX_TEXT_CHARS),
        artist = artist.trim().take(MAX_TEXT_CHARS),
        album = album.trim().take(MAX_TEXT_CHARS),
        year = year.trim(),
        genre = genre.trim().take(MAX_TEXT_CHARS),
        track = track.trim(),
    )

    /** null = 合法；否则是给用户看的原因 */
    fun validate(): String? {
        val tags = cleaned()
        if (tags.year.isNotEmpty()) {
            val yearValue = tags.year.toIntOrNull()
            if (yearValue == null || tags.year.length != 4 || yearValue !in 1000..9999) {
                return "年份要填四位数字（如 2024），或留空"
            }
        }
        if (tags.track.isNotEmpty()) {
            val parts = tags.track.split('/')
            val valid = parts.size in 1..2 && parts.all {
                val value = it.trim().toIntOrNull()
                value != null && value in 1..999
            }
            if (!valid) return "音轨号要填数字（如 3 或 3/12），或留空"
        }
        return null
    }

    companion object {
        const val MAX_TEXT_CHARS = 500
    }
}

enum class AudioTagFormat(val label: String) {
    MP3_ID3("MP3（ID3v2）"),
    FLAC("FLAC（Vorbis Comment）"),
    UNSUPPORTED("不支持写入"),
}

/**
 * 头部解析结果。[audioOffset] 之后是原样保留的音频数据；
 * [coverBytes] 是现有内嵌封面（可能为 null = 没有或大到不值得读进内存）。
 */
class TagInspection(
    val format: AudioTagFormat,
    val audioOffset: Long,
    val tags: AudioTags,
    val coverBytes: ByteArray?,
    val coverMime: String?,
    /** format 为 UNSUPPORTED 时的人话原因 */
    val unsupportedReason: String?,
) {
    val writable: Boolean get() = format != AudioTagFormat.UNSUPPORTED
}

object AudioTagCodec {

    /** 头部读取上限：正常标签（含封面）远小于此；超过如实失败不硬读 */
    const val MAX_HEADER_BYTES = 16 * 1024 * 1024

    /** 新封面上限：再大对播放器没有意义，只会把文件撑爆 */
    const val MAX_COVER_BYTES = 8 * 1024 * 1024

    private val MANAGED_ID3_FRAMES =
        setOf("TIT2", "TPE1", "TALB", "TYER", "TDRC", "TCON", "TRCK", "APIC")
    private val MANAGED_VORBIS_KEYS =
        setOf("TITLE", "ARTIST", "ALBUM", "DATE", "YEAR", "GENRE", "TRACKNUMBER")

    /**
     * 解析文件头部。[header] 是文件开头的一段字节（执行层最多读
     * [MAX_HEADER_BYTES]），[fileSize] 是文件总长（未知传 -1）。
     * 头部不足以判定/装不下完整标签头时返回 UNSUPPORTED + 原因，
     * 不猜。
     */
    fun inspect(header: ByteArray, fileSize: Long): TagInspection {
        if (header.size < 12) {
            return unsupported("文件太小，读不出格式")
        }
        return when {
            header.startsWithAscii("fLaC") -> inspectFlac(header)
            header.startsWithAscii("ID3") -> inspectId3(header, fileSize)
            isMp3FrameSync(header) -> TagInspection(
                format = AudioTagFormat.MP3_ID3,
                audioOffset = 0L,
                tags = AudioTags(),
                coverBytes = null,
                coverMime = null,
                unsupportedReason = null,
            )
            header.startsWithAscii("OggS") ->
                unsupported("OGG/Opus 的标签重写暂不支持（怕写坏文件），可先转成 M4A/WAV 再处理")
            header.startsWithAscii("RIFF") ->
                unsupported("WAV 没有统一的标签标准，本工具不写入 WAV 标签")
            header.copyOfRange(4, 8).startsWithAscii("ftyp") ->
                unsupported("M4A/AAC 的标签重写暂不支持（怕写坏文件）")
            header.startsWithAscii("MAC ") ->
                unsupported("APE 格式的标签重写暂不支持")
            header.startsWithAscii("DSD ") ->
                unsupported("DSF/DSD 格式的标签重写暂不支持")
            isAdtsSync(header) ->
                unsupported("裸 AAC（ADTS）没有标准标签容器，无法写入")
            else -> unsupported("认不出这个文件的格式，不敢写入标签")
        }
    }

    /**
     * 生成编辑后的新头部字节。
     *
     * @param inspection [inspect] 的结果（必须 writable）
     * @param originalHeader 与 inspect 时同一段头部字节（保留未知帧/块要用）
     * @param newTags 编辑后的标签（内部会 cleaned + validate，不合法抛异常）
     * @param cover 封面动作：保留原封面 / 换新封面 / 移除封面
     */
    fun buildHeader(
        inspection: TagInspection,
        originalHeader: ByteArray,
        newTags: AudioTags,
        cover: CoverAction,
    ): ByteArray {
        require(inspection.writable) { "不支持写入的格式不能生成标签头" }
        val tags = newTags.cleaned()
        tags.validate()?.let { throw IllegalArgumentException(it) }
        val coverBytes: ByteArray? = when (cover) {
            CoverAction.Keep -> inspection.coverBytes
            CoverAction.Remove -> null
            is CoverAction.Replace -> {
                require(cover.bytes.isNotEmpty()) { "封面图片是空的" }
                require(cover.bytes.size <= MAX_COVER_BYTES) {
                    "封面图片超过 ${MAX_COVER_BYTES / 1024 / 1024}MB，请换一张小一点的"
                }
                require(imageMimeOf(cover.bytes) != null) {
                    "封面只支持 JPG / PNG 图片"
                }
                cover.bytes
            }
        }
        return when (inspection.format) {
            AudioTagFormat.MP3_ID3 -> buildId3Header(originalHeader, inspection, tags, coverBytes, cover)
            AudioTagFormat.FLAC -> buildFlacHeader(originalHeader, inspection, tags, coverBytes, cover)
            AudioTagFormat.UNSUPPORTED -> error("unreachable")
        }
    }

    sealed interface CoverAction {
        data object Keep : CoverAction
        data object Remove : CoverAction
        class Replace(val bytes: ByteArray) : CoverAction
    }

    /** 图片魔数判定：只认 JPEG / PNG（播放器封面事实标准） */
    fun imageMimeOf(bytes: ByteArray): String? = when {
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() ->
            "image/png"
        else -> null
    }

    // ------------------------------------------------------------------ ID3

    private fun inspectId3(header: ByteArray, fileSize: Long): TagInspection {
        if (header.size < 10) return unsupported("ID3 标签头不完整")
        val major = header[3].toInt() and 0xFF
        if (major !in 3..4) return unsupported("ID3v2.$major 的帧格式与主流版本不同，不敢重写")
        if ((header[5].toInt() and 0x80) != 0) {
            // Unsynchronisation 转义下帧长口径各家实现不一，硬解析可能写坏
            return unsupported("这个文件的 ID3 标签用了 Unsynchronisation 转义，不敢重写")
        }
        val tagSize = syncSafe(header, 6)
        val hasFooter = (header[5].toInt() and 0x10) != 0
        val audioOffset = 10L + tagSize + if (hasFooter) 10L else 0L
        if (fileSize in 0 until audioOffset) {
            return unsupported("文件比它声明的标签头还短，文件可能已损坏")
        }
        if (audioOffset > header.size) {
            return unsupported(
                "这个文件的标签头超过 ${MAX_HEADER_BYTES / 1024 / 1024}MB，" +
                    "为防把文件写坏，本工具不处理",
            )
        }
        val frames = parseId3Frames(header, major, 10, 10 + tagSize)
        var tags = AudioTags()
        var cover: ByteArray? = null
        var coverMime: String? = null
        for (frame in frames) {
            when (frame.id) {
                "TIT2" -> tags = tags.copy(title = decodeTextFrame(frame.data))
                "TPE1" -> tags = tags.copy(artist = decodeTextFrame(frame.data))
                "TALB" -> tags = tags.copy(album = decodeTextFrame(frame.data))
                "TYER", "TDRC" -> tags = tags.copy(
                    year = decodeTextFrame(frame.data).take(4),
                )
                "TCON" -> tags = tags.copy(genre = decodeGenre(decodeTextFrame(frame.data)))
                "TRCK" -> tags = tags.copy(track = decodeTextFrame(frame.data))
                "APIC" -> parseApic(frame.data)?.let { (mime, bytes) ->
                    coverMime = mime
                    cover = bytes.takeIf { it.size <= MAX_COVER_BYTES }
                }
            }
        }
        return TagInspection(
            format = AudioTagFormat.MP3_ID3,
            audioOffset = audioOffset,
            tags = tags.cleaned(),
            coverBytes = cover,
            coverMime = coverMime,
            unsupportedReason = null,
        )
    }

    private class Id3Frame(val id: String, val data: ByteArray)

    /** 解析 ID3v2.3/2.4 帧序列；遇到填充零或坏帧就停（后面的不猜） */
    private fun parseId3Frames(
        header: ByteArray,
        major: Int,
        start: Int,
        end: Int,
    ): List<Id3Frame> {
        val frames = mutableListOf<Id3Frame>()
        var pos = start
        // 扩展头（v2.3 flag 0x40 / v2.4 flag 0x40）：跳过它再读帧
        val flags = header[5].toInt() and 0xFF
        if (flags and 0x40 != 0 && pos + 4 <= end) {
            val extSize = if (major == 4) syncSafe(header, pos) else u32be(header, pos)
            pos += if (major == 4) extSize else 4 + extSize
        }
        while (pos + 10 <= end) {
            val idBytes = header.copyOfRange(pos, pos + 4)
            if (idBytes.all { it == 0.toByte() }) break // 填充区
            val id = String(idBytes, Charsets.US_ASCII)
            if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break
            val size = if (major == 4) {
                syncSafe(header, pos + 4)
            } else {
                u32be(header, pos + 4)
            }
            if (size < 0 || pos + 10 + size > end) break
            frames += Id3Frame(id, header.copyOfRange(pos + 10, pos + 10 + size))
            pos += 10 + size
        }
        return frames
    }

    private fun buildId3Header(
        originalHeader: ByteArray,
        inspection: TagInspection,
        tags: AudioTags,
        coverBytes: ByteArray?,
        coverAction: CoverAction,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        fun textFrame(id: String, value: String) {
            if (value.isEmpty()) return
            val payload = ByteArrayOutputStream()
            payload.write(1) // UTF-16 with BOM
            payload.write(0xFF); payload.write(0xFE) // LE BOM
            payload.write(value.toByteArray(Charsets.UTF_16LE))
            writeId3Frame(body, id, payload.toByteArray())
        }
        textFrame("TIT2", tags.title)
        textFrame("TPE1", tags.artist)
        textFrame("TALB", tags.album)
        textFrame("TYER", tags.year)
        textFrame("TCON", tags.genre)
        textFrame("TRCK", tags.track)
        if (coverBytes != null) {
            val mime = imageMimeOf(coverBytes) ?: inspection.coverMime ?: "image/jpeg"
            val payload = ByteArrayOutputStream()
            payload.write(0) // 描述用 Latin-1
            payload.write(mime.toByteArray(Charsets.US_ASCII))
            payload.write(0)
            payload.write(3) // front cover
            payload.write(0) // 空描述终止符
            payload.write(coverBytes)
            writeId3Frame(body, "APIC", payload.toByteArray())
        }
        // 保留我们不管的旧帧（歌词 USLT、作曲 TCOM 等），不弄丢别人的数据
        if (inspection.audioOffset > 0L && originalHeader.startsWithAscii("ID3")) {
            val major = originalHeader[3].toInt() and 0xFF
            val tagSize = syncSafe(originalHeader, 6)
            val end = minOf(10 + tagSize, originalHeader.size)
            for (frame in parseId3Frames(originalHeader, major, 10, end)) {
                val keepRawCover = frame.id == "APIC" &&
                    coverBytes == null &&
                    coverAction is CoverAction.Keep &&
                    inspection.coverMime != null
                if (frame.id !in MANAGED_ID3_FRAMES || keepRawCover) {
                    writeId3Frame(body, frame.id, frame.data)
                }
            }
        }
        val padding = 1024
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.US_ASCII))
        out.write(3); out.write(0); out.write(0) // v2.3.0, 无标志
        writeSyncSafe(out, bodyBytes.size + padding)
        out.write(bodyBytes)
        out.write(ByteArray(padding))
        return out.toByteArray()
    }

    private fun writeId3Frame(out: ByteArrayOutputStream, id: String, data: ByteArray) {
        out.write(id.toByteArray(Charsets.US_ASCII))
        // v2.3 帧长是普通大端 u32（不是 syncsafe）
        for (shift in 24 downTo 0 step 8) out.write(data.size shr shift)
        out.write(0); out.write(0) // 帧标志
        out.write(data)
    }

    /** 文本帧解码：编码字节 0=Latin1 1=UTF-16 2=UTF-16BE 3=UTF-8 */
    private fun decodeTextFrame(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val text = when (data[0].toInt() and 0xFF) {
            0 -> String(data, 1, data.size - 1, Charsets.ISO_8859_1)
            1 -> String(data, 1, data.size - 1, Charsets.UTF_16)
            2 -> String(data, 1, data.size - 1, Charsets.UTF_16BE)
            3 -> String(data, 1, data.size - 1, Charsets.UTF_8)
            else -> String(data, 1, data.size - 1, Charsets.UTF_8)
        }
        // 多值帧用 \0 分隔：展示/编辑取全部值以 " / " 连接，不静默丢
        return text.split('\u0000').map { it.trim() }
            .filter { it.isNotEmpty() }.joinToString(" / ")
    }

    /** TCON 可能是 "(17)" 这种 ID3v1 流派编号：认不出就原样保留，不编造名称 */
    private fun decodeGenre(raw: String): String = raw.trim()

    private fun parseApic(data: ByteArray): Pair<String, ByteArray>? {
        if (data.size < 4) return null
        val encoding = data[0].toInt() and 0xFF
        var pos = 1
        val mimeEnd = indexOfZero(data, pos)
        if (mimeEnd < 0) return null
        val mime = String(data, pos, mimeEnd - pos, Charsets.US_ASCII)
        pos = mimeEnd + 1
        if (pos >= data.size) return null
        pos += 1 // picture type
        // 描述终止符：UTF-16 是双零，其余单零
        if (encoding == 1 || encoding == 2) {
            var found = -1
            var i = pos
            while (i + 1 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    found = i; break
                }
                i += 2
            }
            if (found < 0) return null
            pos = found + 2
        } else {
            val descEnd = indexOfZero(data, pos)
            if (descEnd < 0) return null
            pos = descEnd + 1
        }
        if (pos >= data.size) return null
        return mime to data.copyOfRange(pos, data.size)
    }

    // ----------------------------------------------------------------- FLAC

    private class FlacBlock(val type: Int, val data: ByteArray)

    /** 解析 FLAC 元数据块；返回块列表与音频偏移，结构坏了返回 null */
    private fun parseFlacBlocks(header: ByteArray): Pair<List<FlacBlock>, Int>? {
        var pos = 4
        val blocks = mutableListOf<FlacBlock>()
        while (true) {
            if (pos + 4 > header.size) return null
            val blockHeader = header[pos].toInt() and 0xFF
            val isLast = blockHeader and 0x80 != 0
            val type = blockHeader and 0x7F
            val length = (header[pos + 1].toInt() and 0xFF shl 16) or
                (header[pos + 2].toInt() and 0xFF shl 8) or
                (header[pos + 3].toInt() and 0xFF)
            if (type == 127) return null // 保留类型，结构不可信
            if (pos + 4 + length > header.size) return null
            blocks += FlacBlock(type, header.copyOfRange(pos + 4, pos + 4 + length))
            pos += 4 + length
            if (isLast) break
            if (blocks.size > 64) return null
        }
        if (blocks.isEmpty() || blocks.first().type != 0) return null
        return blocks to pos
    }

    private fun inspectFlac(header: ByteArray): TagInspection {
        val (blocks, audioOffset) = parseFlacBlocks(header)
            ?: return unsupported(
                "FLAC 元数据块读不完整（可能标签头超过 " +
                    "${MAX_HEADER_BYTES / 1024 / 1024}MB 或文件已损坏），不敢重写",
            )
        var tags = AudioTags()
        var cover: ByteArray? = null
        var coverMime: String? = null
        for (block in blocks) {
            when (block.type) {
                4 -> tags = parseVorbisComment(block.data)
                6 -> parseFlacPicture(block.data)?.let { (mime, bytes) ->
                    coverMime = mime
                    cover = bytes.takeIf { it.size <= MAX_COVER_BYTES }
                }
            }
        }
        return TagInspection(
            format = AudioTagFormat.FLAC,
            audioOffset = audioOffset.toLong(),
            tags = tags.cleaned(),
            coverBytes = cover,
            coverMime = coverMime,
            unsupportedReason = null,
        )
    }

    private fun parseVorbisComment(data: ByteArray): AudioTags {
        var tags = AudioTags()
        for ((key, value) in vorbisEntries(data)) {
            when (key.uppercase()) {
                "TITLE" -> tags = tags.copy(title = value)
                "ARTIST" -> tags = tags.copy(artist = value)
                "ALBUM" -> tags = tags.copy(album = value)
                "DATE", "YEAR" -> tags = tags.copy(year = value.take(4))
                "GENRE" -> tags = tags.copy(genre = value)
                "TRACKNUMBER" -> tags = tags.copy(track = value)
            }
        }
        return tags
    }

    /** Vorbis Comment 条目解析（小端长度）；坏数据返回已读到的部分 */
    private fun vorbisEntries(data: ByteArray): List<Pair<String, String>> {
        var pos = 0
        fun u32le(): Int? {
            if (pos + 4 > data.size) return null
            var value = 0
            for (i in 0..3) value = value or ((data[pos + i].toInt() and 0xFF) shl (8 * i))
            pos += 4
            return value
        }
        val vendorLength = u32le() ?: return emptyList()
        if (vendorLength < 0 || pos + vendorLength > data.size) return emptyList()
        pos += vendorLength
        val count = u32le() ?: return emptyList()
        if (count < 0 || count > 10_000) return emptyList()
        val entries = mutableListOf<Pair<String, String>>()
        repeat(count) {
            val length = u32le() ?: return entries
            if (length < 0 || pos + length > data.size) return entries
            val text = String(data, pos, length, Charsets.UTF_8)
            pos += length
            val eq = text.indexOf('=')
            if (eq > 0) entries += text.substring(0, eq) to text.substring(eq + 1)
        }
        return entries
    }

    private fun parseFlacPicture(data: ByteArray): Pair<String, ByteArray>? {
        var pos = 0
        fun u32be(): Int? {
            if (pos + 4 > data.size) return null
            var value = 0
            for (i in 0..3) value = (value shl 8) or (data[pos + i].toInt() and 0xFF)
            pos += 4
            return value
        }
        u32be() ?: return null // picture type
        val mimeLength = u32be() ?: return null
        if (mimeLength < 0 || pos + mimeLength > data.size) return null
        val mime = String(data, pos, mimeLength, Charsets.US_ASCII)
        pos += mimeLength
        val descLength = u32be() ?: return null
        if (descLength < 0 || pos + descLength > data.size) return null
        pos += descLength
        // 宽/高/色深/索引色数 4 个 u32
        repeat(4) { u32be() ?: return null }
        val dataLength = u32be() ?: return null
        if (dataLength <= 0 || pos + dataLength > data.size) return null
        return mime to data.copyOfRange(pos, pos + dataLength)
    }

    private fun buildFlacHeader(
        originalHeader: ByteArray,
        inspection: TagInspection,
        tags: AudioTags,
        coverBytes: ByteArray?,
        coverAction: CoverAction,
    ): ByteArray {
        val (blocks, _) = parseFlacBlocks(originalHeader)
            ?: throw IllegalArgumentException("FLAC 元数据块已变化，请重新打开文件再编辑")
        val streamInfo = blocks.first()
        // 保留 STREAMINFO 之外我们不管的块（SEEKTABLE/CUESHEET/APPLICATION…），
        // 丢弃旧 PADDING/VORBIS/PICTURE（下面重建）
        val keepRawPicture = coverBytes == null &&
            coverAction is CoverAction.Keep &&
            inspection.coverMime != null
        val kept = blocks.drop(1).filter {
            it.type !in setOf(1, 4) && (it.type != 6 || keepRawPicture)
        }
        val unknownEntries = blocks.firstOrNull { it.type == 4 }
            ?.let { vorbisEntries(it.data) }
            ?.filter { it.first.uppercase() !in MANAGED_VORBIS_KEYS }
            ?: emptyList()

        val vorbis = ByteArrayOutputStream()
        fun writeU32le(out: ByteArrayOutputStream, value: Int) {
            for (i in 0..3) out.write(value shr (8 * i))
        }
        val vendor = "YieYu Music".toByteArray(Charsets.UTF_8)
        writeU32le(vorbis, vendor.size)
        vorbis.write(vendor)
        val entries = mutableListOf<Pair<String, String>>()
        if (tags.title.isNotEmpty()) entries += "TITLE" to tags.title
        if (tags.artist.isNotEmpty()) entries += "ARTIST" to tags.artist
        if (tags.album.isNotEmpty()) entries += "ALBUM" to tags.album
        if (tags.year.isNotEmpty()) entries += "DATE" to tags.year
        if (tags.genre.isNotEmpty()) entries += "GENRE" to tags.genre
        if (tags.track.isNotEmpty()) entries += "TRACKNUMBER" to tags.track
        entries += unknownEntries
        writeU32le(vorbis, entries.size)
        for ((key, value) in entries) {
            val bytes = "$key=$value".toByteArray(Charsets.UTF_8)
            writeU32le(vorbis, bytes.size)
            vorbis.write(bytes)
        }

        val newBlocks = mutableListOf<FlacBlock>()
        newBlocks += streamInfo
        newBlocks += FlacBlock(4, vorbis.toByteArray())
        if (coverBytes != null) {
            val mime = (imageMimeOf(coverBytes) ?: inspection.coverMime ?: "image/jpeg")
                .toByteArray(Charsets.US_ASCII)
            val picture = ByteArrayOutputStream()
            fun writeU32be(out: ByteArrayOutputStream, value: Int) {
                for (shift in 24 downTo 0 step 8) out.write(value shr shift)
            }
            writeU32be(picture, 3) // front cover
            writeU32be(picture, mime.size)
            picture.write(mime)
            writeU32be(picture, 0) // 描述为空
            repeat(4) { writeU32be(picture, 0) } // 宽高色深未知填 0（规范允许）
            writeU32be(picture, coverBytes.size)
            picture.write(coverBytes)
            newBlocks += FlacBlock(6, picture.toByteArray())
        }
        newBlocks += kept
        newBlocks += FlacBlock(1, ByteArray(1024)) // padding，方便以后再编辑

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        newBlocks.forEachIndexed { index, block ->
            val isLast = index == newBlocks.lastIndex
            out.write(block.type or if (isLast) 0x80 else 0)
            out.write(block.data.size shr 16)
            out.write(block.data.size shr 8)
            out.write(block.data.size)
            out.write(block.data)
        }
        return out.toByteArray()
    }

    // ----------------------------------------------------------------- 工具

    private fun unsupported(reason: String): TagInspection = TagInspection(
        format = AudioTagFormat.UNSUPPORTED,
        audioOffset = 0L,
        tags = AudioTags(),
        coverBytes = null,
        coverMime = null,
        unsupportedReason = reason,
    )

    /** MPEG 音频帧同步：0xFFE* 且 Layer 位非 0（ADTS 的 Layer 恒为 0） */
    private fun isMp3FrameSync(header: ByteArray): Boolean {
        if (header.size < 3) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        if (b0 != 0xFF || b1 and 0xE0 != 0xE0) return false
        val layer = (b1 shr 1) and 0x03
        val bitrateIndex = (header[2].toInt() and 0xFF) shr 4
        return layer != 0 && bitrateIndex != 0 && bitrateIndex != 15
    }

    private fun isAdtsSync(header: ByteArray): Boolean {
        if (header.size < 3) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        return b0 == 0xFF && b1 and 0xF0 == 0xF0 && (b1 shr 1) and 0x03 == 0
    }

    private fun syncSafe(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (i in 0..3) {
            value = (value shl 7) or (bytes[offset + i].toInt() and 0x7F)
        }
        return value
    }

    private fun writeSyncSafe(out: ByteArrayOutputStream, value: Int) {
        for (shift in 21 downTo 0 step 7) out.write((value shr shift) and 0x7F)
    }

    private fun u32be(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (i in 0..3) value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF)
        return value
    }

    private fun indexOfZero(bytes: ByteArray, from: Int): Int {
        for (i in from until bytes.size) {
            if (bytes[i] == 0.toByte()) return i
        }
        return -1
    }

    private fun ByteArray.startsWithAscii(prefix: String): Boolean {
        if (size < prefix.length) return false
        return prefix.indices.all { this[it] == prefix[it].code.toByte() }
    }
}
