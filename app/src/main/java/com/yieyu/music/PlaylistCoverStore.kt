package com.yieyu.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.yieyu.core.domain.util.PlaylistCoverCrop
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 歌单自定义封面：选图 → 降采样解码 → 用户裁剪 → 存私有目录。
 *
 * 不存相册 URI（授权会过期、原图会被删）；裁剪结果压到
 * [PlaylistCoverCrop.OUTPUT_EDGE_PX] 边长 JPEG，一张几十 KB。
 * 封面只存本机、不随备份走（与背景图同口径，界面如实标注）。
 */
@Singleton
class PlaylistCoverStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val dir: File
        get() = File(context.filesDir, "playlist_covers").apply { mkdirs() }

    /**
     * 把选中的图降采样解码成可裁剪的 Bitmap（长边 ≤
     * [PlaylistCoverCrop.DECODE_EDGE_PX]，EXIF 方向转正）。
     * 读不到/解不了返回 null，调用方给人话提示。Bitmap 用完由调用方回收。
     */
    suspend fun decodeForCrop(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        var rawFile: File? = null
        try {
            // 只打开一次 Uri 流复制落盘，后续解码/EXIF 读本地文件
            // （部分 ROM 的 Photo Picker 二次打开会失败，背景图导入踩过）
            rawFile = copyRawToTemp(uri) ?: return@withContext null
            val decoded = decodeDownsampled(rawFile) ?: return@withContext null
            applyExifRotation(rawFile, decoded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        } finally {
            rawFile?.delete()
        }
    }

    /**
     * 按裁剪框切出正方形、缩到输出边长存盘，返回 file:// 路径；
     * 失败返回 null。这里**不删旧封面**：新路径还没记进歌单时
     * 删旧文件，一旦保存被取消，歌单就指着已删的旧封面。
     * 调用方提交新路径后再调 [deleteStaleCovers] 清理。
     */
    suspend fun saveCropped(
        playlistId: String,
        source: Bitmap,
        square: PlaylistCoverCrop.Square,
    ): String? = withContext(Dispatchers.IO) {
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        var newFile: File? = null
        try {
            val left = square.left.coerceIn(0, (source.width - 1).coerceAtLeast(0))
            val top = square.top.coerceIn(0, (source.height - 1).coerceAtLeast(0))
            val size = square.size
                .coerceAtMost(source.width - left)
                .coerceAtMost(source.height - top)
                .coerceAtLeast(1)
            cropped = Bitmap.createBitmap(source, left, top, size, size)
            scaled = if (size == PlaylistCoverCrop.OUTPUT_EDGE_PX) {
                cropped
            } else {
                Bitmap.createScaledBitmap(
                    cropped,
                    PlaylistCoverCrop.OUTPUT_EDGE_PX,
                    PlaylistCoverCrop.OUTPUT_EDGE_PX,
                    true,
                )
            }
            val file = File(
                dir,
                "cover_${sanitizeId(playlistId)}_${System.currentTimeMillis()}.jpg",
            ).also { newFile = it }
            val written = FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (!written) {
                file.delete()
                return@withContext null
            }
            // 提交门：已取消就删刚写的新文件、旧封面原样保留，
            // 不让歌单指向一个从未提交过的新路径
            ensureActive()
            Uri.fromFile(file).toString()
        } catch (e: CancellationException) {
            newFile?.delete()
            throw e
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        } finally {
            if (scaled !== cropped) scaled?.recycle()
            cropped?.recycle()
        }
    }

    /**
     * 清掉该歌单除 [keepPath] 外的旧封面文件。只能在新路径已记进
     * 歌单之后调用（见 [saveCropped] 的提交顺序说明）。
     */
    suspend fun deleteStaleCovers(playlistId: String, keepPath: String) {
        withContext(Dispatchers.IO) {
            val keep = File(Uri.parse(keepPath).path ?: return@withContext)
            dir.listFiles()
                ?.filter {
                    it.name.startsWith("cover_${sanitizeId(playlistId)}_") &&
                        it.absolutePath != keep.absolutePath
                }
                ?.forEach { it.delete() }
        }
    }

    /** 删除一张自定义封面文件（恢复默认/删歌单时）；路径不是本目录的直接忽略 */
    fun deleteCover(coverPath: String?) {
        val path = coverPath?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val file = File(Uri.parse(path).path ?: return)
            if (file.parentFile?.absolutePath == dir.absolutePath) file.delete()
        }
    }

    private fun sanitizeId(id: String): String =
        id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(64).ifBlank { "playlist" }

    private fun copyRawToTemp(uri: Uri): File? {
        val temp = File(dir, "import_${System.nanoTime()}.tmp")
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            var total = 0L
            input.use { stream ->
                FileOutputStream(temp).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_RAW_BYTES) {
                            temp.delete()
                            return null
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
            temp
        } catch (e: Exception) {
            temp.delete()
            null
        }
    }

    private fun decodeDownsampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = PlaylistCoverCrop.sampleSize(
                bounds.outWidth,
                bounds.outHeight,
                PlaylistCoverCrop.DECODE_EDGE_PX,
            )
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            ?: return null
        val longEdge = maxOf(decoded.width, decoded.height)
        if (longEdge <= PlaylistCoverCrop.DECODE_EDGE_PX) return decoded
        val scale = PlaylistCoverCrop.DECODE_EDGE_PX.toFloat() / longEdge
        val scaled = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun applyExifRotation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private companion object {
        const val JPEG_QUALITY = 88
        const val MAX_RAW_BYTES = 64L * 1024 * 1024
    }
}
