package com.yieyu.core.network.di

import com.yieyu.core.domain.repository.ArtworkSource
import com.yieyu.core.domain.repository.CatalogRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.network.RemoteApiSettingsImpl
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.FavoriteRepositoryImpl
import com.yieyu.core.network.library.LibraryRepositoryImpl
import com.yieyu.core.network.download.DownloadRepositoryImpl
import com.yieyu.core.network.source.CatalogRepositoryImpl
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.MusicRepositoryImpl
import com.yieyu.core.network.MusicSourceConfig
import com.yieyu.core.network.net.CleartextGuardInterceptor
import com.yieyu.core.network.SearchHistoryRepositoryImpl
import com.yieyu.core.network.source.MusicApiServiceImpl
import com.yieyu.core.network.source.NetworkArtworkSource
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
    fun provideOkHttpClient(settings: RemoteApiSettings): OkHttpClient = OkHttpClient.Builder()
        // 明文 http 默认拦下：自建网关确实常见没有证书，但"能连"不等于"该默认允许"
        .addInterceptor(CleartextGuardInterceptor { settings.allowCleartext() })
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

    // 说明：解析客户端（:core:network/source）每次请求都会读一遍设置，
    // 所以在设置页改了地址/密钥**立刻生效**，不需要重启，也不需要重建 Retrofit。
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindMusicApiService(impl: MusicApiServiceImpl): MusicApiService

    @Binds
    @Singleton
    abstract fun bindArtworkSource(impl: NetworkArtworkSource): ArtworkSource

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

    @Binds
    @Singleton
    abstract fun bindLibraryRepository(impl: LibraryRepositoryImpl): LibraryRepository

    @Binds
    @Singleton
    abstract fun bindCatalogRepository(impl: CatalogRepositoryImpl): CatalogRepository

    @Binds
    @Singleton
    abstract fun bindDownloadRepository(impl: DownloadRepositoryImpl): DownloadRepository
}
