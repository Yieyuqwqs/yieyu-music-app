package com.yieyu.music

import android.content.Context
import android.util.Log
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.AttemptPlan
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
import com.yieyu.core.domain.util.AudioHeadSniff
import com.yieyu.core.domain.util.HttpDefaults
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import com.yieyu.core.player.audio.Qmc2Decryptor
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.HttpURLConnection
import java.net.URL

/** 一次解析执行的展开形态：全计划 / 单档全通道 / 基础尝试（预取） */
private enum class ResolveExecuteMode { PLAN, CHANNELS, BASIC, CANDIDATE }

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

        /** 加密链验头结论：明文能播 / 解密后能播 / 解不开死链 / 探不到 */
        private enum class EncryptedHeadVerdict { PLAIN, ENCRYPTED, DEAD, UNKNOWN }

        /** 解密探到的头字节再验：解出真音频头才算这条链能出声。 */
        private fun decryptHeadIsAudio(link: PlayUrl, head: ByteArray): Boolean =
            link.ekey?.takeIf { it.isNotBlank() }
                ?.let { Qmc2Decryptor.fromEkey(it) }
                ?.let { decryptor ->
                    val copy = head.copyOf()
                    decryptor.decrypt(copy, 0, copy.size, 0L)
                    AudioHeadSniff.sniffHead(copy).isAudio
                } ?: false

        /** 加密链真实字节验头：只探加密链（明文首链即播不加请求），
         * Range 只读 16 字节。非音频头必须解密后验出真音频头才停计划，
         * 解不开（ekey 缺失/派生失败/解密后仍非音频）作死链继续计划，
         * 不冒充能播把别的通道堵死。探不到交拉流层首块分流。 */
        private suspend fun probeEncryptedHead(link: PlayUrl): EncryptedHeadVerdict =
            withContext(Dispatchers.IO) {
                runCatching {
                    val conn = URL(link.url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 2_500
                    conn.readTimeout = 2_500
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("Range", "bytes=0-15")
                    conn.setRequestProperty("User-Agent", HttpDefaults.USER_AGENT)
                    link.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                    conn.responseCode.takeIf { it == 200 || it == 206 }?.let {
                        val head = conn.inputStream.use { input ->
                            ByteArray(16).also { buf ->
                                var off = 0
                                while (off < buf.size) {
                                    val n = input.read(buf, off, buf.size - off)
                                    n.takeIf { it > 0 }?.let { off += it } ?: break
                                }
                            }
                        }
                        when {
                            AudioHeadSniff.sniffHead(head).isAudio ->
                                EncryptedHeadVerdict.PLAIN
                            decryptHeadIsAudio(link, head) ->
                                EncryptedHeadVerdict.ENCRYPTED
                            else -> EncryptedHeadVerdict.DEAD
                        }
                    }.also { conn.disconnect() }
                }.getOrNull() ?: EncryptedHeadVerdict.UNKNOWN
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

            /** 跨平台候选：单通道一次，脚本优先（谁能出声放谁） */
            override suspend fun resolveCandidate(
                song: Song,
                quality: AudioQuality,
            ): ResolvedSource =
                execute(song, quality, resumeAfter = null, mode = ResolveExecuteMode.CANDIDATE)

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
                // 通道序（ResolvePlan 纯函数，按歌的平台）：默认序能用的打头，
                // 用户排过序按其顺序。失败步在此之上展开音质维度成一维计划。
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
                val attempts = when (mode) {
                    ResolveExecuteMode.PLAN -> AttemptPlan.build(
                        channels = plan.channels,
                        requestedQuality = quality,
                        policy = failurePolicy(),
                        resumeAfter = resumeAfter,
                    )
                    ResolveExecuteMode.CHANNELS ->
                        plan.channels.map { ResolveAttempt(it, quality) }
                    ResolveExecuteMode.BASIC -> AttemptPlan.basic(plan.channels, quality)
                    // 候选单通道：脚本→直连→网关取第一个可用，不展开计划
                    ResolveExecuteMode.CANDIDATE -> listOf(
                        ResolveChannel.CUSTOM,
                        ResolveChannel.DIRECT,
                        ResolveChannel.GATEWAY,
                    ).firstOrNull { it in plan.channels }
                        ?.let { listOf(ResolveAttempt(it, quality)) }
                        ?: emptyList()
                }
                if (attempts.isEmpty()) {
                    // 流失败续走时计划已走完：如实失败，播放器收尾跳歌/报错
                    throw ResolveRace.AllFailed(
                        listOf("解析计划已试完（换服务/降质都试过了）"),
                    )
                }
                logInfo(
                    "resolve plan attempts=" + attempts.joinToString(",") {
                        "${it.channel.name}@${it.quality.name}"
                    },
                )
                val chainStartedAt = System.currentTimeMillis()
                val failures = mutableListOf<String>()
                var resolvedUrl: PlayUrl? = null
                var resolvedAttempt: ResolveAttempt? = null
                // 验头非音频的加密死链：只作全计划兜底，不交播放器
                // 触发恢复链回头刷别的平台（687 真机酷狗全绿不放）
                var deadLinkFallback: PlayUrl? = null
                var deadLinkAttempt: ResolveAttempt? = null
                // 明确无链的通道剪掉其剩余降档尝试：试听/无版权/404
                // 降档还是无链，不白打；其余通道不受影响照常试。
                val prunedChannels = mutableSetOf<ResolveChannel>()
                // 通道预算跨尝试共享一份 deadline：同一通道的降档尝试不再每档重领整份预算（预算不叠乘）。网关预算为
                // null（不封顶旧口径），不进这张表、不受影响。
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
                            // 单尝试预算：直连 min(25s, 通道剩余)，脚本原样剩余；网关不进此分支（预算恒 null 不封顶，
                            // 见 channelBudgetMs）
                            val attemptBudgetMs =
                                ResolveRace.attemptBudgetMs(attempt.channel, remainingMs)
                                    ?: remainingMs
                            withTimeout(attemptBudgetMs) { runChannel() }
                        }
                        // 空链/已过期链不算成功：继续下一尝试
                        val usable = resolved?.takeIf {
                            it.url.isNotBlank() &&
                                (it.expiresAt ?: Long.MAX_VALUE) >
                                System.currentTimeMillis()
                        }
                        // 谁能出声放谁：明文首链立刻播停请求；加密链验真实
                        // 字节头分流：真音频是 ekey 误报、摘掉 ekey 明文播，
                        // 解密后验出真音频头才停请求解密播，解不开作死链
                        // 兜底继续计划试别的通道，探不到交拉流首块分流。
                        val playable = usable?.let { link ->
                            link.takeUnless { it.encrypted }
                                ?: when (probeEncryptedHead(link)) {
                                    EncryptedHeadVerdict.PLAIN ->
                                        link.copy(ekey = null)
                                    EncryptedHeadVerdict.ENCRYPTED ->
                                        link.takeIf { !it.ekey.isNullOrBlank() }
                                    EncryptedHeadVerdict.DEAD -> null
                                    EncryptedHeadVerdict.UNKNOWN -> link
                                }
                        }
                        if (usable != null) {
                            playable?.let {
                                resolvedUrl = it
                                resolvedAttempt = attempt
                            }
                            when (resolvedUrl) {
                                null -> Unit
                                else -> break
                            }
                            deadLinkFallback = deadLinkFallback ?: usable
                            deadLinkAttempt = deadLinkAttempt ?: attempt
                            // 内梯通道一次已试完各档才剪；直连低档可能明文照试
                            attempt.channel.takeIf { it.internalLadder }
                                ?.let { prunedChannels += it }
                        }
                        failures += "${attempt.channel.label}@${attempt.quality.label}：" +
                            "暂无可用解析"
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
                val playUrl = resolvedUrl
                    ?: deadLinkFallback?.takeIf {
                        mode == ResolveExecuteMode.PLAN ||
                            mode == ResolveExecuteMode.CHANNELS
                    }
                    ?: run {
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
                    fallbackUrl = playUrl.fallbackUrl,
                    backupUrl = playUrl.backupUrl,
                    ekey = playUrl.ekey,
                    actualQuality = playUrl.quality,
                    // 流失败按出链尝试续走剩余计划，不重打已试过的
                    attempt = resolvedAttempt ?: deadLinkAttempt ?: attempts.last(),
                )
            }
        }
    }
}
