package com.yieyu.core.network

import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.netease.NeteaseDirectMusicApiService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 平台路由：目前内置真实直连的是网易云；其余四家未实现签名，会明确报错而不是假装成功。
 */
@Singleton
class MusicApiServiceRouter @Inject constructor(
    private val settings: MusicSourceSettings,
    private val netease: NeteaseDirectMusicApiService,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity =
        delegate().search(keyword, page, pageSize)

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity =
        delegate().getPlayUrl(songId, quality)

    override suspend fun getLyric(songId: String): LyricResponseEntity =
        delegate().getLyric(songId)

    override suspend fun suggestions(keyword: String): List<String> =
        delegate().suggestions(keyword)

    private fun delegate(): MusicApiService {
        val platform = settings.platform()
        if (platform == MusicPlatform.NETEASE) return netease
        throw IllegalStateException("${platform.label} 尚未接入（签名算法未实现）")
    }
}
