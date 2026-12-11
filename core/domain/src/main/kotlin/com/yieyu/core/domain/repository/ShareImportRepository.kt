package com.yieyu.core.domain.repository

/**
 * 分享链接导入（单曲）：解析公开分享页的曲目元数据。
 *
 * 目前只有番茄单曲分享实测可解析（2026-12-12，见实现注释）：
 * 分享页 SSR 里有歌名/歌手/专辑/封面/book_id，没有时长。
 * 导入的歌曲保留来源平台（[MusicPlatform.FANQIE]），番茄本身没有
 * 可用直连，播放时由跨平台换源匹配其他平台同曲并如实标注实际来源；
 * 匹配不到就如实报错，不拿推荐列表/试听冒充。
 *
 * 边界：只拉用户粘贴/分享进来的公开链接，只读元数据；
 * 不绕滑块/付费墙/地区限制，不伪造设备指纹，不取分享页里的播放地址。
 */
interface ShareImportRepository {

    /**
     * 拉取番茄分享单曲。[textTitle]/[textArtist] 是分享文案
     * 【音乐《歌名》—歌手】里的元数据，页面解析失败时作兜底
     * （并在 [ImportedPlaylist.note] 里说明来源是文案而非页面）。
     * 失败抛 [PlaylistImportException]（人话原因），不造数据。
     */
    suspend fun fetchFanqieSong(
        url: String,
        textTitle: String? = null,
        textArtist: String? = null,
    ): ImportedPlaylist
}
