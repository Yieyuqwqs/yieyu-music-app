package com.yieyu.feature.player

// ALLOW_MEDIASTORE：仅把用户主动生成的歌词海报写入相册（insert），不查询/不扫描本地媒体库

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.lyricTypeface
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 歌词海报分享：选一行歌词（默认当前行）生成图片卡。
 *
 * 背景优先用用户自定义主题背景图，其次专辑封面，都没有就用封面色渐变；
 * 背景做模糊（缩小再放大）+ 暗化，歌词行居中，底部歌名/歌手。
 * 字体族与行距跟随歌词字体设置。分享走 FileProvider，保存走 MediaStore
 * 写入 Pictures/YieYuMusic（这是写图片，不是扫描本地媒体）。
 */
@Composable
fun LyricPosterDialog(
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    coverColor: Color,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = LocalYieYuTokens.current
    val scope = rememberCoroutineScope()
    val lines = state.lyric.lines
    val song = state.song

    // 打开时定位到当前行；之后用户选行不被播放进度抢走
    var selectedIndex by remember(song?.id, lines) {
        mutableIntStateOf(
            lines.indexOfLast { it.timeMs <= positionFlow.value }
                .coerceAtLeast(0),
        )
    }
    val listState = rememberLazyListState()
    LaunchedEffect(Unit) {
        if (selectedIndex > 0) listState.scrollToItem(selectedIndex)
    }
    var busy by remember { mutableStateOf(false) }

    val selectedLine = lines.getOrNull(selectedIndex)
    val poster by produceState<Bitmap?>(
        initialValue = null,
        selectedLine,
        song,
        tokens.settings,
        coverColor,
    ) {
        value = if (song != null && selectedLine != null) {
            withContext(Dispatchers.IO) {
                runCatching {
                    renderLyricPoster(
                        context = context.applicationContext,
                        song = song,
                        line = selectedLine,
                        settings = tokens.settings,
                        fallbackColorArgb = coverColor.toArgb(),
                    )
                }.getOrNull()
            }
        } else {
            null
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("歌词海报", style = MaterialTheme.typography.titleMedium)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(POSTER_WIDTH.toFloat() / POSTER_HEIGHT)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val bitmap = poster
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "歌词海报预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                }

                Text(
                    text = "选择歌词行",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 150.dp),
                ) {
                    itemsIndexed(lines, key = { index, line -> "$index|${line.timeMs}" }) {
                        index, line ->
                        val selected = index == selectedIndex
                        Text(
                            text = line.text,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (selected) {
                                FontWeight.SemiBold
                            } else {
                                FontWeight.Normal
                            },
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (selected) {
                                        MaterialTheme.colorScheme.primary
                                            .copy(alpha = 0.14f)
                                    } else {
                                        Color.Transparent
                                    },
                                )
                                .clickable { selectedIndex = index }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text("关闭") }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        enabled = poster != null && !busy,
                        onClick = {
                            val bitmap = poster ?: return@TextButton
                            busy = true
                            scope.launch {
                                val message = withContext(Dispatchers.IO) {
                                    saveImageBitmapToGallery(context, bitmap, "YieYuMusic-${song?.title?.take(24) ?: "lyric"}")
                                }
                                busy = false
                                Toast.makeText(context, message, Toast.LENGTH_SHORT)
                                    .show()
                            }
                        },
                    ) { Text("保存到相册") }
                    Button(
                        enabled = poster != null && !busy,
                        onClick = {
                            val bitmap = poster ?: return@Button
                            busy = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    shareImageBitmap(context, bitmap, "分享歌词海报")
                                }
                                busy = false
                                if (!ok) {
                                    Toast.makeText(
                                        context,
                                        "分享失败，可以先保存到相册",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        },
                    ) { Text("分享") }
                }
            }
        }
    }
}

internal const val POSTER_WIDTH = 1080
internal const val POSTER_HEIGHT = 1350

