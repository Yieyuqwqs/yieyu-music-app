package com.yieyu.core.player.di

import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.player.ExoMusicPlayer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.settings.PlaybackSettingsImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class PlayerModule {

    @Binds
    @Singleton
    abstract fun bindMusicPlayer(impl: ExoMusicPlayer): MusicPlayer

    @Binds
    @Singleton
    abstract fun bindPlaybackSettings(impl: PlaybackSettingsImpl): PlaybackSettings
}
