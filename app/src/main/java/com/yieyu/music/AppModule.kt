package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import com.yieyu.core.player.playback.ResolveRace
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Singleton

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

        // runCatching：日志绝不能成为解析失败的新原因（单测 Stub 同理）
        private fun logInfo(message: String) {
            runCatching { Log.i(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        private fun logWarn(message: String) {
            runCatching { Log.w(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        // 通道预算与底层 callTimeout(10s) 对齐（ResolveRace 单一事实源）：
        // 预算短于 callTimeout 会先掐死通道、socket 还占连接等自己超时
        private fun channelBudgetMs(channel: ResolveChannel): Long = when (channel) {
            ResolveChannel.DIRECT -> ResolveRace.DIRECT_LANE_BUDGET_MS
            ResolveChannel.GATEWAY -> ResolveRace.GATEWAY_LANE_BUDGET_MS
            ResolveChannel.CUSTOM -> ResolveRace.CUSTOM_LANE_BUDGET_MS
        }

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
            // 播放链路防御日志（脱敏）：只记平台/音质/通道/结果与耗时，
            // 不记歌名/id/直链/请求头；错误文案过 LogRedactor（可能带签名 URL）。
            // 「放不了歌」时 logcat 里逐通道看卡在哪一环，不用猜。
            logInfo("resolve start platform=${song.source.name} quality=${quality.name} " +
                    "order=${order.joinToString(",") { it.name }} " +
                    "disabled=${disabled.joinToString(",") { it.name }}",
            )
            // 恢复最初能播版本的旧接口口径：解析网关串行优先。
            // 最初版本只有网关一条路（POST /app/getUrl 一档一档试，
            // 无通道竞速、无 12 秒通道预算、无 18 秒整链封顶），
            // 网易云/酷我不填卡密也能出链、QQ/酷狗填卡密出链。
            // 后来三通道并行竞速 + 预算封顶后真机放不了歌：
            // 网关慢响应被预算掐死、并行请求又放大网关断连。
            // 现在网关先单独串行走完旧路（成功即播，本身就是
            // 秒播）；网关明确失败后，才让直连/自定义源竞速兜底
            // （保留竞速优化，但不与旧接口冲突）。用户在设置里
            // 关掉网关通道时跳过旧路、直接竞速其余通道。
            val enabled = order.filter { it !in disabled }
            if (enabled.isEmpty()) {
                throw IllegalStateException(
                    "所有解析通道都被关掉了，去「第三方解析服务 → 解析优先级」打开至少一个",
                )
            }
            val chainStartedAt = System.currentTimeMillis()
            var gatewayFailure: Throwable? = null
            val playUrl = if (ResolveChannel.GATEWAY in enabled) {
                try {
                    // 传整首歌：解析要用歌自己的平台（song.source），不能用全局设置
                    getPlayUrl(song, quality).getOrThrow()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    gatewayFailure = e
                    null
                }
            } else {
                null
            } ?: run {
                val fallback = enabled.filter { it != ResolveChannel.GATEWAY }
                if (fallback.isEmpty()) {
                    // 只有网关一条路且已失败：原样抛旧路的失败，
                    // 文案与最初版本一致，不套竞速汇总壳
                    throw gatewayFailure
                        ?: IllegalStateException("解析失败")
                }
                val lanes = fallback.mapIndexed { index, channel ->
                    ResolveRace.Lane(
                        channel.label,
                        index,
                        budgetMs = channelBudgetMs(channel),
                        callTimeoutMs = ResolveRace.UNDERLYING_CALL_TIMEOUT_MS,
                    ) {
                        channelProviders.firstOrNull { it.channel == channel }
                            ?.resolve(song, quality)
                    }
                }
                try {
                    ResolveRace.race(
                        lanes,
                        requestedQuality = quality,
                        qualityOf = { it.quality },
                        encryptedOf = { it.encrypted },
                    )
                } catch (e: ResolveRace.AllFailed) {
                    val failures = listOfNotNull(
                        gatewayFailure?.let {
                            "${ResolveChannel.GATEWAY.label}：${it.message ?: it.javaClass.simpleName}"
                        },
                    ) + e.failures
                    logWarn(LogRedactor.redact(
                            "resolve all-failed platform=${song.source.name} " +
                                "quality=${quality.name} failures=${failures.joinToString(";")}",
                        ),
                    )
                    throw ResolveRace.AllFailed(failures)
                }
            }
            logInfo("resolve ok platform=${song.source.name} " +
                    "actualQuality=${playUrl.quality.name} " +
                    "encrypted=${playUrl.encrypted} " +
                    "elapsedMs=${System.currentTimeMillis() - chainStartedAt}",
            )
            return@PlayUrlProvider ResolvedSource(
                url = playUrl.url,
                headers = playUrl.headers,
                expiresAtMs = playUrl.expiresAt,
                encrypted = playUrl.encrypted,
                fallbackUrl = playUrl.fallbackUrl,
                backupUrl = playUrl.backupUrl,
                actualQuality = playUrl.quality,
            )
        }
    }
}
