package com.yieyu.core.domain.model

/** 在线内容（歌单 / 专辑 / 歌手 / 榜单）。 */

/** 歌单 / 榜单的元信息（不含歌曲，歌曲按需分页取） */
data class OnlinePlaylist(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val description: String? = null,
    val trackCount: Int = 0,
    val playCount: Long = 0L,
    val creator: String? = null,
    /** 歌单来自哪个平台：构造点必须传真实来源，不给默认平台冒充 */
    val source: com.yieyu.core.domain.repository.MusicPlatform,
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
    /** 专辑搜索给的歌手名/id 与曲目数；歌手页网格不给时保持空/0 */
    val artist: String? = null,
    val artistId: String? = null,
    val songCount: Int = 0,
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

/** 百科小节（标题 + 正文），如「主要成就」「代表作品」；平台给什么展示什么 */
data class ArtistWikiSection(
    val title: String,
    val text: String,
)

/** 相似/相关歌手摘要：可点进歌手页（有 id 用 id，没有靠名字降级搜） */
data class ArtistSummary(
    val id: String? = null,
    val name: String,
    val avatarUrl: String? = null,
    /** 与当前歌手的关系说明（如「合作 3 首」），如实标注来源，不冒充平台推荐 */
    val relation: String? = null,
    /** 歌手搜索给的专辑数/歌曲数/别名；平台不给保持 0/空 */
    val albumCount: Int = 0,
    val songCount: Int = 0,
    val aliases: List<String> = emptyList(),
    val source: com.yieyu.core.domain.repository.MusicPlatform =
        com.yieyu.core.domain.repository.MusicPlatform.NETEASE,
)

/** 歌手详情：热门歌曲 + 专辑 + 百科 + 相似歌手。 */
data class ArtistDetail(
    val id: String,
    val name: String,
    val avatarUrl: String? = null,
    val albumCount: Int = 0,
    val hotSongs: List<Song> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    val source: com.yieyu.core.domain.repository.MusicPlatform =
        com.yieyu.core.domain.repository.MusicPlatform.NETEASE,
    /** 平台给的简介（网易云 briefDesc）；没有为 null */
    val briefDesc: String? = null,
    /** 别名/外文名（网易云 alias + trans）；没有为空 */
    val aliases: List<String> = emptyList(),
    /** 平台报的歌曲总数（网易云 musicSize）；0 = 平台没给 */
    val songCount: Int = 0,
    /** 平台报的 MV 数（网易云 mvSize）；0 = 平台没给或确实没有 */
    val mvCount: Int = 0,
    /** 百科分节（网易云 introduction 接口）；拉不到为空 */
    val wikiSections: List<ArtistWikiSection> = emptyList(),
    /** 相似/相关歌手（合作关系派生，relation 标注依据）；没有为空 */
    val similarArtists: List<ArtistSummary> = emptyList(),
)

/** 一页歌曲。[hasMore] 由调用方决定（数据层知道总数），UI 不需要自己算 offset 边界——算错
 * 一次就会重复加载或者永远加载不完。 */
data class SongPage(
    val songs: List<Song> = emptyList(),
    val hasMore: Boolean = false,
)

/** 搜索类型（结构吸收自参考包的 SearchType 四分法）。 */
enum class SearchKind(val label: String) {
    SONG("歌曲"),
    ARTIST("歌手"),
    ALBUM("专辑"),
    PLAYLIST("歌单"),
}

/** 目录类搜索结果条目：三类各带自己的摘要模型，UI 按类型渲染/跳转 */
sealed interface CatalogEntry {
    val id: String

    data class Album(val summary: AlbumSummary) : CatalogEntry {
        override val id: String get() = summary.id
    }

    data class Artist(val summary: ArtistSummary) : CatalogEntry {
        override val id: String get() = summary.id.orEmpty()
    }

    data class Playlist(val summary: OnlinePlaylist) : CatalogEntry {
        override val id: String get() = summary.id
    }
}

/** 一页目录搜索结果。 */
data class CatalogSearchPage<T>(
    val items: List<T> = emptyList(),
    val total: Int = 0,
    val hasNext: Boolean = false,
)
