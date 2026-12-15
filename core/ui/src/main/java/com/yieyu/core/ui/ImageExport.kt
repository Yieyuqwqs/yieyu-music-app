package com.yieyu.core.ui

// ALLOW_MEDIASTORE：仅把用户主动生成的图片（歌词海报/故事卡/年度报告/壁纸图）
// 写入相册（insert），不查询/不扫描本地媒体库

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.TextPaint
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

/** 生成图的保存 / 分享 / 绘制小工具（歌词海报、歌曲故事卡、年度报告、歌词壁纸共用一份，
 * 不再各写一遍 MediaStore 流程）。 */

/** 按比例压暗 ARGB（海报/报告图的渐变底色用） */
fun darkenArgb(argb: Int, factor: Float): Int = AndroidColor.rgb(
    (AndroidColor.red(argb) * factor).toInt(),
    (AndroidColor.green(argb) * factor).toInt(),
    (AndroidColor.blue(argb) * factor).toInt(),
)

/** 超宽文本逐字截断加省略号（Canvas 绘制用） */
fun ellipsizeText(text: String, paint: TextPaint, maxWidth: Float): String =
    text.takeIf { paint.measureText(it) <= maxWidth } ?: run {
        var result = text
        while (result.isNotEmpty() && paint.measureText("$result…") > maxWidth) {
            result = result.dropLast(1)
        }
        "$result…"
    }

/** 写缓存并拉起系统分享图片（FileProvider 授权读） */
fun shareImageBitmap(
    context: Context,
    bitmap: Bitmap,
    baseName: String,
    chooserTitle: String,
): Boolean {
    return runCatching {
        val dir = File(context.cacheDir, "posters").apply { mkdirs() }
        val file = File(dir, "$baseName-${System.currentTimeMillis()}.jpg")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(intent, chooserTitle)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)
}

/** 保存到相册 Pictures/YieYuMusic：API 29+ 写 MediaStore（无需存储权限）；
 * 更低版本没有免权限写公共相册的路，落到 App 外部目录并如实告知路径。 */
fun saveImageBitmapToGallery(
    context: Context,
    bitmap: Bitmap,
    baseName: String,
): String {
    val fileName = "$baseName-${System.currentTimeMillis()}.jpg"
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            saveViaMediaStore(context, bitmap, fileName)
        else -> saveViaExternalDir(context, bitmap, fileName)
    }
}

/** API 29+ 写 MediaStore（无需存储权限） */
private fun saveViaMediaStore(context: Context, bitmap: Bitmap, fileName: String): String {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(
            MediaStore.Images.Media.RELATIVE_PATH,
            Environment.DIRECTORY_PICTURES + "/YieYuMusic",
        )
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri: Uri = resolver.insert(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        values,
    ) ?: return "保存失败：相册不接受写入"
    val written = runCatching {
        resolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        } ?: error("no output stream")
    }.isSuccess
    written.takeUnless { it }?.let {
        runCatching { resolver.delete(uri, null, null) }
        return "保存失败，请重试"
    }
    values.clear()
    values.put(MediaStore.Images.Media.IS_PENDING, 0)
    resolver.update(uri, values, null, null)
    return "已保存到相册 Pictures/YieYuMusic"
}

/** 低版本没有免权限写公共相册的路，落到 App 外部目录并如实告知路径 */
private fun saveViaExternalDir(context: Context, bitmap: Bitmap, fileName: String): String {
    val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
        ?: return "保存失败：外部存储不可用"
    val file = File(dir, fileName)
    val written = runCatching {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
    }.isSuccess
    return listOf(
        "保存失败，请重试",
        "已保存到 ${file.absolutePath}（本机系统版本无法免权限写公共相册）",
    )[written.compareTo(false)]
}
