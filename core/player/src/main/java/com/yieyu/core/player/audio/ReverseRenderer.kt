package com.yieyu.core.player.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.util.RecorderAudio
import com.yieyu.core.domain.util.ReversePlaybackLogic
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

/** 倒放渲染器：本地/已下载文件整首解码 → PCM 落临时文件 →帧序翻转写成反转 WAV（filesDir/
 * reverse 缓存），当普通本地文件播。 */
class ReverseRenderer(private val context: Context) {

    data class Rendered(val song: Song, val fromCache: Boolean)

    private val cacheDir: File
        get() = File(context.filesDir, "reverse").apply { mkdirs() }

    /** 渲染 [song]（必须是本地文件 id）的倒放版。[onProgress] 0..1（解码段占 0..0.8，
     * 翻转段 0.8..1）。 */
    suspend fun render(song: Song, onProgress: (Float) -> Unit): Rendered {
        val uriString = song.localUriString()
            ?: throw IllegalStateException(
                "在线流不能直接倒放：先下载这首歌，或选本地文件（已下载的会自动用下载文件）",
            )
        val uri = Uri.parse(uriString)
        val sizeBytes = querySize(uri)
        val key = ReversePlaybackLogic.cacheKey(uriString, sizeBytes, song.durationMs)
        val output = File(cacheDir, "$key.wav")
        output.takeIf { it.isFile && it.length() > WAV_HEADER_BYTES }
            ?.let {
                onProgress(1f)
                return Rendered(reversedSong(song, it), fromCache = true)
            }
        val tempPcm = File(cacheDir, "$key.pcm.tmp")
        val tempWav = File(cacheDir, "$key.wav.tmp")
        try {
            val spec = decodeToPcm(uri, song, tempPcm, onProgress)
            reversePcmToWav(tempPcm, tempWav, spec, onProgress)
            tempWav.takeUnless { it.renameTo(output) }?.let {
                it.copyTo(output, overwrite = true)
                it.delete()
            }
            pruneCache(keep = output)
            onProgress(1f)
            return Rendered(reversedSong(song, output), fromCache = false)
        } catch (e: CancellationException) {
            tempWav.delete()
            throw e
        } catch (e: IllegalStateException) {
            tempWav.delete()
            throw e
        } catch (e: Exception) {
            tempWav.delete()
            throw IllegalStateException(
                "倒放渲染失败：${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } finally {
            tempPcm.delete()
        }
    }

    private fun reversedSong(original: Song, file: File): Song = original.copy(
        id = LOCAL_SONG_ID_PREFIX + Uri.fromFile(file).toString(),
        title = ReversePlaybackLogic.reversedTitle(original.title),
    )

    private data class PcmSpec(
        val sampleRate: Int,
        val channels: Int,
        val frames: Long,
    )

    /** 解码到临时 PCM16 文件（交织、最多双声道），返回规格 */
    private suspend fun decodeToPcm(
        uri: Uri,
        song: Song,
        tempPcm: File,
        onProgress: (Float) -> Unit,
    ): PcmSpec {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val foundTrack = (0 until extractor.trackCount).asSequence()
                .map { it to extractor.getTrackFormat(it) }
                .firstOrNull { (_, format) ->
                    format.getString(MediaFormat.KEY_MIME)
                        .orEmpty().startsWith("audio/")
                }
            val trackIndex = foundTrack?.first ?: -1
            val trackFormat = foundTrack?.second
            val format = trackFormat
                ?: throw IllegalStateException("这个文件里没有音频轨，倒放不了")
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("读不出这个文件的音频格式")
            val sourceRate = runCatching {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }.getOrDefault(0)
            val sourceChannels = runCatching {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }.getOrDefault(0)
            listOf(sourceRate, sourceChannels)
                .takeIf { values -> values.all { it > 0 } }
                ?: throw IllegalStateException(
                    "源文件采样率/声道数异常，倒放不了",
                )
            val outChannels = minOf(sourceChannels, 2)
            val durationUs = runCatching {
                format.getLong(MediaFormat.KEY_DURATION)
            }.getOrDefault(song.durationMs * 1000L)
            val estimatedFrames = durationUs.takeIf { it > 0L }
                ?.let { it * sourceRate / 1_000_000L } ?: 0L
            extractor.selectTrack(trackIndex)
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw IllegalStateException("系统解码器不支持 $mime 格式，这个文件倒放不了")
            }
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            var framesWritten = 0L
            var inputDone = false
            var outputDone = false
            val info = MediaCodec.BufferInfo()
            tempPcm.outputStream().buffered().use { sink ->
                val pcmBytes = ByteArray(DECODE_CHUNK_BYTES)
                while (!outputDone) {
                    coroutineContext.ensureActive()
                    inputDone.takeUnless { it }?.let {
                        codec.dequeueInputBuffer(TIMEOUT_US)
                            .takeIf { index -> index >= 0 }
                            ?.let { inputIndex ->
                                val sampleSize = codec
                                    .getInputBuffer(inputIndex)
                                    ?.let { extractor.readSampleData(it, 0) }
                                    ?: -1
                                sampleSize.takeIf { it < 0 }?.let {
                                    codec.queueInputBuffer(
                                        inputIndex, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputDone = true
                                } ?: run {
                                    codec.queueInputBuffer(
                                        inputIndex, 0, sampleSize,
                                        extractor.sampleTime
                                            .coerceAtLeast(0L), 0,
                                    )
                                    extractor.advance()
                                }
                            }
                    }
                    val outputIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                    when {
                        outputIndex >= 0 -> {
                            codec.getOutputBuffer(outputIndex)
                                ?.takeIf { info.size > 0 }
                                ?.let { outputBuffer ->
                                    val encoding = outputEncoding(codec)
                                    framesWritten += writePcm16(
                                        outputBuffer, info, encoding,
                                        sourceChannels, outChannels,
                                        sink, pcmBytes,
                                    )
                                    estimatedFrames.takeIf { it > 0L }
                                        ?.let { estimated ->
                                            onProgress(
                                                (framesWritten.toFloat() /
                                                    estimated)
                                                    .coerceIn(0f, 1f) *
                                                    DECODE_PROGRESS_SHARE,
                                            )
                                        }
                                }
                            codec.releaseOutputBuffer(outputIndex, false)
                            outputDone = outputDone ||
                                info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        else -> Unit
                    }
                }
            }
            framesWritten.takeIf { it > 0L }
                ?: throw IllegalStateException(
                    "解码没产出任何音频，这个文件可能已损坏",
                )
            return PcmSpec(sourceRate, outChannels, framesWritten)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun outputEncoding(codec: MediaCodec): Int = runCatching {
        codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
    }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)

    /** 解码输出块转 PCM16 写盘，返回写出的帧数。只认 16bit 与 float 两种解码输出；
     * 其它编码如实失败不猜。 */
    private fun writePcm16(
        buffer: java.nio.ByteBuffer,
        info: MediaCodec.BufferInfo,
        encoding: Int,
        sourceChannels: Int,
        outChannels: Int,
        sink: java.io.OutputStream,
        scratch: ByteArray,
    ): Long {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        return when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frameBytes = 2 * sourceChannels
                val frames = info.size / frameBytes
                if (sourceChannels == outChannels) {
                    var remaining = frames * frameBytes
                    while (remaining > 0) {
                        val take = minOf(remaining, scratch.size)
                        buffer.get(scratch, 0, take)
                        sink.write(scratch, 0, take)
                        remaining -= take
                    }
                } else {
                    val shorts = buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                    val out = ByteArray(frames * outChannels * 2)
                    var offset = 0
                    for (frame in 0 until frames) {
                        for (channel in 0 until outChannels) {
                            val sample = shorts.get(frame * sourceChannels + channel)
                            out[offset++] = sample.toByte()
                            out[offset++] = (sample.toInt() ushr 8).toByte()
                        }
                    }
                    sink.write(out)
                }
                frames.toLong()
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameBytes = 4 * sourceChannels
                val frames = info.size / frameBytes
                val floats = buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer()
                val out = ByteArray(frames * outChannels * 2)
                var offset = 0
                for (frame in 0 until frames) {
                    for (channel in 0 until outChannels) {
                        val value = floats.get(frame * sourceChannels + channel)
                        val sample = (value.coerceIn(-1f, 1f) * 32767f).toInt()
                        out[offset++] = sample.toByte()
                        out[offset++] = (sample ushr 8).toByte()
                    }
                }
                sink.write(out)
                frames.toLong()
            }
            else -> throw IllegalStateException(
                "解码输出编码 $encoding 不支持，倒放不了这个文件",
            )
        }
    }

