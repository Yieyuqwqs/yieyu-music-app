package com.yieyu.core.nativebridge.di

import com.yieyu.core.domain.lyric.LyricParser
import com.yieyu.core.nativebridge.NativeLyricParser
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class LyricModule {

    @Binds
    @Singleton
    abstract fun bindLyricParser(impl: NativeLyricParser): LyricParser
}
