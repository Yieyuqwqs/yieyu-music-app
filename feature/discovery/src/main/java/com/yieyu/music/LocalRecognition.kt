package com.yieyu.music

import com.yieyu.core.domain.util.FingerprintCache

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.domain.util.AudioFingerprint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt
import com.yieyu.core.player.LocalSong

/** 一条可识别的本地曲目（本地扫描 + 已完成下载） */
data class RecognitionEntry(
    val key: String,
    val song: Song,
    val sourceLabel: String,
    val uri: String,
    val durationMs: Long,
    val sizeBytes: Long,
)

/** 一条识别候选：相似度与片段在原曲中的位置都如实展示 */
data class RecognitionCandidate(
    val entry: RecognitionEntry,
    val similarity: Float,
    val offsetSeconds: Float,
) {
    val recognized: Boolean
        get() = similarity >= AudioFingerprint.SNIPPET_MATCH_THRESHOLD
}

data class RecognitionOutcome(
    val candidates: List<RecognitionCandidate>,
    /** 实际参与匹配的曲目数 */
    val matchedCount: Int,
    /** 本地库总数（超过上限截断时如实报） */
    val libraryCount: Int,
    /** 解码失败/太短没能建指纹的曲目数 */
    val failedCount: Int,
)

/** 本地听歌识曲：麦克风录一段 → 本地指纹 → 与本地扫描/已下载曲目的整曲指纹做片段匹配（[
 * AudioFingerprint.matchSnippet]）。 */
