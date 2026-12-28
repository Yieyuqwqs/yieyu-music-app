package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.StemModelFile
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.model.StemSeparation
import com.yieyu.core.domain.model.StemTrack
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * AI 分轨插件存储：模型外置下载（同字体插件口径），双轨结果进独立缓存目录。
 * 推理引擎已随包内置（onnxruntime-mobile，见 StemEngine），这里只管文件生命周期，
 * 不碰解析/拉流；分离入口只接受本机文件，见 [StemSeparation.eligible]。
 */
object StemModelStore {

    fun modelDir(context: Context, tier: StemModelTier): File =
        File(context.filesDir, "stem-models/${tier.modelVersion}").apply { mkdirs() }

    fun cacheRoot(context: Context): File =
        File(context.filesDir, "stem-cache").apply { mkdirs() }

    /** 双轨缓存目录：vocals.m4a / accompaniment.m4a + meta.json，目录名由内容哈希决定。 */
    fun stemCacheDir(context: Context, contentSha256: String, tier: StemModelTier): File? =
        StemSeparation.cacheDirName(contentSha256, tier)
            ?.let { File(cacheRoot(context), it) }

    fun isModelReady(context: Context, tier: StemModelTier): Boolean =
        tier.available && tier.files.all { file ->
            File(modelDir(context, tier), file.name)
                .let { it.isFile && it.length() == file.sizeBytes }
        }

    fun deleteModel(context: Context, tier: StemModelTier): Boolean =
        modelDir(context, tier).deleteRecursively()

    fun cacheBytes(context: Context): Long =
        cacheRoot(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun clearCache(context: Context): Boolean =
        cacheRoot(context).listFiles()?.all { it.deleteRecursively() } ?: true

    fun stemFile(dir: File, track: StemTrack): File = File(dir, track.fileName)

    fun readMeta(dir: File): StemSeparation.CacheMeta? =
        File(dir, StemSeparation.META_FILE_NAME)
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?.let { StemSeparation.decodeMeta(it) }

    fun writeMeta(dir: File, meta: StemSeparation.CacheMeta) {
        dir.mkdirs()
        File(dir, StemSeparation.META_FILE_NAME)
            .writeText(StemSeparation.encodeMeta(meta))
    }

    /** 完整缓存才回 meta：半截双轨/字节对不上按无缓存，重新分离覆盖。 */
    fun completeMeta(dir: File): StemSeparation.CacheMeta? =
        readMeta(dir)?.takeIf { meta ->
            StemSeparation.cacheComplete(
                meta,
                stemFile(dir, StemTrack.VOCALS).length(),
                stemFile(dir, StemTrack.ACCOMPANIMENT).length(),
            )
        }

    /** 命中/播放时刷新最近使用：meta 与目录 mtime 双写，LRU 据此淘汰。 */
    fun touch(dir: File, nowMs: Long = System.currentTimeMillis()) {
        readMeta(dir)?.let { writeMeta(dir, it.copy(lastUsedMs = nowMs)) }
        dir.setLastModified(nowMs)
    }

    /** 全部缓存条目：占用按目录实测字节，最近使用取 meta（无 meta 退目录 mtime）。 */
    fun cacheEntries(context: Context): List<StemSeparation.CacheEntry> =
        cacheRoot(context).listFiles()
            ?.filter { it.isDirectory }
            ?.map { dir ->
                StemSeparation.CacheEntry(
                    dirName = dir.name,
                    bytes = dir.walkTopDown()
                        .filter { it.isFile }.sumOf { it.length() },
                    lastUsedMs = readMeta(dir)?.lastUsedMs ?: dir.lastModified(),
                )
            }
            ?: emptyList()

    /** 按预算 LRU 淘汰，[protectedDirNames]（正在播/正在分离）永不删；回实际删掉的目录名。 */
    fun evictCache(
        context: Context,
        protectedDirNames: Set<String>,
    ): List<String> = StemSeparation.evictionPlan(
        cacheEntries(context),
        StemSeparation.CACHE_BUDGET_BYTES,
        protectedDirNames,
    ).filter { dirName ->
        File(cacheRoot(context), dirName).deleteRecursively()
    }

    sealed interface DownloadResult {
        data object Success : DownloadResult
        data class Failure(val message: String) : DownloadResult
    }

    /** 逐文件下载：临时文件 + 大小上限 + SHA-256 校验 + 原子改名，半截文件不冒充可用模型。 */
    suspend fun downloadModel(
        context: Context,
        tier: StemModelTier,
        onProgress: (Float) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val problems = StemSeparation.manifestProblems(tier)
        problems.isNotEmpty().takeIf { it }?.let { _ ->
            return@withContext DownloadResult.Failure(problems.first())
        }
        isModelReady(context, tier).takeIf { it }?.let { _ -> return@withContext DownloadResult.Success }
        var doneBytes = 0L
        tier.files.forEach { file ->
            val target = File(modelDir(context, tier), file.name)
            (target.isFile && target.length() == file.sizeBytes)
                .takeIf { it }?.let { _ ->
                    doneBytes += file.sizeBytes
                    return@forEach
                }
            val result = downloadFile(file, target) { fileDone ->
                onProgress(
                    ((doneBytes + fileDone).toFloat() / tier.downloadBytes)
                        .coerceIn(0f, 1f),
                )
            }
            (result as? DownloadResult.Failure)?.let {
                return@withContext it
            }
            doneBytes += file.sizeBytes
        }
        onProgress(1f)
        DownloadResult.Success
    }

    private suspend fun downloadFile(
        file: StemModelFile,
        target: File,
        onFileProgress: (Long) -> Unit,
    ): DownloadResult {
        val tmp = File(target.parentFile, "${target.name}.part")
        return try {
            val connection = (URL(file.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            try {
                (connection.responseCode !in 200..299).takeIf { it }?.let { _ ->
                    return DownloadResult.Failure(
                        "下载失败（HTTP ${connection.responseCode}），检查网络后重试",
                    )
                }
                connection.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        val job = coroutineContext[kotlinx.coroutines.Job]
                        generateSequence {
                            job?.ensureActive()
                            input.read(buffer)
                        }.takeWhile { it >= 0 }.forEach { read ->
                            output.write(buffer, 0, read)
                            done += read
                            require(done <= file.sizeBytes) { "模型文件大小异常" }
                            onFileProgress(done)
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            (tmp.length() != file.sizeBytes || sha256(tmp) != file.sha256).takeIf { it }?.let { _ ->
                tmp.delete()
                return DownloadResult.Failure("模型文件校验失败，已丢弃，请重试")
            }
            tmp.renameTo(target).takeUnless { it }?.let { _ ->
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            DownloadResult.Success
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            DownloadResult.Failure(
                "下载失败：${e.message ?: e.javaClass.simpleName}，检查网络后重试",
            )
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            generateSequence { input.read(buffer) }
                .takeWhile { it >= 0 }
                .forEach { digest.update(buffer, 0, it) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
