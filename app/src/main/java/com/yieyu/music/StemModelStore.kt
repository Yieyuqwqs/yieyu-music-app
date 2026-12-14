package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.StemModelFile
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.model.StemSeparation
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
        if (problems.isNotEmpty()) {
            return@withContext DownloadResult.Failure(problems.first())
        }
        if (isModelReady(context, tier)) return@withContext DownloadResult.Success
        var doneBytes = 0L
        for (file in tier.files) {
            val target = File(modelDir(context, tier), file.name)
            if (target.isFile && target.length() == file.sizeBytes) {
                doneBytes += file.sizeBytes
                continue
            }
            val result = downloadFile(file, target) { fileDone ->
                onProgress(
                    ((doneBytes + fileDone).toFloat() / tier.downloadBytes)
                        .coerceIn(0f, 1f),
                )
            }
            if (result is DownloadResult.Failure) return@withContext result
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
                if (connection.responseCode !in 200..299) {
                    return DownloadResult.Failure(
                        "下载失败（HTTP ${connection.responseCode}），检查网络后重试",
                    )
                }
                connection.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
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
            if (tmp.length() != file.sizeBytes || sha256(tmp) != file.sha256) {
                tmp.delete()
                return DownloadResult.Failure("模型文件校验失败，已丢弃，请重试")
            }
            if (!tmp.renameTo(target)) {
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
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
