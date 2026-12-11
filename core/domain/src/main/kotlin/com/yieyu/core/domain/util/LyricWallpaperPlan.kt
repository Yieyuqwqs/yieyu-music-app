package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.LyricLine

/**
 * 歌词壁纸的纯逻辑：选行窗口、文本清洗、画布尺寸钳制。
 * 渲染（Canvas/Bitmap/WallpaperManager）在 app 层，这里只决定
 * 「画什么、多大」，保证单测能钉住边界，渲染层不各自发挥。
 */
object LyricWallpaperPlan {

    /** 一次最多选几行：壁纸不是歌词页，太多行必然小到看不清 */
    const val MAX_LINES = 8

    /** 画布宽上限：再大只是浪费内存（壁纸服务还会再缩放） */
    const val MAX_WIDTH_PX = 1440

    /** 画布高上限 */
    const val MAX_HEIGHT_PX = 3200

    /** 系统没给期望尺寸时的默认画布（主流手机分辨率量级） */
    const val DEFAULT_WIDTH_PX = 1080
    const val DEFAULT_HEIGHT_PX = 2400

    data class CanvasSize(val widthPx: Int, val heightPx: Int)

    /**
     * 由系统期望壁纸尺寸（WallpaperManager.desiredMinimumWidth/Height，
     * 可能为 0 或异常大）钳制出实际画布：保持宽高比缩到上限内，
     * 宽高至少 720×1280 保证文字清晰。内存上限约
     * 1440×3200×4B ≈ 18MB（瞬时，设完即释放），常驻为零。
     */
    fun canvasSize(desiredWidthPx: Int, desiredHeightPx: Int): CanvasSize {
        var width = desiredWidthPx.takeIf { it > 0 } ?: DEFAULT_WIDTH_PX
        var height = desiredHeightPx.takeIf { it > 0 } ?: DEFAULT_HEIGHT_PX
        // 壁纸期望尺寸通常是「两屏宽」：竖屏手机上取一半宽更贴合单屏，
        // 但系统给了就尊重系统（它知道桌面怎么滚动），只做上限钳制。
        if (width > MAX_WIDTH_PX || height > MAX_HEIGHT_PX) {
            val scale = minOf(
                MAX_WIDTH_PX.toDouble() / width,
                MAX_HEIGHT_PX.toDouble() / height,
            )
            width = (width * scale).toInt().coerceAtLeast(1)
            height = (height * scale).toInt().coerceAtLeast(1)
        }
        return CanvasSize(
            widthPx = width.coerceAtLeast(720),
            heightPx = height.coerceAtLeast(1280),
        )
    }

    /**
     * 从歌词里取 [startIndex] 起 [count] 行做壁纸文本：
     * - 跳过空行（间奏标记不该占壁纸版面）；
     * - count 钳制到 1..[MAX_LINES]；
     * - startIndex 越界钳制到最后一行；
     * - 文本清洗：压空白、去掉首尾标点空白。
     * 歌词为空返回空列表，UI 如实空态，不生成只有歌名的假壁纸。
     */
    fun selectLines(
        lines: List<LyricLine>,
        startIndex: Int,
        count: Int,
    ): List<String> {
        val cleaned = lines.map { cleanLine(it.text) }
        val nonEmptyIndices = cleaned.indices.filter { cleaned[it].isNotEmpty() }
        if (nonEmptyIndices.isEmpty()) return emptyList()
        val wanted = count.coerceIn(1, MAX_LINES)
        val startPos = nonEmptyIndices.indexOfFirst { it >= startIndex }
            .takeIf { it >= 0 } ?: nonEmptyIndices.lastIndex
        return nonEmptyIndices
            .subList(startPos, minOf(startPos + wanted, nonEmptyIndices.size))
            .map { cleaned[it] }
    }

    /** 单行清洗：全角/半角空白压成单空格，首尾空白去掉 */
    fun cleanLine(text: String): String =
        text.replace(Regex("[\\s\\u3000]+"), " ").trim()

    /**
     * 字号档位（相对画布宽的比例）：行数越多字越小，
     * 保证选满 8 行也放得下、只选 1 行时够大够醒目。
     */
    fun fontSizeRatio(lineCount: Int): Float = when (lineCount.coerceIn(1, MAX_LINES)) {
        1 -> 0.085f
        2 -> 0.072f
        3 -> 0.062f
        4 -> 0.054f
        5, 6 -> 0.047f
        else -> 0.041f
    }
}
