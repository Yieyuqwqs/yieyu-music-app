package com.yieyu.core.player.audio

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DSD 的 Media3 Extractor：DSF/DFF → 176.4kHz PCM16（默认）或
 * DoP 24bit 载波帧（仅当 [dopDecider] 确认直通+DAC 能力都满足时，
 * 判定在播放器层，Extractor 不自己猜硬件）。
 *
 * 流式恒定内存：每次读一个块组（DSF 4096 字节/声道，DFF 同量级），
 * 解码/打包后立刻交给 TrackOutput，缓冲全部复用，文件多大内存都不涨。
 *
 * 拖动定位：SeekMap 按时间→字节位置精确映射（DSF 落到块组起点 +
 * 块内跳过，DFF 直接字节定位），精度到一个 PCM 帧（约 5.7µs），
 * seek 后滤波历史重置，约 0.2ms 收敛。损坏文件抛
 * [DsdFormatException] 带原因，播放器走既有失败恢复（报错/跳歌），不崩。
 */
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
    private var pcmBuffer: ByteBuffer = ByteBuffer.allocate(0)

    override fun sniff(input: ExtractorInput): Boolean {
        val header = ByteArray(12)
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
        val stream = info
        if (stream == null) {
            pendingSeekTimeUs = timeUs
            return
        }
        applySeek(stream, timeUs)
    }

    override fun release() = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val stream = info ?: return parseHeader(input, seekPosition)
        if (dataRemaining <= 0L) return finishStream()
        return when (stream.container) {
            DsdContainer.DSF -> readDsfGroup(input, stream)
            DsdContainer.DFF -> readDffChunk(input, stream)
        }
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
        if (dopMode) {
            packer = DopPacker(outputChannels)
            decoder = null
        } else {
            decoder = DsdPcmDecoder(parsed, outputChannels)
            packer = null
        }
        val format = Format.Builder()
            .setId("dsd")
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(outputChannels)
            .setSampleRate(
                if (dopMode) parsed.dopCarrierRate
                else DsdStreamInfo.PCM_OUTPUT_RATE,
            )
            .setPcmEncoding(
                if (dopMode) C.ENCODING_PCM_24BIT else C.ENCODING_PCM_16BIT,
            )
            .setAverageBitrate(
                if (dopMode) {
                    parsed.dopCarrierRate * 24 * outputChannels
                } else {
                    DsdStreamInfo.PCM_OUTPUT_RATE * 16 * outputChannels
                },
            )
            .build()
        track?.format(format)
        output?.seekMap(DsdSeekMap(parsed, dopMode))
        val startTimeUs = pendingSeekTimeUs ?: 0L
        pendingSeekTimeUs = null
        val target = applySeek(parsed, startTimeUs)
        if (input.position != target) {
            seekPosition.position = target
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
            if (offset > 0L) {
                // advancePeekPosition 只接受 Int，分段推进
                var remaining = offset
                while (remaining > 0L) {
                    val step = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
                    input.advancePeekPosition(step)
                    remaining -= step
                }
            }
            while (read < length) {
                val chunk = input.peek(buffer, read, length - read)
                if (chunk < 0) break
                read += chunk
            }
        } catch (_: EOFException) {
            // 读到文件尾：返回已读部分，解析层按短数据报错
        } finally {
            runCatching { input.resetPeekPosition() }
        }
        return if (read == length) buffer else buffer.copyOf(read)
    }

    // ------------------------------------------------------------ seek 映射

    /**
     * 时间 → 文件位置 + 流状态。返回目标文件位置（调用方决定是否
     * 需要 RESULT_SEEK 让 period 重开数据源）。
     */
    private fun applySeek(stream: DsdStreamInfo, timeUs: Long): Long {
        val alignBytes = if (dopMode) 2 else stream.decimation / 8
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
        if (read <= 0) return truncatedOrEnd()
        dataRemaining -= read
        // 每声道切片拷进声道缓冲（尾组可能某声道短一截，取最短者对齐）
        var sliceLength = block
        for (ch in 0 until outputChannels) {
            val start = ch * block
            val available = (read - start).coerceIn(0, block)
            if (available > 0) {
                readBuffer.copyInto(channelBuffers[ch], 0, start, start + available)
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
        if (length == 0) {
            return if (remainingBytesPerChannel <= 0L) {
                finishStream()
            } else {
                Extractor.RESULT_CONTINUE
            }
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
        if (toRead <= 0) {
            dataRemaining = 0L
            return finishStream()
        }
        ensureBuffers(toRead, bytesPerChannelWanted)
        val read = readFullyCounted(input, readBuffer, toRead)
        if (read <= 0) return truncatedOrEnd()
        val aligned = read - read % frameBytes
        dataRemaining -= read
        val perChannel = aligned / frameBytes
        if (perChannel == 0) return Extractor.RESULT_CONTINUE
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
        while (read < length) {
            val chunk = input.read(buffer, read, length - read)
            if (chunk < 0) break
            read += chunk
        }
        return read
    }

    private fun truncatedOrEnd(): Int {
        dataRemaining = 0L
        if (!emittedAnySample) {
            throw DsdFormatException("DSD 文件数据截断：一帧音频都读不出来")
        }
        return finishStream()
    }

    /** 声道切片 → PCM/DoP 样本 → TrackOutput */
    private fun emit(stream: DsdStreamInfo, offset: Int, length: Int): Int {
        if (stream.lsbFirst) {
            for (ch in 0 until outputChannels) {
                DsdBits.reverseInPlace(channelBuffers[ch], offset, length)
            }
        }
        val trackOutput = track ?: return Extractor.RESULT_CONTINUE
        if (dopMode) {
            val dop = packer ?: return Extractor.RESULT_CONTINUE
            val byteCount = dop.process(channelBuffers, offset, length)
            if (byteCount == 0) return Extractor.RESULT_CONTINUE
            val frames = byteCount / (outputChannels * 3)
            writeSample(trackOutput, dop.output, byteCount, frames, stream)
        } else {
            val pcm = decoder ?: return Extractor.RESULT_CONTINUE
            val frames = pcm.process(channelBuffers, offset, length)
            if (frames == 0) return Extractor.RESULT_CONTINUE
            val byteCount = frames * outputChannels * 2
            ensurePcmBuffer(byteCount)
            pcmBuffer.clear()
            val shorts = pcm.output
            for (i in 0 until frames * outputChannels) {
                pcmBuffer.putShort(shorts[i])
            }
            pcmBuffer.flip()
            writeSample(trackOutput, pcmBuffer, byteCount, frames, stream)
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
        ensurePcmBuffer(byteCount)
        pcmBuffer.clear()
        pcmBuffer.put(bytes, 0, byteCount)
        pcmBuffer.flip()
        writeSample(trackOutput, pcmBuffer, byteCount, frames, stream)
    }

    private fun writeSample(
        trackOutput: TrackOutput,
        buffer: ByteBuffer,
        byteCount: Int,
        frames: Int,
        stream: DsdStreamInfo,
    ) {
        val rate = if (dopMode) {
            stream.dopCarrierRate
        } else {
            DsdStreamInfo.PCM_OUTPUT_RATE
        }
        val timeUs = baseTimeUs + framesEmitted * 1_000_000L / rate
        trackOutput.sampleData(buffer, byteCount)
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
        if (dopMode && !flushedTail) {
            flushedTail = true
            val dop = packer
            val trackOutput = track
            val stream = info
            if (dop != null && trackOutput != null && stream != null) {
                val byteCount = dop.flush()
                if (byteCount > 0) {
                    writeSample(
                        trackOutput,
                        dop.output,
                        byteCount,
                        byteCount / (outputChannels * 3),
                        stream,
                    )
                    return Extractor.RESULT_CONTINUE
                }
            }
        }
        return Extractor.RESULT_END_OF_INPUT
    }

    private fun ensureBuffers(readSize: Int, channelSize: Int) {
        if (readBuffer.size < readSize) readBuffer = ByteArray(readSize)
        if (channelBuffers.size < outputChannels ||
            channelBuffers.any { it.size < channelSize }
        ) {
            channelBuffers = Array(outputChannels) { ByteArray(channelSize) }
        }
    }

    private fun ensurePcmBuffer(byteCount: Int) {
        if (pcmBuffer.capacity() < byteCount) {
            pcmBuffer = ByteBuffer.allocate(byteCount)
                .order(ByteOrder.LITTLE_ENDIAN)
        }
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
        val alignBytes = if (dopMode) 2 else info.decimation / 8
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
        return SeekMap.SeekPoints(SeekMap.SeekPoint(clamped, position))
    }
}

/**
 * Extractor 工厂：DSD 排在系统默认 Extractor 之前（sniff 只认
 * DSF/DFF 魔数，不会抢别的格式），其余格式原样走 Media3 默认链。
 */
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
