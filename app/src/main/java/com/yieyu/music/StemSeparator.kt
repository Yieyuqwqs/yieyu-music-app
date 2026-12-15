package com.yieyu.music

import android.content.Context
import android.net.Uri
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.model.StemPhase
import com.yieyu.core.domain.model.StemSeparation
import com.yieyu.core.domain.model.StemSourceKind
import com.yieyu.core.domain.model.StemTrack
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * AI 分轨全链编排：本机文件哈希定缓存键 → 命中完整缓存直接回 →
 * 解码 PCM → 重采样到模型口径 → [StemEngine] 分离 → 双轨 AAC 落盘 +
 * meta → LRU 淘汰。只吃本机 Uri，不碰解析/拉流冻结层；
 * 失败一律人话原因，半成品不冒充缓存（meta 最后写、字节对不上不算命中）。
 */
object StemSeparator {

    data class Ready(
        val dir: File,
        val meta: StemSeparation.CacheMeta,
        val fromCache: Boolean,
    ) {
        fun file(track: StemTrack): File = StemModelStore.stemFile(dir, track)
    }

    sealed interface Outcome {
        data class Success(val ready: Ready) : Outcome
        data class Failure(val message: String) : Outcome
    }

    /** 只查缓存不分离：入口展示「已分离」用。哈希整文件，调用方放 IO。 */
    suspend fun lookupCached(
        context: Context,
        uri: Uri,
        tier: StemModelTier,
    ): Ready? = withContext(Dispatchers.IO) {
        val (dir, _) = cacheDir(context, uri, tier) { }
            ?: return@withContext null
        StemModelStore.completeMeta(dir)?.let { meta ->
            Ready(dir, meta, fromCache = true)
        }
    }

