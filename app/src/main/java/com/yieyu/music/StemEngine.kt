package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.util.LinearResampler
import com.yieyu.core.nativebridge.NativeStem
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

/**
 * AI 分轨引擎：已下载的 Spleeter 双模型（插件文件）+ 内置 ONNX Runtime，
 * 只处理本机已有 PCM（本地/已下载歌曲解码后喂入），不碰解析/拉流。
 * 原模型先经 [StemModelTransform] 折叠 BN/Constant 再加载（mobile 算子集缺这两类）。
 * 512 帧一块推进（约 11.9 秒/块），块间 STFT 重叠靠 carry 连续，
 * 输出双轨交织立体声、已限幅，采样率恒 44.1kHz（模型口径）。
 */
object StemEngine {

    const val SAMPLE_RATE = 44_100

    sealed interface Result {
        data class Success(
            val vocals: FloatArray,
            val accompaniment: FloatArray,
            val sampleRate: Int = SAMPLE_RATE,
        ) : Result

        data class Failure(val message: String) : Result
    }

    /**
     * 分离交织 PCM（[channels] 1 或 2，单声道复制成双声道）。
     * 非 44.1kHz 先线性重采样到模型口径。进度回调在计算线程触发，
     * UI 侧自行切主线程；协程取消在块间与双模型之间生效并原样抛出
     * [CancellationException]，单块推理本身不可中断。
     */
    suspend fun separate(
        context: Context,
        tier: StemModelTier,
        interleaved: FloatArray,
        channels: Int,
        sampleRate: Int,
        threads: Int = defaultThreads(),
        onProgress: (Float) -> Unit = {},
    ): Result {
        val modelDir = StemModelStore.modelDir(context, tier)
        val vocalsModel = File(modelDir, "vocals.fp16.onnx")
        val accompanimentModel = File(modelDir, "accompaniment.fp16.onnx")
        val problem = when {
            !tier.available -> "该档位模型未发布"
            !StemModelStore.isModelReady(context, tier) ->
                "分轨模型未下载完整，先在设置里下载"
            channels !in 1..2 -> "只支持单/双声道，当前 $channels 声道"
            sampleRate <= 0 -> "采样率不合法：$sampleRate"
            interleaved.size < channels -> "音频太短，无法分离"
            else -> null
        }
        problem?.let { return Result.Failure(it) }
        return withContext(Dispatchers.Default) {
            runSeparation(
                vocalsModel, accompanimentModel, interleaved,
                channels, sampleRate, threads, onProgress,
            )
        }
    }

