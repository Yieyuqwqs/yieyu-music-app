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
import com.yieyu.core.network.BuildConfig
import com.yieyu.core.network.net.CleartextGuardInterceptor
import com.yieyu.core.network.net.CredentialGuardInterceptor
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
import java.net.URI
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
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
        // 防篡改降级收口：确凿检出重打包/注入时摘凭据头（见 CredentialGuard）
        .addInterceptor(CredentialGuardInterceptor { settings.keyHeader() })
        .addNetworkInterceptor(CredentialGuardInterceptor { settings.keyHeader() })
        .apply { gatewayCertificatePinner()?.let { certificatePinner(it) } }
        // 明文守卫：本机/局域网 http 自动放行（本地网关填了就该能连），
        // 公网 http 默认拦下、用户打开「允许明文 http」才放行。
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
        // 秒播连接复用：搜索/解析/封面/播放流共用这一台 client 的连接池。
        // 空闲连接上限从默认 5 提到 10——多平台并行搜索 + 解析 + 播放流
        // 同时占连接时，默认池会把刚热好的网关/CDN 连接挤掉，下一次点歌
        // 又要重走 TCP+TLS 握手（移动网络上 100~400ms）。保活 5 分钟
        // 与直链缓存 TTL 同量级，池里连接过期前大概率被复用。
        .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
        // HTTP/2 ping 保活：提前发现已被 NAT/服务端掐掉的半开连接，
        // 免得点歌那一请求撞上死连接先等超时再重试。30s 一帧小 ping，
        // 只对池中有 HTTP/2 连接时才发，流量可忽略。
        .pingInterval(30, TimeUnit.SECONDS)
        // 不挂 HttpLoggingInterceptor：BASIC 级别会把完整 URL 打进 logcat，
        // 而 LX 网关的密钥可能就在 ?key= 里——调试日志不该成为密钥泄露面。
        .build()

    /**
     * 自有解析网关的证书固定（SPKI pin）。口径刻意保守，防把用户锁死：
     * - 只 pin 构建时默认网关的 host；平台域名永不 pin（证书轮换即砖，
     *   且平台流量本就走系统信任链）。用户在设置里改成别的 host 后
     *   pinner 对新 host 不生效——pin 过期时的自救路径就是改地址。
     * - pin 值不硬编码进源码：构建期由 GATEWAY_CERT_PINS 注入
     *   （逗号分隔的 sha256/<base64>，获取方法见 RELEASE.md）。
     *   没注入 = 不 pin（现状），注入了也必须 ≥2 个（主 + 备用，
     *   轮换时先发带新 pin 的版本再换证书）才启用，单个 pin 直接忽略。
     */
    private fun gatewayCertificatePinner(): CertificatePinner? {
        val pins = BuildConfig.GATEWAY_CERT_PINS.split(',')
            .map { it.trim() }
            .filter { it.startsWith("sha256/") }
        if (pins.size < 2) return null
        val host = runCatching { URI(BuildConfig.MUSIC_API_BASE_URL).host }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return CertificatePinner.Builder()
            .add(host, *pins.toTypedArray())
            .build()
    }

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
