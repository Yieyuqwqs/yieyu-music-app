package com.yieyu.music

// ALLOW_MEDIASTORE：仅把用户主动生成的报告图/壁纸图写入相册（insert），
// 不查询/不扫描本地媒体库

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.yieyu.core.domain.model.AnnualReport
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.LyricWallpaperPlan
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 年度报告分享图与歌词壁纸图的渲染 + 保存/分享。
 *
 * 渲染是纯 Canvas 绘制（不截屏 Compose）：尺寸固定、结果可预期，
 * 生成在 IO 线程，预览与分享用同一张 Bitmap，所见即所得。
 * 封面加载失败就用强调色渐变兜底，不让一张图因为网络挂掉。
 */
object CreativeImageRenderer {

    const val REPORT_WIDTH = 1080
    const val REPORT_HEIGHT = 1440

    // ---------------------------------------------------------- 年度报告图

    suspend fun renderAnnualReport(
        context: Context,
        report: AnnualReport,
        accentArgb: Int,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(
            REPORT_WIDTH, REPORT_HEIGHT, Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        val accent = accentArgb or 0xFF000000.toInt()
        val dark = darken(accent, 0.32f)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, REPORT_WIDTH.toFloat(), REPORT_HEIGHT.toFloat(),
                intArrayOf(dark, AndroidColor.rgb(16, 18, 26)),
                null, Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, REPORT_WIDTH.toFloat(), REPORT_HEIGHT.toFloat(), bgPaint)

        val margin = 84f
        var y = 118f
        y = drawText(
            canvas, "${report.year}", margin, y,
            textPaint(96f, AndroidColor.WHITE, bold = true),
        ) + 12f
        y = drawText(
            canvas, "年度听歌报告", margin, y,
            textPaint(44f, AndroidColor.WHITE, bold = true),
        ) + 10f
        y = drawText(
            canvas, "夜雨音乐 · 本地统计生成", margin, y,
            textPaint(28f, AndroidColor.argb(200, 255, 255, 255)),
        ) + 42f

        // 核心数字两列
        val hours = report.listenedMs / 3_600_000.0
        val stats = listOf(
            formatHours(hours) to "收听时长",
            "${report.playCount}" to "有效播放次数",
            "${report.activeDays}" to "有歌陪伴的天数",
            "${report.longestStreakDays}" to "最长连续收听（天）",
        )
        val colWidth = (REPORT_WIDTH - margin * 2) / 2f
        stats.chunked(2).forEach { row ->
            var rowBottom = y
            row.forEachIndexed { index, (value, label) ->
                val x = margin + index * colWidth
                var cellY = drawText(
                    canvas, value, x, y,
                    textPaint(60f, AndroidColor.WHITE, bold = true),
                )
                cellY = drawText(
                    canvas, label, x, cellY + 6f,
                    textPaint(28f, AndroidColor.argb(190, 255, 255, 255)),
                )
                rowBottom = maxOf(rowBottom, cellY)
            }
            y = rowBottom + 34f
        }

        // 每月分布柱状图
        y = drawText(
            canvas, "每月收听", margin, y,
            textPaint(34f, AndroidColor.WHITE, bold = true),
        ) + 18f
        val chartHeight = 118f
        val maxMonth = report.monthlyListenedMs.maxOrNull()?.coerceAtLeast(1L) ?: 1L
        val barAreaWidth = REPORT_WIDTH - margin * 2
        val barSlot = barAreaWidth / 12f
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val barDimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(70, 255, 255, 255)
        }
        val monthLabelPaint = textPaint(26f, AndroidColor.argb(180, 255, 255, 255))
        report.monthlyListenedMs.forEachIndexed { index, ms ->
            val barHeight = if (ms > 0L) {
                14f + (chartHeight - 14f) * ms / maxMonth
            } else {
                8f
            }
            val left = margin + index * barSlot + barSlot * 0.18f
            val right = margin + (index + 1) * barSlot - barSlot * 0.18f
            canvas.drawRoundRect(
                RectF(left, y + chartHeight - barHeight, right, y + chartHeight),
                10f, 10f,
                if (ms > 0L) barPaint else barDimPaint,
            )
            val label = "${index + 1}月"
            val labelWidth = monthLabelPaint.measureText(label)
            canvas.drawText(
                label,
                margin + index * barSlot + (barSlot - labelWidth) / 2f,
                y + chartHeight + 40f,
                monthLabelPaint,
            )
        }
        y += chartHeight + 62f

