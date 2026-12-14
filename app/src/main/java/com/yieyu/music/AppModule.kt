package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.customsource.CustomSourceStore
import com.yieyu.core.customsource.LxProtocol
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.AttemptPlan
import com.yieyu.core.domain.repository.ChannelPlayUrlProvider
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.PlatformAccountRepository
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.ResolvePlan
import com.yieyu.core.domain.repository.ScriptContentProvider
import com.yieyu.core.domain.repository.canResolve
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.localUriString
import com.yieyu.core.domain.usecase.GetPlayUrlUseCase
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import com.yieyu.core.player.playback.DefinitiveResolveFailure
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

/** 一次解析执行的展开形态：全计划 / 单档全通道 / 基础尝试（预取） */
private enum class ResolveExecuteMode { PLAN, CHANNELS, BASIC }

/**
 * 组装层：domain 的取地址能力 -> player 的 URL 解析入口。
 * 解析结果带请求头（UA/Referer 等），播放器据此防止直链 403。
 *
 * 多解析优先级在这里真生效：执行计划由 domain 的 [ResolvePlan]
 * 按歌的平台生成，串行逐通道尝试、成功即停，永不并行竞速。
 * 默认序能用的打头（有直连的直连第一、无直连的网关第一），
 * 不行串行换网关/脚本（见 [ResolvePlan]）；
 * 用户明确排过序则按其顺序逐个试，全部失败把各通道原因汇总
 * 抛出。直连与自定义源由各自模块实现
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

    /**
     * 自定义源 lyric/pic 动作往这个集合里注册（歌词链兜底）；
     * 没人注册时是空集。声明与注入两处统一抑制通配，理由同上：
     * 裸写 Set<ScriptContentProvider> 会变成 Set<? extends …>，
     * 与 @IntoSet 贡献的精确绑定对不上，Hilt 报 MissingBinding。
     */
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

        // 通道总预算（ResolveRace 单一事实源，预算本身已含余量）：
        // 直连容两跳串行请求；自定义是多请求脚本，预算对齐脚本
        // 总预算。网关恢复旧口径（2026-12-13 夜雨拍板）：不套
        // 通道预算、不封顶，等它一档一档试完——最初能播的版本
        // 就是这么走的，后加的 20 秒封顶会在网关慢响应时把梯子
        // 掐死在能出链的那一档之前。脚本兜底排在网关真跑完
        // 失败之后，串行顺序不变。null = 不封顶。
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
            accountRepository: PlatformAccountRepository,
            customSourceStore: CustomSourceStore,
        ): PlayUrlProvider = object : PlayUrlProvider {

            override fun failurePolicy(): FailurePolicy =
                playbackSettings.options().failurePolicy

            /** 单音质全通道（缓存/投屏等旧口径调用方） */
            override suspend fun resolve(song: Song, quality: AudioQuality): ResolvedSource =
                execute(song, quality, resumeAfter = null, mode = ResolveExecuteMode.CHANNELS)

            /** 一维计划一次走完：失败步决定展开维度，流失败按尝试续走 */
            override suspend fun resolvePlan(
                song: Song,
                quality: AudioQuality,
                resumeAfter: ResolveAttempt?,
            ): ResolvedSource =
                execute(song, quality, resumeAfter, mode = ResolveExecuteMode.PLAN)

            /** 基础尝试（预取）：首选通道 × 请求档，只打一次不展开 */
            override suspend fun resolveBasic(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource =
                execute(song, quality, resumeAfter = null, mode = ResolveExecuteMode.BASIC)

            private suspend fun execute(
                song: Song,
                quality: AudioQuality,
                resumeAfter: ResolveAttempt?,
                mode: ResolveExecuteMode,
            ): ResolvedSource {
                // 本地文件：SAF Uri 即直链，不联网、不走解析通道
                if (song.isLocalFile()) {
                    val uri = song.localUriString()
                        ?: throw IllegalStateException("本地文件地址损坏：${song.title}")
                    return ResolvedSource(url = uri, actualQuality = quality)
                }
                val (order, disabled) = AppPrefs.resolveChain(context)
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
                // 通道序（ResolvePlan 纯函数，按歌的平台）：默认序能用的打头，
                // 用户排过序按其顺序。账号候选入列由 canResolve 单点派生
                // （已登录 && allowResolve && 有直连），占直连槽位、不多打
                // 请求；脚本槽位带首个启用且声明该平台的脚本 id。
                // 失败步在此之上展开音质维度成一维计划。
                val plan = ResolvePlan.of(
                    order, disabled, song.source,
                    accountCanResolve = canResolve(
                        accountRepository.accounts.value[song.source],
                        accountRepository.credentialUse(song.source),
                    ),
                    scriptId = LxProtocol.codeOf(song.source)?.let { code ->
                        customSourceStore.sources.value.firstOrNull {
                            it.enabled && code in it.musicUrlCodes
                        }?.id
                    },
                )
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
                val attempts = when (mode) {
                    ResolveExecuteMode.PLAN -> AttemptPlan.build(
                        candidates = plan.candidates,
                        requestedQuality = quality,
                        policy = failurePolicy(),
                        resumeAfter = resumeAfter,
                    )
                    ResolveExecuteMode.CHANNELS -> plan.candidates.map {
                        ResolveAttempt(it.channel, quality, it.resolverId)
                    }
                    ResolveExecuteMode.BASIC ->
                        AttemptPlan.basic(plan.candidates, quality)
                }
                if (attempts.isEmpty()) {
                    // 流失败续走时计划已走完：如实失败，播放器收尾跳歌/报错
                    throw ResolveRace.AllFailed(
                        listOf("解析计划已试完（换服务/降质都试过了）"),
                    )
                }
                logInfo(
                    "resolve plan attempts=" + attempts.joinToString(",") {
                        "${it.resolverId}@${it.quality.name}"
                    },
                )
                val chainStartedAt = System.currentTimeMillis()
                val failures = mutableListOf<String>()
                var resolvedUrl: PlayUrl? = null
                var resolvedAttempt: ResolveAttempt? = null
                // 加密链只作全计划兜底：先记下、继续串行试其余尝试，
                // 全程无明文才用它试播（ekey 有时误报、文件其实明文）。
                var encryptedFallback: PlayUrl? = null
                // 明确无链的通道剪掉其剩余降档尝试：试听/无版权/404
                // 降档还是无链，不白打；其余通道不受影响照常试。
                val prunedChannels = mutableSetOf<ResolveChannel>()
                // 通道预算跨尝试共享一份 deadline：同一通道的降档
                // 尝试不再每档重领整份预算（预算不叠乘）。网关预算
                // 为 null（不封顶旧口径），不进这张表、不受影响。
                val channelDeadlines = mutableMapOf<ResolveChannel, Long>()
                for (attempt in attempts) {
                    if (attempt.channel in prunedChannels) continue
                    try {
                        val runChannel: suspend () -> PlayUrl? = {
                            when (attempt.channel) {
                                // 传整首歌：解析要用歌自己的平台（song.source），
                                // 不能用全局设置；网关旧路不套预算、等它跑完
                                ResolveChannel.GATEWAY ->
                                    getPlayUrl(song, attempt.quality).getOrThrow()
                                else -> channelProviders
                                    .firstOrNull { it.channel == attempt.channel }
                                    ?.resolve(song, attempt.quality)
                            }
                        }
                        val budgetMs = channelBudgetMs(attempt.channel)
                        val resolved = if (budgetMs == null) {
                            runChannel()
                        } else {
                            val deadline = channelDeadlines.getOrPut(attempt.channel) {
                                System.currentTimeMillis() + budgetMs
                            }
                            val remainingMs = deadline - System.currentTimeMillis()
                            // 本通道预算已在前面尝试里耗尽：不再重领，
                            // 按超时记失败继续下一通道（不假装试过）
                            if (remainingMs <= 0L) {
                                throw IllegalStateException(
                                    "通道预算已耗尽（前面尝试已用完）",
                                )
                            }
                            withTimeout(remainingMs) { runChannel() }
                        }
                        // 空链/已过期链不算成功：继续下一尝试
                        val usable = resolved?.takeIf {
                            it.url.isNotBlank() &&
                                (it.expiresAt ?: Long.MAX_VALUE) >
                                System.currentTimeMillis()
                        }
                        if (usable != null && !usable.encrypted) {
                            resolvedUrl = usable
                            resolvedAttempt = attempt
                            break
                        }
                        if (usable != null && encryptedFallback == null) {
                            encryptedFallback = usable
                        }
                        failures += "${attempt.channel.label}@${attempt.quality.label}：" +
                            if (usable != null) "只有加密直链" else "暂无可用解析"
                    } catch (e: TimeoutCancellationException) {
                        // 通道预算超时 vs 整场被取消（切歌）：后者原样上抛；
                        // 只有一条尝试时超时原样抛、不套汇总壳
                        if (!currentCoroutineContext().isActive) throw e
                        if (attempts.size == 1) throw e
                        failures += "${attempt.channel.label}@${attempt.quality.label}：超时未返回"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // 只有一条尝试：原样抛它的失败，不套汇总壳
                        if (attempts.size == 1) throw e
                        failures += "${attempt.channel.label}@${attempt.quality.label}：" +
                            (e.message ?: e.javaClass.simpleName)
                        // 撞限流立刻停整条计划：继续换通道/降档只会
                        // 多打网关把限流打狠，退避在网关层不在这里连环试
                        if (DefinitiveResolveFailure.isRateLimited(e.message)) break
                        if (DefinitiveResolveFailure.isDefinitive(e.message)) {
                            prunedChannels += attempt.channel
                        }
                    }
                }
                // 加密兜底用时复验：记下它之后整条计划还要串行
                // 走完（网关不封顶，等待窗口真实存在），交付时已
                // 过期的兜底不交付、不进缓存，按全失败如实收尾
                val usableFallback = encryptedFallback?.takeIf {
                    (it.expiresAt ?: Long.MAX_VALUE) > System.currentTimeMillis()
                }
                val playUrl = resolvedUrl ?: usableFallback ?: run {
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
                return ResolvedSource(
                    url = playUrl.url,
                    headers = playUrl.headers,
                    expiresAtMs = playUrl.expiresAt,
                    encrypted = playUrl.encrypted,
                    encryption = playUrl.encryption,
                    fallbackUrl = playUrl.fallbackUrl,
                    backupUrl = playUrl.backupUrl,
                    actualQuality = playUrl.quality,
                    // 加密兜底是整条计划走完才用的：尝试记为计划末尾，
                    // 流失败续走为空，不把已试过的尝试再打一遍
                    attempt = resolvedAttempt ?: attempts.last(),
                )
            }
        }
    }
}
