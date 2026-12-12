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
        val yearValid = tags.year.isEmpty() ||
            (tags.year.length == 4 && (tags.year.toIntOrNull() ?: 0) in 1000..9999)
        val trackParts = tags.track.split('/')
        val trackValid = tags.track.isEmpty() ||
            (trackParts.size in 1..2 &&
                trackParts.all { (it.trim().toIntOrNull() ?: 0) in 1..999 })
        // 规则表：(是否通过 to 不通过时的人话原因)，首个未通过即返回
        return listOf(
            yearValid to "年份要填四位数字（如 2024），或留空",
            trackValid to "音轨号要填数字（如 3 或 3/12），或留空",
        ).firstOrNull { !it.first }?.second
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

    /** ID3 文本帧 -> 如何把帧数据套进 [AudioTags]（TYER/TDRC 只取年份前四位） */
    private val ID3_TEXT_FRAMES: Map<String, (AudioTags, ByteArray) -> AudioTags> = mapOf(
        "TIT2" to { tags, data -> tags.copy(title = decodeTextFrame(data)) },
        "TPE1" to { tags, data -> tags.copy(artist = decodeTextFrame(data)) },
        "TALB" to { tags, data -> tags.copy(album = decodeTextFrame(data)) },
        "TYER" to { tags, data -> tags.copy(year = decodeTextFrame(data).take(4)) },
        "TDRC" to { tags, data -> tags.copy(year = decodeTextFrame(data).take(4)) },
        "TCON" to { tags, data -> tags.copy(genre = decodeGenre(decodeTextFrame(data))) },
        "TRCK" to { tags, data -> tags.copy(track = decodeTextFrame(data)) },
    )

    /** Vorbis 键（大写）-> 如何把值套进 [AudioTags]（DATE/YEAR 只取年份前四位） */
    private val VORBIS_FIELDS: Map<String, (AudioTags, String) -> AudioTags> = mapOf(
        "TITLE" to { tags, value -> tags.copy(title = value) },
        "ARTIST" to { tags, value -> tags.copy(artist = value) },
        "ALBUM" to { tags, value -> tags.copy(album = value) },
        "DATE" to { tags, value -> tags.copy(year = value.take(4)) },
        "YEAR" to { tags, value -> tags.copy(year = value.take(4)) },
        "GENRE" to { tags, value -> tags.copy(genre = value) },
        "TRACKNUMBER" to { tags, value -> tags.copy(track = value) },
    )

    /** 文本帧编码字节 -> 字符集；未知编码按 UTF-8 兜底（与原行为一致） */
    private val TEXT_FRAME_CHARSETS = mapOf(
        0 to Charsets.ISO_8859_1,
        1 to Charsets.UTF_16,
        2 to Charsets.UTF_16BE,
        3 to Charsets.UTF_8,
    )

    /**
     * 解析文件头部。[header] 是文件开头的一段字节（执行层最多读
     * [MAX_HEADER_BYTES]），[fileSize] 是文件总长（未知传 -1）。
     * 头部不足以判定/装不下完整标签头时返回 UNSUPPORTED + 原因，
     * 不猜。
     */
    fun inspect(header: ByteArray, fileSize: Long): TagInspection =
        when {
            header.size < 12 -> unsupported("文件太小，读不出格式")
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

    /** 图片魔数表：(所需最小长度, 前缀字节) to MIME，只认 JPEG / PNG */
    private val IMAGE_SIGNATURES: List<Pair<Pair<Int, ByteArray>, String>> =
        listOf(
            (3 to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())) to
                "image/jpeg",
            (8 to byteArrayOf(
                0x89.toByte(), 'P'.code.toByte(),
                'N'.code.toByte(), 'G'.code.toByte(),
            )) to "image/png",
        )

    /** 图片魔数判定：只认 JPEG / PNG（播放器封面事实标准） */
    fun imageMimeOf(bytes: ByteArray): String? = IMAGE_SIGNATURES
        .firstOrNull { (signature, _) ->
            val (minSize, prefix) = signature
            bytes.size >= minSize &&
                prefix.indices.all { bytes[it] == prefix[it] }
        }?.second

    // ------------------------------------------------------------------ ID3

    private fun inspectId3(header: ByteArray, fileSize: Long): TagInspection {
        header.takeIf { it.size >= 10 } ?: return unsupported("ID3 标签头不完整")
        val major = header[3].toInt() and 0xFF
        // 拒绝原因表：首个命中的即返回（Unsynchronisation 帧长口径不一，硬解析可能写坏）
        listOf(
            (major !in 3..4) to "ID3v2.$major 的帧格式与主流版本不同，不敢重写",
            ((header[5].toInt() and 0x80) != 0) to
                "这个文件的 ID3 标签用了 Unsynchronisation 转义，不敢重写",
        ).firstOrNull { it.first }?.let { return unsupported(it.second) }
        val tagSize = syncSafe(header, 6)
        val hasFooter = (header[5].toInt() and 0x10) != 0
        val audioOffset = 10L + tagSize +
            mapOf(true to 10L, false to 0L).getValue(hasFooter)
        listOf(
            (fileSize in 0 until audioOffset) to
                "文件比它声明的标签头还短，文件可能已损坏",
            (audioOffset > header.size) to
                "这个文件的标签头超过 ${MAX_HEADER_BYTES / 1024 / 1024}MB，" +
                "为防把文件写坏，本工具不处理",
        ).firstOrNull { it.first }?.let { return unsupported(it.second) }
        val frames = parseId3Frames(header, major, 10, 10 + tagSize)
        var tags = AudioTags()
        var cover: ByteArray? = null
        var coverMime: String? = null
        for (frame in frames) {
            // 文本帧查表套用；APIC 是二进制封面，单独解析；未知帧忽略（保留在原文件）
            ID3_TEXT_FRAMES[frame.id]?.let { apply -> tags = apply(tags, frame.data) }
                ?: frame.takeIf { it.id == "APIC" }
                    ?.let { parseApic(it.data) }
                    ?.let { (mime, bytes) ->
                        coverMime = mime
                        cover = bytes.takeIf { it.size <= MAX_COVER_BYTES }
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
        // v2.4 扩展头长度含自身 4 字节（syncsafe），v2.3 是其后长度（u32）
        val hasExtendedHeader = flags and 0x40 != 0 && pos + 4 <= end
        pos += when {
            !hasExtendedHeader -> 0
            major == 4 -> syncSafe(header, pos)
            else -> 4 + u32be(header, pos)
        }
        while (pos + 10 <= end) {
            val id = String(header.copyOfRange(pos, pos + 4), Charsets.US_ASCII)
            val size = when (major) {
                4 -> syncSafe(header, pos + 4)
                else -> u32be(header, pos + 4)
            }
            // 填充零区（ID 全 \0）/ 坏 ID / 帧长越界：停，后面的不猜
            val frameFits = id.all { it in 'A'..'Z' || it in '0'..'9' } &&
                size >= 0 && pos + 10 + size <= end
            if (!frameFits) break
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
            value.takeIf { it.isNotEmpty() } ?: return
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
        coverBytes?.let { cover ->
            val mime = imageMimeOf(cover) ?: inspection.coverMime ?: "image/jpeg"
            val payload = ByteArrayOutputStream()
            payload.write(0) // 描述用 Latin-1
            payload.write(mime.toByteArray(Charsets.US_ASCII))
            payload.write(0)
            payload.write(3) // front cover
            payload.write(0) // 空描述终止符
            payload.write(cover)
            writeId3Frame(body, "APIC", payload.toByteArray())
        }
        // 保留我们不管的旧帧（歌词 USLT、作曲 TCOM 等），不弄丢别人的数据
        val hasOriginalId3 = inspection.audioOffset > 0L &&
            originalHeader.startsWithAscii("ID3")
        hasOriginalId3.takeIf { it }?.let {
            val major = originalHeader[3].toInt() and 0xFF
            val end = minOf(10 + syncSafe(originalHeader, 6), originalHeader.size)
            // 封面过大没读进内存时 Keep 要保留原始 APIC 帧，不能把封面弄丢
            val keepRawCover = coverBytes == null &&
                coverAction is CoverAction.Keep && inspection.coverMime != null
            parseId3Frames(originalHeader, major, 10, end)
                .filter { frame ->
                    frame.id !in MANAGED_ID3_FRAMES ||
                        (keepRawCover && frame.id == "APIC")
                }
                .forEach { frame -> writeId3Frame(body, frame.id, frame.data) }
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
        data.takeIf { it.isNotEmpty() } ?: return ""
        val charset = TEXT_FRAME_CHARSETS[data[0].toInt() and 0xFF] ?: Charsets.UTF_8
        val text = String(data, 1, data.size - 1, charset)
        // 多值帧用 \0 分隔：展示/编辑取全部值以 " / " 连接，不静默丢
        return text.split('\u0000').map { it.trim() }
            .filter { it.isNotEmpty() }.joinToString(" / ")
    }

    /** TCON 可能是 "(17)" 这种 ID3v1 流派编号：认不出就原样保留，不编造名称 */
    private fun decodeGenre(raw: String): String = raw.trim()

    private fun parseApic(data: ByteArray): Pair<String, ByteArray>? {
        data.takeIf { it.size >= 4 } ?: return null
        val encoding = data[0].toInt() and 0xFF
        val mimeEnd = indexOfZero(data, 1).takeIf { it >= 0 } ?: return null
        val mime = String(data, 1, mimeEnd - 1, Charsets.US_ASCII)
        // mimeEnd+1 是 picture type，其后是描述串
        val descStart = (mimeEnd + 2).takeIf { it <= data.size } ?: return null
        val imageStart = apicDescriptionEnd(data, descStart, encoding)
            ?.takeIf { it < data.size } ?: return null
        return mime to data.copyOfRange(imageStart, data.size)
    }

    /** APIC 描述串结束后的下标（图片数据起点）；找不到终止符返回 null */
    private fun apicDescriptionEnd(data: ByteArray, from: Int, encoding: Int): Int? =
        when (encoding) {
            // UTF-16 描述以双零终止，按 2 字节步进对齐扫描
            1, 2 -> (from until data.size - 1 step 2)
                .firstOrNull { data[it] == 0.toByte() && data[it + 1] == 0.toByte() }
                ?.plus(2)
            else -> indexOfZero(data, from).takeIf { it >= 0 }?.plus(1)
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
            // 保留类型 127 结构不可信；块长越界同理——都整份拒绝
            if (type == 127 || pos + 4 + length > header.size) return null
            blocks += FlacBlock(type, header.copyOfRange(pos + 4, pos + 4 + length))
            pos += 4 + length
            if (isLast) break
            if (blocks.size > 64) return null
        }
        // 首块必须是 STREAMINFO，否则不是可信 FLAC 头
        return (blocks to pos).takeIf { blocks.firstOrNull()?.type == 0 }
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

    private fun parseVorbisComment(data: ByteArray): AudioTags =
        vorbisEntries(data).fold(AudioTags()) { tags, (key, value) ->
            VORBIS_FIELDS[key.uppercase()]?.invoke(tags, value) ?: tags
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
        val vendorLength = u32le()?.takeIf { it >= 0 && pos + it <= data.size }
            ?: return emptyList()
        pos += vendorLength
        val count = u32le()?.takeIf { it in 0..10_000 } ?: return emptyList()
        val entries = mutableListOf<Pair<String, String>>()
        repeat(count) {
            val length = u32le()?.takeIf { it >= 0 && pos + it <= data.size }
                ?: return entries
            val text = String(data, pos, length, Charsets.UTF_8)
            pos += length
            text.indexOf('=').takeIf { it > 0 }?.let { eq ->
                entries += text.substring(0, eq) to text.substring(eq + 1)
            }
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
        // 读一段「u32be 长度 + 字节」字段，越界返回 null
        fun lengthPrefixed(): ByteArray? {
            val length = u32be()?.takeIf { it >= 0 && pos + it <= data.size }
                ?: return null
            return data.copyOfRange(pos, pos + length).also { pos += length }
        }
        u32be() ?: return null // picture type
        val mime = lengthPrefixed()?.let { String(it, Charsets.US_ASCII) }
            ?: return null
        lengthPrefixed() ?: return null // 描述串，内容不用
        // 宽/高/色深/索引色数 4 个 u32
        repeat(4) { u32be() ?: return null }
        val image = lengthPrefixed()?.takeIf { it.isNotEmpty() } ?: return null
        return mime to image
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
        val entries = listOf(
            "TITLE" to tags.title,
            "ARTIST" to tags.artist,
            "ALBUM" to tags.album,
            "DATE" to tags.year,
            "GENRE" to tags.genre,
            "TRACKNUMBER" to tags.track,
        ).filter { it.second.isNotEmpty() } + unknownEntries
        writeU32le(vorbis, entries.size)
        for ((key, value) in entries) {
            val bytes = "$key=$value".toByteArray(Charsets.UTF_8)
            writeU32le(vorbis, bytes.size)
            vorbis.write(bytes)
        }

        val newBlocks = mutableListOf<FlacBlock>()
        newBlocks += streamInfo
        newBlocks += FlacBlock(4, vorbis.toByteArray())
        coverBytes?.let { cover ->
            val mime = (imageMimeOf(cover) ?: inspection.coverMime ?: "image/jpeg")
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
            writeU32be(picture, cover.size)
            picture.write(cover)
            newBlocks += FlacBlock(6, picture.toByteArray())
        }
        newBlocks += kept
        newBlocks += FlacBlock(1, ByteArray(1024)) // padding，方便以后再编辑

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        newBlocks.forEachIndexed { index, block ->
            val lastFlag = mapOf(true to 0x80, false to 0)
                .getValue(index == newBlocks.lastIndex)
            out.write(block.type or lastFlag)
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
        header.takeIf { it.size >= 3 } ?: return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val layer = (b1 shr 1) and 0x03
        val bitrateIndex = (header[2].toInt() and 0xFF) shr 4
        return b0 == 0xFF && b1 and 0xE0 == 0xE0 &&
            layer != 0 && bitrateIndex !in setOf(0, 15)
    }

    private fun isAdtsSync(header: ByteArray): Boolean {
        header.takeIf { it.size >= 3 } ?: return false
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

    private fun ByteArray.startsWithAscii(prefix: String): Boolean =
        size >= prefix.length &&
            prefix.indices.all { this[it] == prefix[it].code.toByte() }
}
