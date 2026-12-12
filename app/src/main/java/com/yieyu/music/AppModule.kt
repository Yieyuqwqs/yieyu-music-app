package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.ResolvePlan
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
 * 多解析优先级在这里真生效：执行计划由 domain 的 [ResolvePlan]
 * 按用户排序生成（默认序网关旧路优先、用户排过序则尊重排序，
 * 自定义排网关前就先走自定义），任一阶段成功即用，全部失败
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

        // 通道预算与底层 callTimeout 对齐（ResolveRace 单一事实源）：
        // 直连单请求对齐 10 秒 callTimeout；自定义是多请求脚本，
        // 预算对齐脚本总预算、不套单请求 callTimeout（沙箱自己钳
        // 单请求超时并在取消时真关 socket），否则梯子多档会被掐死。
        private fun channelBudgetMs(channel: ResolveChannel): Long = when (channel) {
            ResolveChannel.DIRECT -> ResolveRace.DIRECT_LANE_BUDGET_MS
            ResolveChannel.GATEWAY -> ResolveRace.GATEWAY_LANE_BUDGET_MS
            ResolveChannel.CUSTOM -> ResolveRace.CUSTOM_LANE_BUDGET_MS
        }

        private fun channelCallTimeoutMs(channel: ResolveChannel): Long? =
            if (channel == ResolveChannel.CUSTOM) null
            else ResolveRace.UNDERLYING_CALL_TIMEOUT_MS

        /**
         * 一个竞速阶段（网关前或网关后）：通道并行竞速，优先级用
         * 用户排序的全局下标（阶段内相对序与设置一致）。全部失败
         * 返回 null 并把明细追加进 [failures]，由调用方决定下一阶段；
         * 取消原样上抛。
         */
        private suspend fun racePhase(
            channels: List<ResolveChannel>,
            order: List<ResolveChannel>,
            channelProviders: Set<ChannelPlayUrlProvider>,
            song: Song,
            quality: AudioQuality,
            failures: MutableList<String>,
        ): PlayUrl? {
            if (channels.isEmpty()) return null
            val lanes = channels.map { channel ->
                ResolveRace.Lane(
                    channel.label,
                    order.indexOf(channel),
                    budgetMs = channelBudgetMs(channel),
                    callTimeoutMs = channelCallTimeoutMs(channel),
                ) {
                    channelProviders.firstOrNull { it.channel == channel }
                        ?.resolve(song, quality)
                }
            }
            return try {
                ResolveRace.race(
                    lanes,
                    requestedQuality = quality,
                    qualityOf = { it.quality },
                    encryptedOf = { it.encrypted },
                )
            } catch (e: ResolveRace.AllFailed) {
                failures += e.failures
                null
            }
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
            val enabled = order.filter { it !in disabled }
            if (enabled.isEmpty()) {
                throw IllegalStateException(
                    "所有解析通道都被关掉了，去「第三方解析服务 → 解析优先级」打开至少一个",
                )
            }
            // 执行计划（ResolvePlan 纯函数）：默认序保持旧行为——
            // 网关串行优先（最初能播版本的旧接口口径：POST 一档一档
            // 试、无竞速预算；并行竞速+预算封顶曾让网关慢响应被掐死、
            // 并行请求放大断连），失败后直连/自定义竞速兜底。用户
            // 排过序则尊重排序：排在网关前的通道先竞速（把自定义
            // 排第一就先走脚本、成功不打网关），全失败才走网关旧路，
            // 再失败轮到网关后的通道。网关被关掉则其余通道直接竞速。
            val plan = ResolvePlan.of(order, disabled)
            val chainStartedAt = System.currentTimeMillis()
            val failures = mutableListOf<String>()
            var gatewayFailure: Throwable? = null
            val playUrl = racePhase(
                plan.beforeGateway, order, channelProviders, song, quality, failures,
            ) ?: if (plan.gatewayEnabled) {
                try {
                    // 传整首歌：解析要用歌自己的平台（song.source），不能用全局设置
                    getPlayUrl(song, quality).getOrThrow()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    gatewayFailure = e
                    failures += "${ResolveChannel.GATEWAY.label}：" +
                        (e.message ?: e.javaClass.simpleName)
                    null
                }
            } else {
                null
            } ?: racePhase(
                plan.afterGateway, order, channelProviders, song, quality, failures,
            ) ?: run {
                // 只有网关一条路且已失败：原样抛旧路的失败，
                // 文案与最初版本一致，不套竞速汇总壳
                if (enabled == listOf(ResolveChannel.GATEWAY)) {
                    throw gatewayFailure ?: IllegalStateException("解析失败")
                }
                logWarn(LogRedactor.redact(
                        "resolve all-failed platform=${song.source.name} " +
                            "quality=${quality.name} failures=${failures.joinToString(";")}",
                    ),
                )
                throw ResolveRace.AllFailed(failures)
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
