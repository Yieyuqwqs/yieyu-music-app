package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/** Domain 层只认接口，数据层负责实现（当前实现：:core:network） */
interface MusicRepository {
    suspend fun search(keyword: String, page: Int = 1, pageSize: Int = 30): List<Song>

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

    suspend fun getLyric(songId: String): Lyric

    /** 搜索联想；平台不支持时返回空列表 */
    suspend fun suggestions(keyword: String): List<String> = emptyList()
}
