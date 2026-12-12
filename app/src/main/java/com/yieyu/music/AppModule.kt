package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.ResolvePlan
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.network.source.SourceProtocol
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout

/**
 * 组装层：domain 的取地址能力 -> player 的 URL 解析入口。
 * 解析结果带请求头（UA/Referer 等），播放器据此防止直链 403。
 *
 * 多解析优先级在这里真生效：执行计划由 domain 的 [ResolvePlan]
 * 按歌的平台生成，串行逐通道尝试、成功即停，永不并行竞速。
 * 默认序该平台能用的排第一（有直连先直连，网易云/酷我网关旧路
 * 原样；用户自建本机/局域网网关时网关打头、直连兜底，见
 * [ResolvePlan]），不行才轮到下一条；用户明确排过序则按其顺序逐个试，
 * 全部失败把各通道原因汇总抛出。直连与自定义源由各自模块实现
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

        // 非网关通道的串行预算与底层 callTimeout 对齐（ResolveRace
        // 单一事实源，预算本身已含余量）：直连单请求对齐 10 秒
        // callTimeout；自定义是多请求脚本，预算对齐脚本总预算、
        // 不套单请求 callTimeout（沙箱自己钳单请求超时并在取消时
        // 真关 socket），否则梯子多档会被掐死。网关旧路不套预算：
        // 等它跑完，慢响应不被封顶掐死（真机已验证）。
        private fun channelBudgetMs(channel: ResolveChannel): Long = when (channel) {
            ResolveChannel.DIRECT -> ResolveRace.DIRECT_LANE_BUDGET_MS
            ResolveChannel.CUSTOM -> ResolveRace.CUSTOM_LANE_BUDGET_MS
            ResolveChannel.GATEWAY -> error("网关旧路不套通道预算")
        }

        @Provides
        @Singleton
        fun providePlayUrlProvider(
            @ApplicationContext context: Context,
            getPlayUrl: GetPlayUrlUseCase,
            remoteApiSettings: RemoteApiSettings,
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
            // 执行计划（ResolvePlan 纯函数，按歌的平台）：串行逐通道
            // 尝试、成功即停，永不并行竞速。默认序能用的排第一——
            // 网易云/酷我仍是网关旧路打头（POST 一档一档试、无预算
            // 封顶等它跑完，成功零额外请求）；有直连的平台直连打头，
            // 不行才轮到网关、再不行脚本。没有实现的通道不进
            // 计划（哔哩/JOOX 不白打网关）。用户排过序则按其顺序。
            // 自建本机/局域网网关是例外：用户亲手配的地址且是
            // 本机/私网 host（与 ResolveClient 的 LX 优先判定同口径，
            // 出厂预填的旧本机地址不算自定义、不会误触发），网关
            // 打头秒播，直连退为兜底——不让 QQ/酷狗先串行等一整趟
            // 注定失败的直连才轮到他自己的网关。
            val localGateway = remoteApiSettings.isCustomized() &&
                SourceProtocol.probeLxFirst(remoteApiSettings.baseUrl())
            val plan = ResolvePlan.of(order, disabled, song.source, localGateway)
            if (plan.channels.isEmpty()) {
                throw IllegalStateException(
                    if (song.source.searchable) {
                        "${song.source.label}的解析通道都被关掉了，" +
                            "去「第三方解析服务 → 解析优先级」打开至少一个；搜索与歌词不受影响"
                    } else {
                        "${song.source.label}未接入解析（${song.source.capabilityNote}）"
                    },
                )
            }
            logInfo(
                "resolve plan channels=" +
                    plan.channels.joinToString(",") { it.name } +
                    " localGateway=$localGateway",
            )
            val chainStartedAt = System.currentTimeMillis()
            val failures = mutableListOf<String>()
            var resolvedUrl: PlayUrl? = null
            for (channel in plan.channels) {
                try {
                    val resolved = when (channel) {
                        // 传整首歌：解析要用歌自己的平台（song.source），
                        // 不能用全局设置；网关旧路无预算、等它跑完
                        ResolveChannel.GATEWAY ->
                            getPlayUrl(song, quality).getOrThrow()
                        else -> withTimeout(channelBudgetMs(channel)) {
                            channelProviders.firstOrNull { it.channel == channel }
                                ?.resolve(song, quality)
                        }
                    }
                    if (resolved != null) {
                        resolvedUrl = resolved
                        break
                    }
                    failures += "${channel.label}：暂无可用解析"
                } catch (e: TimeoutCancellationException) {
                    // 通道预算超时 vs 整场被取消（切歌）：后者上下文已
                    // inactive，原样上抛；前者只算这一通道失败、继续串行。
                    // 只有一条路时超时原样抛、不套汇总壳
                    if (!currentCoroutineContext().isActive) throw e
                    if (plan.channels.size == 1) throw e
                    failures += "${channel.label}：超时未返回"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 只有一条路：原样抛它的失败，不套汇总壳
                    if (plan.channels.size == 1) throw e
                    // Error（如脚本引擎 LinkageError）也只算这一通道
                    // 失败：记录原因后继续下一通道，不连带整条链
                    failures += "${channel.label}：" +
                        (e.message ?: e.javaClass.simpleName)
                }
            }
            val playUrl = resolvedUrl ?: run {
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
