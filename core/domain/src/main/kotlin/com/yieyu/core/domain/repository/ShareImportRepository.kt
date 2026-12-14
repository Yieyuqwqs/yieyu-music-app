package com.yieyu.core.domain.repository

/** 分享链接导入（单曲）：解析公开分享页的曲目元数据。目前只有番茄单曲分享实测可解析（2026-12-12，见实现注释）：
 * 分享页 SSR 里有歌名/歌手/专辑/封面/book_id，没有时长。 */
interface ShareImportRepository {

    /** 拉取番茄分享单曲。[textTitle]/[textArtist] 是分享文案【音乐《歌名》—歌手】里的元数据，
     * 页面解析失败时作兜底（并在 [ImportedPlaylist.note] 里说明来源是文案而非页面）。 */
    suspend fun fetchFanqieSong(
        url: String,
        textTitle: String? = null,
        textArtist: String? = null,
    ): ImportedPlaylist
}
