package com.yieyu.music

import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.player.PlayUrlProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 组装层：把 domain 的取播放地址能力接到 player 的 URL 解析入口。
 * 这样 :core:player 不需要依赖 :core:network。
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun providePlayUrlProvider(getPlayUrl: GetPlayUrlUseCase): PlayUrlProvider =
        PlayUrlProvider { song, quality -> getPlayUrl(song.id, quality).getOrThrow().url }
}
