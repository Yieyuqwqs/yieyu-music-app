package com.yieyu.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 背景图导入全链路：构造 jpg/png/带 EXIF/大尺寸图走完整导入，
 * 断言落盘文件可解码（渲染侧 Coil 读的就是这个路径）。
 */
@RunWith(AndroidJUnit4::class)
class BackgroundImageStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = BackgroundImageStore(context)

    private fun writeImage(
        name: String,
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat,
    ): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(40, 80, 160))
        val file = File(context.cacheDir, name)
        FileOutputStream(file).use { bitmap.compress(format, 90, it) }
        bitmap.recycle()
        return file
    }

    private fun assertImports(file: File) = runBlocking {
        val result = store.importDetailed(Uri.fromFile(file))
        assertTrue("导入应成功: $result", result is BackgroundImportResult.Success)
        val imported = (result as BackgroundImportResult.Success).imported
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imported.path, bounds)
        assertTrue(bounds.outWidth > 0 && bounds.outHeight > 0)
        assertTrue(File(imported.path).isFile)
    }

    @Test
    fun jpegImports() = assertImports(
        writeImage("bg_test.jpg", 800, 600, Bitmap.CompressFormat.JPEG),
    )

    @Test
    fun pngImports() = assertImports(
        writeImage("bg_test.png", 800, 600, Bitmap.CompressFormat.PNG),
    )

    @Test
    fun largeImageDownsamples() = runBlocking {
        val file = writeImage("bg_large.jpg", 6000, 4000, Bitmap.CompressFormat.JPEG)
        val result = store.importDetailed(Uri.fromFile(file))
        assertTrue(result is BackgroundImportResult.Success)
        val path = (result as BackgroundImportResult.Success).imported.path
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        assertTrue(maxOf(bounds.outWidth, bounds.outHeight) <= 2048)
    }

    @Test
    fun exifRotatedImports() = runBlocking {
        val file = writeImage("bg_exif.jpg", 400, 200, Bitmap.CompressFormat.JPEG)
        val exif = ExifInterface(file.absolutePath)
        exif.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_ROTATE_90.toString(),
        )
        exif.saveAttributes()
        val result = store.importDetailed(Uri.fromFile(file))
        assertTrue(result is BackgroundImportResult.Success)
        val path = (result as BackgroundImportResult.Success).imported.path
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        // 旋转 90° 后宽高互换
        assertEquals(200, bounds.outWidth)
        assertEquals(400, bounds.outHeight)
    }
}
