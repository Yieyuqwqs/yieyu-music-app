package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AlbumDetail
import com.yieyu.core.domain.model.ArtistDetail
import com.yieyu.core.domain.model.ChartSummary
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.model.SongPage

/**
 * 在线目录：发现页、歌单、专辑、歌手、榜单。
 *
 * 和 [MusicRepository] 的分工：那边负责「搜索到能播的歌」，这边负责「逛」。
 * 分开的理由是它们的失败语义完全不同——搜不到是搜索的问题，逛不动是目录接口的问题，
 * 混在一个接口里，出错时根本不知道该给用户看哪句提示。
 */
interface CatalogRepository {

    /** 推荐歌单（发现页顶部横排） */
    suspend fun personalizedPlaylists(limit: Int = 12): List<OnlinePlaylist>

    /** 全部榜单（飙升/新歌/热歌…） */
    suspend fun toplists(): List<ChartSummary>

    /** 歌单元信息 */
    suspend fun playlist(id: String): OnlinePlaylist?

    /**
     * 歌单歌曲，分页。
     *
     * 注意：网易云的「歌单全部歌曲」接口要登录，所以实现是**先取 trackIds 再分批补详情**。
     * 分页大小别开太大，50 首一次是实测能稳定返回的上限。
     */
    suspend fun playlistSongs(id: String, offset: Int = 0, limit: Int = 50): SongPage

    /**
     * 专辑详情。[platform] 决定走哪条路：网易云有真目录接口；
     * 其他平台没有专辑目录接口，用该平台搜索按专辑名降级凑曲目。
     * [id] 可为空（老数据/平台不给 id），此时靠 [name] 搜；两者都空返回 null。
     */
    suspend fun album(
        platform: MusicPlatform = MusicPlatform.NETEASE,
        id: String? = null,
        name: String? = null,
    ): AlbumDetail?

    /** 歌手详情，降级规则同 [album]：非网易云按歌手名搜热门曲、按专辑名分组。 */
    suspend fun artist(
        platform: MusicPlatform = MusicPlatform.NETEASE,
        id: String? = null,
        name: String? = null,
    ): ArtistDetail?
}
