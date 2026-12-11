package com.yieyu.core.domain.model

/**
 * 自建歌单。
 *
 * [songs] 存的是**歌曲快照**，不是 id 引用。理由：在线曲库会变（下架、换 id、换封面），
 * 只存 id 的话歌单会慢慢变成一堆点不开的空条目，而用户根本不知道自己丢了什么。
 * 代价是占一点存储，但这些字段全是短文本，几千首也就几十 KB。
 */
data class UserPlaylist(
    val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val songs: List<Song> = emptyList(),
    /**
     * 用户自选封面的本机文件路径（file:// 形态，裁剪后存私有目录）。
     * 只存本机、不随备份走（与背景图同口径：路径换台设备无意义，
     * 界面如实标注）；null = 没设过，封面借首曲的。
     */
    val customCoverPath: String? = null,
) {
    /** 展示封面：自定义优先，其次借首曲的封面 */
    val coverUrl: String?
        get() = customCoverPath?.takeIf { it.isNotBlank() }
            ?: songs.firstOrNull()?.coverUrl
}

/** 一条播放记录：谁、什么时候放的 */
data class PlayRecord(
    val song: Song,
    val playedAt: Long,
)

/**
 * 用户库的完整快照。
 *
 * 存在意义：收藏、最近播放、歌单三份数据其实共享一次落盘，
 * 分开读会出现"歌单里已经有的歌，收藏状态还是旧的"这种前后不一致。
 */
data class LibrarySnapshot(
    val favorites: List<Song> = emptyList(),
    val recents: List<PlayRecord> = emptyList(),
    val playlists: List<UserPlaylist> = emptyList(),
) {
    companion object {
        /**
         * 最近播放的上限。
         *
         * 不设上限的话，一个天天听歌的人半年就是几万条，每次启动要反序列化一大坨 JSON，
         * 首屏会被拖慢。200 条足够覆盖"我上周好像听过"这种真实需求。
         */
        const val MAX_RECENTS = 200

        /** 收藏上限：仅是防御性上限，正常使用碰不到 */
        const val MAX_FAVORITES = 5_000

        /** 歌单数量上限，同上 */
        const val MAX_PLAYLISTS = 200

        /** 单个歌单的曲目上限，同上 */
        const val MAX_PLAYLIST_SONGS = 5_000
    }
}
