package com.yieyu.core.network.di

import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.network.RemoteApiSettingsImpl
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.FavoriteRepositoryImpl
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.MusicRepositoryImpl
import com.yieyu.core.network.MusicSourceConfig
import com.yieyu.core.network.SearchHistoryRepositoryImpl
import com.yieyu.core.network.lxs.LxSourceClient
import com.yieyu.core.network.lxs.LxSourceGateway
import com.yieyu.core.network.lxs.LxSourceMusicApiService
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .apply {
            if (BuildConfig.DEBUG) {
                addInterceptor(
                    HttpLoggingInterceptor().apply {
                        level = HttpLoggingInterceptor.Level.BASIC
                    },
                )
            }
        }
        .build()

    // 说明：网关客户端（:core:network/lxs）每次请求都会读一遍设置，
    // 所以在设置页改了地址/密钥**立刻生效**，不需要重启，也不需要重建 Retrofit。
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindMusicApiService(impl: LxSourceMusicApiService): MusicApiService

    /** LX-Source 网关端口（单测可替换成假实现） */
    @Binds
    @Singleton
    abstract fun bindLxSourceGateway(impl: LxSourceClient): LxSourceGateway

    @Binds
    @Singleton
    abstract fun bindMusicRepository(impl: MusicRepositoryImpl): MusicRepository

    @Binds
    @Singleton
    abstract fun bindSearchHistoryRepository(
        impl: SearchHistoryRepositoryImpl,
    ): SearchHistoryRepository

    @Binds
    @Singleton
    abstract fun bindMusicSourceSettings(impl: MusicSourceConfig): MusicSourceSettings

    @Binds
    @Singleton
    abstract fun bindFavoriteRepository(impl: FavoriteRepositoryImpl): FavoriteRepository

    @Binds
    @Singleton
    abstract fun bindRemoteApiSettings(impl: RemoteApiSettingsImpl): RemoteApiSettings
}
