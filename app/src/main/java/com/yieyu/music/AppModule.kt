package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.ResolvePlan
import com.yieyu.core.domain.repository.ScriptContentProvider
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import com.yieyu.core.ui.AppPrefs

/** 组装层：domain 的取地址能力 -> player 的 URL 解析入口。解析结果带请求头（UA/Referer 等），
 * 播放器据此防止直链 403。 */

@Module
@InstallIn(SingletonComponent::class)
abstract class AppModule {

    /** 直连/自定义源模块往这个集合里注册；没人注册时是空集，链上只剩网关。 */
    @Multibinds
    abstract fun channelProviders(): Set<@JvmSuppressWildcards ChannelPlayUrlProvider>

    /** 自定义源 lyric/pic 动作往这个集合里注册（歌词链兜底）；没人注册时是空集。 */
    @Multibinds
    abstract fun scriptContentProviders(): Set<@JvmSuppressWildcards ScriptContentProvider>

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

        // 通道总预算（ResolveRace 单一事实源，预算本身已含余量）：直连容两跳串行请求；自定义是多请求脚本，
        // 预算对齐脚本总预算。
        private fun channelBudgetMs(channel: ResolveChannel): Long? = when (channel) {
            ResolveChannel.DIRECT -> ResolveRace.DIRECT_LANE_BUDGET_MS
            ResolveChannel.CUSTOM -> ResolveRace.CUSTOM_LANE_BUDGET_MS
            ResolveChannel.GATEWAY -> null
        }

        @Provides
        @Singleton
        fun providePlayUrlProvider(
            @ApplicationContext context: Context,
            getPlayUrl: GetPlayUrlUseCase,
            channelProviders: Set<@JvmSuppressWildcards ChannelPlayUrlProvider>,
            playbackSettings: PlaybackSettings,
        ): PlayUrlProvider = object : PlayUrlProvider {

            override fun failurePolicy(): FailurePolicy =
                playbackSettings.options().failurePolicy

            override suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource =
                execute(song, quality)

            override suspend fun resolvePlan(
                song: Song,
                quality: AudioQuality,
                resumeAfter: ResolveAttempt?,
            ): ResolvedSource = execute(song, quality)

            override suspend fun resolveBasic(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource = execute(song, quality)

            override suspend fun resolveCandidate(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource = execute(song, quality)

            // 金标链路：串行逐通道试、成功即停，拿到链直接交播放器
            private suspend fun execute(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource {
                // 本地文件：SAF Uri 即直链，不联网、不走解析通道
                if (song.isLocalFile()) {
                    val uri = song.localUriString()
                        ?: throw IllegalStateException("本地文件地址损坏：${song.title}")
                    return ResolvedSource(url = uri, actualQuality = quality)
                }
                val chain = AppPrefs.resolveChain(context)
                val order = chain.order
                val disabled = chain.disabled
                // 播放链路防御日志（脱敏）：只记平台/音质/通道/结果与耗时，
                // 不记歌名/id/直链/请求头；错误文案过 LogRedactor（可能带签名 URL）。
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
                // 金标计划：默认序只网关，否则启用通道全表串行
                val plan = ResolvePlan.of(
                    order, disabled, song.source, chain.thirdPartyEnabled,
                )
                if (plan.channels.isEmpty()) {
                    throw IllegalStateException(
                        when {
                            !chain.thirdPartyEnabled ->
                                "第三方解析总开关关着，这个平台没有个人账号直连，" +
                                    "去「第三方解析服务」打开总开关；搜索与歌词不受影响"
                            song.source.searchable ->
                                "${song.source.label}的解析通道都被关掉了，" +
                                    "去「第三方解析服务 → 解析优先级」打开至少一个；搜索与歌词不受影响"
                            else ->
                            "${song.source.label}未接入解析（${song.source.capabilityNote}）"
                        },
                    )
                }
                logInfo(
                    "resolve plan channels=" +
                        plan.channels.joinToString(",") { it.name },
                )
                val chainStartedAt = System.currentTimeMillis()
                val failures = mutableListOf<String>()
                var resolvedUrl: PlayUrl? = null
                var resolvedChannel: ResolveChannel? = null
                for (channel in plan.channels) {
                    try {
                        val resolved = when (channel) {
                            ResolveChannel.GATEWAY ->
                                getPlayUrl(song, quality).getOrThrow()
                            else -> withTimeout(channelBudgetMs(channel)!!) {
                                channelProviders
                                    .firstOrNull { it.channel == channel }
                                    ?.resolve(song, quality)
                            }
                        }
                        when (resolved) {
                            null -> failures += "${channel.label}：暂无可用解析"
                            else -> {
                                resolvedUrl = resolved
                                resolvedChannel = channel
                                break
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        when {
                            !currentCoroutineContext().isActive -> throw e
                            plan.channels ==
                                listOf(ResolveChannel.GATEWAY) -> throw e
                            else -> failures += "${channel.label}：超时未返回"
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        when {
                            plan.channels ==
                                listOf(ResolveChannel.GATEWAY) -> throw e
                            else -> failures += "${channel.label}：" +
                                (e.message ?: e.javaClass.simpleName)
                        }
                    }
                }
                val playUrl = resolvedUrl ?: run {
                    logWarn(LogRedactor.redact(
                        "resolve all-failed platform=${song.source.name} " +
                            "quality=${quality.name} " +
                            "failures=${failures.joinToString(";")}",
                    ))
                    throw ResolveRace.AllFailed(failures)
                }
                logInfo("resolve ok platform=${song.source.name} " +
                        "actualQuality=${playUrl.quality.name} " +
                        "encrypted=${playUrl.encrypted} " +
                        "elapsedMs=${System.currentTimeMillis() - chainStartedAt}")
                return ResolvedSource(
                    url = playUrl.url,
                    headers = playUrl.headers,
                    expiresAtMs = playUrl.expiresAt,
                    encrypted = playUrl.encrypted,
                    fallbackUrl = playUrl.fallbackUrl,
                    backupUrl = playUrl.backupUrl,
                    ekey = playUrl.ekey,
                    actualQuality = playUrl.quality,
                    attempt = resolvedChannel?.let { ResolveAttempt(it, quality) },
                )
            }
        }
    }
}
