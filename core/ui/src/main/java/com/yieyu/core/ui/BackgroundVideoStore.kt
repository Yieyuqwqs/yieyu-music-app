package com.yieyu.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 视频壁纸导入结果：私有目录视频 + 首帧海报 + 海报亮度采样 */
data class ImportedBackgroundVideo(
    val videoPath: String,
    val posterPath: String?,
    val luminance: BackgroundLuminance?,
)

sealed interface BackgroundVideoImportResult {
    data class Success(val imported: ImportedBackgroundVideo) :
        BackgroundVideoImportResult

    data class Failure(val message: String) : BackgroundVideoImportResult
}

/**
 * 动态视频壁纸导入：选视频后单次打开流复制进私有目录（不依赖 Uri 授权存活），
 * 抽首帧作海报（低电量/省电/后台/解码失败静态兜底 + 亮度采样决定文字深浅）。
 * 默认关，用户在主题与背景子页主动导入才启用；耗电高于静态图，UI 如实标注。
 */
@Singleton
class BackgroundVideoStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val imageStore: BackgroundImageStore,
) {

    private val dir: File get() = File(context.filesDir, "theme").apply { mkdirs() }

    suspend fun importDetailed(uri: Uri): BackgroundVideoImportResult =
        withContext(Dispatchers.IO) {
            try {
                val mime = context.contentResolver.getType(uri).orEmpty()
                val ext = when {
                    mime.contains("webm") -> "webm"
                    mime.contains("quicktime") -> "mov"
                    mime.contains("3gpp") -> "3gp"
                    else -> "mp4"
                }
                val dest = File(
                    dir,
                    "background_video_${System.currentTimeMillis()}_" +
                        "${(0..Int.MAX_VALUE).random()}.$ext",
                )
                val copied = copyUri(uri, dest)
                if (!copied) {
                    dest.delete()
                    return@withContext BackgroundVideoImportResult.Failure(
                        "读不到这个视频（授权失效或文件太大），重新选一次试试",
                    )
                }
                // 首帧海报 + 亮度：抽不到不挡导入，文字深浅回退手动偏好
                val poster = extractPoster(dest)
                val luminance = poster?.let { imageStore.analyzeFile(it) }
                BackgroundVideoImportResult.Success(
                    ImportedBackgroundVideo(
                        videoPath = dest.absolutePath,
                        posterPath = poster,
                        luminance = luminance,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                BackgroundVideoImportResult.Failure(
                    "读不到这个视频（授权失效），重新选一次试试",
                )
            } catch (e: Exception) {
                BackgroundVideoImportResult.Failure(
                    "视频壁纸导入失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }

    fun deleteIfOurs(path: String?) {
        if (path.isNullOrBlank()) return
        val file = File(path)
        if (file.parentFile?.absolutePath == dir.absolutePath) {
            runCatching { file.delete() }
        }
    }

    private fun copyUri(uri: Uri, dest: File): Boolean = try {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        input.use { stream ->
            FileOutputStream(dest).use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_VIDEO_BYTES) return false
                    out.write(buffer, 0, read)
                }
            }
        }
        dest.length() > 0L
    } catch (e: SecurityException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private fun extractPoster(video: File): String? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            val frame = retriever.getFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return null
            val poster = File(
                dir,
                "background_video_poster_${System.currentTimeMillis()}.jpg",
            )
            val ok = FileOutputStream(poster).use { out ->
                frame.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            frame.recycle()
            if (ok && poster.length() > 0L) poster.absolutePath else null
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private companion object {
        /** 视频壁纸上限 200MB：再大复制/解码都拖垮体验，如实拒绝 */
        const val MAX_VIDEO_BYTES = 200L * 1024 * 1024
    }
}
