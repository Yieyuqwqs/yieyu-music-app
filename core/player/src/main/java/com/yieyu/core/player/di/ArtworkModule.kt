package com.yieyu.core.player.di

import android.content.Context
import com.yieyu.core.player.artwork.ArtworkCache
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ArtworkModule {

    /**
     * 放在 `cacheDir` 而不是 `filesDir`：
     * 封面是**可重建**的数据，系统空间紧张时该被清掉，清掉最多是下次少一张图。
     */
    @Provides
    @Singleton
    fun provideArtworkCache(@ApplicationContext context: Context): ArtworkCache =
        ArtworkCache(File(context.cacheDir, ArtworkCache.DIR_NAME))
}