        // 榜单（口径脚注在图底，如实标注累计）
        if (report.topSongs.isNotEmpty()) {
            y = drawText(
                canvas, "最常听的歌", margin, y,
                textPaint(34f, AndroidColor.WHITE, bold = true),
            ) + 16f
            report.topSongs.take(5).forEachIndexed { index, stat ->
                val line = "${index + 1}. ${stat.song.title} — ${stat.song.artist}"
                y = drawEllipsized(
                    canvas, line, margin, y,
                    textPaint(33f, AndroidColor.argb(235, 255, 255, 255)),
                    REPORT_WIDTH - margin * 2 - 130f,
                )
                val countText = "${stat.playCount} 次"
                val countPaint = textPaint(30f, accent)
                canvas.drawText(
                    countText,
                    REPORT_WIDTH - margin - countPaint.measureText(countText),
                    y,
                    countPaint,
                )
                y += 14f
            }
            y += 10f
        }
        if (report.topArtists.isNotEmpty()) {
            val artists = report.topArtists.joinToString(" · ") { it.artist }
            y = drawEllipsized(
                canvas, "最常听的歌手：$artists", margin, y,
                textPaint(30f, AndroidColor.argb(220, 255, 255, 255)),
                REPORT_WIDTH - margin * 2,
            ) + 24f
        }

