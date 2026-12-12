package com.yieyu.feature.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongNoteLogic
import com.yieyu.core.domain.model.SongStory
import com.yieyu.core.domain.model.SongStoryLogic
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.repository.SongNoteRepository
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.darkenArgb
import com.yieyu.core.ui.ellipsizeText
import com.yieyu.core.ui.lyricTypeface
import com.yieyu.core.ui.saveImageBitmapToGallery
import com.yieyu.core.ui.shareImageBitmap
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 歌曲故事分享卡：封面 + 代表歌词句 + 本地收听数据（次数/累计/排名/笔记数）。
 * 数据全部真实：没听过的歌如实标注「还没留下收听记录」，不编造。
 * 绘图/保存/分享复用歌词海报设施（LyricPoster.kt 的 internal 助手）。
 */
@HiltViewModel
class SongStoryViewModel @Inject constructor(
    private val stats: ListeningStatsRepository,
    private val notes: SongNoteRepository,
) : ViewModel() {

    fun storyFor(song: Song, lyric: Lyric): SongStory = SongStoryLogic.build(
        song = song,
        lyric = lyric,
        stats = stats.snapshot.value,
        noteCount = SongNoteLogic.forSong(
            notes.notes.value,
            song.source.name,
            song.id,
        ).size,
    )

    /** 统计/笔记任一变化就 bump，卡片数据跟着刷新（播放中打开也能更新） */
    val dataVersion: kotlinx.coroutines.flow.StateFlow<Int> =
        kotlinx.coroutines.flow.combine(stats.snapshot, notes.notes) { _, _ -> 1 }
            .runningFold(0) { acc, _ -> acc + 1 }
            .stateIn(
                viewModelScope,
                kotlinx.coroutines.flow.SharingStarted.Eagerly,
                0,
            )
}