    private fun defaultThreads(): Int =
        (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    private suspend fun runSeparation(
        vocalsModel: File,
        accompanimentModel: File,
        interleaved: FloatArray,
        channels: Int,
        sampleRate: Int,
        threads: Int,
        onProgress: (Float) -> Unit,
    ): Result {
        val pcm = LinearResampler(sampleRate, SAMPLE_RATE, channels)
            .process(interleaved, interleaved.size / channels)
        val frames = pcm.size / channels
        val chunkCount = ceil(frames.toDouble() / NativeStem.CHUNK_ADVANCE)
            .toInt().coerceAtLeast(1)
        val vocals = FloatArray(frames * 2)
        val accompaniment = FloatArray(frames * 2)
        val planar = FloatArray(NativeStem.CHANNELS * NativeStem.CHUNK_SAMPLES)
        val magnitude = FloatArray(NativeStem.SPEC_SIZE)
        val real = FloatArray(NativeStem.SPEC_SIZE)
        val imag = FloatArray(NativeStem.SPEC_SIZE)
        val estimateVocals = FloatArray(NativeStem.SPEC_SIZE)
        val estimateAccompaniment = FloatArray(NativeStem.SPEC_SIZE)
        val carryVocals = FloatArray(NativeStem.CHANNELS * NativeStem.CARRY_SAMPLES)
        val carryAccompaniment =
            FloatArray(NativeStem.CHANNELS * NativeStem.CARRY_SAMPLES)
        val normCarry = FloatArray(NativeStem.CARRY_SAMPLES)
        val outVocals = FloatArray(NativeStem.CHANNELS * NativeStem.CHUNK_ADVANCE)
        val outAccompaniment =
            FloatArray(NativeStem.CHANNELS * NativeStem.CHUNK_ADVANCE)

        val (vocalsFile, accompanimentFile) = try {
            StemModelTransform.ensureTransformed(vocalsModel) to
                StemModelTransform.ensureTransformed(accompanimentModel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Failure(
                "模型图变换失败：${e.message ?: e.javaClass.simpleName}",
            )
        }
        val vocalsSession = NativeStem(vocalsFile.absolutePath, threads)
        val accompanimentSession =
            NativeStem(accompanimentFile.absolutePath, threads)
        try {
            val loadError = vocalsSession.error ?: accompanimentSession.error
            loadError?.let { return Result.Failure(it) }
            for (chunk in 0 until chunkCount) {
                coroutineContext.ensureActive()
                fillPlanar(pcm, channels, frames, chunk, planar)
                (NativeStem.stft(planar, magnitude, real, imag) !=
                    NativeStem.STATUS_OK).takeIf { it }?.let { _ ->
                    return Result.Failure(NativeStem.lastError())
                }
                coroutineContext.ensureActive()
                val vocalsStatus = vocalsSession.runChunk(magnitude, estimateVocals)
                (vocalsStatus != NativeStem.STATUS_OK).takeIf { it }?.let { _ ->
                    return Result.Failure(NativeStem.lastError())
                }
                coroutineContext.ensureActive()
                val accompanimentStatus =
                    accompanimentSession.runChunk(magnitude, estimateAccompaniment)
                (accompanimentStatus != NativeStem.STATUS_OK).takeIf { it }?.let { _ ->
                    return Result.Failure(NativeStem.lastError())
                }
                val istftStatus = NativeStem.istftPair(
                    real, imag, estimateVocals, estimateAccompaniment,
                    carryVocals, carryAccompaniment, normCarry,
                    outVocals, outAccompaniment,
                )
                (istftStatus != NativeStem.STATUS_OK).takeIf { it }?.let { _ ->
                    return Result.Failure(NativeStem.lastError())
                }
                writeInterleaved(outVocals, vocals, chunk, frames)
                writeInterleaved(outAccompaniment, accompaniment, chunk, frames)
                onProgress((chunk + 1).toFloat() / chunkCount)
            }
            return Result.Success(vocals, accompaniment)
        } finally {
            vocalsSession.close()
            accompanimentSession.close()
        }
    }

    /** 一块 planar 输入：越界部分补零（尾块），单声道复制到右声道。 */
    private fun fillPlanar(
        pcm: FloatArray,
        channels: Int,
        frames: Int,
        chunk: Int,
        planar: FloatArray,
    ) {
        planar.fill(0f)
        val start = chunk * NativeStem.CHUNK_ADVANCE
        val available = minOf(NativeStem.CHUNK_SAMPLES, frames - start)
        for (i in 0 until available) {
            val left = pcm[(start + i) * channels]
            planar[i] = left
            planar[NativeStem.CHUNK_SAMPLES + i] =
                pcm.getOrElse((start + i) * channels + 1) { left }
                    .takeIf { channels == 2 } ?: left
        }
    }

    /** planar 块输出交织回整曲数组，尾块超出曲长部分截掉。 */
    private fun writeInterleaved(
        planarOut: FloatArray,
        target: FloatArray,
        chunk: Int,
        frames: Int,
    ) {
        val start = chunk * NativeStem.CHUNK_ADVANCE
        val available = minOf(NativeStem.CHUNK_ADVANCE, frames - start)
        for (i in 0 until available) {
            target[(start + i) * 2] = planarOut[i]
            target[(start + i) * 2 + 1] =
                planarOut[NativeStem.CHUNK_ADVANCE + i]
        }
    }
}
