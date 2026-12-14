package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.SongPage
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/** Domain 层只认接口，数据层负责实现（当前实现：:core:network） */
interface MusicRepository {
    /**
     * 搜索。[platform] 为 null 时用全局设置里的当前平台；
     * 显式传平台时以它为准（搜索结果的 [Song.source] 刻这个平台）。
     */
    suspend fun search(
        keyword: String,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): List<Song>

    /**
     * 取直链。
     *
     * [source] 是**这首歌自己的平台**（[Song.source]），不是全局设置的当前平台。
     * 加在最后一个参数并给默认值，是为了让老调用点继续编译。
     */
    suspend fun getPlayUrl(
        songId: String,
        quality: AudioQuality = AudioQuality.HIGH,
        source: MusicPlatform = MusicPlatform.NETEASE,
    ): PlayUrl

    /**
     * 按整首歌取直链：自定义源脚本需要歌名/歌手/专辑做按名兜底，
     * 只给 id 会让这类脚本无从下手。默认实现退回 id 版，老实现不受影响。
     */
    suspend fun getPlayUrl(song: Song, quality: AudioQuality = AudioQuality.HIGH): PlayUrl =
        getPlayUrl(song.id, quality, song.source)

    /**
     * 取歌词。收整个 [Song]：歌词必须按「歌自己的平台」去查，
     * 只拿 id 会把酷我/QQ 的 id 拿去查网易云，轻则没歌词、重则串词。
     */
    suspend fun getLyric(song: Song): Lyric

    /** 兼容旧调用点：只给 id 时按网易云查。新代码请传 [Song]。 */
    suspend fun getLyric(songId: String): Lyric =
        getLyric(Song(id = songId, title = "", artist = "", source = MusicPlatform.NETEASE))

    /**
     * 按歌词片段搜歌。网易云有真歌词搜索（type=1006）；其余平台
     * 没有歌词搜索接口，默认退回关键词搜索，命中与否由上层取词校验
     * （见 LyricSearchFinder），不在这一层假装是歌词命中。
     */
    suspend fun searchByLyric(
        fragment: String,
        pageSize: Int = 20,
        platform: MusicPlatform,
    ): List<Song> = search(fragment, page = 1, pageSize = pageSize, platform = platform)

    /** 搜索联想；[platform] 为 null 时用当前平台，平台不支持时返回空列表 */
    suspend fun suggestions(keyword: String, platform: MusicPlatform? = null): List<String> =
        emptyList()

    /**
     * 平台热搜词（真实来源：网易云公开热搜接口，匿名可得，2026-12-12 实测）。
     * 拿不到返回空列表，界面如实不展示，绝不编造热词。
     */
    suspend fun hotKeywords(): List<String> = emptyList()

    /**
     * 带分页信息的歌曲搜索：[SongPage.hasMore] 按平台报的总数推导。
     * 默认实现退回 [search] 用「本页满不满」估（老实现/假实现兼容）；
     * 真实现覆写走总数口径——总数恰为整页倍数时旧估法会多打一页
     * 空请求，去重后不满页又误判到底。
     */
    suspend fun searchPage(
        keyword: String,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): SongPage {
        val songs = search(keyword, page, pageSize, platform)
        return SongPage(songs = songs, hasMore = songs.size >= pageSize)
    }

    /** 该平台支持的搜索类型；UI 只展示声明过的类型 */
    fun searchKinds(platform: MusicPlatform): Set<SearchKind> = setOf(SearchKind.SONG)

    /**
     * 目录搜索（歌手/专辑/歌单）。平台未声明该类型返回空页；
     * 真失败抛异常，不拿空页冒充无结果。
     */
    suspend fun searchCatalog(
        keyword: String,
        kind: SearchKind,
        page: Int = 1,
        pageSize: Int = 30,
        platform: MusicPlatform? = null,
    ): CatalogSearchPage<CatalogEntry> = CatalogSearchPage()
}
