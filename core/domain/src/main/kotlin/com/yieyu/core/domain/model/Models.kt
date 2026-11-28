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

enum class AudioQuality(val apiValue: String) {
    STANDARD("standard"),
    HIGH("higher"),
    LOSSLESS("lossless"),
}

data class PlayUrl(
    val url: String,
    val quality: AudioQuality,
    val sizeBytes: Long? = null,
    val expiresAt: Long? = null,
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