    suspend fun separate(
        context: Context,
        song: Song,
        uri: Uri,
        kind: StemSourceKind,
        tier: StemModelTier,
        protectedDirNames: Set<String> = emptySet(),
        onProgress: (StemPhase, Float) -> Unit = { _, _ -> },
    ): Outcome {
        StemSeparation.eligible(kind).takeUnless { it }?.let { _ ->
            return Outcome.Failure("在线歌曲先下载到本机，再回来分离")
        }
        StemModelStore.isModelReady(context, tier).takeUnless { it }?.let { _ ->
            return Outcome.Failure("分轨模型未下载完整，先在上方下载模型")
        }
        StemSeparation.durationProblem(song.durationMs)?.let {
            return Outcome.Failure(it)
        }
        return try {
            withContext(Dispatchers.IO) {
                runPipeline(
                    context, song, uri, kind, tier,
                    protectedDirNames, onProgress,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Outcome.Failure("这首歌分离时内存不够（整曲分离吃内存），换首短一点的试试")
        } catch (e: IllegalStateException) {
            Outcome.Failure(e.message ?: "分离失败")
        } catch (e: Exception) {
            Outcome.Failure("分离失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun runPipeline(
        context: Context,
        song: Song,
        uri: Uri,
        kind: StemSourceKind,
        tier: StemModelTier,
        protectedDirNames: Set<String>,
        onProgress: (StemPhase, Float) -> Unit,
    ): Outcome {
        val (dir, contentHash) = cacheDir(context, uri, tier) { fraction ->
            onProgress(StemPhase.HASHING, fraction)
        } ?: return Outcome.Failure("读不到这个本机文件（可能已被移动或授权失效）")
        StemModelStore.completeMeta(dir)?.let { meta ->
            StemModelStore.touch(dir)
            onProgress(StemPhase.ENCODING, 1f)
            return Outcome.Success(Ready(dir, meta, fromCache = true))
        }
        val decoded = StemAudioDecoder.decode(context, uri) { fraction ->
            onProgress(StemPhase.DECODING, fraction)
        }
        val pcm = StemSeparation.resampleLinear(
            decoded.interleaved, decoded.channels,
            decoded.sampleRate, StemEngine.SAMPLE_RATE,
        )
        val separated = separatePcm(context, tier, pcm, decoded.channels) {
            onProgress(StemPhase.SEPARATING, it)
        }
        return when (separated) {
            is StemEngine.Result.Failure -> Outcome.Failure(separated.message)
            is StemEngine.Result.Success -> {
                val ready = writeStems(
                    context, song, kind, tier, dir, contentHash, decoded.durationMs,
                    separated, protectedDirNames,
                ) { onProgress(StemPhase.ENCODING, it) }
                Outcome.Success(ready)
            }
        }
    }

    /** 输入 PCM 只活在本帧：引擎返回后即可回收，编码段不与输入同驻。 */
    private suspend fun separatePcm(
        context: Context,
        tier: StemModelTier,
        pcm: FloatArray,
        channels: Int,
        onProgress: (Float) -> Unit,
    ): StemEngine.Result = StemEngine.separate(
        context, tier, pcm, channels, StemEngine.SAMPLE_RATE,
        onProgress = onProgress,
    )

    private suspend fun writeStems(
        context: Context,
        song: Song,
        kind: StemSourceKind,
        tier: StemModelTier,
        dir: File,
        contentHash: String,
        durationMs: Long,
        separated: StemEngine.Result.Success,
        protectedDirNames: Set<String>,
        onProgress: (Float) -> Unit,
    ): Ready {
        dir.mkdirs()
        val tracks = listOf(
            StemTrack.VOCALS to separated.vocals,
            StemTrack.ACCOMPANIMENT to separated.accompaniment,
        )
        try {
            tracks.forEachIndexed { index, (track, pcm) ->
                val tmp = File(dir, "${track.fileName}.part")
                AudioTranscoder.encodePcmToM4a(
                    interleaved = pcm,
                    sampleRate = separated.sampleRate,
                    channels = 2,
                    output = tmp,
                    aacBitrateBps =
                        StemSeparation.CACHE_BITS_PER_SECOND_PER_STEM.toInt(),
                ) { fraction ->
                    onProgress((index + fraction) / tracks.size)
                }
                val target = StemModelStore.stemFile(dir, track)
                tmp.renameTo(target).takeUnless { it }?.let { _ ->
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            tracks.forEach { (track, _) ->
                File(dir, "${track.fileName}.part").delete()
            }
            throw e
        }
        val now = System.currentTimeMillis()
        val meta = StemSeparation.CacheMeta(
            contentSha256 = contentHash,
            modelVersion = tier.modelVersion,
            title = song.title,
            artist = song.artist,
            durationMs = durationMs,
            sampleRate = separated.sampleRate,
            createdAtMs = now,
            lastUsedMs = now,
            vocalsBytes = StemModelStore.stemFile(dir, StemTrack.VOCALS).length(),
            accompanimentBytes =
                StemModelStore.stemFile(dir, StemTrack.ACCOMPANIMENT).length(),
            sourceKind = kind,
        )
        StemModelStore.writeMeta(dir, meta)
        StemModelStore.evictCache(context, protectedDirNames + dir.name)
        onProgress(1f)
        return Ready(dir, meta, fromCache = false)
    }

    /** 流式哈希整文件定缓存目录并回完整哈希（meta 要存）；读不到文件返回 null。 */
    private suspend fun cacheDir(
        context: Context,
        uri: Uri,
        tier: StemModelTier,
        onProgress: (Float) -> Unit,
    ): Pair<File, String>? {
        val digest = MessageDigest.getInstance("SHA-256")
        val total = querySize(context, uri)
        var done = 0L
        val opened = runCatching {
            context.contentResolver.openInputStream(uri)
        }.getOrNull() ?: return null
        opened.use { input ->
            val buffer = ByteArray(64 * 1024)
            val job = coroutineContext[kotlinx.coroutines.Job]
            generateSequence {
                job?.ensureActive()
                input.read(buffer)
            }.takeWhile { it >= 0 }.forEach { read ->
                digest.update(buffer, 0, read)
                done += read
                (total > 0L).takeIf { it }?.let { _ ->
                    onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        onProgress(1f)
        return StemModelStore.stemCacheDir(context, hash, tier)?.let { it to hash }
    }

    private fun querySize(context: Context, uri: Uri): Long =
        when (uri.scheme) {
            "file" -> uri.path?.let { File(it).length() } ?: -1L
            else -> runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.SIZE),
                    null, null, null,
                )?.use { cursor ->
                    cursor.moveToFirst().takeIf { it }?.let { _ ->
                        cursor.getColumnIndex(
                            android.provider.OpenableColumns.SIZE,
                        ).takeIf { index ->
                            index >= 0 && !cursor.isNull(index)
                        }?.let { index -> cursor.getLong(index) } ?: -1L
                    } ?: -1L
                } ?: -1L
            }.getOrDefault(-1L)
        }
}