/** Canvas 绘制海报（IO 线程调用）。背景图/封面加载失败时降级渐变底，不抛。 */
private suspend fun renderLyricPoster(
    context: Context,
    song: Song,
    line: LyricLine,
    settings: ThemeSettings,
    fallbackColorArgb: Int,
): Bitmap {
    val bitmap = Bitmap.createBitmap(POSTER_WIDTH, POSTER_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    val background = loadLyricBackgroundBitmap(context, song, settings)
    if (background != null) {
        drawBlurredCoverFill(canvas, background)
        if (background != bitmap) background.recycle()
    } else {
        val paint = Paint().apply {
            shader = LinearGradient(
                0f,
                0f,
                0f,
                POSTER_HEIGHT.toFloat(),
                darkenArgb(fallbackColorArgb, 0.55f),
                AndroidColor.BLACK,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, POSTER_WIDTH.toFloat(), POSTER_HEIGHT.toFloat(), paint)
    }

    // 暗化遮罩：整体压暗 + 底部更深，保证白字对比度
    canvas.drawRect(
        0f,
        0f,
        POSTER_WIDTH.toFloat(),
        POSTER_HEIGHT.toFloat(),
        Paint().apply { color = AndroidColor.argb(110, 0, 0, 0) },
    )
    canvas.drawRect(
        0f,
        POSTER_HEIGHT * 0.55f,
        POSTER_WIDTH.toFloat(),
        POSTER_HEIGHT.toFloat(),
        Paint().apply {
            shader = LinearGradient(
                0f,
                POSTER_HEIGHT * 0.55f,
                0f,
                POSTER_HEIGHT.toFloat(),
                AndroidColor.TRANSPARENT,
                AndroidColor.argb(190, 0, 0, 0),
                Shader.TileMode.CLAMP,
            )
        },
    )

    val margin = 96f
    val textWidth = (POSTER_WIDTH - margin * 2).toInt()

    // 强调色小横线（歌词上方）
    val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = settings.accentArgb
    }
    val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 66f
        typeface = settings.lyricTypeface(context, bold = true)
        setShadowLayer(10f, 0f, 3f, AndroidColor.argb(160, 0, 0, 0))
    }
    val lyricLayout = StaticLayout.Builder
        .obtain(line.text, 0, line.text.length, lyricPaint, textWidth)
        .setAlignment(Layout.Alignment.ALIGN_CENTER)
        .setLineSpacing(0f, settings.lyricLineSpacing)
        .build()

    val translationLayout = line.translation?.takeIf { it.isNotBlank() }?.let { text ->
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(205, 255, 255, 255)
            textSize = 40f
            typeface = settings.lyricTypeface(context, bold = false)
        }
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, settings.lyricLineSpacing)
            .build()
    }

    val blockHeight = lyricLayout.height +
        (translationLayout?.let { it.height + 28 } ?: 0)
    // 歌词块中心放在画面 42% 高度处，底部留给歌名/歌手
    val blockTop = POSTER_HEIGHT * 0.42f - blockHeight / 2f
    canvas.drawRoundRect(
        POSTER_WIDTH / 2f - 36f,
        blockTop - 56f,
        POSTER_WIDTH / 2f + 36f,
        blockTop - 46f,
        5f,
        5f,
        accentPaint,
    )
    canvas.save()
    canvas.translate(margin, blockTop)
    lyricLayout.draw(canvas)
    translationLayout?.let {
        canvas.translate(0f, lyricLayout.height + 28f)
        it.draw(canvas)
    }
    canvas.restore()

    // 底部：歌名 / 歌手 / 水印
    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 46f
        typeface = settings.lyricTypeface(context, bold = true)
        textAlign = Paint.Align.CENTER
    }
    val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(200, 255, 255, 255)
        textSize = 38f
        typeface = settings.lyricTypeface(context, bold = false)
        textAlign = Paint.Align.CENTER
    }
    val watermarkPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(130, 255, 255, 255)
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText(
        ellipsizeText(song.title, titlePaint, textWidth.toFloat()),
        POSTER_WIDTH / 2f,
        POSTER_HEIGHT - 196f,
        titlePaint,
    )
    canvas.drawText(
        ellipsizeText(song.artist, artistPaint, textWidth.toFloat()),
        POSTER_WIDTH / 2f,
        POSTER_HEIGHT - 138f,
        artistPaint,
    )
    canvas.drawText("YieYu Music", POSTER_WIDTH / 2f, POSTER_HEIGHT - 72f, watermarkPaint)
    return bitmap
}