    /** 临时 PCM 帧序翻转写 WAV：从文件尾块读、块内帧翻转，内存恒定 */
    private suspend fun reversePcmToWav(
        tempPcm: File,
        tempWav: File,
        spec: PcmSpec,
        onProgress: (Float) -> Unit,
    ) {
        val frameBytes = 2 * spec.channels
        val dataBytes = spec.frames * frameBytes
        RandomAccessFile(tempPcm, "r").use { source ->
            tempWav.outputStream().buffered().use { sink ->
                sink.write(
                    RecorderAudio.wavHeader(spec.sampleRate, spec.channels, dataBytes),
                )
                val blockFrames = REVERSE_BLOCK_FRAMES
                val block = ByteArray(blockFrames * frameBytes)
                var remainingFrames = spec.frames
                while (remainingFrames > 0L) {
                    coroutineContext.ensureActive()
                    val take = minOf(remainingFrames, blockFrames.toLong()).toInt()
                    val startFrame = remainingFrames - take
                    source.seek(startFrame * frameBytes)
                    source.readFully(block, 0, take * frameBytes)
                    // 块内帧翻转（声道顺序保持，左右不互换）
                    var head = 0
                    var tail = (take - 1) * frameBytes
                    val swap = ByteArray(frameBytes)
                    while (head < tail) {
                        System.arraycopy(block, head, swap, 0, frameBytes)
                        System.arraycopy(block, tail, block, head, frameBytes)
                        System.arraycopy(swap, 0, block, tail, frameBytes)
                        head += frameBytes
                        tail -= frameBytes
                    }
                    sink.write(block, 0, take * frameBytes)
                    remainingFrames -= take
                    val done = 1f - remainingFrames.toFloat() / spec.frames
                    onProgress(
                        DECODE_PROGRESS_SHARE +
                            done * (1f - DECODE_PROGRESS_SHARE),
                    )
                }
            }
        }
    }

