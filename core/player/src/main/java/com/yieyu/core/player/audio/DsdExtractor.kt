package com.yieyu.core.player.audio

import com.yieyu.core.domain.util.asBit

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.EOFException

/** DSD 的 Media3 Extractor：DSF/DFF → 176.4kHz PCM16默认或 DoP
 * 24bit 载波帧仅当 [dopDecider] 确认直通+DAC 能力都满足时。 */
class DsdExtractor(
    private val dopDecider: (DsdStreamInfo) -> Boolean,
) : Extractor {

    private var output: ExtractorOutput? = null
    private var track: TrackOutput? = null

    private var info: DsdStreamInfo? = null
    private var dopMode = false
    private var decoder: DsdPcmDecoder? = null
    private var packer: DopPacker? = null
    private var outputChannels = 2

    /** 数据区还剩多少字节没读（seek 时按目标位置重算） */
    private var dataRemaining = 0L

    /** 当前样本时间基准：seek 落点时间 + 已产出帧数换算，避免逐块累加漂移 */
    private var baseTimeUs = 0L
    private var framesEmitted = 0L

    /** DSF seek 后首个块组内每声道要跳过的字节（块内定位） */
    private var skipInBlock = 0

    /** 每声道还剩多少有效 DSD 字节（DSF 尾块填充不算，防把填充当音频播） */
    private var remainingBytesPerChannel = 0L

    /** 头还没解析时收到的 seek（period 可能先 seek 后 read） */
    private var pendingSeekTimeUs: Long? = null

    private var emittedAnySample = false
    private var flushedTail = false

    // 复用缓冲：读入块、每声道切片、PCM 输出字节
    private var readBuffer = ByteArray(0)
    private var channelBuffers: Array<ByteArray> = emptyArray()
    private var pcmBytes = ByteArray(0)

    /** 交给 TrackOutput 的复用包装（Media3 1.4 的 sampleData 只收 ParsableByteArray） */
    private val sampleData = ParsableByteArray()

    override fun sniff(input: ExtractorInput): Boolean {
        // DFF 的 formType 在偏移 12..16，嗅探至少要读满 16 字节
        val header = ByteArray(16)
        val ok = try {
            input.peekFully(header, 0, header.size)
            DsdFormat.sniff(header) != null
        } catch (_: EOFException) {
            false
        } finally {
            runCatching { input.resetPeekPosition() }
        }
        return ok
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
        track = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
    }

    override fun seek(position: Long, timeUs: Long) {
        info?.let { applySeek(it, timeUs) }
            ?: run { pendingSeekTimeUs = timeUs }
    }

    override fun release() = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val stream = info ?: return parseHeader(input, seekPosition)
        return dataRemaining.takeIf { it > 0L }?.let {
            when (stream.container) {
                DsdContainer.DSF -> readDsfGroup(input, stream)
                DsdContainer.DFF -> readDffChunk(input, stream)
            }
        } ?: finishStream()
    }

    // ------------------------------------------------------------ 头解析

    private fun parseHeader(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        val fileLength = input.length
        val header = peekBytes(input, 0L, HEADER_PEEK_BYTES)
        val container = DsdFormat.sniff(header)
            ?: throw DsdFormatException("不是 DSF/DFF 文件（文件头对不上）")
        val parsed = when (container) {
            DsdContainer.DSF -> DsdFormat.parseDsf(header, fileLength)
            DsdContainer.DFF -> DsdFormat.parseDff(
                fileLength,
                stopAfterData = true,
            ) { offset, length ->
                peekBytes(input, offset, length)
            }.first
        }
        info = parsed
        dopMode = dopDecider(parsed)
        outputChannels = minOf(2, parsed.channelCount)
        dopMode.takeIf { it }?.let {
            packer = DopPacker(outputChannels)
            decoder = null
        } ?: run {
            decoder = DsdPcmDecoder(parsed, outputChannels)
            packer = null
        }
        val format = Format.Builder()
            .setId("dsd")
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(outputChannels)
            .setSampleRate(
                listOf(
                    DsdStreamInfo.PCM_OUTPUT_RATE, parsed.dopCarrierRate,
                )[dopMode.asBit()],
            )
            .setPcmEncoding(
                listOf(
                    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT,
                )[dopMode.asBit()],
            )
            .setAverageBitrate(
                listOf(
                    DsdStreamInfo.PCM_OUTPUT_RATE * 16 * outputChannels,
                    parsed.dopCarrierRate * 24 * outputChannels,
                )[dopMode.asBit()],
            )
            .build()
        track?.format(format)
        output?.seekMap(DsdSeekMap(parsed, dopMode))
        val startTimeUs = pendingSeekTimeUs ?: 0L
        pendingSeekTimeUs = null
        val target = applySeek(parsed, startTimeUs)
        target.takeUnless { it == input.position }?.let {
            seekPosition.position = it
            return Extractor.RESULT_SEEK
        }
        return Extractor.RESULT_CONTINUE
    }

    /** peek 任意偏移（读不到返回短数组）；peek 位置用完复位，不影响正式读 */
    private fun peekBytes(
        input: ExtractorInput,
        offset: Long,
        length: Int,
    ): ByteArray {
        val buffer = ByteArray(length)
        var read = 0
        try {
            input.resetPeekPosition()
            offset.takeIf { it > 0L }?.let { start ->
                // advancePeekPosition 只接受 Int，分段推进
                var remaining = start
                while (remaining > 0L) {
                    val step = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
                    input.advancePeekPosition(step)
                    remaining -= step
                }
            }
            generateSequence {
                (length - read).takeIf { it > 0 }
                    ?.let { input.peek(buffer, read, it) }
                    ?.takeIf { it >= 0 }
            }.forEach { read += it }
        } catch (_: EOFException) {
            // 读到文件尾：返回已读部分，解析层按短数据报错
        } finally {
            runCatching { input.resetPeekPosition() }
        }
        return buffer.takeIf { read == length } ?: buffer.copyOf(read)
    }

    // ------------------------------------------------------------ seek 映射

    /** 时间 → 文件位置 + 流状态。返回目标文件位置（调用方决定是否需要 RESULT_SEEK 让
     * period 重开数据源）。 */
    private fun applySeek(stream: DsdStreamInfo, timeUs: Long): Long {
        val alignBytes = listOf(stream.decimation / 8, 2)[dopMode.asBit()]
        val maxBytesPerChannel = stream.sampleCountPerChannel / 8L
        var bytesPerChannel = (timeUs.coerceAtLeast(0L) * stream.sampleRate /
            1_000_000L) / 8L
        bytesPerChannel = bytesPerChannel / alignBytes * alignBytes
        bytesPerChannel = bytesPerChannel.coerceIn(0L, maxBytesPerChannel)
        val target: Long
        when (stream.container) {
            DsdContainer.DSF -> {
                val block = stream.blockSizePerChannel.toLong()
                val group = bytesPerChannel / block
                skipInBlock = (bytesPerChannel % block).toInt()
                target = stream.dataOffset + group * block * stream.channelCount
                dataRemaining = stream.dataLength -
                    group * block * stream.channelCount
            }
            DsdContainer.DFF -> {
                skipInBlock = 0
                target = stream.dataOffset + bytesPerChannel * stream.channelCount
                dataRemaining = stream.dataLength -
                    bytesPerChannel * stream.channelCount
            }
        }
        remainingBytesPerChannel = maxBytesPerChannel - bytesPerChannel
        baseTimeUs = bytesPerChannel * 8L * 1_000_000L / stream.sampleRate
        framesEmitted = 0L
        flushedTail = false
        decoder?.reset()
        packer?.reset()
        return target
    }

    // ------------------------------------------------------------ 数据读取

    private fun readDsfGroup(input: ExtractorInput, stream: DsdStreamInfo): Int {
        val block = stream.blockSizePerChannel
        val groupBytes = block * stream.channelCount
        val toRead = minOf(groupBytes.toLong(), dataRemaining).toInt()
        ensureBuffers(groupBytes, block)
        val read = readFullyCounted(input, readBuffer, toRead)
            .takeIf { it > 0 } ?: return truncatedOrEnd()
        dataRemaining -= read
        // 每声道切片拷进声道缓冲（尾组可能某声道短一截，取最短者对齐）
        var sliceLength = block
        for (ch in 0 until outputChannels) {
            val start = ch * block
            val available = (read - start).coerceIn(0, block)
            available.takeIf { it > 0 }?.let {
                readBuffer.copyInto(channelBuffers[ch], 0, start, start + it)
            }
            sliceLength = minOf(sliceLength, available)
        }
        val offset = skipInBlock
        skipInBlock = 0
        // 尾块填充封顶：有效字节到 sampleCount 为止
        val length = minOf(
            (sliceLength - offset).coerceAtLeast(0).toLong(),
            remainingBytesPerChannel,
        ).toInt()
        length.takeIf { it == 0 }?.let {
            return remainingBytesPerChannel.takeIf { remaining ->
                remaining <= 0L
            }?.let { finishStream() } ?: Extractor.RESULT_CONTINUE
        }
        remainingBytesPerChannel -= length
        return emit(stream, offset, length)
    }

    private fun readDffChunk(input: ExtractorInput, stream: DsdStreamInfo): Int {
        val bytesPerChannelWanted = DFF_CHUNK_BYTES_PER_CHANNEL
        val frameBytes = stream.channelCount
        var toRead = minOf(
            (bytesPerChannelWanted * frameBytes).toLong(),
            dataRemaining,
        ).toInt()
        toRead -= toRead % frameBytes
        toRead.takeIf { it > 0 } ?: run {
            dataRemaining = 0L
            return finishStream()
        }
        ensureBuffers(toRead, bytesPerChannelWanted)
        val read = readFullyCounted(input, readBuffer, toRead)
            .takeIf { it > 0 } ?: return truncatedOrEnd()
        val aligned = read - read % frameBytes
        dataRemaining -= read
        val perChannel = (aligned / frameBytes)
            .takeIf { it > 0 } ?: return Extractor.RESULT_CONTINUE
        remainingBytesPerChannel -= perChannel
        for (ch in 0 until outputChannels) {
            val target = channelBuffers[ch]
            var src = ch
            for (i in 0 until perChannel) {
                target[i] = readBuffer[src]
                src += frameBytes
            }
        }
        return emit(stream, 0, perChannel)
    }

    /** 读满 [length] 或到文件尾，返回实际字节数（不抛 EOF） */
    private fun readFullyCounted(
        input: ExtractorInput,
        buffer: ByteArray,
        length: Int,
    ): Int {
        var read = 0
        generateSequence {
            (length - read).takeIf { it > 0 }
                ?.let { input.read(buffer, read, it) }
                ?.takeIf { it >= 0 }
        }.forEach { read += it }
        return read
    }

    private fun truncatedOrEnd(): Int {
        dataRemaining = 0L
        emittedAnySample.takeIf { it }
            ?: throw DsdFormatException("DSD 文件数据截断：一帧音频都读不出来")
        return finishStream()
    }

    /** 声道切片 → PCM/DoP 样本 → TrackOutput */
    private fun emit(stream: DsdStreamInfo, offset: Int, length: Int): Int {
        stream.takeIf { it.lsbFirst }?.let {
            for (ch in 0 until outputChannels) {
                DsdBits.reverseInPlace(channelBuffers[ch], offset, length)
            }
        }
        val trackOutput = track ?: return Extractor.RESULT_CONTINUE
        dopMode.takeIf { it }?.let {
            val dop = packer ?: return Extractor.RESULT_CONTINUE
            val byteCount = dop.process(channelBuffers, offset, length)
                .takeIf { it > 0 } ?: return Extractor.RESULT_CONTINUE
            val frames = byteCount / (outputChannels * 3)
            writeSample(trackOutput, dop.output, byteCount, frames, stream)
        } ?: run {
            val pcm = decoder ?: return Extractor.RESULT_CONTINUE
            val frames = pcm.process(channelBuffers, offset, length)
                .takeIf { it > 0 } ?: return Extractor.RESULT_CONTINUE
            val byteCount = frames * outputChannels * 2
            ensurePcmBuffer(byteCount)
            val shorts = pcm.output
            // PCM16 小端序手动打包（与原 ByteBuffer LITTLE_ENDIAN 一致）
            for (i in 0 until frames * outputChannels) {
                val value = shorts[i].toInt()
                pcmBytes[i * 2] = (value and 0xFF).toByte()
                pcmBytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
            writeSample(trackOutput, pcmBytes, byteCount, frames, stream)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun writeSample(
        trackOutput: TrackOutput,
        bytes: ByteArray,
        byteCount: Int,
        frames: Int,
        stream: DsdStreamInfo,
    ) {
        val rate = listOf(
            DsdStreamInfo.PCM_OUTPUT_RATE, stream.dopCarrierRate,
        )[dopMode.asBit()]
        val timeUs = baseTimeUs + framesEmitted * 1_000_000L / rate
        sampleData.reset(bytes, byteCount)
        trackOutput.sampleData(sampleData, byteCount)
        trackOutput.sampleMetadata(
            timeUs,
            C.BUFFER_FLAG_KEY_FRAME,
            byteCount,
            0,
            null,
        )
        framesEmitted += frames
        emittedAnySample = true
    }

    private fun finishStream(): Int {
        val dop = packer.takeIf { dopMode && !flushedTail }
        flushedTail = flushedTail || dopMode
        dop?.let { packer ->
            track?.let { trackOutput ->
                info?.let { stream ->
                    packer.flush().takeIf { it > 0 }?.let { byteCount ->
                        writeSample(
                            trackOutput,
                            packer.output,
                            byteCount,
                            byteCount / (outputChannels * 3),
                            stream,
                        )
                        return Extractor.RESULT_CONTINUE
                    }
                }
            }
        }
        return Extractor.RESULT_END_OF_INPUT
    }

    private fun ensureBuffers(readSize: Int, channelSize: Int) {
        readBuffer = readBuffer.takeIf { it.size >= readSize }
            ?: ByteArray(readSize)
        channelBuffers = channelBuffers.takeIf { buffers ->
            buffers.size >= outputChannels &&
                buffers.none { it.size < channelSize }
        } ?: Array(outputChannels) { ByteArray(channelSize) }
    }

    private fun ensurePcmBuffer(byteCount: Int) {
        pcmBytes = pcmBytes.takeIf { it.size >= byteCount }
            ?: ByteArray(byteCount)
    }

    private companion object {
        const val HEADER_PEEK_BYTES = 512
        const val DFF_CHUNK_BYTES_PER_CHANNEL = 4096
    }
}

/** DSD SeekMap：时间↔字节位置线性映射（恒定码率，精确可 seek） */
private class DsdSeekMap(
    private val info: DsdStreamInfo,
    private val dopMode: Boolean,
) : SeekMap {

    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = info.durationMs * 1000L

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val clamped = timeUs.coerceIn(0L, durationUs)
        val alignBytes = listOf(info.decimation / 8, 2)[dopMode.asBit()]
        var bytesPerChannel = (clamped * info.sampleRate / 1_000_000L) / 8L
        bytesPerChannel = bytesPerChannel / alignBytes * alignBytes
        val position = when (info.container) {
            DsdContainer.DSF -> {
                val block = info.blockSizePerChannel.toLong()
                info.dataOffset + (bytesPerChannel / block) * block *
                    info.channelCount
            }
            DsdContainer.DFF ->
                info.dataOffset + bytesPerChannel * info.channelCount
        }
        return SeekMap.SeekPoints(SeekPoint(clamped, position))
    }
}

/** Extractor 工厂：DSD 排在系统默认 Extractor 之前（sniff 只认 DSF/DFF 魔数，
 * 不会抢别的格式），其余格式原样走 Media3 默认链。 */
class DsdExtractorsFactory(
    private val dopDecider: (DsdStreamInfo) -> Boolean,
) : ExtractorsFactory {

    private val defaults = DefaultExtractorsFactory()

    override fun createExtractors(): Array<Extractor> =
        createExtractors(Uri.EMPTY, emptyMap())

    override fun createExtractors(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> =
        arrayOf<Extractor>(DsdExtractor(dopDecider)) +
            defaults.createExtractors(uri, responseHeaders)
}
