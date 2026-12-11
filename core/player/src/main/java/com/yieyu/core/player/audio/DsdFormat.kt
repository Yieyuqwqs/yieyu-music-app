package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.AudioTagCodec
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * DSD 容器解析：DSF（Sony）与 DFF/DSDIFF（Philips）两种文件头 +
 * 元数据尽力读取（DSF 的尾部 ID3、DFF 的 DIIN 原生标签 / 非标准 ID3 块）。
 *
 * 纯字节逻辑（随机访问只经 [SeekableByteChannel] 读头与标签区，
 * 永不把音频数据读进内存），单测用合成文件钉住。
 * 损坏/不支持一律抛 [DsdFormatException] 带人话原因，调用方报错不崩。
 *
 * 格式要点（写在这里免得下次重新查）：
 * - DSF：小端。`DSD `块(28) → `fmt `块(52) → `data`块；
 *   数据按每声道 4096 字节一块交替排布（L 块、R 块、L 块…）；
 *   fmt.bitsPerSample=1 表示位序 LSB-first（要逐字节位反转），
 *   =8 表示 MSB-first；fmt.sampleCount 是每声道 1-bit 样本数；
 *   DSD 块头 metadataPointer 指向尾部 ID3v2（0 = 无）。
 * - DFF：大端 IFF。`FRM8`+u64 size+`DSD `（formType 在偏移 12，
 *   子块从偏移 16 起），子块 id+u64 大端长度
 *   （奇数长度补 1 字节对齐）；`PROP`→`SND ` 内含 `FS `/`CHNL`/`CMPR`；
 *   `DSD ` 块是原始数据，字节交织（每声道 1 字节轮流）、MSB-first；
 *   `CMPR`=`DST ` 是 DST 无损压缩（另一套编解码），如实报不支持；
 *   `DIIN` 内含 `DITI`（标题）/`DIAR`（艺人）原生标签。
 */

enum class DsdContainer(val label: String) {
    DSF("DSF"),
    DFF("DFF"),
}

/** 解析失败的人话原因（损坏文件/不支持的变体），播放与扫描共用 */
class DsdFormatException(message: String) : IOException(message)

/**
 * DSD 流描述：解码器与 Extractor 的共同输入。
 * [dataOffset]/[dataLength] 是音频数据区在文件中的位置与长度（字节）；
 * [sampleCountPerChannel] 是每声道 1-bit 样本数（时长 = 它 / [sampleRate]）。
 */
data class DsdStreamInfo(
    val container: DsdContainer,
    /** DSD 采样率：2822400=DSD64，5644800=DSD128，11289600=DSD256，22579200=DSD512 */
    val sampleRate: Int,
    val channelCount: Int,
    /** 位序是否 LSB-first（DSF bitsPerSample=1）；解码/DoP 前需位反转成 MSB-first */
    val lsbFirst: Boolean,
    val dataOffset: Long,
    val dataLength: Long,
    val sampleCountPerChannel: Long,
    /** DSF 每声道块大小（4096）；DFF 字节交织记 1 */
    val blockSizePerChannel: Int,
    /** DSF 尾部 ID3 偏移（0/负 = 无）；DFF 恒 0（标签在块里） */
    val metadataOffset: Long = 0L,
) {
    /** DSD 代数：64/128/256/512；非标准率返回 0（界面显示原始率，不硬套代数） */
    val generation: Int
        get() = when (sampleRate) {
            2_822_400 -> 64
            5_644_800 -> 128
            11_289_600 -> 256
            22_579_200 -> 512
            else -> 0
        }

    val generationLabel: String
        get() = if (generation > 0) {
            "DSD$generation"
        } else {
            "DSD ${BitPerfectLogic.formatSampleRate(sampleRate)}"
        }

    val durationMs: Long
        get() = if (sampleRate > 0) {
            sampleCountPerChannel * 1000L / sampleRate
        } else {
            0L
        }

    /** DoP 载波率（24bit 帧，16bit DSD 载荷）：DSD 率 / 16 */
    val dopCarrierRate: Int get() = sampleRate / 16

    /** DSD→PCM 抽取比：统一落到 176.4kHz（DSD64→/16，128→/32，256→/64，512→/128） */
    val decimation: Int
        get() = (sampleRate / PCM_OUTPUT_RATE).coerceAtLeast(1)

    companion object {
        /** DSD 转 PCM 的输出采样率（88.2 的两倍，保留更多超声衰减余量给补偿滤波） */
        const val PCM_OUTPUT_RATE = 176_400
    }
}