/** 背景图加载（海报/歌词视频/故事卡共用）：自定义背景优先，其次封面 */
internal suspend fun loadLyricBackgroundBitmap(
    context: Context,
    song: Song,
    settings: ThemeSettings,
): Bitmap? {
    // 1) 用户自定义主题背景图
    settings.backgroundImagePath?.let { path ->
        decodeSampledFile(path, POSTER_WIDTH)?.let { return it }
    }
    // 2) 专辑封面（Coil 已有缓存，allowHardware 关掉才能画进 Canvas）
    val coverUrl = song.coverUrl?.takeIf { it.isNotBlank() } ?: return null
    return runCatching {
        val request = ImageRequest.Builder(context)
            .data(coverUrl)
            .size(POSTER_WIDTH, POSTER_HEIGHT)
            .allowHardware(false)
            .build()
        val result = context.imageLoader.execute(request)
        if (result !is SuccessResult) return@runCatching null
        val drawable = result.drawable
        if (drawable is android.graphics.drawable.BitmapDrawable) {
            drawable.bitmap
        } else {
            val width = drawable.intrinsicWidth.coerceAtLeast(1)
            val height = drawable.intrinsicHeight.coerceAtLeast(1)
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                val canvas = Canvas(it)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
            }
        }
    }.getOrNull()
}

private fun decodeSampledFile(path: String, targetWidth: Int): Bitmap? {
    val file = File(path)
    if (!file.isFile) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth) sample *= 2
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }.getOrNull()
}

/** 缩小再放大实现柔和模糊，同时 crop-fill 铺满画布（不拉伸变形） */
/** 模糊铺满画布（海报/歌词视频/故事卡共用）；尺寸默认海报规格 */
internal fun drawBlurredCoverFill(
    canvas: Canvas,
    source: Bitmap,
    targetWidth: Int = POSTER_WIDTH,
    targetHeight: Int = POSTER_HEIGHT,
) {
    val smallWidth = 90
    val smallHeight = (smallWidth.toFloat() * source.height / source.width)
        .toInt().coerceAtLeast(1)
    val small = Bitmap.createScaledBitmap(source, smallWidth, smallHeight, true)
    val scale = maxOf(
        targetWidth.toFloat() / small.width,
        targetHeight.toFloat() / small.height,
    )
    val drawWidth = small.width * scale
    val drawHeight = small.height * scale
    val left = (targetWidth - drawWidth) / 2f
    val top = (targetHeight - drawHeight) / 2f
    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    canvas.drawBitmap(
        small,
        null,
        android.graphics.RectF(left, top, left + drawWidth, top + drawHeight),
        paint,
    )
    if (small != source) small.recycle()
}

internal fun darkenArgb(argb: Int, factor: Float): Int = AndroidColor.rgb(
    (AndroidColor.red(argb) * factor).toInt(),
    (AndroidColor.green(argb) * factor).toInt(),
    (AndroidColor.blue(argb) * factor).toInt(),
)

internal fun ellipsizeText(text: String, paint: TextPaint, maxWidth: Float): String {
    if (paint.measureText(text) <= maxWidth) return text
    var result = text
    while (result.isNotEmpty() && paint.measureText("$result…") > maxWidth) {
        result = result.dropLast(1)
    }
    return "$result…"
}

/** 写缓存并拉起系统分享图片（FileProvider 授权读；海报/故事卡共用） */
internal fun shareImageBitmap(context: Context, bitmap: Bitmap, chooserTitle: String): Boolean {
    return runCatching {
        val dir = File(context.cacheDir, "posters").apply { mkdirs() }
        val file = File(dir, "lyric-poster-${System.currentTimeMillis()}.jpg")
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

/**
 * 保存到相册：API 29+ 写 MediaStore Pictures/YieYuMusic（无需存储权限）；
 * 更低版本没有免权限写公共相册的路，落到 App 外部目录并如实告知路径，
 * 不为这一件事申请 WRITE_EXTERNAL_STORAGE。
 */
internal fun saveImageBitmapToGallery(
    context: Context,
    bitmap: Bitmap,
    baseName: String,
): String {
    val fileName = "$baseName-${System.currentTimeMillis()}.jpg"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return "保存失败，请重试"
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "已保存到相册 Pictures/YieYuMusic"
    }
    val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
        ?: return "保存失败：外部存储不可用"
    val file = File(dir, fileName)
    val written = runCatching {
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
    }.isSuccess
    return if (written) {
        "已保存到 ${file.absolutePath}（本机系统版本无法免权限写公共相册）"
    } else {
        "保存失败，请重试"
    }
}
