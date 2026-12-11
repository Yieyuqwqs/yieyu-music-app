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
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.repository.PlaylistImportRepository
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.FavoriteRepositoryImpl
import com.yieyu.core.network.library.LibraryRepositoryImpl
import com.yieyu.core.network.download.DownloadRepositoryImpl
import com.yieyu.core.network.source.CatalogRepositoryImpl
import com.yieyu.core.network.MusicApiService
import com.yieyu.core.network.MusicRepositoryImpl
import com.yieyu.core.network.MusicSourceConfig
import com.yieyu.core.network.net.CleartextGuardInterceptor
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.network.net.DataUsageInterceptor
import com.yieyu.core.network.stats.DataUsageStore
import com.yieyu.core.network.SearchHistoryRepositoryImpl
import com.yieyu.core.network.source.MusicApiServiceImpl
import com.yieyu.core.network.backup.BackupRepositoryImpl
import com.yieyu.core.network.source.NetworkArtworkSource
import com.yieyu.core.network.source.PlaylistImportRepositoryImpl
import com.yieyu.core.network.stats.ListeningStatsStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient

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
    fun provideOkHttpClient(
        settings: RemoteApiSettings,
        dataUsage: DataUsageRepository,
    ): OkHttpClient = OkHttpClient.Builder()
        // 明文 http 默认拦下：自建网关确实常见没有证书，但"能连"不等于"该默认允许"。
        // 同一个守卫挂两遍：network 层每一跳都跑，https→http 降级重定向和
        // 跨 host 带密钥重定向都绕不过去（见 CleartextGuardInterceptor）。
        .addInterceptor(CleartextGuardInterceptor({ settings.allowCleartext() }, { settings.keyHeader() }))
        .addNetworkInterceptor(CleartextGuardInterceptor({ settings.allowCleartext() }, { settings.keyHeader() }))
        // 流量计量（network 层数线上字节，口径见 DataUsageLogic）：
        // 搜索/歌词/封面/解析/下载共用这台 client，一处计量全覆盖
        .addNetworkInterceptor(DataUsageInterceptor(dataUsage))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        // 不挂 HttpLoggingInterceptor：BASIC 级别会把完整 URL 打进 logcat，
        // 而 LX 网关的密钥可能就在 ?key= 里——调试日志不该成为密钥泄露面。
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

    @Binds
    @Singleton
    abstract fun bindListeningStatsRepository(
        impl: ListeningStatsStore,
    ): ListeningStatsRepository

    @Binds
    @Singleton
    abstract fun bindDataUsageRepository(impl: DataUsageStore): DataUsageRepository

    @Binds
    @Singleton
    abstract fun bindBackupRepository(impl: BackupRepositoryImpl): BackupRepository

    @Binds
    @Singleton
    abstract fun bindHomeGreetingSettings(
        impl: com.yieyu.core.network.HomeGreetingSettingsImpl,
    ): com.yieyu.core.domain.repository.HomeGreetingSettings

    @Binds
    @Singleton
    abstract fun bindPlaylistImportRepository(
        impl: PlaylistImportRepositoryImpl,
    ): PlaylistImportRepository

    @Binds
    @Singleton
    abstract fun bindShareImportRepository(
        impl: com.yieyu.core.network.source.ShareImportRepositoryImpl,
    ): com.yieyu.core.domain.repository.ShareImportRepository

    @Binds
    @Singleton
    abstract fun bindCommentRepository(
        impl: com.yieyu.core.network.source.CommentProvider,
    ): com.yieyu.core.domain.repository.CommentRepository

    @Binds
    @Singleton
    abstract fun bindPlatformAccountRepository(
        impl: com.yieyu.core.network.account.PlatformLoginClient,
    ): com.yieyu.core.domain.repository.PlatformAccountRepository

    /** 哔哩多P分P列表（歌曲菜单「选择分P」） */
    @Binds
    @Singleton
    abstract fun bindSongPartsRepository(
        impl: com.yieyu.core.network.source.BilibiliPartsRepository,
    ): com.yieyu.core.domain.repository.SongPartsRepository

    /** 平台直连解析通道：注册进解析优先级链（DIRECT），组装在 app 层 */
    @Binds
    @Singleton
    @dagger.multibindings.IntoSet
    abstract fun bindDirectChannel(
        impl: com.yieyu.core.network.source.DirectPlayResolver,
    ): com.yieyu.core.domain.repository.ChannelPlayUrlProvider
}
