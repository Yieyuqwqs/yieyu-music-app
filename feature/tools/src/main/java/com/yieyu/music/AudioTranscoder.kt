package com.yieyu.music

// ALLOW_MEDIASTORE：仅把用户主动剪辑的铃声写入系统铃声库（insert），
// 不查询/不扫描本地媒体库

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import com.yieyu.core.domain.util.ClipPlan
import com.yieyu.core.domain.util.ClipPlanner
import com.yieyu.core.domain.util.LinearResampler
import com.yieyu.core.domain.util.TranscodePlanner
import com.yieyu.core.domain.util.TranscodeTarget
import com.yieyu.core.domain.util.floatToPcm16
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** 本地音频文件处理引擎：铃声剪辑与格式转码共用一条流水线。 */
object AudioTranscoder {

    data class SourceInfo(
        val durationMs: Long,
        val sampleRate: Int,
        val channels: Int,
        val mime: String,
        val title: String?,
    )

    data class Outcome(
        val file: File,
        val sampleRate: Int,
        val channels: Int,
        val resampled: Boolean,
        val droppedChannels: Boolean,
        /** 实际写出的时长（按输出帧数折算） */
        val durationMs: Long,
        val bytes: Long,
    )

    /** 探测源文件：读不出返回 null（UI 如实提示选错了文件/文件损坏） */
    fun probe(context: Context, uri: Uri): SourceInfo? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val format = (0 until extractor.trackCount).asSequence()
                .map { extractor.getTrackFormat(it) }
                .firstOrNull {
                    it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
                } ?: return null
            run {
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val durationUs = runCatching {
                    format.getLong(MediaFormat.KEY_DURATION)
                }.getOrDefault(0L)
                val title = runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_TITLE,
                        )
                    } finally {
                        runCatching { retriever.release() }
                    }
                }.getOrNull()
                return SourceInfo(
                    durationMs = (durationUs / 1000L).coerceAtLeast(0L),
                    sampleRate = runCatching {
                        format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }.getOrDefault(0),
                    channels = runCatching {
                        format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }.getOrDefault(0),
                    mime = mime,
                    title = title?.takeIf { it.isNotBlank() },
                )
            }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** 执行转码/剪辑。阻塞式长任务，调用方放 IO 线程；协程取消会在解码循环里被感知并中止（半成品文件由调用方删
     * ）。 */
    suspend fun transcode(
        context: Context,
        input: Uri,
        output: File,
        target: TranscodeTarget,
        aacBitrateBps: Int,
        clip: ClipPlan?,
        onProgress: (Float) -> Unit,
    ): Outcome {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var wavFile: RandomAccessFile? = null
        try {
            extractor.setDataSource(context, input, null)
            val (trackIndex, sourceFormat) = (0 until extractor.trackCount)
                .asSequence()
                .map { it to extractor.getTrackFormat(it) }
                .firstOrNull { (_, format) ->
                    format.getString(MediaFormat.KEY_MIME).orEmpty()
                        .startsWith("audio/")
                }
                ?: throw IllegalStateException("这个文件里没有音频轨，可能不是音频文件")
            val sourceMime = sourceFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("读不出这个文件的音频格式")
            val sourceRate = runCatching {
                sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }.getOrDefault(0)
            val sourceChannels = runCatching {
                sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }.getOrDefault(0)
            val spec = TranscodePlanner.outputSpec(target, sourceRate, sourceChannels)
                ?: throw IllegalStateException(
                    "源文件采样率/声道数异常（${sourceRate}Hz/${sourceChannels}声道），无法转码",
                )
            val sourceDurationUs = runCatching {
                sourceFormat.getLong(MediaFormat.KEY_DURATION)
            }.getOrDefault(0L)
            extractor.selectTrack(trackIndex)
            clip?.takeIf { it.startMs > 0L }?.let {
                extractor.seekTo(it.startMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val dec = try {
                MediaCodec.createDecoderByType(sourceMime)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "系统解码器不支持 $sourceMime 格式，这个文件转不了",
                )
            }
            decoder = dec
            dec.configure(sourceFormat, null, null, 0)
            dec.start()

            // 输出端：AAC 编码器+Muxer，或 WAV 直写
            val sink: PcmSink = when (target) {
                TranscodeTarget.M4A_AAC -> {
                    val encFormat = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC,
                        spec.sampleRate,
                        spec.channels,
                    ).apply {
                        setInteger(
                            MediaFormat.KEY_AAC_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                        )
                        setInteger(
                            MediaFormat.KEY_BIT_RATE,
                            TranscodePlanner.clampAacBitrate(aacBitrateBps),
                        )
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    }
                    val enc = try {
                        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    } catch (e: Exception) {
                        throw IllegalStateException("系统 AAC 编码器不可用，无法输出 M4A")
                    }
                    encoder = enc
                    enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    enc.start()
                    val mux = MediaMuxer(
                        output.absolutePath,
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                    )
                    muxer = mux
                    AacSink(enc, mux, spec.sampleRate, spec.channels)
                }
                TranscodeTarget.WAV_PCM16 -> {
                    val raf = RandomAccessFile(output, "rw")
                    wavFile = raf
                    raf.setLength(0L)
                    raf.write(
                        TranscodePlanner.wavHeader(spec.sampleRate, spec.channels, 0L),
                    )
                    WavSink(raf, spec.sampleRate, spec.channels)
                }
            }

            val clipStartUs = (clip?.startMs ?: 0L) * 1000L
            val clipEndUs = clip?.let { it.endMs * 1000L } ?: Long.MAX_VALUE
            val totalUs = when {
                clip != null -> clip.durationMs * 1000L
                sourceDurationUs > 0L -> sourceDurationUs
                else -> 0L
            }
            val clipTotalFrames = clip?.takeIf { sourceRate > 0 }
                ?.let { ClipPlanner.msToFrames(it.durationMs, sourceRate) } ?: 0L

            var actualRate = sourceRate
            var actualChannels = sourceChannels
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var resampler: LinearResampler? = null
            var keptFrames = 0L
            var lastProgress = -1f

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var iterations = 0L
            var stallRounds = 0
            while (!outputDone) {
                (++iterations > MAX_ITERATIONS).takeIf { it }?.let { _ ->
                    throw IllegalStateException("解码长时间无进展，已中止（文件可能已损坏）")
                }
                (iterations % 64L == 0L).takeIf { it }?.let { _ -> coroutineContext.ensureActive() }

                inputDone.takeUnless { it }?.let { _ ->
                    val inputIndex = dec.dequeueInputBuffer(TIMEOUT_US)
                    (inputIndex >= 0).takeIf { it }?.let { _ ->
                        val buffer = dec.getInputBuffer(inputIndex)
                        val size = buffer?.let { extractor.readSampleData(it, 0) } ?: -1
                        val sampleTimeUs = extractor.sampleTime
                        when {
                            size < 0 || sampleTimeUs > clipEndUs -> {
                                dec.queueInputBuffer(
                                    inputIndex, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            }
                            else -> {
                                dec.queueInputBuffer(
                                    inputIndex, 0, size, sampleTimeUs, 0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputIndex = dec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = dec.outputFormat
                        actualRate = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }.getOrDefault(actualRate)
                        actualChannels = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }.getOrDefault(actualChannels).coerceAtLeast(1)
                        pcmEncoding = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                        (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                            pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT).takeIf { it }?.let { _ ->
                            throw IllegalStateException(
                                "解码输出了不支持的 PCM 编码（$pcmEncoding），无法转码",
                            )
                        }
                        resampler = LinearResampler(
                            sourceRate = actualRate,
                            targetRate = spec.sampleRate,
                            channels = spec.channels,
                        )
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        sink.drain()
                        // 输入已喂完却长时间不出数据 = 解码器卡死，
                        // 别让用户对着进度条无限等（约 5 秒无输出判失败）
                        (inputDone && ++stallRounds > 500).takeIf { it }?.let { _ ->
                            throw IllegalStateException(
                                "解码长时间无输出，已中止（文件可能已损坏）",
                            )
                        }
                    }
                    else -> (outputIndex >= 0).takeIf { it }?.let { _ ->
                        stallRounds = 0
                        dec.getOutputBuffer(outputIndex)
                            ?.takeIf { info.size > 0 && actualRate > 0 }
                            ?.let { buffer ->
                            val pcm = decodeToFloat(
                                buffer, info, actualChannels, pcmEncoding,
                            )
                            val framesInBuffer = actualChannels
                                .takeIf { it > 0 }
                                ?.let { pcm.size / it } ?: 0
                            // 剪辑窗口裁剪：按帧时间戳判定，不靠 seek 精度
                            var firstFrame = 0
                            var frameCount = framesInBuffer
                            clip?.let { clip ->
                                val frameUs = 1_000_000.0 / actualRate
                                val bufferStartUs = info.presentationTimeUs
                                val skip = ((clipStartUs - bufferStartUs) / frameUs)
                                    .toInt().coerceIn(0, framesInBuffer)
                                firstFrame = skip
                                frameCount -= skip
                                val keptStartUs = bufferStartUs +
                                    (firstFrame * frameUs).toLong()
                                (keptStartUs + frameCount * frameUs > clipEndUs).takeIf { it }?.let { _ ->
                                    val allowed = ((clipEndUs - keptStartUs) / frameUs)
                                        .toInt().coerceAtLeast(0)
                                    frameCount = minOf(frameCount, allowed)
                                }
                            }
                            (frameCount > 0).takeIf { it }?.let { _ ->
                                val mapped = mapChannelsAndGain(
                                    pcm = pcm,
                                    firstFrame = firstFrame,
                                    frameCount = frameCount,
                                    sourceChannels = actualChannels,
                                    targetChannels = spec.channels,
                                    clip = clip,
                                    keptFramesBefore = keptFrames,
                                    clipTotalFrames = clipTotalFrames,
                                    sampleRate = actualRate,
                                )
                                keptFrames += frameCount
                                val activeResampler = resampler ?: LinearResampler(
                                    sourceRate = actualRate,
                                    targetRate = spec.sampleRate,
                                    channels = spec.channels,
                                ).also { resampler = it }
                                val resampled = activeResampler.process(
                                    mapped, frameCount,
                                )
                                resampled.takeIf { it.isNotEmpty() }?.let(sink::write)
                            }
                            totalUs.takeIf { it > 0L }?.let { total ->
                                val doneUs = (info.presentationTimeUs - clipStartUs)
                                    .coerceAtLeast(0L)
                                val progress = (doneUs.toFloat() / total)
                                    .coerceIn(0f, 1f)
                                progress.takeIf { it - lastProgress >= 0.01f }?.let {
                                    lastProgress = it
                                    onProgress(it)
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outputIndex, false)
                        sink.drain()
                        outputDone = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            }

            (keptFrames == 0L).takeIf { it }?.let { _ ->
                throw IllegalStateException(
                    clip?.let { "选的片段里没有解出音频（起点可能超出了文件时长）" }
                        ?: "没有解出任何音频，文件可能已损坏或格式不受支持",
                )
            }
            val writtenFrames = sink.finish()
            onProgress(1f)
            return Outcome(
                file = output,
                sampleRate = spec.sampleRate,
                channels = spec.channels,
                resampled = spec.resample,
                droppedChannels = spec.droppedChannels,
                durationMs = spec.sampleRate.takeIf { it > 0 }
                    ?.let { writtenFrames * 1000L / it } ?: 0L,
                bytes = output.length(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(
                "处理失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { wavFile?.close() }
            runCatching { extractor.release() }
        }
    }

    /** 解码输出块 → 交织 float PCM（-1..1） */
    private fun decodeToFloat(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int,
    ): FloatArray {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = buffer.asFloatBuffer()
                FloatArray(floats.remaining()) { floats.get(it) }
            }
            else -> {
                val shorts = buffer.asShortBuffer()
                FloatArray(shorts.remaining()) { shorts.get(it) / 32768f }
            }
        }
    }

    /** 声道映射 + 剪辑增益，一次遍历完成（不产生中间数组）：目标 1 声道 = 源前两声道平均；
     * 目标 2 声道 = 源 L/R（单声道复制）；源多于 2 声道时只取 L/R（结果里 droppedChannels 会如实标注）。 */
    private fun mapChannelsAndGain(
        pcm: FloatArray,
        firstFrame: Int,
        frameCount: Int,
        sourceChannels: Int,
        targetChannels: Int,
        clip: ClipPlan?,
        keptFramesBefore: Long,
        clipTotalFrames: Long,
        sampleRate: Int,
    ): FloatArray {
        val out = FloatArray(frameCount * targetChannels)
        for (frame in 0 until frameCount) {
            val srcBase = (firstFrame + frame) * sourceChannels
            val gain = clip?.let {
                ClipPlanner.gainAt(
                    frameIndex = keptFramesBefore + frame,
                    totalFrames = clipTotalFrames,
                    sampleRate = sampleRate,
                    fadeInMs = it.fadeInMs,
                    fadeOutMs = it.fadeOutMs,
                )
            } ?: 1f
            val left = pcm.getOrElse(srcBase) { 0f }
            val right = pcm.getOrElse(srcBase + 1) { left }
                .takeIf { sourceChannels >= 2 } ?: left
            val dstBase = frame * targetChannels
            out[dstBase] = ((left + right) * 0.5f * gain)
                .takeIf { targetChannels == 1 } ?: left * gain
            (targetChannels == 1).takeUnless { it }?.let { _ ->
                out[dstBase + 1] = right * gain
            }
        }
        return out
    }

    /** PCM 出口：AAC 编码或 WAV 直写，统一 write/drain/finish 语义 */
    private interface PcmSink {
        /** 写入一块交织 float PCM（目标采样率/声道） */
        fun write(pcm: FloatArray)

        /** 非阻塞地把已编码数据搬走（WAV 无此需要） */
        fun drain() = Unit

        /** 收尾，返回实际写出的帧数 */
        fun finish(): Long
    }

    private class WavSink(
        private val file: RandomAccessFile,
        private val sampleRate: Int,
        private val channels: Int,
    ) : PcmSink {
        private var dataBytes = 0L
        private var frames = 0L

        override fun write(pcm: FloatArray) {
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val sample = floatToPcm16(pcm[i]).toInt()
                bytes[i * 2] = sample.toByte()
                bytes[i * 2 + 1] = (sample shr 8).toByte()
            }
            TranscodePlanner.wavDataFits(dataBytes + bytes.size).takeUnless { it }?.let { _ ->
                throw IllegalStateException(
                    "WAV 输出超过 4GB 上限，已中止；请改用 M4A 或截取片段",
                )
            }
            file.write(bytes)
            dataBytes += bytes.size
            frames += pcm.size / channels
        }

        override fun finish(): Long {
            file.seek(0L)
            file.write(TranscodePlanner.wavHeader(sampleRate, channels, dataBytes))
            file.close()
            return frames
        }
    }

    private class AacSink(
        private val encoder: MediaCodec,
        private val muxer: MediaMuxer,
        private val sampleRate: Int,
        private val channels: Int,
    ) : PcmSink {
        private var muxerStarted = false
        private var trackIndex = -1
        private var framesFed = 0L
        private var framesWritten = 0L

        /** 待喂给编码器的 PCM16 字节队列（编码器输入缓冲大小不一，分块喂） */
        private val pending = ArrayDeque<ByteArray>()
        private var pendingOffset = 0
        private var pendingFrames = 0L

        override fun write(pcm: FloatArray) {
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val sample = floatToPcm16(pcm[i]).toInt()
                bytes[i * 2] = sample.toByte()
                bytes[i * 2 + 1] = (sample shr 8).toByte()
            }
            pending.addLast(bytes)
            pendingFrames += pcm.size / channels
            feedEncoder(endOfStream = false)
            drain()
        }

        override fun drain() {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val index = encoder.dequeueOutputBuffer(info, 0L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "编码器输出格式重复变化" }
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)
                        val isConfig = info.flags and
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        buffer?.takeIf { info.size > 0 && !isConfig }?.let { buffer ->
                            check(muxerStarted) { "Muxer 尚未启动就收到编码数据" }
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, buffer, info)
                        }
                        val isEos = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        encoder.releaseOutputBuffer(index, false)
                        isEos.takeIf { it }?.let { _ -> return }
                    }
                    else -> return
                }
            }
        }

        override fun finish(): Long {
            // 把队列里剩下的 PCM 全部喂完再发 EOS
            var guard = 0
            while (pending.isNotEmpty()) {
                (++guard > MAX_ITERATIONS).takeIf { it }?.let { _ ->
                    throw IllegalStateException("AAC 编码长时间无进展，已中止")
                }
                feedEncoder(endOfStream = false)
                drain()
            }
            feedEncoder(endOfStream = true)
            // 等编码器吐完 EOS
            guard = 0
            var eos = false
            while (!eos) {
                (++guard > MAX_ITERATIONS).takeIf { it }?.let { _ ->
                    throw IllegalStateException("AAC 编码收尾超时，已中止")
                }
                val info = MediaCodec.BufferInfo()
                val index = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxerStarted.takeUnless { it }?.let { _ ->
                            trackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)
                        val isConfig = info.flags and
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        buffer?.takeIf { info.size > 0 && !isConfig && muxerStarted }
                            ?.let { buffer ->
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxer.writeSampleData(trackIndex, buffer, info)
                            }
                        val isEos = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        encoder.releaseOutputBuffer(index, false)
                        eos = isEos
                    }
                }
            }
            muxerStarted.takeUnless { it }?.let { _ ->
                throw IllegalStateException("AAC 编码器没有产出任何数据")
            }
            muxer.stop()
            framesWritten = framesFed
            return framesWritten
        }

        /** 尽量把 pending 喂给编码器；[endOfStream] 时在队列空后发 EOS */
        private fun feedEncoder(endOfStream: Boolean) {
            var eosWaits = 0
            while (true) {
                pending.firstOrNull()?.let { head ->
                    val index = encoder.dequeueInputBuffer(0L)
                    (index < 0).takeIf { it }?.let { _ -> return }
                    val buffer = encoder.getInputBuffer(index) ?: run {
                        encoder.queueInputBuffer(index, 0, 0, 0L, 0)
                        return
                    }
                    buffer.clear()
                    val frameBytes = channels * 2
                    val capacityFrames = buffer.capacity() / frameBytes
                    val availableFrames = (head.size - pendingOffset) / frameBytes
                    val frames = minOf(capacityFrames, availableFrames)
                    (frames <= 0).takeIf { it }?.let { _ ->
                        // 输入缓冲小到装不下一帧：不该发生，如实失败而不是死循环
                        throw IllegalStateException("AAC 编码器输入缓冲异常")
                    }
                    val byteCount = frames * frameBytes
                    buffer.put(head, pendingOffset, byteCount)
                    val ptsUs = framesFed * 1_000_000L / sampleRate
                    encoder.queueInputBuffer(index, 0, byteCount, ptsUs, 0)
                    framesFed += frames
                    pendingOffset += byteCount
                    (pendingOffset >= head.size).takeIf { it }?.let { _ ->
                        pending.removeFirst()
                        pendingOffset = 0
                    }
                } ?: run {
                    // 队列空：非收尾直接回，收尾发 EOS（拿不到输入缓冲就 drain 后重试）
                    endOfStream.takeUnless { it }?.let { _ -> return }
                    encoder.dequeueInputBuffer(TIMEOUT_US).takeIf { it >= 0 }
                        ?.let { index ->
                            val ptsUs = framesFed * 1_000_000L / sampleRate
                            encoder.queueInputBuffer(
                                index, 0, 0, ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            return
                        } ?: run {
                            (++eosWaits > 500).takeIf { it }?.let { _ ->
                                throw IllegalStateException("AAC 编码器无响应，已中止")
                            }
                            drain()
                        }
                }
            }
        }
    }

    /**
     * 整段交织 float PCM 编码落盘 M4A（AI 分轨双轨缓存用）：分片喂编码器，
     * 待编码队列有界。阻塞式长任务，调用方放 IO 线程；取消在分片间感知，
     * 半成品文件由调用方删。
     */
    suspend fun encodePcmToM4a(
        interleaved: FloatArray,
        sampleRate: Int,
        channels: Int,
        output: File,
        aacBitrateBps: Int,
        onProgress: (Float) -> Unit = {},
    ) {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels,
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            setInteger(
                MediaFormat.KEY_BIT_RATE,
                TranscodePlanner.clampAacBitrate(aacBitrateBps),
            )
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val encoder = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        } catch (e: Exception) {
            throw IllegalStateException("系统 AAC 编码器不可用，双轨保存不了")
        }
        var muxer: MediaMuxer? = null
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val mux = MediaMuxer(
                output.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = mux
            val sink = AacSink(encoder, mux, sampleRate, channels)
            val totalFrames = interleaved.size / channels
            var doneFrames = 0
            while (doneFrames < totalFrames) {
                coroutineContext.ensureActive()
                val take = minOf(ENCODE_SLICE_FRAMES, totalFrames - doneFrames)
                sink.write(
                    interleaved.copyOfRange(
                        doneFrames * channels,
                        (doneFrames + take) * channels,
                    ),
                )
                doneFrames += take
                onProgress(doneFrames.toFloat() / totalFrames.coerceAtLeast(1))
            }
            sink.finish()
            onProgress(1f)
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    // ------------------------------------------------------------ 铃声安装

    /** 能否直接改系统默认铃声（WRITE_SETTINGS 特殊权限） */
    fun canSetDefaultRingtone(context: Context): Boolean =
        Settings.System.canWrite(context)

    /** 把剪好的 M4A 写进系统铃声库并设为默认铃声（系统路径）：MediaStore insert（IS_
     * RINGTONE）→ 拷文件 → RingtoneManager setActualDefaultRingtoneUri。 */
    fun installAsRingtone(context: Context, file: File, title: String): Uri {
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q).takeIf { it }?.let { _ ->
            throw IllegalStateException(
                "本机系统版本（API ${Build.VERSION.SDK_INT}）没有免权限写铃声库的路径；" +
                    "请先导出文件，再到系统设置里手动选它做铃声",
            )
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Audio.Media.TITLE, title)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
            put(
                MediaStore.Audio.Media.RELATIVE_PATH,
                Environment.DIRECTORY_RINGTONES,
            )
            put(MediaStore.Audio.Media.IS_RINGTONE, 1)
            put(MediaStore.Audio.Media.IS_NOTIFICATION, 0)
            put(MediaStore.Audio.Media.IS_ALARM, 0)
            put(MediaStore.Audio.Media.IS_MUSIC, 0)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values,
        ) ?: throw IllegalStateException("系统铃声库不接受写入")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("打不开铃声库的写入通道")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            (e as? IllegalStateException)?.let { throw it }
            throw IllegalStateException(
                "写入铃声库失败：${e.message ?: e.javaClass.simpleName}",
            )
        }
        canSetDefaultRingtone(context).takeUnless { it }?.let { _ ->
            throw RingtoneInstallException(
                installedUri = uri,
                message = "铃声已存入系统铃声库，但改默认铃声需要「修改系统设置」权限；" +
                    "授权后点「设为默认铃声」即可，不用重新剪辑",
            )
        }
        RingtoneManager.setActualDefaultRingtoneUri(
            context, RingtoneManager.TYPE_RINGTONE, uri,
        )
        return uri
    }

    /** 已授权后把已入库的铃声设为默认（不重复入库） */
    fun setDefaultRingtone(context: Context, uri: Uri) {
        canSetDefaultRingtone(context).takeUnless { it }?.let { _ ->
            throw IllegalStateException("还没有「修改系统设置」权限，无法改默认铃声")
        }
        RingtoneManager.setActualDefaultRingtoneUri(
            context, RingtoneManager.TYPE_RINGTONE, uri,
        )
    }

    class RingtoneInstallException(
        val installedUri: Uri,
        message: String,
    ) : IllegalStateException(message)

    private const val TIMEOUT_US = 10_000L
    private const val ENCODE_SLICE_FRAMES = 44_100

    /** 循环上限：防坏文件让编解码死循环（正常文件远达不到） */
    private const val MAX_ITERATIONS = 2_000_000L
}
