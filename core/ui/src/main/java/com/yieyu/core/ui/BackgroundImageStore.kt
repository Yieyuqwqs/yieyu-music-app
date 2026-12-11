package com.yieyu.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.palette.graphics.Palette
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 导入结果：私有目录里的新图路径 + 从图里提取的主色（提取不到为 null） */
data class ImportedBackground(
    val path: String,
    val accentArgb: Int?,
)

/** 导入失败分类：给用户看人话，也给排查留证据，不再把所有异常吞成一个 null */
enum class BackgroundImportFailure(val userMessage: String) {
    NO_ACCESS("读不到这张图（授权失效或文件已被移动），重新选一次试试"),
    UNSUPPORTED("这张图格式不支持或已损坏（HEIC 等格式部分机型解不了），换一张 JPG/PNG 试试"),
    TOO_LARGE("这张图太大了，内存不够处理，换一张小一点的试试"),
    WRITE_FAILED("背景图保存失败（存储空间可能不足），清理空间后重试"),
    UNKNOWN("背景图导入失败，换一张图或改用文件选图试试"),
}

sealed interface BackgroundImportResult {
    data class Success(val imported: ImportedBackground) : BackgroundImportResult
    data class Failure(
        val failure: BackgroundImportFailure,
        val detail: String? = null,
    ) : BackgroundImportResult
}

/**
 * 自定义背景图导入：选图后立刻复制进 App 私有目录。
 *
 * 不存相册 URI——URI 授权会过期、原图会被删，存路径才是持久化。
 * 大图先降采样再解码（长边 ≤ [MAX_EDGE_PX]），防 OOM；
 * EXIF 方向在导入时就转正，渲染侧不用再操心。
 */
@Singleton
class BackgroundImageStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val dir: File get() = File(context.filesDir, "theme").apply { mkdirs() }

    /** 兼容旧调用：失败返回 null。新代码用 [importDetailed] 拿失败分类。 */
    suspend fun import(uri: Uri): ImportedBackground? =
        (importDetailed(uri) as? BackgroundImportResult.Success)?.imported

    /**
     * 把 [uri] 的图片导入私有目录，失败带分类返回，绝不抛异常给调用方
     * （OutOfMemoryError 是 Error 不是 Exception，以前 catch(Exception)
     * 漏掉它，大图导入直接崩进程，用户只看到「点了没反应/闪退」）。
     */
    suspend fun importDetailed(uri: Uri): BackgroundImportResult =
        withContext(Dispatchers.IO) {
            var bitmap: Bitmap? = null
            var rotated: Bitmap? = null
            try {
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                    return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.WRITE_FAILED, "mkdirs ${dir.absolutePath}",
                    )
                }
                bitmap = decodeDownsampled(uri)
                    ?: return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.UNSUPPORTED,
                    )
                rotated = applyExifRotation(uri, bitmap)
                val accent = extractAccent(rotated)
                // 文件名带随机后缀：同毫秒连选两张不互相覆盖，
                // 也保证 Coil 按路径的缓存不会串到上一张图
                val file = File(
                    dir,
                    "background_${System.currentTimeMillis()}_" +
                        "${(0..Int.MAX_VALUE).random()}.jpg",
                )
                val written = try {
                    FileOutputStream(file).use { out ->
                        rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    }
                } catch (e: Exception) {
                    file.delete()
                    return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.WRITE_FAILED, e.message,
                    )
                }
                if (!written || file.length() <= 0L) {
                    file.delete()
                    return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.WRITE_FAILED, "compress=$written",
                    )
                }
                BackgroundImportResult.Success(
                    ImportedBackground(path = file.absolutePath, accentArgb = accent),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                BackgroundImportResult.Failure(BackgroundImportFailure.TOO_LARGE, e.message)
            } catch (e: SecurityException) {
                BackgroundImportResult.Failure(BackgroundImportFailure.NO_ACCESS, e.message)
            } catch (e: Exception) {
                BackgroundImportResult.Failure(BackgroundImportFailure.UNKNOWN, e.message)
            } finally {
                // rotated 与 bitmap 可能是同一张（无 EXIF 旋转时），只回收一次
                if (rotated !== bitmap) bitmap?.recycle()
                rotated?.recycle()
            }
        }

    /** 换图成功后删旧图；只删自己目录里的文件，防误删外部路径 */
    fun deleteIfOurs(path: String?) {
        if (path.isNullOrBlank()) return
        val file = File(path)
        if (file.parentFile?.absolutePath == dir.absolutePath) {
            runCatching { file.delete() }
        }
    }

    /** 从已导入的背景图重新提取主色（用户点「从背景图取色」时用） */
    suspend fun extractAccentFromFile(path: String): Int? = withContext(Dispatchers.IO) {
        try {
            val options = BitmapFactory.Options().apply { inSampleSize = 8 }
            val bitmap = BitmapFactory.decodeFile(path, options) ?: return@withContext null
            try {
                extractAccent(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeDownsampled(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE_PX) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return null

        // 采样是 2 的幂，长边可能还略超上限，再精确缩一次
        val longEdge = max(decoded.width, decoded.height)
        if (longEdge <= MAX_EDGE_PX) return decoded
        val scale = MAX_EDGE_PX.toFloat() / longEdge
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun applyExifRotation(uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (e: OutOfMemoryError) {
            bitmap
        }
    }

    private fun extractAccent(bitmap: Bitmap): Int? = try {
        val palette = Palette.from(bitmap).clearFilters().maximumColorCount(16).generate()
        val swatch = palette.vibrantSwatch
            ?: palette.dominantSwatch
            ?: palette.mutedSwatch
        swatch?.rgb?.let { it or ALPHA_OPAQUE }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val MAX_EDGE_PX = 2048
        const val JPEG_QUALITY = 88
        const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
    }
}
