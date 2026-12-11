package com.yieyu.core.player.service

import kotlin.math.max
import kotlin.math.min

/**
 * 媒体通知要显示什么：**纯计算**，不碰 Android 类，可在 JVM 单测里钉死。
 *
 * 渲染归系统 MediaStyle（见 [YieyuMediaNotificationProvider] 的取舍说明），
 * 这里只决定三行文案的层级与封面强调色——这两件事错了不会崩，
 * 只会让人看到"标题副标题颠倒 / 空副标题 / 浅色封面配白字看不见"。
 */
object NotificationPaint {

    /**
     * 系统媒体模板的三行：标题（歌名）/ 正文（歌手）/ 副行（专辑）。
     * [subText] 为 null 时整行不出现，不留空白占位。
     */
    data class Content(
        val title: String,
        val text: String,
        val subText: String?,
    )

    const val UNKNOWN_TITLE = "未在播放"

    /**
     * 文案层级只有一个数据源：歌名永远是标题，歌手永远是正文，
     * 专辑只进副行。歌手缺失时专辑顶到正文（副行随之消失，避免同一词出现两次）；
     * 专辑与歌手同名时副行也不重复。
     */
    fun content(
        title: CharSequence?,
        artist: CharSequence?,
        album: CharSequence?,
    ): Content {
        val cleanTitle = title?.toString()?.trim().orEmpty()
        val cleanArtist = artist?.toString()?.trim().orEmpty()
        val cleanAlbum = album?.toString()?.trim().orEmpty()
        return Content(
            title = cleanTitle.ifEmpty { UNKNOWN_TITLE },
            text = cleanArtist.ifEmpty { cleanAlbum },
            subText = cleanAlbum.takeIf { it.isNotEmpty() && cleanArtist.isNotEmpty() && it != cleanArtist },
        )
    }

    /**
     * 从封面采样像素算强调色（colorized 通知的背景色）。
     *
     * 按饱和度加权平均：灰白像素权重低，封面的主色调才算数；
     * 全透明/无像素时返回 null，调用方退回主题强调色。
     * 明度夹在 [MIN_LUMINANCE]..[MAX_LUMINANCE]：太浅的封面（白底专辑图）
     * 直接当背景会让系统选的浅色文字糊掉，太深又和纯黑通知无区别。
     */
    fun accentColor(pixels: IntArray): Int? {
        var weightSum = 0.0
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        for (pixel in pixels) {
            val alpha = pixel ushr 24
            if (alpha < 128) continue
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val saturation = (max(r, max(g, b)) - min(r, min(g, b))) / 255.0
            val weight = 0.15 + saturation
            weightSum += weight
            red += r * weight
            green += g * weight
            blue += b * weight
        }
        if (weightSum == 0.0) return null
        var r = red / weightSum
        var g = green / weightSum
        var b = blue / weightSum
        val luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
        val scale = when {
            luminance > MAX_LUMINANCE -> MAX_LUMINANCE / luminance
            luminance in 0.001..MIN_LUMINANCE -> MIN_LUMINANCE / luminance
            else -> 1.0
        }
        r = (r * scale).coerceAtMost(255.0)
        g = (g * scale).coerceAtMost(255.0)
        b = (b * scale).coerceAtMost(255.0)
        return (0xFF shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or b.toInt()
    }

    private const val MIN_LUMINANCE = 0.12
    private const val MAX_LUMINANCE = 0.5
}
