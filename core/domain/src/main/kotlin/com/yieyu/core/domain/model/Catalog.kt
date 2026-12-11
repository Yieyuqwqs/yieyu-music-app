package com.yieyu.core.domain.model

/**
 * 在线内容（歌单 / 专辑 / 歌手 / 榜单）。
 *
 * 这一组模型只描述**线上目录**，和 [LibrarySnapshot] 那组用户自己的数据严格分开：
 * 线上目录是只读的、会变的、可能随时 404；用户库是本地的、要能持久化、不能丢。
 * 混在一起是很多播放器最后数据打架的根因。
 */

/** 歌单 / 榜单的元信息（不含歌曲，歌曲按需分页取） */
data class OnlinePlaylist(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val description: String? = null,
    val trackCount: Int = 0,
    val playCount: Long = 0L,
    val creator: String? = null,
)

/** 榜单条目（榜单本身也是一个歌单，id 可以直接喂给 [OnlinePlaylist] 那条链路） */
data class ChartSummary(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val updateFrequency: String? = null,
)

/** 专辑摘要（歌手页的专辑网格用，不加载曲目） */
data class AlbumSummary(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val publishYear: String? = null,
    val source: com.yieyu.core.domain.repository.MusicPlatform =
        com.yieyu.core.domain.repository.MusicPlatform.NETEASE,
)

/** 专辑详情 */
data class AlbumDetail(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val publishYear: String? = null,
    val songs: List<Song> = emptyList(),
    val source: com.yieyu.core.domain.repository.MusicPlatform =
        com.yieyu.core.domain.repository.MusicPlatform.NETEASE,
)

/** 歌手详情：热门歌曲 + 专辑 */
data class ArtistDetail(
    val id: String,
    val name: String,
    val avatarUrl: String? = null,
    val albumCount: Int = 0,
    val hotSongs: List<Song> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    val source: com.yieyu.core.domain.repository.MusicPlatform =
        com.yieyu.core.domain.repository.MusicPlatform.NETEASE,
)

/**
 * 一页歌曲。
 *
 * [hasMore] 由调用方决定（数据层知道总数），UI 不需要自己算 offset 边界——
 * 算错一次就会重复加载或者永远加载不完。
 */
data class SongPage(
    val songs: List<Song> = emptyList(),
    val hasMore: Boolean = false,
)
