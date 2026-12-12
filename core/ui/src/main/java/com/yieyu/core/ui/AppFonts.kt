package com.yieyu.core.ui

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.ThemeSettings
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
 * 字体文件管理：完整字库，绝不子集化（缺字混排系统字体太影响体验）。
 *
 * - 包内不带任何 CJK 字体文件（体积），默认系统字体；
 * - 五款首次选中时从官方源（GitHub/Google Fonts）下载完整文件
 *   到 filesDir/fonts，SHA-256 与代码里钉住的哈希校验一致才落盘，
 *   之后离线可用，可在设置里删除释放空间；
 * - 选中但文件不在（被删/换机恢复备份）时回退系统字体，
 *   设置页会显示「需下载」，不假装已生效。
 * 全部 SIL OFL 1.1，许可证在 assets/licenses。
 */
object FontStore {

    fun dir(context: Context): File = File(context.filesDir, "fonts").apply { mkdirs() }

    fun fileFor(context: Context, font: AppFont): File? =
        font.fileName?.let { File(dir(context), it) }

    /** 系统字体恒可用；下载款看文件在不在且大小对得上 */
    fun isAvailable(context: Context, font: AppFont): Boolean = when {
        font == AppFont.SYSTEM -> true
        else -> fileFor(context, font)?.let { it.isFile && it.length() == font.sizeBytes }
            ?: false
    }

    fun delete(context: Context, font: AppFont): Boolean =
        fileFor(context, font)?.delete() ?: false

    sealed interface DownloadResult {
        data object Success : DownloadResult
        data class Failure(val message: String) : DownloadResult
    }

    /**
     * 下载完整字体：临时文件 + 哈希校验 + 原子改名，
     * 中途失败/取消不留半截文件冒充可用字体。
     * [onProgress] 0..1（服务器不给长度时用预期大小估算）。
     */
    suspend fun download(
        context: Context,
        font: AppFont,
        onProgress: (Float) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val url = font.downloadUrl
            ?: return@withContext DownloadResult.Failure("这款字体不需要下载")
        val target = fileFor(context, font)
            ?: return@withContext DownloadResult.Failure("这款字体不需要下载")
        if (isAvailable(context, font)) return@withContext DownloadResult.Success
        val tmp = File(dir(context), "${target.name}.part")
        try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            try {
                if (connection.responseCode !in 200..299) {
                    return@withContext DownloadResult.Failure(
                        "下载失败（HTTP ${connection.responseCode}），检查网络后重试",
                    )
                }
                val total = connection.contentLengthLong.takeIf { it > 0 }
                    ?: font.sizeBytes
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
                            // 预期大小已知：超了就是源异常，立刻停，
                            // 不让异常响应把磁盘写满才在哈希阶段发现
                            require(done <= font.sizeBytes) {
                                "字体文件大小异常"
                            }
                            onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            val actualHash = sha256(tmp)
            if (font.sha256 != null && actualHash != font.sha256) {
                tmp.delete()
                return@withContext DownloadResult.Failure(
                    "字体文件校验失败（可能下载损坏或源文件已更新），已丢弃，请重试",
                )
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress(1f)
            DownloadResult.Success
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            DownloadResult.Failure("下载失败：${e.message ?: e.javaClass.simpleName}，检查网络后重试")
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

/** AppFont -> Compose FontFamily；下载款文件不在时回退系统（设置页会提示需下载） */
fun AppFont.toComposeFontFamily(context: Context): FontFamily = when {
    this == AppFont.SYSTEM -> FontFamily.Default
    else -> FontStore.fileFor(context, this)
        ?.takeIf { it.isFile && it.length() == sizeBytes }
        ?.let { FontFamily(Font(it, FontWeight.Normal)) }
        ?: FontFamily.Default
}

/** AppFont -> 平台 Typeface（桌面歌词/海报）；同上回退规则 */
fun AppFont.toTypeface(context: Context, bold: Boolean = false): Typeface {
    val style = if (bold) Typeface.BOLD else Typeface.NORMAL
    val base = when {
        this == AppFont.SYSTEM -> Typeface.DEFAULT
        else -> FontStore.fileFor(context, this)
            ?.takeIf { it.isFile && it.length() == sizeBytes }
            ?.let { runCatching { Typeface.createFromFile(it) }.getOrNull() }
            ?: Typeface.DEFAULT
    }
    return Typeface.create(base, style)
}

/**
 * 当前全局字体的平台 [Typeface]（YieYuTheme 注入）。
 * 给需要字形轮廓路径的绘制用（如首页「夜雨」签名 Logo 的矢量描边动画）：
 * Compose FontFamily 拿不到轮廓，Typeface + Paint.getTextPath 才行。
 * 与字阶同源同回退规则，用户换字体这里同步变。
 */
val LocalAppTypeface = staticCompositionLocalOf<Typeface> { Typeface.DEFAULT }

/** 全局字体（组合内读，切换即时生效） */
@Composable
fun rememberAppFontFamily(settings: ThemeSettings): FontFamily {
    val context = LocalContext.current
    val font = settings.appFont
    // 文件可用性也进 key：下载完成/删除后字体立刻切换，不用重启
    val available = FontStore.isAvailable(context, font)
    return remember(font, available) { font.toComposeFontFamily(context) }
}

/** 全局字体的平台 Typeface，与 [rememberAppFontFamily] 同 key 同回退 */
@Composable
fun rememberAppTypeface(settings: ThemeSettings): Typeface {
    val context = LocalContext.current
    val font = settings.appFont
    val available = FontStore.isAvailable(context, font)
    return remember(font, available) { font.toTypeface(context) }
}

/**
 * 歌词字体解析：跟随全局 / 系统字体族 / 指定 AppFont 三路归一，
 * 沉浸歌词、歌词窗、设置预览共用，不会出现各页字体不一致。
 */
@Composable
fun rememberLyricFontFamily(settings: ThemeSettings): FontFamily {
    val context = LocalContext.current
    val appFontFamily = rememberAppFontFamily(settings)
    val lyric = settings.lyricFontFamily
    val lyricAppFont = lyric.appFont
    val available = lyricAppFont?.let { FontStore.isAvailable(context, it) } ?: true
    return remember(lyric, appFontFamily, available) {
        when {
            lyric == LyricFontFamily.DEFAULT -> appFontFamily
            lyricAppFont != null -> lyricAppFont.toComposeFontFamily(context)
            else -> when (lyric) {
                LyricFontFamily.SERIF -> FontFamily.Serif
                LyricFontFamily.MONOSPACE -> FontFamily.Monospace
                LyricFontFamily.CURSIVE -> FontFamily.Cursive
                else -> appFontFamily
            }
        }
    }
}

/** 桌面歌词/海报用的歌词 Typeface，与 [rememberLyricFontFamily] 同口径 */
fun ThemeSettings.lyricTypeface(context: Context, bold: Boolean = false): Typeface {
    val style = if (bold) Typeface.BOLD else Typeface.NORMAL
    return when {
        lyricFontFamily == LyricFontFamily.DEFAULT -> appFont.toTypeface(context, bold)
        lyricFontFamily.appFont != null ->
            lyricFontFamily.appFont!!.toTypeface(context, bold)
        else -> when (lyricFontFamily) {
            LyricFontFamily.SERIF -> Typeface.create(Typeface.SERIF, style)
            LyricFontFamily.MONOSPACE -> Typeface.create(Typeface.MONOSPACE, style)
            LyricFontFamily.CURSIVE -> Typeface.create("cursive", style)
            else -> appFont.toTypeface(context, bold)
        }
    }
}
