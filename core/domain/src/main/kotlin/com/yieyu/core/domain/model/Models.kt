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

    companion object {
        val EMPTY = Lyric()
    }
}
