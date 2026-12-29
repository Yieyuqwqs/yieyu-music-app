package com.yieyu.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import android.media.ExifInterface
import android.net.Uri
import androidx.palette.graphics.Palette
import com.yieyu.core.domain.util.BackgroundImageMagic
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 背景图亮度采样：平均相对亮度 + p10/p90 分区亮度。 */
data class BackgroundLuminance(
    val mean: Float,
    val low: Float,
    val high: Float,
)

/** 导入结果：私有目录里的新图路径 + 主色（提取不到为 null）+ 亮度采样 */
data class ImportedBackground(
    val path: String,
    val accentArgb: Int?,
    val luminance: BackgroundLuminance? = null,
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

/** 自定义背景图导入：选图后立刻复制进 App 私有目录。不存相册 URI——URI 授权会过期、原图会被删，
 * 存路径才是持久化。 */
@Singleton
class BackgroundImageStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val dir: File get() = File(context.filesDir, "theme").apply { mkdirs() }

    /** 兼容旧调用：失败返回 null。新代码用 [importDetailed] 拿失败分类。 */
    suspend fun import(uri: Uri): ImportedBackground? =
        (importDetailed(uri) as? BackgroundImportResult.Success)?.imported

    /** 把 [uri] 的图片导入私有目录，失败带分类返回，绝不抛异常给调用方OutOfMemoryError 是
     * Error 不是 Exception，以前 catchException 漏掉它。 */
    suspend fun importDetailed(uri: Uri): BackgroundImportResult =
        withContext(Dispatchers.IO) {
            var bitmap: Bitmap? = null
            var rotated: Bitmap? = null
            var rawFile: File? = null
            try {
                (dir.isDirectory || dir.mkdirs() || dir.isDirectory)
                    .takeUnless { it }?.let {
                        return@withContext BackgroundImportResult.Failure(
                            BackgroundImportFailure.WRITE_FAILED,
                            "mkdirs ${dir.absolutePath}",
                        )
                    }
                // 第一步只打开一次 Uri 流、整文件复制落盘，后续解码/EXIF 全部读本地文件。
                rawFile = copyRawToTemp(uri)
                    ?: return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.NO_ACCESS,
                    )
                bitmap = decodeDownsampledFile(rawFile)
                val raw = rawFile
                val decoded = bitmap ?: run {
                    // 解码器都解不了但魔数是普通图片：原图直存，
                    // 渲染侧 Coil 再试解码——普通图导入必成功
                    val head = ByteArray(16)
                    val read = raw.inputStream().use { it.read(head) }
                    val format = read.takeIf { it > 0 }?.let {
                        BackgroundImageMagic.detect(head.copyOf(it))
                    } ?: return@withContext BackgroundImportResult.Failure(
                        BackgroundImportFailure.UNSUPPORTED,
                    )
                    val dest = File(
                        dir,
                        "background_${System.currentTimeMillis()}_" +
                            "${(0..Int.MAX_VALUE).random()}.${format.extension}",
                    )
                    raw.renameTo(dest).takeUnless { it }?.let {
                        raw.copyTo(dest, overwrite = true)
                        raw.delete()
                    }
                    rawFile = null
                    return@withContext BackgroundImportResult.Success(
                        ImportedBackground(
                            path = dest.absolutePath,
                            accentArgb = null,
                            luminance = null,
                        ),
                    )
                }
                rotated = applyExifRotationFile(rawFile, decoded)
                val accent = extractAccent(rotated)
                val luminance = analyzeLuminance(rotated)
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
                // 落盘自检：写出的文件必须能再解出尺寸，否则不算成功
                val verify = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, verify)
                (written && file.length() > 0L &&
                    verify.outWidth > 0 && verify.outHeight > 0)
                    .takeUnless { it }?.let {
                        file.delete()
                        return@withContext BackgroundImportResult.Failure(
                            BackgroundImportFailure.WRITE_FAILED, "compress=$written",
                        )
                    }
                BackgroundImportResult.Success(
                    ImportedBackground(
                        path = file.absolutePath,
                        accentArgb = accent,
                        luminance = luminance,
                    ),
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
                bitmap.recycleUnlessSameAs(rotated)
                rotated?.recycle()
                rawFile?.delete()
            }
        }

    /** 单次打开 Uri 流复制到私有目录临时文件；超上限/读不到返回 null */
    private fun copyRawToTemp(uri: Uri): File? {
        val temp = File(dir, "import_${System.nanoTime()}.tmp")
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            input.use { stream ->
                FileOutputStream(temp).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    val exceeded = generateSequence {
                        stream.read(buffer).takeIf { it > 0 }
                    }.any { read ->
                        total += read
                        (total > MAX_RAW_BYTES).also { over ->
                            over.takeUnless { it }?.let {
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                    exceeded.takeIf { it }?.let {
                        temp.delete()
                        return null
                    }
                }
            }
            temp.takeIf { it.length() > 0L } ?: run {
                temp.delete()
                null
            }
        } catch (e: SecurityException) {
            temp.delete()
            throw e
        } catch (e: Exception) {
            temp.delete()
            null
        }
    }

    /** 换图成功后删旧图；只删自己目录里的文件，防误删外部路径 */
    fun deleteIfOurs(path: String?) = dir.deleteChildIfOurs(path)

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

    /** 给已存在的背景图补采样亮度（旧版本导入的图没有采样数据，启动时回填一次，之后「随背景图」文字模式才有依据）。 */
    suspend fun analyzeFile(path: String): BackgroundLuminance? =
        withContext(Dispatchers.IO) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                (bounds.outWidth > 0 && bounds.outHeight > 0)
                    .takeUnless { it }?.let { return@withContext null }
                var sample = 1
                while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) {
                    sample *= 2
                }
                val bitmap = BitmapFactory.decodeFile(
                    path,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@withContext null
                try {
                    analyzeLuminance(bitmap)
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

    /** 网格采样算相对亮度分布：mean 判深/浅字，p10/p90 判遮罩厚度。 */
    private fun analyzeLuminance(bitmap: Bitmap): BackgroundLuminance? = try {
        val stepX = (bitmap.width / 64).coerceAtLeast(1)
        val stepY = (bitmap.height / 64).coerceAtLeast(1)
        val samples = ArrayList<Float>(4096)
        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                samples.add(relativeLuminance(bitmap.getPixel(x, y)))
                x += stepX
            }
            y += stepY
        }
        samples.takeIf { it.isNotEmpty() }?.let { sorted ->
            sorted.sort()
            BackgroundLuminance(
                mean = sorted.average().toFloat(),
                low = sorted[(sorted.size * 0.10f).toInt()
                    .coerceIn(0, sorted.lastIndex)],
                high = sorted[(sorted.size * 0.90f).toInt()
                    .coerceIn(0, sorted.lastIndex)],
            )
        }
    } catch (e: Exception) {
        null
    }

    private fun relativeLuminance(argb: Int): Float {
        fun channel(shift: Int): Double {
            val srgb = ((argb shr shift) and 0xFF) / 255.0
            return srgb.takeIf { it <= 0.04045 }?.div(12.92)
                ?: Math.pow((srgb + 0.055) / 1.055, 2.4)
        }
        return (0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0))
            .toFloat()
    }

    private fun decodeDownsampledFile(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        (bounds.outWidth > 0 && bounds.outHeight > 0).takeUnless { it }?.let {
            // HEIC/AVIF 等 BitmapFactory 不认的格式走系统 ImageDecoder
            return decodeWithImageDecoder(file)
        }

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE_PX) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: return decodeWithImageDecoder(file)

        // 采样是 2 的幂，长边可能还略超上限，再精确缩一次
        val scaled = decoded.scaledToLongEdge(MAX_EDGE_PX)
        decoded.recycleUnlessSameAs(scaled)
        return scaled
    }

    private fun applyExifRotationFile(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            file.inputStream().use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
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

    /** 系统解码兜底（HEIC/AVIF，API 28+）；目标长边钳到上限防 OOM */
    private fun decodeWithImageDecoder(file: File): Bitmap? =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P).takeIf { it }?.let {
            try {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val longEdge = max(info.size.width, info.size.height)
                    longEdge.takeIf { it > MAX_EDGE_PX }?.let { edge ->
                        val scale = MAX_EDGE_PX.toFloat() / edge
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1),
                        )
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } catch (e: Exception) {
                null
            } catch (e: OutOfMemoryError) {
                null
            }
        }

    private fun extractAccent(bitmap: Bitmap): Int? = try {
        // Palette 只需要小图：2048px 原图直接喂是导入 OOM/慢的来源之一
        val small = bitmap.scaledToLongEdge(256)
        val palette = Palette.from(small).clearFilters().maximumColorCount(16).generate()
        small.recycleUnlessSameAs(bitmap)
        val swatch = palette.vibrantSwatch
            ?: palette.dominantSwatch
            ?: palette.mutedSwatch
        swatch?.rgb?.let { it or ALPHA_OPAQUE }
    } catch (e: Exception) {
        null
    }

    private companion object {
        const val MAX_EDGE_PX = 2048
        const val MAX_RAW_BYTES = 64L * 1024 * 1024
        const val JPEG_QUALITY = 88
        const val ALPHA_OPAQUE: Int = 0xFF000000.toInt()
    }
}

/** 换图/换视频成功后删旧文件；只删自己目录里的，防误删外部路径（图片/视频 store 共用） */
internal fun File.deleteChildIfOurs(path: String?) {
    path?.takeIf { it.isNotBlank() }?.let { childPath ->
        File(childPath).takeIf { it.parentFile?.absolutePath == absolutePath }
            ?.let { runCatching { it.delete() } }
    }
}

/** 与 [other] 是同一块图时不回收（调用方还要用），不同才回收自己。 */
private fun Bitmap?.recycleUnlessSameAs(other: Bitmap?) {
    takeUnless { it === other }?.recycle()
}

/** 长边超 [maxEdge] 才等比缩到上限，否则原样返回（调用方据同一性决定回收） */
private fun Bitmap.scaledToLongEdge(maxEdge: Int): Bitmap {
    val longEdge = maxOf(width, height)
    return longEdge.takeIf { it > maxEdge }?.let { edge ->
        val scale = maxEdge.toFloat() / edge
        Bitmap.createScaledBitmap(
            this,
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
            true,
        )
    } ?: this
}
