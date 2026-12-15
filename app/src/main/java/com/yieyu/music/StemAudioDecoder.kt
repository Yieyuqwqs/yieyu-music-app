package com.yieyu.music

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.yieyu.core.domain.model.StemSeparation
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 本机音频文件整曲解码成交织 float PCM（AI 分轨输入）：MediaExtractor +
 * MediaCodec，同转码/倒放先例。内存有界：按元数据时长预分配、
 * 帧数硬顶 [StemSeparation.maxFrames]，超限如实报错不 OOM。
 * 多于双声道只取前两声道；解码输出只认 PCM16/float，其余如实失败。
 */
object StemAudioDecoder {

    data class Decoded(
        val interleaved: FloatArray,
        val channels: Int,
        val sampleRate: Int,
        val durationMs: Long,
    )

    /** 阻塞式长任务，调用方放 IO 线程；协程取消在解码循环里感知。 */
    suspend fun decode(
        context: Context,
        uri: Uri,
        onProgress: (Float) -> Unit = {},
    ): Decoded {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val (trackIndex, format) = audioTrack(extractor)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("读不出这个文件的音频格式，分离不了")
            val sampleRate = runCatching {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }.getOrDefault(0)
            val sourceChannels = runCatching {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }.getOrDefault(0)
            val specProblem = when {
                sampleRate <= 0 -> "源文件采样率异常（${sampleRate}Hz），分离不了"
                sourceChannels <= 0 -> "源文件声道数异常（$sourceChannels 声道），分离不了"
                else -> null
            }
            specProblem?.let { throw IllegalStateException(it) }
            val durationUs = runCatching {
                format.getLong(MediaFormat.KEY_DURATION)
            }.getOrDefault(0L)
            StemSeparation.durationProblem(durationUs / 1_000L)
                ?.let { throw IllegalStateException(it) }
            extractor.selectTrack(trackIndex)
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw IllegalStateException(
                    "系统解码器不支持 $mime 格式，这个文件分离不了",
                )
            }
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            return pump(
                extractor, codec, sampleRate,
                outChannels = minOf(sourceChannels, 2),
                sourceChannels = sourceChannels,
                estimatedFrames = durationUs * sampleRate / 1_000_000L,
                onProgress = onProgress,
            )
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            (e as? kotlinx.coroutines.CancellationException)?.let { throw it }
            throw IllegalStateException(
                "读取本机文件失败：${e.message ?: e.javaClass.simpleName}" +
                    "（文件可能已被移动或授权失效）",
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun audioTrack(extractor: MediaExtractor): Pair<Int, MediaFormat> =
        (0 until extractor.trackCount).asSequence()
            .map { it to extractor.getTrackFormat(it) }
            .firstOrNull { (_, format) ->
                format.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            }
            ?: throw IllegalStateException("这个文件里没有音频轨，分离不了")

    private suspend fun pump(
        extractor: MediaExtractor,
        codec: MediaCodec,
        sampleRate: Int,
        outChannels: Int,
        sourceChannels: Int,
        estimatedFrames: Long,
        onProgress: (Float) -> Unit,
    ): Decoded {
        val frameCap = StemSeparation.maxFrames(sampleRate)
        var capacityFrames = when {
            estimatedFrames > 0L ->
                minOf(frameCap, estimatedFrames + sampleRate)
            else -> minOf(frameCap, sampleRate * 60L)
        }.coerceAtLeast(1L)
        var pcm = FloatArray((capacityFrames * outChannels).toInt())
        var frames = 0L
        var inputDone = false
        var outputDone = false
        var stallRounds = 0
        var iterations = 0L
        val info = MediaCodec.BufferInfo()
        while (!outputDone) {
            (++iterations > MAX_ITERATIONS).takeIf { it }?.let { _ ->
                throw IllegalStateException("解码长时间无进展，已中止（文件可能已损坏）")
            }
            (iterations % 64L == 0L).takeIf { it }?.let { _ -> coroutineContext.ensureActive() }
            inputDone.takeUnless { it }?.let { _ ->
                val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                (inputIndex >= 0).takeIf { it }?.let { _ ->
                    val buffer = codec.getInputBuffer(inputIndex)
                    val size = buffer?.let { extractor.readSampleData(it, 0) } ?: -1
                    (size < 0).takeIf { it }?.let { _ ->
                        codec.queueInputBuffer(
                            inputIndex, 0, 0, 0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputDone = true
                    } ?: run {
                        codec.queueInputBuffer(
                            inputIndex, 0, size,
                            extractor.sampleTime.coerceAtLeast(0L), 0,
                        )
                        extractor.advance()
                    }
                }
            }
            when (val outputIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    (inputDone && ++stallRounds > 500).takeIf { it }?.let { _ ->
                        throw IllegalStateException(
                            "解码长时间无输出，已中止（文件可能已损坏）",
                        )
                    }
                }
                else -> (outputIndex >= 0).takeIf { it }?.let { _ ->
                    stallRounds = 0
                    codec.getOutputBuffer(outputIndex)
                        ?.takeIf { info.size > 0 }?.let { buffer ->
                        val encoding = runCatching {
                            codec.outputFormat
                                .getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                        val chunkFrames = framesIn(info.size, encoding, sourceChannels)
                        (frames + chunkFrames > frameCap).takeIf { it }?.let { _ ->
                            throw IllegalStateException(
                                StemSeparation.durationProblem(
                                    StemSeparation.MAX_DURATION_MS + 1,
                                ) ?: "这首歌太长，暂分离不了",
                            )
                        }
                        (frames + chunkFrames).takeIf { it > capacityFrames }
                            ?.let { needed ->
                                capacityFrames = minOf(
                                    frameCap,
                                    maxOf(capacityFrames * 2, needed),
                                )
                                pcm = pcm.copyOf((capacityFrames * outChannels).toInt())
                            }
                        append(
                            buffer, info, encoding, sourceChannels,
                            outChannels, pcm, frames,
                        )
                        frames += chunkFrames
                        estimatedFrames.takeIf { it > 0L }?.let {
                            onProgress((frames.toFloat() / it).coerceIn(0f, 1f))
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    outputDone = info.flags and
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        }
        (frames == 0L).takeIf { it }?.let { _ ->
            throw IllegalStateException("没有解出任何音频，文件可能已损坏或格式不受支持")
        }
        onProgress(1f)
        return Decoded(
            interleaved = pcm.copyOf((frames * outChannels).toInt()),
            channels = outChannels,
            sampleRate = sampleRate,
            durationMs = frames * 1_000L / sampleRate,
        )
    }

    private fun framesIn(sizeBytes: Int, encoding: Int, channels: Int): Long =
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> sizeBytes / (4L * channels)
            AudioFormat.ENCODING_PCM_16BIT -> sizeBytes / (2L * channels)
            else -> throw IllegalStateException(
                "解码输出了不支持的 PCM 编码（$encoding），分离不了这个文件",
            )
        }

    /** 解码块写入预分配数组：只取前 [outChannels] 声道，16bit/float 统一成 float。 */
    private fun append(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        encoding: Int,
        sourceChannels: Int,
        outChannels: Int,
        target: FloatArray,
        startFrame: Long,
    ) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val chunkFrames = framesIn(info.size, encoding, sourceChannels).toInt()
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = buffer.asFloatBuffer()
                for (frame in 0 until chunkFrames) {
                    for (channel in 0 until outChannels) {
                        target[((startFrame + frame) * outChannels).toInt() + channel] =
                            floats.get(frame * sourceChannels + channel)
                    }
                }
            }
            else -> {
                val shorts = buffer.asShortBuffer()
                for (frame in 0 until chunkFrames) {
                    for (channel in 0 until outChannels) {
                        target[((startFrame + frame) * outChannels).toInt() + channel] =
                            shorts.get(frame * sourceChannels + channel) / 32768f
                    }
                }
            }
        }
    }

    private const val TIMEOUT_US = 10_000L
    private const val MAX_ITERATIONS = 2_000_000L
}
