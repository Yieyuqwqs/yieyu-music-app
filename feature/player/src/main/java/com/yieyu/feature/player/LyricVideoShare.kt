package com.yieyu.feature.player

// ALLOW_MEDIASTORE：仅把用户主动生成的歌词视频写入相册（insert），不查询/不扫描本地媒体库

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongNoteLogic
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.LyricVideoPlan
import com.yieyu.core.domain.util.LyricVideoSegment
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.darkenArgb
import com.yieyu.core.ui.ellipsizeText
import com.yieyu.core.ui.lyricTypeface
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 歌词视频分享：选起始行 + 时长档位，MediaCodec 编码 H.264 MP4 （720×1280 竖屏，
 * 封面模糊背景 + 当前行大字 + 前后行弱显 + 进度条）。 */
@Composable
fun LyricVideoDialog(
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

    var startIndex by remember(song?.id, lines) {
        mutableIntStateOf(
            lines.indexOfLast { it.timeMs <= positionFlow.value }.coerceAtLeast(0),
        )
    }
    var durationSec by remember { mutableIntStateOf(30) }
    val segment = remember(lines, startIndex, durationSec, state.durationMs) {
        LyricVideoPlan.plan(lines, startIndex, durationSec, state.durationMs)
    }

    var encoding by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var resultFile by remember { mutableStateOf<File?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var encodeJob by remember { mutableStateOf<Job?>(null) }

    val listState = rememberLazyListState()
    LaunchedEffect(Unit) {
        startIndex.takeIf { it > 0 }?.let { listState.scrollToItem(it) }
    }

    Dialog(onDismissRequest = {
        encoding.takeUnless { it }?.let { onDismiss() }
    }) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("歌词视频", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "封面 + 歌词滚动的竖屏视频。无声：本机没有这首歌的音频文件可混流，" +
                        "生成的是纯画面，适合配文案发动态。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    text = "从哪一行开始",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 140.dp),
                ) {
                    itemsIndexed(lines, key = { index, line -> "$index|${line.timeMs}" }) {
                        index, line ->
                        val selected = index == startIndex
                        Text(
                            text = "${SongNoteLogic.formatPosition(line.timeMs)}  ${line.text}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = listOf(
                                FontWeight.Normal, FontWeight.SemiBold,
                            )[selected.compareTo(false)],
                            color = listOf(
                                MaterialTheme.colorScheme.onSurface,
                                MaterialTheme.colorScheme.primary,
                            )[selected.compareTo(false)],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    listOf(
                                        Color.Transparent,
                                        MaterialTheme.colorScheme.primary
                                            .copy(alpha = 0.14f),
                                    )[selected.compareTo(false)],
                                )
                                .clickable(enabled = !encoding) { startIndex = index }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                Text(
                    text = "时长",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LyricVideoPlan.DURATION_OPTIONS_SEC.forEach { option ->
                        CapsuleChip(
                            selected = durationSec == option,
                            enabled = !encoding,
                            onClick = { durationSec = option },
                        ) {
                            Text(option.takeIf { it == 0 }?.let { "到结尾" }
                                ?: "${option} 秒")
                        }
                    }
                }
                Text(
                    text = when {
                        segment == null ->
                            "从这一行起剩余太短，生成不了，换一行或选更短时长"
                        durationSec == 0 ->
                            "实际 ${segment.durationMs / 1000} 秒（最长 90 秒）· ${segment.lines.size} 行歌词"
                        segment.durationMs < durationSec * 1000L ->
                            "实际 ${segment.durationMs / 1000} 秒（歌曲剩余不足 ${durationSec} 秒）· ${segment.lines.size} 行歌词"
                        else ->
                            "实际 ${segment.durationMs / 1000} 秒 · ${segment.lines.size} 行歌词"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                encoding.takeIf { it }?.let { _ ->
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "编码中 ${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                errorText?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                (resultFile != null && !encoding).takeIf { it }?.let { _ ->
                    Text(
                        text = "视频已生成，可以保存或分享",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    encoding.takeIf { it }?.let {
                        TextButton(onClick = { encodeJob?.cancel() }) { Text("取消编码") }
                    } ?: TextButton(onClick = onDismiss) { Text("关闭") }
                    Spacer(Modifier.weight(1f))
                    (resultFile != null && !encoding).takeIf { it }?.let { _ ->
                        TextButton(onClick = {
                            val file = resultFile ?: return@TextButton
                            scope.launch {
                                val message = withContext(Dispatchers.IO) {
                                    saveVideoToGallery(context, file, song)
                                }
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("保存到相册") }
                        Button(onClick = {
                            val file = resultFile ?: return@Button
                            shareVideo(context, file).takeUnless { it }?.let {
                                Toast.makeText(
                                    context,
                                    "分享失败，可以先保存到相册",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }) { Text("分享") }
                    } ?: run {
                        Button(
                            enabled = segment != null && song != null && !encoding,
                            onClick = {
                                val plan = segment ?: return@Button
                                val targetSong = song ?: return@Button
                                encoding = true
                                progress = 0f
                                errorText = null
                                resultFile = null
                                encodeJob = scope.launch {
                                    val outcome = runCatching {
                                        withContext(Dispatchers.Default) {
                                            encodeLyricVideo(
                                                context = context.applicationContext,
                                                song = targetSong,
                                                segment = plan,
                                                settings = tokens.settings,
                                                fallbackColorArgb = coverColor.toArgb(),
                                                onProgress = { value ->
                                                    scope.launch { progress = value }
                                                },
                                            )
                                        }
                                    }
                                    encoding = false
                                    outcome.onSuccess { file -> resultFile = file }
                                        .onFailure { error ->
                                            errorText = (error as? CancellationException)
                                                ?.let { "已取消编码" }
                                                ?: "编码失败：" +
                                                (error.message
                                                    ?: error.javaClass.simpleName)
                                        }
                                }
                            },
                        ) { Text("生成视频") }
                    }
                }
            }
        }
    }
}

private const val VIDEO_WIDTH = 720
private const val VIDEO_HEIGHT = 1280
private const val VIDEO_BITRATE = 2_500_000

/** 编码主循环（Default 线程调用）：逐帧 Canvas 绘制 → YUV420 → MediaCodec
 * H.264 → MediaMuxer MP4。 */
internal suspend fun encodeLyricVideo(
    context: Context,
    song: Song,
    segment: LyricVideoSegment,
    settings: ThemeSettings,
    fallbackColorArgb: Int,
    onProgress: (Float) -> Unit,
): File {
    val dir = File(context.cacheDir, "lyric-videos").apply { mkdirs() }
    // 只留最新一份，旧视频不堆缓存
    dir.listFiles()?.forEach { it.delete() }
    val output = File(dir, "lyric-video-${System.currentTimeMillis()}.mp4")

    val staticLayer = renderVideoStaticLayer(context, song, settings, fallbackColorArgb)
    val frameBitmap = Bitmap.createBitmap(VIDEO_WIDTH, VIDEO_HEIGHT, Bitmap.Config.ARGB_8888)
    val frameCanvas = Canvas(frameBitmap)
    val pixels = IntArray(VIDEO_WIDTH * VIDEO_HEIGHT)
    val renderer = LyricVideoFrameRenderer(context, segment, settings)

    var codec: MediaCodec? = null
    var muxer: MediaMuxer? = null
    try {
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            VIDEO_WIDTH,
            VIDEO_HEIGHT,
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, segment.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        fun drain(endOfStream: Boolean) {
            while (true) {
                val index = codec!!.dequeueOutputBuffer(
                    bufferInfo,
                    listOf(0L, 10_000L)[endOfStream.compareTo(false)],
                )
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "编码器输出格式重复变化" }
                        trackIndex = muxer!!.addTrack(codec!!.outputFormat)
                        muxer!!.start()
                        muxerStarted = true
                    }
                    index >= 0 -> {
                        val buffer = codec!!.getOutputBuffer(index)
                        buffer?.takeIf { bufferInfo.size > 0 && muxerStarted }
                            ?.let { output ->
                                output.position(bufferInfo.offset)
                                output.limit(bufferInfo.offset + bufferInfo.size)
                                muxer!!.writeSampleData(
                                    trackIndex, output, bufferInfo,
                                )
                            }
                        val eos = bufferInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec!!.releaseOutputBuffer(index, false)
                        eos.takeIf { it }?.let { return }
                    }
                    else -> return
                }
            }
        }

        val frameCount = segment.frameCount
        for (frame in 0 until frameCount) {
            currentCoroutineContext().ensureActive()
            val offsetMs = frame * 1000L / segment.fps
            frameCanvas.drawBitmap(staticLayer, 0f, 0f, null)
            renderer.draw(frameCanvas, offsetMs)
            frameBitmap.getPixels(pixels, 0, VIDEO_WIDTH, 0, 0, VIDEO_WIDTH, VIDEO_HEIGHT)

            val inputIndex = codec.dequeueInputBuffer(10_000)
            check(inputIndex >= 0) { "编码器输入队列超时" }
            val image = codec.getInputImage(inputIndex)
                ?: error("编码器不支持 YUV 输入面")
            fillYuv420(image, pixels, VIDEO_WIDTH, VIDEO_HEIGHT)
            codec.queueInputBuffer(
                inputIndex,
                0,
                VIDEO_WIDTH * VIDEO_HEIGHT * 3 / 2,
                segment.framePtsUs(frame),
                0,
            )
            drain(endOfStream = false)
            onProgress((frame + 1).toFloat() / frameCount)
        }

        val eosIndex = codec.dequeueInputBuffer(10_000)
        check(eosIndex >= 0) { "编码器输入队列超时" }
        codec.queueInputBuffer(
            eosIndex,
            0,
            0,
            segment.framePtsUs(frameCount),
            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
        )
        drain(endOfStream = true)
        check(muxerStarted && output.length() > 0L) { "编码器没有产出数据" }
        return output
    } catch (error: Throwable) {
        output.delete()
        throw error
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        staticLayer.recycle()
        frameBitmap.recycle()
    }
}

/** ARGB 像素填进编码器 YUV420Flexible 输入面（BT.601 有限范围，色度 2×2 采样） */
internal fun fillYuv420(
    image: android.media.Image,
    pixels: IntArray,
    width: Int,
    height: Int,
) {
    val planes = image.planes
    val yPlane = planes[0]
    val uPlane = planes[1]
    val vPlane = planes[2]
    val yBuffer = yPlane.buffer
    val uBuffer = uPlane.buffer
    val vBuffer = vPlane.buffer
    for (row in 0 until height) {
        val rowOffset = row * width
        val yRowOffset = row * yPlane.rowStride
        for (col in 0 until width) {
            val pixel = pixels[rowOffset + col]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
            yBuffer.put(yRowOffset + col * yPlane.pixelStride, y.toByte())
            (row % 2 == 0 && col % 2 == 0).takeIf { it }?.let {
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                val chromaIndex = (row / 2) * uPlane.rowStride +
                    (col / 2) * uPlane.pixelStride
                uBuffer.put(chromaIndex, u.coerceIn(0, 255).toByte())
                val vIndex = (row / 2) * vPlane.rowStride +
                    (col / 2) * vPlane.pixelStride
                vBuffer.put(vIndex, v.coerceIn(0, 255).toByte())
            }
        }
    }
}

/** 静态层：模糊封面背景 + 暗化 + 封面方图 + 歌名/歌手，逐帧只画歌词与进度 */
private suspend fun renderVideoStaticLayer(
    context: Context,
    song: Song,
    settings: ThemeSettings,
    fallbackColorArgb: Int,
): Bitmap {
    val bitmap = Bitmap.createBitmap(VIDEO_WIDTH, VIDEO_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val background = loadLyricBackgroundBitmap(context, song, settings)
    background?.let {
        drawBlurredCoverFill(canvas, it, VIDEO_WIDTH, VIDEO_HEIGHT)
    } ?: run {
        val paint = Paint().apply {
            shader = LinearGradient(
                0f,
                0f,
                0f,
                VIDEO_HEIGHT.toFloat(),
                darkenArgb(fallbackColorArgb, 0.55f),
                AndroidColor.BLACK,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, VIDEO_WIDTH.toFloat(), VIDEO_HEIGHT.toFloat(), paint)
    }
    canvas.drawRect(
        0f,
        0f,
        VIDEO_WIDTH.toFloat(),
        VIDEO_HEIGHT.toFloat(),
        Paint().apply { color = AndroidColor.argb(120, 0, 0, 0) },
    )

    // 封面方图（圆角裁切）；没有封面就画强调色占位块 + 音符字
    val coverSize = 420f
    val coverLeft = (VIDEO_WIDTH - coverSize) / 2f
    val coverTop = 150f
    val coverRect = RectF(coverLeft, coverTop, coverLeft + coverSize, coverTop + coverSize)
    canvas.save()
    val clipPath = android.graphics.Path().apply {
        addRoundRect(coverRect, 36f, 36f, android.graphics.Path.Direction.CW)
    }
    canvas.clipPath(clipPath)
    background?.let { cover ->
        val scale = maxOf(coverSize / cover.width, coverSize / cover.height)
        val drawWidth = cover.width * scale
        val drawHeight = cover.height * scale
        canvas.drawBitmap(
            cover,
            null,
            RectF(
                coverLeft + (coverSize - drawWidth) / 2f,
                coverTop + (coverSize - drawHeight) / 2f,
                coverLeft + (coverSize + drawWidth) / 2f,
                coverTop + (coverSize + drawHeight) / 2f,
            ),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
    } ?: run {
        canvas.drawRect(
            coverRect,
            Paint().apply { color = darkenArgb(fallbackColorArgb, 0.8f) },
        )
        val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(200, 255, 255, 255)
            textSize = 180f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("♪", VIDEO_WIDTH / 2f, coverTop + coverSize / 2f + 64f, notePaint)
    }
    canvas.restore()
    background?.recycleUnlessSameAs(bitmap)

    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 44f
        typeface = settings.lyricTypeface(context, bold = true)
        textAlign = Paint.Align.CENTER
    }
    val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(205, 255, 255, 255)
        textSize = 34f
        typeface = settings.lyricTypeface(context, bold = false)
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText(
        ellipsizeText(song.title, titlePaint, VIDEO_WIDTH - 120f),
        VIDEO_WIDTH / 2f,
        VIDEO_HEIGHT - 150f,
        titlePaint,
    )
    canvas.drawText(
        ellipsizeText(song.artist, artistPaint, VIDEO_WIDTH - 120f),
        VIDEO_WIDTH / 2f,
        VIDEO_HEIGHT - 96f,
        artistPaint,
    )
    val watermarkPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(130, 255, 255, 255)
        textSize = 26f
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText("YieYu Music", VIDEO_WIDTH / 2f, VIDEO_HEIGHT - 44f, watermarkPaint)
    return bitmap
}

/** 逐帧歌词绘制：当前行大字居中，前后行弱显，底部进度条；布局预计算不逐帧排版 */
private class LyricVideoFrameRenderer(
    context: Context,
    private val segment: LyricVideoSegment,
    settings: ThemeSettings,
) {
    private val margin = 64f
    private val textWidth = (VIDEO_WIDTH - margin * 2).toInt()
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = settings.accentArgb
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.argb(70, 255, 255, 255)
    }

    private val currentLayouts: List<StaticLayout> = segment.lines.map { line ->
        layout(line.text, 52f, AndroidColor.WHITE, settings, context, bold = true)
    }
    private val sideLayouts: List<StaticLayout> = segment.lines.map { line ->
        layout(
            line.text,
            34f,
            AndroidColor.argb(150, 255, 255, 255),
            settings,
            context,
            bold = false,
        )
    }

    private fun layout(
        text: String,
        sizePx: Float,
        color: Int,
        settings: ThemeSettings,
        context: Context,
        bold: Boolean,
    ): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = sizePx
            typeface = settings.lyricTypeface(context, bold = bold)
            setShadowLayer(8f, 0f, 2f, AndroidColor.argb(160, 0, 0, 0))
        }
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, settings.lyricLineSpacing)
            .build()
    }

    fun draw(canvas: Canvas, offsetMs: Long) {
        val active = segment.activeLineIndexAt(offsetMs)
        val centerY = VIDEO_HEIGHT * 0.62f
        active.takeIf { it >= 0 }?.also {
            // 换行入场：300ms 内从下方 24px 升到位置（只动 translate，不重排版）
            val sinceLineMs = offsetMs - segment.lines[active].timeMs
            val rise = (1f - (sinceLineMs / 300f).coerceIn(0f, 1f)) * 24f
            val current = currentLayouts[active]
            canvas.save()
            canvas.translate(margin, centerY - current.height / 2f + rise)
            current.draw(canvas)
            canvas.restore()

            sideLayouts.getOrNull(active - 1)?.let { previous ->
                canvas.save()
                canvas.translate(margin, centerY - current.height / 2f - previous.height - 36f)
                previous.draw(canvas)
                canvas.restore()
            }
            sideLayouts.getOrNull(active + 1)?.let { next ->
                canvas.save()
                canvas.translate(margin, centerY + current.height / 2f + 36f)
                next.draw(canvas)
                canvas.restore()
            }
        } ?: run {
            // 前奏：第一行弱显预告
            sideLayouts.firstOrNull()?.let { first ->
                canvas.save()
                canvas.translate(margin, centerY - first.height / 2f)
                first.draw(canvas)
                canvas.restore()
            }
        }

        // 进度条（片段进度，不是整首歌进度）
        val barLeft = margin
        val barRight = VIDEO_WIDTH - margin
        val barY = VIDEO_HEIGHT - 210f
        canvas.drawRoundRect(barLeft, barY, barRight, barY + 6f, 3f, 3f, trackPaint)
        val filled = barLeft + (barRight - barLeft) * segment.progressAt(offsetMs)
        filled.takeIf { it > barLeft }?.let {
            canvas.drawRoundRect(barLeft, barY, it, barY + 6f, 3f, 3f, accentPaint)
        }
    }
}

/** 保存到相册 Movies/YieYuMusic（API 29+ 免权限；低版本落 App 外部目录并如实告知） */
private fun saveVideoToGallery(context: Context, file: File, song: Song?): String {
    val fileName = "YieYuMusic-${song?.title?.take(24) ?: "lyric"}-" +
        "${System.currentTimeMillis()}.mp4"
    Build.VERSION.SDK_INT.takeIf { it >= Build.VERSION_CODES.Q }?.let {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/YieYuMusic",
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri: Uri = resolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            values,
        ) ?: return "保存失败：相册不接受写入"
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: error("no output stream")
        }.isSuccess
        written.takeUnless { it }?.let {
            runCatching { resolver.delete(uri, null, null) }
            return "保存失败，请重试"
        }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "已保存到相册 Movies/YieYuMusic"
    }
    val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        ?: return "保存失败：外部存储不可用"
    val target = File(dir, fileName)
    val written = runCatching { file.copyTo(target, overwrite = true) }.isSuccess
    return written.takeIf { it }?.let {
        "已保存到 ${target.absolutePath}（本机系统版本无法免权限写公共相册）"
    } ?: "保存失败，请重试"
}

private fun shareVideo(context: Context, file: File): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(intent, "分享歌词视频")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    true
}.getOrDefault(false)
