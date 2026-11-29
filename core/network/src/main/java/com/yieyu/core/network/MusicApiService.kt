package com.yieyu.core.network

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity

/** 平台无关的数据源契约：各平台适配成这套实体，上层不感知来源 */
interface MusicApiService {

    suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity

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

    suspend fun getLyric(songId: String): LyricResponseEntity

    /** 搜索联想；默认无（只有支持联想的平台覆盖） */
    suspend fun suggestions(keyword: String): List<String> = emptyList()
}