/** 元数据尽力读取的结果；字段为空 = 文件里没有，不编造 */
data class DsdTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val year: String = "",
    val coverBytes: ByteArray? = null,
)

object DsdFormat {

    /** 文件头嗅探：只看魔数，不读全文件 */
    fun sniff(header: ByteArray): DsdContainer? = when {
        header.size >= 4 && header.asciiAt(0, 4) == "DSD " -> DsdContainer.DSF
        header.size >= 16 && header.asciiAt(0, 4) == "FRM8" &&
            header.asciiAt(12, 4) == "DSD " -> DsdContainer.DFF
        else -> null
    }

    fun isDsdExtension(nameOrUri: String): Boolean {
        val ext = nameOrUri.substringBefore('?').substringAfterLast('.', "")
            .lowercase()
        return ext == "dsf" || ext == "dff"
    }

    // ---------------------------------------------------------------- DSF

    /**
     * 解析 DSF 头。[header] 至少含前 92 字节（DSD 块 28 + fmt 块 52 +
     * data 块头 12）；[fileLength] 未知传 -1（数据长度按声明值与
     * sampleCount 取小，防声明撒谎读过界）。
     */
    fun parseDsf(header: ByteArray, fileLength: Long): DsdStreamInfo {
        if (header.size < 92 || header.asciiAt(0, 4) != "DSD ") {
            throw DsdFormatException("DSF 文件头不完整或已损坏")
        }
        val metadataOffset = header.u64Le(20)
        if (header.asciiAt(28, 4) != "fmt ") {
            throw DsdFormatException("DSF 缺少 fmt 块，文件可能已损坏")
        }
        val fmtSize = header.u64Le(32)
        if (fmtSize < 52L) throw DsdFormatException("DSF fmt 块长度异常（$fmtSize）")
        val formatId = header.u32Le(44)
        if (formatId != 0L) {
            throw DsdFormatException("DSF formatId=$formatId 不是原始 DSD，不支持")
        }
        val channelCount = header.u32Le(52).toInt()
        val sampleRate = header.u32Le(56).toInt()
        val bitsPerSample = header.u32Le(60).toInt()
        val sampleCount = header.u64Le(64)
        val blockSize = header.u32Le(72).toInt()
        validateStream(sampleRate, channelCount)
        if (bitsPerSample != 1 && bitsPerSample != 8) {
            throw DsdFormatException("DSF bitsPerSample=$bitsPerSample 不认识（应为 1 或 8）")
        }
        if (blockSize <= 0 || blockSize % 8 != 0) {
            throw DsdFormatException("DSF 每声道块大小异常（$blockSize）")
        }
        val dataHeaderOffset = 28L + fmtSize
        if (header.size < dataHeaderOffset + 12 ||
            header.asciiAt(dataHeaderOffset.toInt(), 4) != "data"
        ) {
            throw DsdFormatException("DSF 缺少 data 块，文件可能已损坏")
        }
        val declaredDataBytes = header.u64Le(dataHeaderOffset.toInt() + 4) - 12L
        val dataOffset = dataHeaderOffset + 12L
        // 数据区按块组填充：不能按 sampleCount 直接截断字节数，
        // 否则尾组右声道块会被切掉。取「装下全部样本所需块组」的
        // 完整长度，再与声明长度/文件剩余取小；真样本数另行封顶。
        val bytesPerChannel = sampleCount / 8L
        val groupsNeeded = (bytesPerChannel + blockSize - 1L) / blockSize
        val paddedLength = groupsNeeded * blockSize * channelCount
        var dataLength = minOf(declaredDataBytes, paddedLength)
        if (fileLength > dataOffset) {
            dataLength = minOf(dataLength, fileLength - dataOffset)
        }
        if (dataLength <= 0L) throw DsdFormatException("DSF 音频数据为空或已损坏")
        // 实际可播样本数按数据长度回算（声明 sampleCount 可能大于真数据）
        val playableSamples = dataLength * 8L / channelCount
        return DsdStreamInfo(
            container = DsdContainer.DSF,
            sampleRate = sampleRate,
            channelCount = channelCount,
            lsbFirst = bitsPerSample == 1,
            dataOffset = dataOffset,
            dataLength = dataLength,
            sampleCountPerChannel = minOf(sampleCount, playableSamples),
            blockSizePerChannel = blockSize,
            metadataOffset = metadataOffset,
        )
    }