        // 脚注：数据口径如实写在图上，分享出去也不误导
        val footnote = buildString {
            append("时长/次数/天数按逐日记录统计；")
            append("歌曲与歌手榜为今年听过歌曲的累计播放次数。")
            report.firstActiveDayStartMs?.let { first ->
                val format = SimpleDateFormat("M月d日", Locale.CHINA)
                append("今年第一次听歌是 ${format.format(Date(first))}。")
            }
        }
        drawWrapped(
            canvas, footnote, margin, REPORT_HEIGHT - 118f,
            textPaint(26f, AndroidColor.argb(165, 255, 255, 255)),
            (REPORT_WIDTH - margin * 2).toInt(),
        )
        return bitmap
    }

    // ---------------------------------------------------------- 歌词壁纸图

    suspend fun renderLyricWallpaper(
        context: Context,
        song: Song,
        lines: List<String>,
        accentArgb: Int,
        desiredWidthPx: Int,
        desiredHeightPx: Int,
    ): Bitmap {
        val size = LyricWallpaperPlan.canvasSize(desiredWidthPx, desiredHeightPx)
        val bitmap = Bitmap.createBitmap(
            size.widthPx, size.heightPx, Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        val accent = accentArgb or 0xFF000000.toInt()

        val cover = loadCover(context, song.coverUrl, 720)
        if (cover != null) {
            drawCoverBlurred(canvas, cover, size.widthPx, size.heightPx)
            cover.recycle()
        } else {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, 0f, size.heightPx.toFloat(),
                    intArrayOf(darken(accent, 0.45f), AndroidColor.rgb(12, 14, 20)),
                    null, Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(
                0f, 0f, size.widthPx.toFloat(), size.heightPx.toFloat(), bgPaint,
            )
        }
        // 暗化遮罩保证歌词可读（封面再亮也不糊字）
        canvas.drawRect(
            0f, 0f, size.widthPx.toFloat(), size.heightPx.toFloat(),
            Paint().apply { color = AndroidColor.argb(120, 0, 0, 0) },
        )

        val margin = size.widthPx * 0.09f
        val textWidth = (size.widthPx - margin * 2).toInt()
        val fontSize = size.widthPx * LyricWallpaperPlan.fontSizeRatio(lines.size)
        val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            textSize = fontSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setShadowLayer(fontSize * 0.12f, 0f, fontSize * 0.04f, AndroidColor.argb(160, 0, 0, 0))
        }
        val layout = StaticLayout.Builder
            .obtain(lines.joinToString("\n"), 0, lines.sumOf { it.length } + lines.size - 1, lyricPaint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(fontSize * 0.55f, 1f)
            .build()
        canvas.save()
        canvas.translate(margin, (size.heightPx - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()

        // 底部歌名/歌手
        val titlePaint = textPaint(
            size.widthPx * 0.038f, AndroidColor.argb(235, 255, 255, 255), bold = true,
        )
        val artistPaint = textPaint(
            size.widthPx * 0.032f, AndroidColor.argb(190, 255, 255, 255),
        )
        val bottomY = size.heightPx - size.heightPx * 0.07f
        drawCenteredEllipsized(
            canvas, song.title, size.widthPx / 2f, bottomY - size.widthPx * 0.05f,
            titlePaint, textWidth.toFloat(),
        )
        drawCenteredEllipsized(
            canvas, song.artist, size.widthPx / 2f, bottomY,
            artistPaint, textWidth.toFloat(),
        )
        return bitmap
    }

    // ---------------------------------------------------------- 保存 / 分享

    /** 保存到相册 Pictures/YieYuMusic；返回给用户看的结果文案 */
    fun saveToGallery(context: Context, bitmap: Bitmap, baseName: String): String {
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
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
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

    /** 写缓存并拉起系统分享（复用歌词海报的 FileProvider 目录） */
    fun shareImage(context: Context, bitmap: Bitmap, baseName: String): Boolean {
        return runCatching {
            val dir = File(context.cacheDir, "posters").apply { mkdirs() }
            val file = File(dir, "$baseName-${System.currentTimeMillis()}.jpg")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(intent, "分享图片")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
    }

    // -------------------------------------------------------------- 绘制工具

    private fun textPaint(sizePx: Float, color: Int, bold: Boolean = false): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = sizePx
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

    /** 在 [x],[topY]（顶部）画一行，返回底部 y */
    private fun drawText(
        canvas: Canvas,
        text: String,
        x: Float,
        topY: Float,
        paint: TextPaint,
    ): Float {
        val baseline = topY - paint.fontMetrics.ascent
        canvas.drawText(text, x, baseline, paint)
        return baseline + paint.fontMetrics.descent
    }

    private fun drawEllipsized(
        canvas: Canvas,
        text: String,
        x: Float,
        topY: Float,
        paint: TextPaint,
        maxWidth: Float,
    ): Float = drawText(canvas, ellipsize(text, paint, maxWidth), x, topY, paint)

    private fun drawCenteredEllipsized(
        canvas: Canvas,
        text: String,
        centerX: Float,
        baselineY: Float,
        paint: TextPaint,
        maxWidth: Float,
    ) {
        val shown = ellipsize(text, paint, maxWidth)
        canvas.drawText(shown, centerX - paint.measureText(shown) / 2f, baselineY, paint)
    }

    private fun drawWrapped(
        canvas: Canvas,
        text: String,
        x: Float,
        topY: Float,
        paint: TextPaint,
        widthPx: Int,
    ) {
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(8f, 1f)
            .build()
        canvas.save()
        canvas.translate(x, topY)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun ellipsize(text: String, paint: TextPaint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var result = text
        while (result.isNotEmpty() && paint.measureText("$result…") > maxWidth) {
            result = result.dropLast(1)
        }
        return "$result…"
    }

    private fun formatHours(hours: Double): String = when {
        hours >= 100 -> "${hours.toInt()} 小时"
        hours >= 1 -> String.format(Locale.CHINA, "%.1f 小时", hours)
        else -> "${(hours * 60).toInt()} 分钟"
    }

    private fun darken(argb: Int, factor: Float): Int = AndroidColor.rgb(
        (AndroidColor.red(argb) * factor).toInt(),
        (AndroidColor.green(argb) * factor).toInt(),
        (AndroidColor.blue(argb) * factor).toInt(),
    )

    private suspend fun loadCover(
        context: Context,
        coverUrl: String?,
        sizePx: Int,
    ): Bitmap? {
        val url = coverUrl?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val request = ImageRequest.Builder(context)
                .data(url)
                .size(sizePx)
                .allowHardware(false)
                .build()
            val result = context.imageLoader.execute(request)
            (result as? SuccessResult)?.drawable?.let { drawable ->
                val bitmap = Bitmap.createBitmap(
                    drawable.intrinsicWidth.coerceAtLeast(1),
                    drawable.intrinsicHeight.coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap
            }
        }.getOrNull()
    }

    /** 封面缩小再放大铺满 = 便宜的模糊（同歌词海报的做法） */
    private fun drawCoverBlurred(
        canvas: Canvas,
        cover: Bitmap,
        width: Int,
        height: Int,
    ) {
        val smallWidth = 48
        val smallHeight = (48f * cover.height / cover.width).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(cover, smallWidth, smallHeight, true)
        val scale = maxOf(
            width.toFloat() / small.width,
            height.toFloat() / small.height,
        )
        val drawWidth = small.width * scale
        val drawHeight = small.height * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(
            small,
            Rect(0, 0, small.width, small.height),
            RectF(left, top, left + drawWidth, top + drawHeight),
            paint,
        )
        if (small != cover) small.recycle()
    }

    /** 从字节解码封面（标签编辑预览用），限制尺寸防大图爆内存 */
    fun decodeCoverPreview(bytes: ByteArray, maxSizePx: Int = 512): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxSizePx ||
            bounds.outHeight / sample > maxSizePx
        ) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