@Singleton
class LocalRecognition @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
) {
    private val fingerprintCache = FingerprintCache(
        File(context.filesDir, "recognition_fingerprint_cache.bin"),
        MAX_CACHE_ENTRIES, MAX_FINGERPRINT_FRAMES,
    )

    /** 本地扫描 + 已完成下载合并成识别曲库（去重：同 uri 只留一份） */
    fun libraryEntries(localSongs: List<LocalSong>): List<RecognitionEntry> {
        val local = localSongs.distinctBy { it.uri }.map { song ->
            RecognitionEntry(
                key = "local:" + song.uri,
                song = song.toSong(),
                sourceLabel = "本地扫描",
                uri = song.uri,
                durationMs = song.durationMs,
                sizeBytes = song.sizeBytes,
            )
        }
        val seenUris = local.map { it.uri }.toMutableSet()
        val fileInfo = downloads.downloadedFiles().associateBy { it.taskId }
        val downloaded = downloads.tasks.value.asSequence()
            .filter { it.state == DownloadState.DONE }
            .mapNotNull { task ->
                fileInfo[task.id]?.takeIf { it.exists }?.let { info ->
                    info.documentUri?.takeIf { seenUris.add(it) }?.let { uri ->
                        RecognitionEntry(
                            key = "download:" + task.id,
                            // 点播走本地文件本身（离线可播），不回平台重新解析
                            song = task.song.copy(id = LOCAL_SONG_ID_PREFIX + uri),
                            sourceLabel = "下载 · " +
                                (task.actualQuality ?: task.quality).label,
                            uri = uri,
                            durationMs = task.song.durationMs,
                            sizeBytes = info.sizeBytes ?: -1L,
                        )
                    }
                }
            }
            .toList()
        return local + downloaded
    }

    /** 录音 [seconds] 秒（单声道 PCM），返回浮点样本与采样率。调用方必须已拿到 RECORD_
     * AUDIO 权限。录音太安静时 RMS 会很低，由调用方如实提示而不是拿噪声硬匹配。 */
    suspend fun record(seconds: Int, onLevel: (Float) -> Unit): Pair<FloatArray, Int>? =
        withContext(Dispatchers.IO) {
            val sampleRate = RECORD_SAMPLE_RATE
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            (minBuffer <= 0).takeIf { it }?.let { _ -> return@withContext null }
            val recorder = try {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuffer, sampleRate))
                    .build()
            } catch (_: Exception) {
                return@withContext null
            }
            try {
                (recorder.state != AudioRecord.STATE_INITIALIZED).takeIf { it }?.let { _ ->
                    return@withContext null
                }
                val totalSamples = sampleRate * seconds.coerceIn(3, 15)
                val pcm = FloatArray(totalSamples)
                val buffer = ShortArray(4096)
                var filled = 0
                recorder.startRecording()
                var read = 0
                // 读不到样本即停：break 条件吸收进 while，ensureActive 仍在每次读之前
                while (filled < totalSamples && run {
                        coroutineContext.ensureActive()
                        recorder.read(
                            buffer, 0, minOf(buffer.size, totalSamples - filled),
                        )
                    }.also { read = it } > 0
                ) {
                    var sumSquares = 0.0
                    for (i in 0 until read) {
                        val value = buffer[i] / 32768f
                        pcm[filled + i] = value
                        sumSquares += value * value
                    }
                    filled += read
                    onLevel(sqrt(sumSquares / read).toFloat())
                }
                filled.takeIf { it >= sampleRate * 3 }
                    ?.let { pcm.copyOf(it) to sampleRate }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }

    /** 把录音指纹与本地库逐首匹配。首次会逐首解码建整曲指纹缓存，[onProgress] 报 (已处理, 总数)；可取消，
     * 取消不写坏缓存。 */
    suspend fun match(
        queryFingerprint: IntArray,
        entries: List<RecognitionEntry>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): RecognitionOutcome = withContext(Dispatchers.Default) {
        val scoped = entries.take(MAX_LIBRARY)
        val fingerprints = fingerprintCache.load()
        val decoded = scoped.mapIndexed { index, entry ->
            coroutineContext.ensureActive()
            val cacheKey = entry.uri + "|" + entry.sizeBytes + "|" + entry.durationMs
            var fingerprint = fingerprints[cacheKey]
            fingerprint ?: run {
                fingerprint = withContext(Dispatchers.IO) {
                    decodeFullFingerprint(Uri.parse(entry.uri))
                }
                fingerprint?.let { fingerprint ->
                    fingerprints[cacheKey] = fingerprint
                }
            }
            onProgress(index + 1, scoped.size)
            entry to fingerprint
        }
        withContext(Dispatchers.IO) { fingerprintCache.save(fingerprints) }
        val failed = decoded.count { (_, fingerprint) ->
            fingerprint == null || fingerprint.isEmpty()
        }
        val candidates = decoded.mapNotNull { (entry, fingerprint) ->
            fingerprint?.takeIf { it.isNotEmpty() }?.let { valid ->
                AudioFingerprint.matchSnippet(queryFingerprint, valid)
                    ?.let { match ->
                        RecognitionCandidate(
                            entry = entry,
                            similarity = match.similarity,
                            offsetSeconds = match.offsetSeconds,
                        )
                    }
            }
        }
        RecognitionOutcome(
            candidates = candidates
                .sortedByDescending { it.similarity }
                .take(MAX_CANDIDATES),
            matchedCount = scoped.size - failed,
            libraryCount = entries.size,
            failedCount = failed,
        )
    }

    // ---------------------------------------------------------------- 整曲解码

    /** 解码整曲（上限 [MAX_ANALYZE_SECONDS] 秒）算指纹。边解码边整数倍抽取降采样（组内平均抗混叠），
     * 内存只留降采样后的单声道样本（10 分钟约 26MB 上限，实际歌曲 3-5 分钟远小于此）。 */
    private fun decodeFullFingerprint(uri: Uri): IntArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val (trackIndex, format) = (0 until extractor.trackCount)
                .asSequence()
                .map { it to extractor.getTrackFormat(it) }
                .firstOrNull { (_, format) ->
                    format.getString(MediaFormat.KEY_MIME).orEmpty()
                        .startsWith("audio/")
                } ?: return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(trackIndex)
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            var sampleRate = runCatching {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }.getOrDefault(0)
            var channels = runCatching {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }.getOrDefault(1).coerceAtLeast(1)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val decimator = Decimator()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var iterations = 0
            while (!outputDone && iterations++ < MAX_CODEC_ITERATIONS &&
                !decimator.isFull
            ) {
                inputDone.takeUnless { it }?.let { _ ->
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    (inputIndex >= 0).takeIf { it }?.let { _ ->
                        val buffer = decoder.getInputBuffer(inputIndex)
                        val size = buffer?.let { extractor.readSampleData(it, 0) } ?: -1
                        (size < 0).takeIf { it }?.let { _ ->
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } ?: run {
                            decoder.queueInputBuffer(
                                inputIndex, 0, size, extractor.sampleTime, 0,
                            )
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        sampleRate = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }.getOrDefault(sampleRate)
                        channels = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }.getOrDefault(channels).coerceAtLeast(1)
                        pcmEncoding = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                        decimator.configure(sampleRate)
                    }
                    outputIndex >= 0 -> {
                        decoder.getOutputBuffer(outputIndex)
                            ?.takeIf { info.size > 0 }?.let { buffer ->
                                sampleRate
                                    .takeIf { decimator.sampleRate == 0 && it > 0 }
                                    ?.let(decimator::configure)
                                readMono(buffer, info, channels, pcmEncoding, decimator)
                            }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        outputDone = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            }
            val effectiveRate = decimator.effectiveRate
            (effectiveRate <= 0 || decimator.size == 0).takeIf { it }?.let { _ -> return null }
            return AudioFingerprint.compute(decimator.toFloatArray(), effectiveRate)
                .takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            (e as? CancellationException)?.let { throw it }
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 整数倍抽取降采样：组内平均，目标采样率约 11-16kHz */
    private class Decimator {
        var sampleRate: Int = 0
            private set
        private var factor: Int = 1
        private var sum: Float = 0f
        private var count: Int = 0
        private val out = ArrayList<Float>(1 shl 20)

        val size: Int get() = out.size
        val effectiveRate: Int
            get() = (sampleRate / factor).coerceAtLeast(0)
        val isFull: Boolean
            get() = effectiveRate > 0 &&
                out.size >= MAX_ANALYZE_SECONDS * effectiveRate

        fun configure(rate: Int) {
            (rate <= 0 || rate == sampleRate).takeIf { it }?.let { _ -> return }
            sampleRate = rate
            factor = maxOf(1, rate / TARGET_RATE)
            sum = 0f
            count = 0
        }

        fun add(value: Float) {
            isFull.takeIf { it }?.let { _ -> return }
            sum += value
            count++
            count.takeIf { it >= factor }?.let {
                out += sum / count
                sum = 0f
                count = 0
            }
        }

        fun toFloatArray(): FloatArray = FloatArray(out.size) { out[it] }
    }

    private fun readMono(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int,
        decimator: Decimator,
    ) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = buffer.asFloatBuffer()
                val frames = floats.remaining() / channels
                for (frame in 0 until frames) {
                    var sum = 0f
                    for (ch in 0 until channels) {
                        sum += floats.get(frame * channels + ch)
                    }
                    decimator.add(sum / channels)
                }
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val shorts = buffer.asShortBuffer()
                val frames = shorts.remaining() / channels
                for (frame in 0 until frames) {
                    var sum = 0f
                    for (ch in 0 until channels) {
                        sum += shorts.get(frame * channels + ch) / 32768f
                    }
                    decimator.add(sum / channels)
                }
            }
            else -> Unit
        }
    }

    companion object {
        const val RECORD_SECONDS = 10
        const val MAX_LIBRARY = 120
        const val MAX_ANALYZE_SECONDS = 600
        private const val RECORD_SAMPLE_RATE = 44_100
        private const val TARGET_RATE = 16_000
        private const val MAX_CANDIDATES = 5
        private const val MAX_CACHE_ENTRIES = 160
        private const val MAX_FINGERPRINT_FRAMES = 60_000
        private const val MAX_CODEC_ITERATIONS = 200_000
    }
}
