package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/** Domain 层只认接口，数据层负责实现（当前实现：:core:network） */
interface MusicRepository {
    suspend fun search(keyword: String, page: Int = 1, pageSize: Int = 30): List<Song>

    suspend fun getPlayUrl(songId: String, quality: AudioQuality = AudioQuality.HIGH): PlayUrl

    suspend fun getLyric(songId: String): Lyric

    /** 搜索联想；平台不支持时返回空列表 */
    suspend fun suggestions(keyword: String): List<String> = emptyList()
}