    // ---------------------------------------------------------------- DFF

    /**
     * 解析 DFF 头。[readAt] 按 (偏移, 长度) 读字节（读不到返回短数组），
     * 因为块表可能散布、数据块巨大，只能跳读块头。
     * 返回流描述 + 顺带收集的标签（DIIN/ID3 块可能在数据块之后，
     * 这里只走块表不读数据区，代价是几次小读）。
     */
    fun parseDff(
        fileLength: Long,
        // Extractor 的 peek 跳读会把跳过的字节读进缓冲：数据块之后
        // 不再走表（标签在数据后时放弃，播放不需要标签）。
        // 随机访问通道（probe）传 false，标签照读。
        stopAfterData: Boolean = false,
        readAt: (offset: Long, length: Int) -> ByteArray,
    ): Pair<DsdStreamInfo, DsdTags> {
        val head = readAt(0L, 16)
        if (head.size < 16 || head.asciiAt(0, 4) != "FRM8" ||
            head.asciiAt(12, 4) != "DSD "
        ) {
            throw DsdFormatException("DFF 文件头不完整或已损坏")
        }
        var sampleRate = 0
        var channelCount = 0
        var compression: String? = null
        var dataOffset = -1L
        var dataLength = 0L
        var tags = DsdTags()

        // FRM8 头 16 字节：id(4)+u64 size(8)+formType(4)，子块从 16 起
        var pos = 16L
        var guard = 0
        val limit = if (fileLength > 0) fileLength else Long.MAX_VALUE
        while (pos + 12 <= limit && guard++ < MAX_CHUNKS) {
            val chunkHead = readAt(pos, 12)
            if (chunkHead.size < 12) break
            val id = chunkHead.asciiAt(0, 4)
            val size = chunkHead.u64Be(4)
            if (size < 0L) throw DsdFormatException("DFF 块 $id 长度异常")
            val payload = pos + 12L
            when (id) {
                "PROP" -> {
                    val prop = readAt(payload, minOf(size, MAX_PROP_BYTES).toInt())
                    if (prop.size >= 4 && prop.asciiAt(0, 4) == "SND ") {
                        val parsed = parseDffProp(prop)
                        sampleRate = parsed.first
                        channelCount = parsed.second
                        compression = parsed.third
                    }
                }
                "DSD " -> {
                    dataOffset = payload
                    dataLength = size
                    if (stopAfterData && sampleRate > 0 && channelCount > 0) {
                        break
                    }
                }
                "DST " -> throw DsdFormatException(
                    "这是 DST 压缩的 DFF（SACD 母带格式），本 App 只支持原始 DSD 的 DFF/DSF",
                )
                "DIIN" -> {
                    val diin = readAt(payload, minOf(size, MAX_TAG_BYTES).toInt())
                    tags = mergeTags(tags, parseDiin(diin))
                }
                "ID3 " -> {
                    val id3 = readAt(payload, minOf(size, MAX_TAG_BYTES).toInt())
                    tags = mergeTags(tags, parseId3(id3))
                }
                else -> Unit // FVER/ABSS/LSCO/编辑标记等：跳过不猜
            }
            // IFF 奇数长度补 1 字节；数据块之后可能还有标签块，继续走表
            pos = payload + size + (size and 1L)
            if (dataOffset >= 0 && sampleRate > 0 && channelCount > 0 &&
                pos >= limit
            ) {
                break
            }
        }
        if (compression == "DST ") {
            throw DsdFormatException(
                "这是 DST 压缩的 DFF（SACD 母带格式），本 App 只支持原始 DSD 的 DFF/DSF",
            )
        }
        if (dataOffset < 0L) throw DsdFormatException("DFF 缺少 DSD 数据块，文件可能已损坏")
        validateStream(sampleRate, channelCount)
        var length = dataLength
        if (fileLength > dataOffset) length = minOf(length, fileLength - dataOffset)
        // 字节交织：长度对齐到整帧（每声道 1 字节）
        length -= length % channelCount
        if (length <= 0L) throw DsdFormatException("DFF 音频数据为空或已损坏")
        val info = DsdStreamInfo(
            container = DsdContainer.DFF,
            sampleRate = sampleRate,
            channelCount = channelCount,
            lsbFirst = false,
            dataOffset = dataOffset,
            dataLength = length,
            sampleCountPerChannel = length / channelCount * 8L,
            blockSizePerChannel = 1,
        )
        return info to tags
    }

