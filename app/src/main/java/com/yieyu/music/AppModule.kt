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
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout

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

        /** 整条解析链总预算：点歌后最迟此时给出结果或明确失败 */
        private const val CHAIN_TIMEOUT_MS = 18_000L

        /** 剩余预算不足此值不再新开通道（开了也只会超时，徒增等待） */
        private const val MIN_CHANNEL_SLICE_MS = 3_000L

        private fun channelBudgetMs(channel: ResolveChannel): Long = when (channel) {
            ResolveChannel.DIRECT -> 8_000L
            ResolveChannel.GATEWAY -> 12_000L
            ResolveChannel.CUSTOM -> 10_000L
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
            val failures = mutableListOf<String>()
            // 解析总预算（根因修复，2026-12-12 真机「缓冲中不解析」）：
            // 以前三通道串行且各自无超时——直连慢、网关探测+逐档降档、
            // 自定义源逐脚本逐档（单档最长约 55 秒）叠起来可达数分钟，
            // 界面只有「缓冲中」。现在每通道有预算、整链有总预算，
            // 超时即记明原因转下一通道，总预算耗尽如实汇总报错，
            // 绝不无限缓冲。预算按实测留余量：网关单请求约 1.3 秒，
            // 探测+五档梯子约 8 秒内；直连 1-2 请求；自定义源初始化
            // +一两次脚本请求。底层 OkHttp 另有 callTimeout 真取消
            // 阻塞读（协程取消停不下 socket 读，见 ResolveClient）。
            val chainStartedAt = System.currentTimeMillis()
            for (channel in order) {
                if (channel in disabled) continue
                val remainingMs = CHAIN_TIMEOUT_MS -
                    (System.currentTimeMillis() - chainStartedAt)
                if (remainingMs < MIN_CHANNEL_SLICE_MS) {
                    failures += "${channel.label}：解析总预算已耗尽，未尝试"
                    continue
                }
                val budgetMs = minOf(channelBudgetMs(channel), remainingMs)
                val channelStartedAt = System.currentTimeMillis()
                try {
                    val playUrl = withTimeout(budgetMs) {
                        when (channel) {
                            // 传整首歌：解析要用歌自己的平台（song.source），不能用全局设置
                            ResolveChannel.GATEWAY -> getPlayUrl(song, quality).getOrThrow()
                            ResolveChannel.DIRECT, ResolveChannel.CUSTOM ->
                                channelProviders.firstOrNull { it.channel == channel }
                                    ?.resolve(song, quality)
                        }
                    }
                    if (playUrl != null) {
                        logInfo("resolve ok channel=${channel.name} " +
                                "platform=${song.source.name} " +
                                "actualQuality=${playUrl.quality.name} " +
                                "encrypted=${playUrl.encrypted} " +
                                "elapsedMs=${System.currentTimeMillis() - channelStartedAt}",
                        )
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
                    logInfo("resolve empty channel=${channel.name} " +
                            "platform=${song.source.name} " +
                            "elapsedMs=${System.currentTimeMillis() - channelStartedAt}",
                    )
                    failures += "${channel.label}：暂无可用解析"
                } catch (e: TimeoutCancellationException) {
                    // 父协程被取消（切歌/连点）与本通道超时长得一样：
                    // 前者必须原样上抛，后者记为本通道失败继续下一条
                    if (!currentCoroutineContext().isActive) throw e
                    logWarn(
                        "resolve timeout channel=${channel.name} " +
                            "platform=${song.source.name} budgetMs=$budgetMs",
                    )
                    failures += "${channel.label}：超时（${budgetMs / 1000} 秒未返回）"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logWarn(LogRedactor.redact(
                            "resolve fail channel=${channel.name} " +
                                "platform=${song.source.name} " +
                                "error=${e.javaClass.simpleName}: ${e.message} " +
                                "elapsedMs=${System.currentTimeMillis() - channelStartedAt}",
                        ),
                    )
                    failures += "${channel.label}：${e.message ?: e.javaClass.simpleName}"
                }
            }
            logWarn(LogRedactor.redact(
                    "resolve all-failed platform=${song.source.name} " +
                        "quality=${quality.name} failures=${failures.joinToString(";")}",
                ),
            )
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
