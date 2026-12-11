package com.yieyu.core.player.di

import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.EqPresetStore
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.player.SessionMusicPlayer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.settings.AudioEffectSettingsImpl
import com.yieyu.core.player.settings.EqPresetStoreImpl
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
    abstract fun bindMusicPlayer(impl: SessionMusicPlayer): MusicPlayer

    @Binds
    @Singleton
    abstract fun bindPlaybackSettings(impl: PlaybackSettingsImpl): PlaybackSettings

    @Binds
    @Singleton
    abstract fun bindEqPresetStore(impl: EqPresetStoreImpl): EqPresetStore

    @Binds
    @Singleton
    abstract fun bindAudioEffectSettings(impl: AudioEffectSettingsImpl): AudioEffectSettings
}
