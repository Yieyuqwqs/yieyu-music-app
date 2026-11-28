package com.yieyu.core.network.di

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.MusicApiServiceRouter
import com.yieyu.core.network.MusicRepositoryImpl
import com.yieyu.core.network.MusicSourceConfig
import com.yieyu.core.network.netease.NeteaseApiProvider
import com.yieyu.core.network.netease.NeteaseApiService
import com.yieyu.core.network.SearchHistoryRepositoryImpl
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
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("Accept", "application/json")
                    .header("User-Agent", "YieYuMusic/1.0 (Android)")
                    .build(),
            )
        }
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

    @Provides
    @Singleton
    /**
     * 唯一注入口：路由会在每次请求时按用户设置选择 Mock 或真实平台，
     * 所以 Repository / Domain / UI 都不需要知道来源。
     */
    @Provides
    @Singleton
    @Provides
    @Singleton
    fun provideNeteaseApi(provider: NeteaseApiProvider): NeteaseApiService = provider.create()

    fun provideMusicApiService(router: MusicApiServiceRouter): MusicApiService = router
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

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
}