@Composable
fun SongStoryDialog(
    state: PlayerUiState,
    coverColor: Color,
    onDismiss: () -> Unit,
    viewModel: SongStoryViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val tokens = LocalYieYuTokens.current
    val scope = rememberCoroutineScope()
    val song = state.song
    val version by viewModel.dataVersion.collectAsStateWithLifecycle()
    val story = remember(song, state.lyric, version) {
        song?.let { viewModel.storyFor(it, state.lyric) }
    }
    var busy by remember { mutableStateOf(false) }

    val card by produceState<Bitmap?>(
        initialValue = null,
        story,
        tokens.settings,
        coverColor,
    ) {
        value = story?.let { data ->
            withContext(Dispatchers.IO) {
                runCatching {
                    renderSongStoryCard(
                        context = context.applicationContext,
                        story = data,
                        settings = tokens.settings,
                        fallbackColorArgb = coverColor.toArgb(),
                    )
                }.getOrNull()
            }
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
                Text("歌曲故事卡", style = MaterialTheme.typography.titleMedium)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(POSTER_WIDTH.toFloat() / POSTER_HEIGHT)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val bitmap = card
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "歌曲故事卡预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                }
                if (story != null && !story.hasListeningData) {
                    Text(
                        text = "这首歌还没留下收听记录，卡片上会如实标注；" +
                            "听完一次有效播放后再来，数据就有了。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text("关闭") }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        enabled = card != null && !busy,
                        onClick = {
                            val bitmap = card ?: return@TextButton
                            busy = true
                            scope.launch {
                                val message = withContext(Dispatchers.IO) {
                                    saveImageBitmapToGallery(
                                        context,
                                        bitmap,
                                        "YieYuMusic-story-${song?.title?.take(24) ?: "song"}",
                                    )
                                }
                                busy = false
                                Toast.makeText(context, message, Toast.LENGTH_SHORT)
                                    .show()
                            }
                        },
                    ) { Text("保存到相册") }
                    Button(
                        enabled = card != null && !busy,
                        onClick = {
                            val bitmap = card ?: return@Button
                            busy = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    shareImageBitmap(context, bitmap, "lyric-poster", "分享歌曲故事卡")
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

/** Canvas 绘制故事卡（IO 线程）：模糊封面底 + 封面方图 + 歌词句 + 数据行 */
private suspend fun renderSongStoryCard(
    context: Context,
    story: SongStory,
    settings: ThemeSettings,
    fallbackColorArgb: Int,
): Bitmap {
    val bitmap = Bitmap.createBitmap(POSTER_WIDTH, POSTER_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val background = loadLyricBackgroundBitmap(context, story.song, settings)
    if (background != null) {
        drawBlurredCoverFill(canvas, background)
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
    canvas.drawRect(
        0f,
        0f,
        POSTER_WIDTH.toFloat(),
        POSTER_HEIGHT.toFloat(),
        Paint().apply { color = AndroidColor.argb(130, 0, 0, 0) },
    )

    val margin = 96f
    val textWidth = (POSTER_WIDTH - margin * 2).toInt()

    // 封面方图居中偏上
    val coverSize = 460f
    val coverLeft = (POSTER_WIDTH - coverSize) / 2f
    val coverTop = 110f
    val coverRect = RectF(coverLeft, coverTop, coverLeft + coverSize, coverTop + coverSize)
    canvas.save()
    canvas.clipPath(
        android.graphics.Path().apply {
            addRoundRect(coverRect, 40f, 40f, android.graphics.Path.Direction.CW)
        },
    )
    if (background != null) {
        val scale = maxOf(coverSize / background.width, coverSize / background.height)
        val drawWidth = background.width * scale
        val drawHeight = background.height * scale
        canvas.drawBitmap(
            background,
            null,
            RectF(
                coverLeft + (coverSize - drawWidth) / 2f,
                coverTop + (coverSize - drawHeight) / 2f,
                coverLeft + (coverSize + drawWidth) / 2f,
                coverTop + (coverSize + drawHeight) / 2f,
            ),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
    } else {
        canvas.drawRect(
            coverRect,
            Paint().apply { color = darkenArgb(fallbackColorArgb, 0.8f) },
        )
        val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(200, 255, 255, 255)
            textSize = 200f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("♪", POSTER_WIDTH / 2f, coverTop + coverSize / 2f + 72f, notePaint)
    }
    canvas.restore()
    if (background != null && background != bitmap) background.recycle()

    var cursorY = coverTop + coverSize + 84f

    // 歌名 / 歌手
    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 52f
        typeface = settings.lyricTypeface(context, bold = true)
        textAlign = Paint.Align.CENTER
    }
    val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(205, 255, 255, 255)
        textSize = 38f
        typeface = settings.lyricTypeface(context, bold = false)
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText(
        ellipsizeText(story.song.title, titlePaint, textWidth.toFloat()),
        POSTER_WIDTH / 2f,
        cursorY,
        titlePaint,
    )
    cursorY += 56f
    canvas.drawText(
        ellipsizeText(story.song.artist, artistPaint, textWidth.toFloat()),
        POSTER_WIDTH / 2f,
        cursorY,
        artistPaint,
    )
    cursorY += 64f

    // 强调色小横线
    canvas.drawRoundRect(
        POSTER_WIDTH / 2f - 36f,
        cursorY - 30f,
        POSTER_WIDTH / 2f + 36f,
        cursorY - 20f,
        5f,
        5f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = settings.accentArgb },
    )

    // 代表歌词句（无歌词如实不画，不编造）
    story.lyricLine?.let { line ->
        val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            textSize = 46f
            typeface = settings.lyricTypeface(context, bold = true)
            setShadowLayer(10f, 0f, 3f, AndroidColor.argb(160, 0, 0, 0))
        }
        val layout = StaticLayout.Builder
            .obtain(line, 0, line.length, lyricPaint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, settings.lyricLineSpacing)
            .setMaxLines(3)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate(margin, cursorY)
        layout.draw(canvas)
        canvas.restore()
        cursorY += layout.height + 52f
    }

    // 收听数据行（无数据时是如实空态文案，见 SongStory.dataLines）
    val dataPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(225, 255, 255, 255)
        textSize = 38f
        typeface = settings.lyricTypeface(context, bold = false)
        textAlign = Paint.Align.CENTER
    }
    story.dataLines().forEach { line ->
        canvas.drawText(
            ellipsizeText(line, dataPaint, textWidth.toFloat()),
            POSTER_WIDTH / 2f,
            cursorY,
            dataPaint,
        )
        cursorY += 56f
    }

    val watermarkPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(130, 255, 255, 255)
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText("YieYu Music", POSTER_WIDTH / 2f, POSTER_HEIGHT - 64f, watermarkPaint)
    return bitmap
}