    private fun querySize(uri: Uri): Long {
        uri.takeIf { it.scheme == "file" }?.let {
            return it.path?.let { path -> File(path).length() } ?: -1L
        }
        return runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.SIZE), null, null, null,
            )?.use { cursor ->
                cursor.takeIf { it.moveToFirst() }?.let {
                    it.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { index -> index >= 0 && !it.isNull(index) }
                        ?.let { index -> it.getLong(index) }
                } ?: -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    /** 缓存淘汰：最多留 [MAX_CACHE_FILES] 个 / [MAX_CACHE_BYTES]，旧的先删 */
    private fun pruneCache(keep: File) {
        val files = cacheDir.listFiles { file ->
            file.isFile && file.extension == "wav"
        }?.sortedByDescending { it.lastModified() } ?: return
        var totalBytes = 0L
        files.forEachIndexed { index, file ->
            totalBytes += file.length()
            file.takeIf {
                it != keep &&
                    (index >= MAX_CACHE_FILES || totalBytes > MAX_CACHE_BYTES)
            }?.delete()
        }
    }

    private companion object {
        const val WAV_HEADER_BYTES = 44L
        const val TIMEOUT_US = 10_000L
        const val DECODE_CHUNK_BYTES = 64 * 1024
        const val REVERSE_BLOCK_FRAMES = 16_384
        const val DECODE_PROGRESS_SHARE = 0.8f
        const val MAX_CACHE_FILES = 5
        const val MAX_CACHE_BYTES = 500L * 1024 * 1024
    }
}
