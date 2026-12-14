package com.yieyu.core.network

import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.CatalogSearchPage
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity

/** 平台无关的数据源契约：各平台适配成这套实体，上层不感知来源 */
interface MusicApiService {

    /** [platform] 是这次搜索要搜的平台（结果歌曲的 source 刻它） */
    suspend fun search(
        keyword: String,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform,
    ): SearchResponseEntity

    /**
     * 取直链。
     *
     * [source] 必须是**这首歌自己的平台**；放在最后一个参数并给默认值，
     * 老调用点（含单测里的假实现）不受影响。
     */
    suspend fun getPlayUrl(
        songId: String,
        quality: String,
        source: MusicPlatform = MusicPlatform.NETEASE,
    ): PlayUrlResponseEntity

    /** 按整首歌取直链（自定义源需要完整 musicInfo）；默认退回 id 版 */
    suspend fun getPlayUrl(song: Song, quality: String): PlayUrlResponseEntity =
        getPlayUrl(song.id, quality, song.source)

    /** 按整首歌取歌词（平台 + id），不再只拿 id 猜平台 */
    suspend fun getLyric(song: Song): LyricResponseEntity

    /** 兼容旧调用点：只给 id 时按网易云查 */
    suspend fun getLyric(songId: String): LyricResponseEntity =
        getLyric(Song(id = songId, title = "", artist = "", source = MusicPlatform.NETEASE))

    /** 按歌词片段搜；默认退回普通搜索，有真歌词搜索的平台在实现层分发 */
    suspend fun searchByLyric(
        fragment: String,
        pageSize: Int,
        platform: MusicPlatform,
    ): SearchResponseEntity = search(fragment, page = 1, pageSize = pageSize, platform = platform)

    /** 搜索联想；平台不支持时返回空列表 */
    suspend fun suggestions(keyword: String, platform: MusicPlatform): List<String> = emptyList()

    /** 网易云热搜词（匿名公开接口）；拿不到返回空列表 */
    suspend fun hotKeywords(): List<String> = emptyList()

    /** 该平台支持的搜索类型（UI 只展示这些）；默认只有歌曲 */
    fun searchKinds(platform: MusicPlatform): Set<SearchKind> = setOf(SearchKind.SONG)

    /**
     * 目录搜索（歌手/专辑/歌单）。平台未声明该类型时返回空页，
     * 不发请求；真失败抛异常由上层转文案，不返回假空页冒充无结果。
     */
    suspend fun searchCatalog(
        keyword: String,
        kind: SearchKind,
        page: Int,
        pageSize: Int,
        platform: MusicPlatform,
    ): CatalogSearchPage<CatalogEntry> = CatalogSearchPage()
}
