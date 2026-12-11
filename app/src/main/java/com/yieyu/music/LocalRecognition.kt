package com.yieyu.music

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
import java.io.DataInputStream
import java.io.DataOutputStream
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

/**
 * 本地听歌识曲：麦克风录一段 → 本地指纹 → 与本地扫描/已下载曲目的
 * 整曲指纹做片段匹配（[AudioFingerprint.matchSnippet]）。
 *
 * 能力边界如实：**只认本地库**，没有云端识别服务，不假装全网识曲；
 * 录音只在本机内存里算指纹，不落盘、不上传。整曲指纹首次识别时
 * 逐首解码建缓存（进度可见、可取消），之后命中缓存直接匹配；
 * 单曲最长分析 [MAX_ANALYZE_SECONDS] 秒、曲库上限 [MAX_LIBRARY]
 * 首，超出如实计数说明，不静默截断装作全库。
 */
@Singleton
class LocalRecognition @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
) {
    private val cacheFile = File(context.filesDir, "recognition_fingerprint_cache.bin")
    private var cache: LinkedHashMap<String, IntArray>? = null

    /** 本地扫描 + 已完成下载合并成识别曲库（去重：同 uri 只留一份） */
    fun libraryEntries(localSongs: List<LocalSong>): List<RecognitionEntry> {
        val entries = mutableListOf<RecognitionEntry>()
        val seenUris = mutableSetOf<String>()
        for (song in localSongs) {
            if (!seenUris.add(song.uri)) continue
            entries += RecognitionEntry(
                key = "local:" + song.uri,
                song = song.toSong(),
                sourceLabel = "本地扫描",
                uri = song.uri,
                durationMs = song.durationMs,
                sizeBytes = song.sizeBytes,
            )
        }
        val fileInfo = downloads.downloadedFiles().associateBy { it.taskId }
        for (task in downloads.tasks.value) {
            if (task.state != DownloadState.DONE) continue
            val info = fileInfo[task.id] ?: continue
            val uri = info.documentUri ?: continue
            if (!info.exists || !seenUris.add(uri)) continue
            entries += RecognitionEntry(
                key = "download:" + task.id,
                // 点播走本地文件本身（离线可播），不回平台重新解析
                song = task.song.copy(id = LOCAL_SONG_ID_PREFIX + uri),
                sourceLabel = "下载 · " + (task.actualQuality ?: task.quality).label,
                uri = uri,
                durationMs = task.song.durationMs,
                sizeBytes = info.sizeBytes ?: -1L,
            )
        }
        return entries
    }

    /**
     * 录音 [seconds] 秒（单声道 PCM），返回浮点样本与采样率。
     * 调用方必须已拿到 RECORD_AUDIO 权限。录音太安静时 RMS 会很低，
     * 由调用方如实提示而不是拿噪声硬匹配。
     */
    suspend fun record(seconds: Int, onLevel: (Float) -> Unit): Pair<FloatArray, Int>? =
        withContext(Dispatchers.IO) {
            val sampleRate = RECORD_SAMPLE_RATE
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) return@withContext null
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
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    return@withContext null
                }
                val totalSamples = sampleRate * seconds.coerceIn(3, 15)
                val pcm = FloatArray(totalSamples)
                val buffer = ShortArray(4096)
                var filled = 0
                recorder.startRecording()
                while (filled < totalSamples) {
                    coroutineContext.ensureActive()
                    val read = recorder.read(
                        buffer, 0, minOf(buffer.size, totalSamples - filled),
                    )
                    if (read <= 0) break
                    var sumSquares = 0.0
                    for (i in 0 until read) {
                        val value = buffer[i] / 32768f
                        pcm[filled + i] = value
                        sumSquares += value * value
                    }
                    filled += read
                    onLevel(sqrt(sumSquares / read).toFloat())
                }
                if (filled < sampleRate * 3) null
                else pcm.copyOf(filled) to sampleRate
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }

    /**
     * 把录音指纹与本地库逐首匹配。首次会逐首解码建整曲指纹缓存，
     * [onProgress] 报 (已处理, 总数)；可取消，取消不写坏缓存。
     */
    suspend fun match(
        queryFingerprint: IntArray,
        entries: List<RecognitionEntry>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): RecognitionOutcome = withContext(Dispatchers.Default) {
        val scoped = entries.take(MAX_LIBRARY)
        val fingerprints = loadCache()
        var failed = 0
        val candidates = mutableListOf<RecognitionCandidate>()
        scoped.forEachIndexed { index, entry ->
            coroutineContext.ensureActive()
            val cacheKey = entry.uri + "|" + entry.sizeBytes + "|" + entry.durationMs
            var fingerprint = fingerprints[cacheKey]
            if (fingerprint == null) {
                fingerprint = withContext(Dispatchers.IO) {
                    decodeFullFingerprint(Uri.parse(entry.uri))
                }
                if (fingerprint != null) {
                    fingerprints[cacheKey] = fingerprint
                }
            }
            if (fingerprint == null || fingerprint.isEmpty()) {
                failed++
            } else {
                AudioFingerprint.matchSnippet(queryFingerprint, fingerprint)
                    ?.let { match ->
                        candidates += RecognitionCandidate(
                            entry = entry,
                            similarity = match.similarity,
                            offsetSeconds = match.offsetSeconds,
                        )
                    }
            }
            onProgress(index + 1, scoped.size)
        }
        withContext(Dispatchers.IO) { saveCache(fingerprints) }
        RecognitionOutcome(
            candidates = candidates
                .sortedByDescending { it.similarity }
                .take(MAX_CANDIDATES),
            matchedCount = scoped.size - failed,
            libraryCount = entries.size,
            failedCount = failed,
        )
    }

    // ---------------------------------------------------------------- 指纹缓存

    private fun loadCache(): LinkedHashMap<String, IntArray> {
        cache?.let { return it }
        val loaded = LinkedHashMap<String, IntArray>()
        runCatching {
            if (cacheFile.isFile) {
                DataInputStream(cacheFile.inputStream().buffered()).use { input ->
                    val count = input.readInt().coerceIn(0, MAX_CACHE_ENTRIES)
                    repeat(count) {
                        val key = input.readUTF()
                        val size = input.readInt().coerceIn(0, MAX_FINGERPRINT_FRAMES)
                        loaded[key] = IntArray(size) { input.readInt() }
                    }
                }
            }
        }
        cache = loaded
        return loaded
    }

    private fun saveCache(fingerprints: LinkedHashMap<String, IntArray>) {
        while (fingerprints.size > MAX_CACHE_ENTRIES) {
            fingerprints.remove(fingerprints.keys.first())
        }
        runCatching {
            DataOutputStream(cacheFile.outputStream().buffered()).use { output ->
                output.writeInt(fingerprints.size)
                fingerprints.forEach { (key, fingerprint) ->
                    output.writeUTF(key)
                    output.writeInt(fingerprint.size)
                    fingerprint.forEach { output.writeInt(it) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 整曲解码

    /**
     * 解码整曲（上限 [MAX_ANALYZE_SECONDS] 秒）算指纹。边解码边整数倍
     * 抽取降采样（组内平均抗混叠），内存只留降采样后的单声道样本
     * （10 分钟约 26MB 上限，实际歌曲 3-5 分钟远小于此）。
     */
    private fun decodeFullFingerprint(uri: Uri): IntArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = format
                    break
                }
            }
            val format = trackFormat ?: return null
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
            while (!outputDone && iterations++ < MAX_CODEC_ITERATIONS) {
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inputIndex)
                        val size = if (buffer != null) {
                            extractor.readSampleData(buffer, 0)
                        } else {
                            -1
                        }
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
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
                        val buffer = decoder.getOutputBuffer(outputIndex)
                        if (buffer != null && info.size > 0) {
                            if (decimator.sampleRate == 0 && sampleRate > 0) {
                                decimator.configure(sampleRate)
                            }
                            readMono(buffer, info, channels, pcmEncoding, decimator)
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                        if (decimator.isFull) break
                    }
                }
            }
            val effectiveRate = decimator.effectiveRate
            if (effectiveRate <= 0 || decimator.size == 0) return null
            return AudioFingerprint.compute(decimator.toFloatArray(), effectiveRate)
                .takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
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
            get() = if (sampleRate > 0) sampleRate / factor else 0
        val isFull: Boolean
            get() = effectiveRate > 0 &&
                out.size >= MAX_ANALYZE_SECONDS * effectiveRate

        fun configure(rate: Int) {
            if (rate <= 0 || rate == sampleRate) return
            sampleRate = rate
            factor = maxOf(1, rate / TARGET_RATE)
            sum = 0f
            count = 0
        }

        fun add(value: Float) {
            if (isFull) return
            sum += value
            count++
            if (count >= factor) {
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
