package com.yieyu.core.domain.model

/** 领域模型：纯 Kotlin，不依赖 Android / Retrofit / Media3 */
data class Song(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long = 0L,
)

/** 音质档位：apiValue 会原样作为 quality 参数传给自建 API */
enum class AudioQuality(val apiValue: String, val label: String) {
    STANDARD("standard", "128k"),
    HIGH("exhigh", "320k"),
    FLAC("lossless", "FLAC"),
    FLAC_24BIT("hires", "FLAC 24bit"),
    MASTER("jymaster", "Master"),
}

/** 解析出的播放源：直链 + 该直链需要的请求头（防 403） */
data class PlayUrl(
    val url: String,
    val quality: AudioQuality,
    val sizeBytes: Long? = null,
    val expiresAt: Long? = null,
    val headers: Map<String, String> = emptyMap(),
)

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
)

data class Lyric(val lines: List<LyricLine> = emptyList()) {

    fun lineAt(positionMs: Long): LyricLine? = lines.lastOrNull { it.timeMs <= positionMs }

    /**
     * 把「翻译歌词」按时间对齐合并进来（C 解析器分别解析正文与译文）。
     *
     * 两边的行数是各自独立的，时间戳可能差几十毫秒，所以用容差匹配而不是相等匹配。
     * 匹配不上的行保留原文、译文为 null —— 缺译文比错位好。
     */
    fun withTranslation(translation: Lyric, toleranceMs: Long = 60L): Lyric {
        if (lines.isEmpty() || translation.lines.isEmpty()) return this
        val byTime = translation.lines
        return copy(
            lines = lines.map { line ->
                val hit = byTime.firstOrNull { kotlin.math.abs(it.timeMs - line.timeMs) <= toleranceMs }
                if (hit == null || hit.text == line.text) line else line.copy(translation = hit.text)
            },
        )
    }

    companion object {
        val EMPTY = Lyric()
    }
}
