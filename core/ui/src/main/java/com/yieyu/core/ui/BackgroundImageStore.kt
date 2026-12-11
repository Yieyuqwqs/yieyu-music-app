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

    /** 把 [uri] 的图片导入私有目录；失败返回 null（调用方给用户提示） */
    suspend fun import(uri: Uri): ImportedBackground? = withContext(Dispatchers.IO) {
        try {
            val bitmap = decodeDownsampled(uri) ?: return@withContext null
            val rotated = applyExifRotation(uri, bitmap)
            val accent = extractAccent(rotated)
            val file = File(dir, "background_${System.currentTimeMillis()}.jpg")
            val written = FileOutputStream(file).use { out ->
                rotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (rotated !== bitmap) bitmap.recycle()
            rotated.recycle()
            if (!written) {
                file.delete()
                return@withContext null
            }
            ImportedBackground(path = file.absolutePath, accentArgb = accent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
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
