package com.yieyu.core.network.mock

import com.yieyu.core.network.model.AlbumEntity
import com.yieyu.core.network.model.ArtistEntity
import com.yieyu.core.network.model.SongEntity

/**
 * 内置演示数据：不需要真实后端也能跑通"搜索 -> 播放 -> 通知栏切歌"。
 * 音频用 SoundHelix 的公开示例 MP3，封面用 picsum。
 */
internal object MockData {

    private val specs = listOf(
        Triple("夜航星", "示例乐队", 212_000L),
        Triple("海边的旧唱片", "示例乐队", 236_000L),
        Triple("城市夜行者", "Mock Player", 198_000L),
        Triple("夏末回声", "Mock Player", 254_000L),
        Triple("雨落电台", "Demo Trio", 187_000L),
        Triple("旧城慢摇", "Demo Trio", 231_000L),
        Triple("凌晨四点的地铁", "Mock Player", 268_000L),
        Triple("纸飞机", "示例乐队", 176_000L),
        Triple("山雾", "Demo Trio", 245_000L),
        Triple("玻璃海", "Mock Player", 209_000L),
        Triple("北纬三十度", "示例乐队", 222_000L),
        Triple("晚安曲", "Demo Trio", 193_000L),
    )

    val songs: List<SongEntity> = specs.mapIndexed { index, spec ->
        song(1001 + index, spec.first, spec.second, spec.third)
    }

    private fun song(id: Int, title: String, artist: String, durationMs: Long): SongEntity =
        SongEntity(
            id = id.toString(),
            name = title,
            artists = listOf(ArtistEntity(id = "artist-$id", name = artist)),
            album = AlbumEntity(
                id = "album-$id",
                name = "示例专辑",
                coverUrl = "https://picsum.photos/seed/yieyu$id/600/600",
            ),
            durationMs = durationMs,
        )

    /** 4 个示例音频轮转使用 */
    fun audioUrl(songId: String): String {
        val raw = songId.toIntOrNull() ?: 1001
        val track = Math.floorMod(raw - 1001, 4) + 1
        return "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-$track.mp3"
    }

    const val LRC: String = """
[00:00.00]示例歌词 · 由 Mock 接口返回
[00:06.50]这一行只是用来验证歌词解析
[00:13.00]时间轴按 LRC 时间戳提取
[00:19.50]由 C 解析器完成，失败回落 Kotlin
[00:26.00]播放地址走 PlayUrlProvider 懒解析
[00:32.50]通知栏按钮由 MediaSession 提供
[00:39.00]切歌由 ExoPlayer playlist 完成
[00:45.50]到这里核心链路就通了
    """
}