    /** PROP/SND 子块：FS（u32 大端采样率）/CHNL（u16 声道数+声道 ID）/CMPR（压缩类型） */
    private fun parseDffProp(prop: ByteArray): Triple<Int, Int, String?> {
        var sampleRate = 0
        var channelCount = 0
        var compression: String? = null
        var pos = 4
        var guard = 0
        while (pos + 12 <= prop.size && guard++ < MAX_CHUNKS) {
            val id = prop.asciiAt(pos, 4)
            val size = prop.u64Be(pos + 4)
            if (size < 0L || pos + 12 + size > prop.size + 1) break
            val payload = pos + 12
            when (id) {
                "FS  " -> if (size >= 4L) sampleRate = prop.u32Be(payload).toInt()
                "CHNL" -> if (size >= 2L) channelCount = prop.u16Be(payload)
                "CMPR" -> if (size >= 4L) compression = prop.asciiAt(payload, 4)
                else -> Unit
            }
            pos = payload + size.toInt() + (size.toInt() and 1)
        }
        return Triple(sampleRate, channelCount, compression)
    }

    /** DIIN 原生标签：DITI=标题、DIAR=艺人，各为 u32 大端长度 + 文本 */
    private fun parseDiin(diin: ByteArray): DsdTags {
        var title = ""
        var artist = ""
        var pos = 0
        var guard = 0
        while (pos + 12 <= diin.size && guard++ < MAX_CHUNKS) {
            val id = diin.asciiAt(pos, 4)
            val size = diin.u64Be(pos + 4)
            if (size < 0L || pos + 12 + size > diin.size + 1) break
            val payload = pos + 12
            val text = if (size >= 4L) {
                val textLength = diin.u32Be(payload).toInt()
                    .coerceIn(0, (size - 4L).toInt().coerceAtLeast(0))
                String(diin, payload + 4, textLength, Charsets.UTF_8)
                    .trim('\u0000', ' ')
            } else {
                ""
            }
            when (id) {
                "DITI" -> title = text
                "DIAR" -> artist = text
                else -> Unit
            }
            pos = payload + size.toInt() + (size.toInt() and 1)
        }
        return DsdTags(title = title, artist = artist)
    }

    /**
     * ID3v2 尽力解析：复用 domain 的 [AudioTagCodec]（标题/歌手/专辑/
     * 年份/封面口径与标签编辑工具一致），读不出返回空标签不报错。
     */
    fun parseId3(bytes: ByteArray): DsdTags {
        if (bytes.size < 10 || bytes.asciiAt(0, 3) != "ID3") return DsdTags()
        val inspection = runCatching {
            AudioTagCodec.inspect(bytes, bytes.size.toLong())
        }.getOrNull() ?: return DsdTags()
        if (!inspection.writable) return DsdTags()
        return DsdTags(
            title = inspection.tags.title,
            artist = inspection.tags.artist,
            album = inspection.tags.album,
            year = inspection.tags.year,
            coverBytes = inspection.coverBytes,
        )
    }

