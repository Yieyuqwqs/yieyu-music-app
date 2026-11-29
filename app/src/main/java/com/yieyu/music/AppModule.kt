package com.yieyu.music

import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 组装层：domain 的取地址能力 -> player 的 URL 解析入口。
 * 解析结果带请求头（UA/Referer 等），播放器据此防止直链 403。
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun providePlayUrlProvider(getPlayUrl: GetPlayUrlUseCase): PlayUrlProvider =
        PlayUrlProvider { song, quality ->
            val playUrl = getPlayUrl(song.id, quality).getOrThrow()
            ResolvedSource(
                url = playUrl.url,
                headers = playUrl.headers,
                expiresAtMs = playUrl.expiresAt,
            )
        }
}
