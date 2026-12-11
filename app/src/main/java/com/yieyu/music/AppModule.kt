package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * 组装层：domain 的取地址能力 -> player 的 URL 解析入口。
 * 解析结果带请求头（UA/Referer 等），播放器据此防止直链 403。
 *
 * 多解析优先级在这里真生效：按用户在设置里排的顺序逐通道尝试
 * （平台直连 / 解析网关 / 自定义音源），任一成功即用，全部失败
 * 把各通道原因汇总抛出。直连与自定义源由各自模块实现
 * [ChannelPlayUrlProvider] 并 @IntoSet 注册后自动入链；
 * 未注册的通道跳过（如实标注在设置页，不假装能解析）。
 * 本地文件不走任何通道：id 里的 SAF Uri 直接就是播放地址。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AppModule {

    /**
     * 直连/自定义源模块往这个集合里注册；没人注册时是空集，链上只剩网关。
     *
     * `@JvmSuppressWildcards` 不能省：Kotlin 的 Set 是协变的，裸写
     * Set<ChannelPlayUrlProvider> 在 JVM 签名里是 Set<? extends …>，
     * 而 Dagger @IntoSet 贡献绑定的是精确的 Set<ChannelPlayUrlProvider>，
     * 两边对不上 Hilt 就报缺失绑定。声明与注入两处统一抑制通配，
     * 各模块的 @IntoSet 贡献本身只返回单类型、无需改动。
     */
    @Multibinds
    abstract fun channelProviders(): Set<@JvmSuppressWildcards ChannelPlayUrlProvider>

    /** app 层杂项设置（语言/界面/桌面歌词/字体清单）的备份端口 */
    @Binds
    abstract fun extraAppSettingsStore(
        impl: ExtraAppSettingsStoreImpl,
    ): com.yieyu.core.domain.repository.ExtraAppSettingsStore

    /** 时间戳音乐笔记（播放页记/跳播，进备份） */
    @Binds
    abstract fun songNoteRepository(
        impl: SongNoteStore,
    ): com.yieyu.core.domain.repository.SongNoteRepository

    companion object {

        @Provides
        @Singleton
        fun providePlayUrlProvider(
            @ApplicationContext context: Context,
            getPlayUrl: GetPlayUrlUseCase,
            channelProviders: Set<@JvmSuppressWildcards ChannelPlayUrlProvider>,
        ): PlayUrlProvider = PlayUrlProvider { song, quality ->
            // 本地文件：SAF Uri 即直链，不联网、不走解析通道
            if (song.isLocalFile()) {
                val uri = song.localUriString()
                    ?: throw IllegalStateException("本地文件地址损坏：${song.title}")
                return@PlayUrlProvider ResolvedSource(url = uri, actualQuality = quality)
            }
            val (order, disabled) = AppPrefs.resolveChain(context)
            val failures = mutableListOf<String>()
            for (channel in order) {
                if (channel in disabled) continue
                try {
                    val playUrl = when (channel) {
                        // 传整首歌：解析要用歌自己的平台（song.source），不能用全局设置
                        ResolveChannel.GATEWAY -> getPlayUrl(song, quality).getOrThrow()
                        ResolveChannel.DIRECT, ResolveChannel.CUSTOM ->
                            channelProviders.firstOrNull { it.channel == channel }
                                ?.resolve(song, quality)
                    }
                    if (playUrl != null) {
                        return@PlayUrlProvider ResolvedSource(
                            url = playUrl.url,
                            headers = playUrl.headers,
                            expiresAtMs = playUrl.expiresAt,
                            encrypted = playUrl.encrypted,
                            fallbackUrl = playUrl.fallbackUrl,
                            actualQuality = playUrl.quality,
                        )
                    }
                    // 通道未注册/对这首歌无结果：记一笔，继续下一通道
                    failures += "${channel.label}：暂无可用解析"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += "${channel.label}：${e.message ?: e.javaClass.simpleName}"
                }
            }
            throw IllegalStateException(
                if (failures.isEmpty()) {
                    "所有解析通道都被关掉了，去「第三方解析服务 → 解析优先级」打开至少一个"
                } else {
                    "解析失败（${failures.joinToString("；")}）"
                },
            )
        }
    }
}
