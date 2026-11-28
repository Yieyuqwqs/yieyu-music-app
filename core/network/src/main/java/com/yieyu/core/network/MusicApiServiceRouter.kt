package com.yieyu.core.network

import com.yieyu.core.domain.repository.MusicSource
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.network.mock.MockMusicApiService
import com.yieyu.core.network.model.LyricResponseEntity
import com.yieyu.core.network.model.PlayUrlResponseEntity
import com.yieyu.core.network.model.SearchResponseEntity
import com.yieyu.core.network.netease.NeteaseMusicApiService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 来源路由：每次请求按当前设置选择 Mock 或真实平台，
 * 上层（Repository / Domain / UI）完全不感知。
 */
@Singleton
class MusicApiServiceRouter @Inject constructor(
    private val settings: MusicSourceSettings,
    private val mock: MockMusicApiService,
    private val neteaseFactory: NeteaseApiFactory,
) : MusicApiService {

    override suspend fun search(keyword: String, page: Int, pageSize: Int): SearchResponseEntity =
        delegate().search(keyword, page, pageSize)

    override suspend fun getPlayUrl(songId: String, quality: String): PlayUrlResponseEntity =
        delegate().getPlayUrl(songId, quality)

    override suspend fun getLyric(songId: String): LyricResponseEntity {
        val songIdValue = songId
        return delegate().getLyric(songIdValue)
    }

    private fun delegate(): MusicApiService = when (settings.source()) {
        MusicSource.MOCK -> mock
        MusicSource.NETEASE -> NeteaseMusicApiService(neteaseFactory.create(settings.baseUrl()))
    }
}