    private fun mergeTags(base: DsdTags, extra: DsdTags): DsdTags = DsdTags(
        title = base.title.ifEmpty { extra.title },
        artist = base.artist.ifEmpty { extra.artist },
        album = base.album.ifEmpty { extra.album },
        year = base.year.ifEmpty { extra.year },
        coverBytes = base.coverBytes ?: extra.coverBytes,
    )

    private fun validateStream(sampleRate: Int, channelCount: Int) {
        if (channelCount !in 1..6) {
            throw DsdFormatException("DSD 声道数异常（$channelCount），文件可能已损坏")
        }
        // DSD 率必须是 44.1k 的 64 倍数族（64/128/256/512）且能整除到 176.4k
        if (sampleRate < 2_822_400 || sampleRate % DsdStreamInfo.PCM_OUTPUT_RATE != 0) {
            throw DsdFormatException(
                "DSD 采样率 ${sampleRate}Hz 不是标准 DSD64/128/256/512，不支持",
            )
        }
    }

    // ------------------------------------------------------------ 随机访问入口

    /**
     * 从可定位通道读流描述 + 标签（本地扫描/打开文件用）。
     * 只读头与标签区；音频数据一字节不读。
     */
    fun probe(channel: SeekableByteChannel): Pair<DsdStreamInfo, DsdTags> {
        val fileLength = runCatching { channel.size() }.getOrDefault(-1L)
        val head = readChannelAt(channel, 0L, 512)
        return when (sniff(head)) {
            DsdContainer.DSF -> {
                val info = parseDsf(head, fileLength)
                val tags = if (info.metadataOffset > 0L &&
                    (fileLength <= 0L || info.metadataOffset < fileLength)
                ) {
                    val id3 = readChannelAt(
                        channel,
                        info.metadataOffset,
                        MAX_TAG_BYTES.toInt(),
                    )
                    parseId3(id3)
                } else {
                    DsdTags()
                }
                info to tags
            }
            DsdContainer.DFF -> parseDff(fileLength) { offset, length ->
                readChannelAt(channel, offset, length)
            }
            null -> throw DsdFormatException("不是 DSF/DFF 文件（文件头对不上）")
        }
    }

    private fun readChannelAt(
        channel: SeekableByteChannel,
        offset: Long,
        length: Int,
    ): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(length)
        channel.position(offset)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) break
        }
        return buffer.array().copyOf(buffer.position())
    }

    private const val MAX_CHUNKS = 256
    private const val MAX_PROP_BYTES = 64L * 1024L
    private const val MAX_TAG_BYTES = 8L * 1024L * 1024L
}

// ------------------------------------------------------------ 字节小工具（文件内）

internal fun ByteArray.asciiAt(offset: Int, length: Int): String {
    if (offset < 0 || offset + length > size) return ""
    return String(this, offset, length, Charsets.US_ASCII)
}

internal fun ByteArray.u32Le(offset: Int): Long =
    (this[offset].toLong() and 0xFF) or
        ((this[offset + 1].toLong() and 0xFF) shl 8) or
        ((this[offset + 2].toLong() and 0xFF) shl 16) or
        ((this[offset + 3].toLong() and 0xFF) shl 24)

internal fun ByteArray.u64Le(offset: Int): Long =
    u32Le(offset) or (u32Le(offset + 4) shl 32)

internal fun ByteArray.u16Be(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)

internal fun ByteArray.u32Be(offset: Int): Long =
    ((this[offset].toLong() and 0xFF) shl 24) or
        ((this[offset + 1].toLong() and 0xFF) shl 16) or
        ((this[offset + 2].toLong() and 0xFF) shl 8) or
        (this[offset + 3].toLong() and 0xFF)

internal fun ByteArray.u64Be(offset: Int): Long =
    (u32Be(offset) shl 32) or u32Be(offset + 4)
