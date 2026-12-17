package com.yieyu.core.player.playback

import com.yieyu.core.domain.util.asBit

import android.util.Log
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.player.OfflineAudioCache
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.ResolvedSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 缓存里的一条直链 */
data class CachedUrl(
    val url: String,
    val headers: Map<String, String>,
    /** 绝对过期时间（ms）；null 表示服务端没给，按 [UrlResolver.SAFE_TTL_MS] 兜底 */
    val expiresAtMs: Long?,
    /** 这条直链可能加密（服务端回了 ekey）；只用于失败时的文案，不阻止播放 */
    val encrypted: Boolean = false,
    /** 入缓存时刻：兜底 TTL 从这里算，不能每次 peek 用当前时间重算（那样永远不过期） */
    val cachedAtMs: Long = System.currentTimeMillis(),
    val fallbackUrl: String? = null,
    val actualQuality: AudioQuality? = null,
    /** 同流备用 CDN 直链（见 ResolvedSource.backupUrl 约定）：
     * 主链 open/read 失败时 DataSource 层自动切换，请求头与主链同口径。 */
    val backupUrl: String? = null,
    /** 这条直链实际来自哪个平台。跨平台换源时与歌曲自己的平台不同，界面据此如实标注（不冒充原平台）；
     * 普通解析等于歌曲平台。 */
    val actualSource: MusicPlatform? = null,
    /** 换源说明（原平台为何没播成、换到了哪）；没换源为 null */
    val sourceSwitchNote: String? = null,
    /** 出链尝试身份（通道 × 请求档）：流失败续走计划用，见 ResolvedSource.attempt */
    val attempt: ResolveAttempt? = null,
    /** 原样透传的 ekey：只随内存缓存走，不落盘、不进日志 */
    val ekey: String? = null,
)

/** 多通道并行竞速：所有通道同时跑，先到先得，败者取消。为什么不能串行逐个试（秒播的根因）：
 * 串行链的成功延迟 =前面每个失败/慢通道的耗时之和。 */
object ResolveRace {

    /** 首个成功后的基础宽限：够同级通道「差一点就到」时翻盘，又不拖秒播 */
    const val DEFAULT_GRACE_MS = 250L

    /** 降一档多给的宽限步长：降档结果先到时保音质/优先级的翻盘窗口 */
    const val DOWNGRADE_GRACE_PER_TIER_MS = 350L

    /** 从首个成功起宽限总封顶（含续期）：再等就不是秒播了 */
    const val MAX_GRACE_MS = 1_200L

    /** 加密直链的竞速评分：低于最低音质档，任何明文链都能翻盘 */
    const val ENCRYPTED_SCORE = -1

    /** 底层单请求硬超时（network 侧 ResolveClient/PlatformHttp 的
     * callTimeout 同为 10 秒；改那边必须同步改这里，反之亦然）。 */
    const val UNDERLYING_CALL_TIMEOUT_MS = 10_000L

    /** 预算高出 callTimeout 的余量：让在飞请求自己超时报真实原因 */
    const val LANE_BUDGET_SLACK_MS = 500L

    /** 平台直连通道预算：哔哩 pagelist→playurl、酷狗 playInfo→wwwapi 都是两跳串行请求，
     * 每跳 callTimeout 10 秒。 */
    const val DIRECT_LANE_BUDGET_MS =
        2 * UNDERLYING_CALL_TIMEOUT_MS + LANE_BUDGET_SLACK_MS

    /** 自定义音源通道预算：与脚本总预算（全部脚本 × 音质梯子， domain 的 [CUSTOM_SOURCE_
     * RESOLVE_TIMEOUT_MS] 单一事实源）对齐再加余量。 */
    const val CUSTOM_LANE_BUDGET_MS =
        CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS + LANE_BUDGET_SLACK_MS

    /** 通道预算与底层 callTimeout 对齐：预算不小于 callTimeout + [LANE_
     * BUDGET_SLACK_MS]。 */
    fun alignedBudgetMs(budgetMs: Long, callTimeoutMs: Long?): Long =
        callTimeoutMs?.let { maxOf(budgetMs, it + LANE_BUDGET_SLACK_MS) }
            ?: budgetMs

    /** 直连单尝试预算上限：一次尝试最多等这么久（通道剩余更少时用剩余） */
    const val DIRECT_ATTEMPT_BUDGET_MS = 25_000L

    /** 单次尝试预算：直连 min(25s, 通道剩余)、脚本原样用通道剩余；
     * 网关恒 null 不封顶（旧口径，等它一档档试完）。 */
    fun attemptBudgetMs(channel: ResolveChannel, channelRemainingMs: Long): Long? =
        when (channel) {
            ResolveChannel.GATEWAY -> null
            ResolveChannel.DIRECT ->
                minOf(DIRECT_ATTEMPT_BUDGET_MS, channelRemainingMs)
            ResolveChannel.CUSTOM -> channelRemainingMs
        }

    /** 首个/更优成功到达时的宽限窗口（纯函数，单测守）：达请求音质只给基础宽限（保优先级）；每降一档多一个步长（保音质），
     * 封顶 [MAX_GRACE_MS]。 */
    fun graceMsFor(scoreOrdinal: Int, requestedOrdinal: Int, baseGraceMs: Long): Long {
        val gap = (requestedOrdinal - scoreOrdinal).coerceAtLeast(0)
        val tiered = DEFAULT_GRACE_MS + gap * DOWNGRADE_GRACE_PER_TIER_MS
        return maxOf(baseGraceMs, minOf(tiered, MAX_GRACE_MS))
    }

    /** 一条竞速通道：[priority] 越小越优先（用户排序的下标）；任务回 null = 无可用解析。 */
    class Lane<T>(
        val label: String,
        val priority: Int,
        val budgetMs: Long? = null,
        val callTimeoutMs: Long? = null,
        val task: suspend () -> T?,
    )

    /** 全部通道失败：[failures] 为「通道：原因」明细，已按优先级序排好 */
    class AllFailed(val failures: List<String>) :
        IllegalStateException("解析失败（${failures.joinToString("；")}）")

    private sealed interface Outcome<T> {
        val index: Int
        data class Success<T>(override val index: Int, val value: T) : Outcome<T>
        data class Failure<T>(override val index: Int, val detail: String) : Outcome<T>
    }

    private class Scored<T>(val value: T, val qualityScore: Int, val priority: Int, val label: String)

    suspend fun <T> race(
        lanes: List<Lane<T>>,
        requestedQuality: AudioQuality,
        graceMs: Long = DEFAULT_GRACE_MS,
        qualityOf: (T) -> AudioQuality?,
        // 加密直链（ekey 非空、本机可能解不开）不算「成功胜出」：它先到时只作全场兜底，评分压到最低档之下，宽限窗开满等明文链翻盘；
        // 以前只看音质，加密链能以请求音质「完美胜出」并取消还在路上的明文通道。
        encryptedOf: (T) -> Boolean = { false },
    ): T {
        require(lanes.isNotEmpty()) { "竞速至少要一条通道" }
        val startedAt = System.nanoTime()
        val outcomes = Channel<Outcome<T>>(Channel.UNLIMITED)
        // 挂在调用方 Job 下的 supervisor：切歌取消能传导进来，
        // 决策后取消败者又不必 join（见类注释）
        val raceJob = SupervisorJob(currentCoroutineContext()[Job])
        val scope = CoroutineScope(currentCoroutineContext() + raceJob)
        lanes.forEachIndexed { index, lane ->
            scope.launch {
                val outcome: Outcome<T> = try {
                    // 预算在竞速层统一封顶并与底层 callTimeout 对齐，
                    // 不靠每个调用方自己记得套 withTimeout 且套对数
                    val budget = lane.budgetMs?.let { alignedBudgetMs(it, lane.callTimeoutMs) }
                    // 网关 budget 恒 null：不套 withTimeout，等它跑完（旧口径）
                    val value = budget?.let { withTimeout(it) { lane.task() } }
                        ?: lane.task()
                    value?.let { Outcome.Success(index, it) }
                        ?: Outcome.Failure(index, "${lane.label}：暂无可用解析")
                } catch (e: TimeoutCancellationException) {
                    // 通道预算超时 vs 整场被取消：后者上下文已 inactive，原样上抛
                    currentCoroutineContext().isActive.takeUnless { it }
                        ?.let { throw e }
                    Outcome.Failure(index, "${lane.label}：超时未返回")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Error 也只算这一条通道失败：脚本引擎 LinkageError、
                    // 解析库 AssertionError 之类不能挂死整场竞速，更不能让上层连换源都跳过。记录类名+原因继续。
                    Outcome.Failure(
                        index,
                        "${lane.label}：${e.message ?: e.javaClass.simpleName}",
                    )
                }
                outcomes.trySend(outcome)
            }
        }
        try {
            var best: Scored<T>? = null
            var graceDeadlineNanos: Long? = null
            var firstSuccessNanos: Long? = null
            val failures = mutableListOf<Pair<Int, String>>()
            val pending = lanes.indices.toMutableSet()
            while (pending.isNotEmpty()) {
                val deadline = graceDeadlineNanos
                val outcome = if (deadline == null) {
                    outcomes.receive()
                } else {
                    val remainingMs = (deadline - System.nanoTime()) / 1_000_000
                    if (remainingMs <= 0) break
                    withTimeoutOrNull(remainingMs) { outcomes.receive() } ?: break
                }
                pending.remove(outcome.index)
                when (outcome) {
                    is Outcome.Success -> {
                        val lane = lanes[outcome.index]
                        // 实际音质未知按请求档算：不因没回报就被降档结果抢走。
                        // qualityOf 本身抛 Error 也不能挂死竞速：按未知音质处理
                        val reported = try {
                            qualityOf(outcome.value)?.ordinal
                        } catch (_: Throwable) {
                            null
                        }
                        val encrypted = try {
                            encryptedOf(outcome.value)
                        } catch (_: Throwable) {
                            false
                        }
                        val score = listOf(
                            minOf(
                                reported ?: requestedQuality.ordinal,
                                requestedQuality.ordinal,
                            ),
                            ENCRYPTED_SCORE,
                        )[encrypted.asBit()]
                        val current = best
                        val improved = current == null || score > current.qualityScore ||
                            (score == current.qualityScore && lane.priority < current.priority)
                        Scored(outcome.value, score, lane.priority, lane.label)
                            .takeIf { improved }?.let { best = it }
                        val now = System.nanoTime()
                        firstSuccessNanos = firstSuccessNanos ?: now
                        // 宽限：首个成功开窗；更优但仍降档的结果到达可续期（它证明待定通道在陆续回来，请求音质可能还在路上），但总窗从首个成功起封顶，
                        // 绝不无限续。完美结果在下面立刻 break，根本走不到等宽限这一步。
                        Unit.takeIf {
                            graceDeadlineNanos == null || improved
                        }?.let {
                            val windowMs = graceMsFor(score, requestedQuality.ordinal, graceMs)
                            val capMs = maxOf(MAX_GRACE_MS, graceMs)
                            val capped = firstSuccessNanos!! + capMs * 1_000_000
                            val proposed = now + windowMs * 1_000_000
                            graceDeadlineNanos = maxOf(
                                graceDeadlineNanos ?: Long.MIN_VALUE,
                                minOf(proposed, capped),
                            )
                        }
                    }
                    is Outcome.Failure ->
                        failures += lanes[outcome.index].priority to outcome.detail
                }
                val winner = best
                // 待定通道已不可能胜出（音质达标且优先级都不更高）就立刻走，不等宽限走完
                if (winner != null && pending.none { index ->
                        winner.qualityScore < requestedQuality.ordinal ||
                            lanes[index].priority < winner.priority
                    }
                ) {
                    break
                }
            }
            val winner = best ?: throw AllFailed(
                failures.sortedBy { it.first }.map { it.second },
            )
            runCatching {
                Log.i(
                    LogRedactor.PLAYBACK_LOG_TAG,
                    "resolve race winner=${winner.label} lanes=${lanes.size} " +
                        "elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}",
                )
            }
            return winner.value
        } finally {
            // 取消败者但不等待：阻塞读靠底层 callTimeout 收尾，不拖胜者
            raceJob.cancel()
        }
    }
}

/** 「这首歌在原平台明确没有可用直链」的失败判定（纯函数，单测守）。 */
object DefinitiveResolveFailure {

    private val MARKERS = listOf(
        "试听", // 试听拦截/只有试听：降档还是试听
        "无版权",
        "没有版权",
        "版权受限",
        "付费/VIP", // QQ 各档 vkey 全无直链后才报这一句（歌级）
        "已下架",
        "没有可用的", // 没有可用的音频流 / 没有可用的平台 id
        "取不到直链",
        "取不到播放直链",
        "地区受限",
        "地区限制",
        "错误占位音频", // 网关梯子全档试完仍占位 = 这首无链
        "支持的平台里", // 不在解析服务/网关支持的平台里
        "code=404",
        "HTTP 404",
    )

    /** 网关限流判定：自愈/手动换源据此停手——限流时逐档降档、换候选都只会多打网关请求把限流打狠，
     * 退避冷却在网关层（ResolveClient），这里只负责不再连环试。 */
    fun isRateLimited(message: String?): Boolean =
        message?.takeUnless { it.isBlank() }?.let { text ->
            listOf(
                "过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
                "too many requests", "rate limit",
            ).any { it in text.lowercase() }
        } ?: false

    fun isDefinitive(message: String?): Boolean =
        // 限流也算「再试无用」：自愈梯子快速失败，不连环重试
        // 404 只在带失败语境时认：裸数字可能来自 id/时长等无关字段
        isRateLimited(message) ||
            message?.takeUnless { it.isBlank() }?.let { text ->
                MARKERS.any { it in text } ||
                    (TextScan.containsStandalone404(text) &&
                        listOf("不存在", "无此", "找不到", "not found", "Not Found")
                            .any { it in text })
            } == true
}

/** 一次解析走多长的候选序列：播放全序列，预取只基础尝试 */
enum class CandidateScope { FULL, PREFETCH }

/** 播放地址缓存：LRU + TTL + single-flight。 */
@Singleton
class UrlResolver @Inject constructor(
    private val provider: PlayUrlProvider,
    musicRepository: MusicRepository,
    /** 智能离线缓存：常听歌的本地文件，只作联网解析失败兜底（见 resolve） */
    private val offlineCache: OfflineAudioCache? = null,
) {

    /** 单测替身：不接跨平台换源（搜索恒空）、不接离线缓存 */
    internal constructor(provider: PlayUrlProvider) : this(
        provider,
        object : MusicRepository {
            override suspend fun search(
                keyword: String,
                page: Int,
                pageSize: Int,
                platform: MusicPlatform?,
            ): List<Song> = emptyList()

            override suspend fun getPlayUrl(
                songId: String,
                quality: AudioQuality,
                source: MusicPlatform,
            ) = throw IllegalStateException("test stub")

            override suspend fun getLyric(song: Song) =
                com.yieyu.core.domain.model.Lyric.EMPTY
        },
    )

    private val crossSourceFinder = CrossSourceFinder { platform, keyword ->
        musicRepository.search(keyword, page = 1, pageSize = 20, platform = platform)
    }

    /** 换源查找结果缓存（songKey → 结果+时刻）：手动换源反复触发时同一首歌不必反复搜五个平台。缓存 10
     * 分钟（含「没匹配到」的负结果），重试只复用候选逐个试解析，不重复搜索。 */
    private val crossFindCache =
        object : LinkedHashMap<String, Pair<Long, CrossSourceFinder.Result>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Pair<Long, CrossSourceFinder.Result>>?,
            ): Boolean = size > CROSS_CACHE_CAPACITY
        }

    @Synchronized
    private fun cachedCrossFind(songKey: String): CrossSourceFinder.Result? {
        val hit = crossFindCache[songKey] ?: return null
        return hit.takeUnless {
            System.currentTimeMillis() - it.first > CROSS_CACHE_TTL_MS
        }?.second ?: run {
            crossFindCache.remove(songKey)
            null
        }
    }

    @Synchronized
    private fun putCrossFind(songKey: String, result: CrossSourceFinder.Result) {
        crossFindCache[songKey] = System.currentTimeMillis() to result
    }

    private val cache = object : LinkedHashMap<String, CachedUrl>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedUrl>?): Boolean =
            size > CAPACITY
    }

    private class LockEntry {
        val mutex = Mutex()
        var refs = 0
    }

    private val locks = ConcurrentHashMap<String, LockEntry>()

    /** invalidate/clearAll 代次：在飞解析完成时若代次已变，不把失效条目写回缓存 */
    private val keyGenerations = ConcurrentHashMap<String, Long>()

    @Volatile
    private var clearGeneration = 0L

    /** 直链 → 请求头（DataSource 需要按解析后的 URL 取头，防 403） */
    private val headersByUrl = object : LinkedHashMap<String, Map<String, String>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > CAPACITY * 2
    }

    @Synchronized
    fun headersFor(url: String): Map<String, String> = headersByUrl[url].orEmpty()

    /** 主直链 → 同流备用 CDN 直链（DataSource 主备切换查这里，O(1) 不联网） */
    private val backupByUrl = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > CAPACITY * 2
    }

    @Synchronized
    fun backupUrlFor(url: String): String? = backupByUrl[url]

    /** 直链 → ekey（加密流解密按 URL 取，只在内存旁表走，不落盘不进日志） */
    private val ekeyByUrl = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > CAPACITY * 2
    }

    @Synchronized
    fun ekeyFor(url: String): String? = ekeyByUrl[url]

    /** 只查直链缓存，给播放器的 DataSource 用（绝不阻塞、绝不联网）。智能离线缓存不在这里顶替：
     * peek 命中离线文件会让播放器绕过联网解析直接播本地文件（旧版口径是联网直链优先）。 */
    @Synchronized
    fun peek(key: String): CachedUrl? {
        val hit = cache[key] ?: return null
        return hit.takeUnless {
            isExpired(it, System.currentTimeMillis())
        } ?: run {
            cache.remove(key)
            // 不删 headers/backup 登记：真实直链可能已进 MediaItem （首曲/无缝下一首），
            // 过期判定发生在切歌 peek 时删头。
            null
        }
    }

    /** 离线条目 → CachedUrl（文件不在了返回 null，不给假地址） */
    private fun offlineCachedUrl(
        entry: com.yieyu.core.domain.model.SmartCacheEntry,
    ): CachedUrl? {
        val store = offlineCache ?: return null
        val file = store.fileFor(entry)
            .takeIf { it.isFile && it.length() > 0L } ?: return null
        return CachedUrl(
            url = file.toURI().toString(),
            headers = emptyMap(),
            expiresAtMs = null,
            actualQuality = entry.quality,
            actualSource = entry.song.source,
            sourceSwitchNote = "已用智能离线缓存（${entry.quality.label}），断网也能播",
        )
    }

    /** 解析（命中缓存直接返回）。同一 key 并发只打一次网络。[scope]：候选序列长度。 */
    suspend fun resolve(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
        scope: CandidateScope = CandidateScope.FULL,
        timeoutMs: Long? = null,
        resumeAfter: ResolveAttempt? = null,
    ): CachedUrl {
        // 键带平台：网易云与 QQ 同数字 id 不能命中对方的直链
        val songKey = "${song.source.name}|${song.id}"
        val key = keyOf(songKey, quality)
        force.takeUnless { it }?.let {
            peek(key)?.let { hit -> return hit }
        }
        val startedAt = System.currentTimeMillis()
        val genAtStart = clearGeneration
        val keyGenAtStart = keyGenerations[key] ?: 0L
        // 降档别名键（实际档）解析前还不知道：全档代次先快照，
        // 解析期间实际档被 invalidate 时别名也不能写回复活
        val aliasGenAtStart = AudioQuality.entries.associateWith {
            keyGenerations[keyOf(songKey, it)] ?: 0L
        }

        val entry = synchronized(locks) {
            locks.getOrPut(key) { LockEntry() }.also { it.refs++ }
        }
        try {
            // 默认不套解析总超时（旧版口径）：等 single-flight 锁 +通道链 +（显式允许时的）换源都等到自己返回/失败，
            // 不把慢但能回的响应掐成「解析超时」。
            val locked: suspend () -> CachedUrl = {
            entry.mutex.withLock {
                // force 时 file: 条目不算「刚刷新过」：离线兜底不进
                // 本缓存，但防御性排除，免得坏文件堵住 force 重解析
                // 非 force 命中直接用；force 时若等待期间别人刚刷新过，也不用再打一次
                peek(key)?.takeIf {
                    !force ||
                        (it.cachedAtMs >= startedAt &&
                            !it.url.startsWith("file:"))
                }?.let { return@withLock it }
                val cached = try {
                    val resolved: ResolvedSource = when (scope) {
                        CandidateScope.PREFETCH -> provider.resolveBasic(song, quality)
                        CandidateScope.FULL ->
                            provider.resolvePlan(song, quality, resumeAfter)
                    }
                    CachedUrl(
                        url = resolved.url,
                        headers = resolved.headers,
                        expiresAtMs = resolved.expiresAtMs,
                        encrypted = resolved.encrypted,
                        fallbackUrl = resolved.fallbackUrl,
                        actualQuality = resolved.actualQuality,
                        backupUrl = resolved.backupUrl,
                        actualSource = song.source,
                        attempt = resolved.attempt,
                        ekey = resolved.ekey,
                    ).also { resetCrossTail("${song.source.name}|${song.id}") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VirtualMachineError) {
                    // OOM/栈溢出后继续换源只会扩大故障，原样上抛
                    throw e
                } catch (e: Throwable) {
                    // Error（如脚本引擎 LinkageError）同样进离线兜底/换源，
                    // 不能因为不是 Exception 就把换源整段跳过
                    logWarn(LogRedactor.redact(
                            "resolve provider fail platform=${song.source.name} " +
                                "quality=${quality.name} force=$force " +
                                "error=${e.javaClass.simpleName}: ${e.message}",
                        ),
                    )
                    // 联网解析失败先看离线缓存兜底（低档缓存也用，
                    // 实际音质如实标注）：断网时常听歌照样能播
                    offlineCache?.entryFor(song)?.let { entry ->
                        offlineCachedUrl(entry)?.let {
                            logInfo(
                                "resolve offline-cache fallback platform=${song.source.name} " +
                                    "quality=${quality.name} cachedQuality=${entry.quality.name}",
                            )
                            // 不写进直链缓存：下次播放仍先联网解析
                            return@withLock it
                        }
                    }
                    // 序列走到尾部：跨平台同曲候选逐个试（有界、同一首只走一遍）；预取段到此为止抛原错误。尾部也全失败把原因并进原错误如实抛，
                    // 全失败不假播由播放器收尾。
                    when {
                        scope == CandidateScope.PREFETCH -> throw e
                        // 撞限流停手后不进跨平台尾部：尾部候选照样打
                        // 网关，只会把限流打狠（离线兜底在上面已试过）
                        DefinitiveResolveFailure.isRateLimited(e.message) -> throw e
                        !provider.failurePolicy().switchServiceActive -> throw e
                        else -> crossSourceResolve(song, quality, e, claimTail = true)
                            ?: throw e
                    }
                }
                // 解析期间被 invalidate/clearAll：结果可以给调用方用，但不能写回缓存复活
                val aliasGenUnchanged = cached.actualQuality?.let {
                    aliasGenAtStart[it] == (keyGenerations[keyOf(songKey, it)] ?: 0L)
                } ?: true
                cached.takeIf {
                    genAtStart == clearGeneration &&
                        keyGenAtStart == (keyGenerations[key] ?: 0L) &&
                        aliasGenUnchanged
                }?.let { cached ->
                    putWithDowngradeAlias(songKey, quality, cached)
                } ?: cached.takeIf { it.headers.isNotEmpty() || !it.ekey.isNullOrBlank() }?.let {
                    // 不写缓存也要登记请求头：调用方拿到的是裸 URL （CachedUrlRef 只带 url），
                    // 头只走这张旁表进 DataSource；不登记哔哩/酷狗类直链必 403，表现为「拿到链播不出」。
                    synchronized(this@UrlResolver) {
                        headersByUrl[it.url] = it.headers
                        it.backupUrl?.let { backup ->
                            headersByUrl[backup] = it.headers
                        }
                        it.ekey?.takeIf { ekey -> ekey.isNotBlank() }?.let { ekey ->
                            ekeyByUrl[it.url] = ekey
                            it.backupUrl?.let { backup -> ekeyByUrl[backup] = ekey }
                        }
                    }
                }
                cached
            }
            }
            return timeoutMs?.let {
                withTimeout(it.coerceAtLeast(1L)) { locked() }
            } ?: locked()
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().isActive.takeUnless { it }
                ?.let { throw e }
            logWarn(
                "resolve timeout platform=${song.source.name} " +
                    "quality=${quality.name} budgetMs=$timeoutMs",
            )
            throw IllegalStateException(
                "解析超时（${(timeoutMs ?: 0L) / 1000} 秒内通道链与换源均未返回），" +
                    "检查网络后点重试",
                e,
            )
        } finally {
            synchronized(locks) {
                entry.refs--
                entry.takeIf { it.refs <= 0 }
                    ?.let { locks.remove(key, it) }
            }
        }
    }

    /** 已走过跨平台尾部的歌（songKey → 时刻）：同一失败回合内尾部只走一遍，
     * 不拿每一档重复打候选网关；名额带过期，用户隔一会儿再点还能跨。 */
    private val crossTailTried = mutableMapOf<String, Long>()

    /** 跨平台候选队列剩余项（songKey → 未试候选）：候选链拉流死了续试下一个，
     * 谁能出声放谁，不再一死收尾。队列有界（MAX_AUTO_CROSS_TRIES）。 */
    private val crossQueues = mutableMapOf<String, List<CrossSourceCandidate>>()

    /** 用户手动重试：允许这一首再走一遍跨平台尾部 */
    @Synchronized
    fun resetCrossTail(songKey: String) {
        crossTailTried.remove(songKey)
        crossQueues.remove(songKey)
    }

    @Synchronized
    private fun claimCrossTail(songKey: String): Boolean {
        crossTailTried.takeIf { it.size >= CAPACITY }?.clear()
        val now = System.currentTimeMillis()
        val fresh = crossTailTried[songKey]
            ?.let { now - it < CROSS_TAIL_CLAIM_TTL_MS } ?: false
        fresh.takeUnless { it }?.let { crossTailTried[songKey] = now }
        return !fresh
    }

    /** 强制跨平台换源解析（不先试原平台）：手动换源入口（用户在歌曲菜单主动换版本）。播放失败自愈不再自动调用它（旧
     * 版口径）。 */
    suspend fun resolveViaCrossSource(
        song: Song,
        quality: AudioQuality,
        timeoutMs: Long? = null,
    ): CachedUrl? {
        val cached = try {
            timeoutMs?.let {
                withTimeout(it.coerceAtLeast(1L)) {
                    crossSourceResolve(song, quality, cause = null)
                }
            } ?: crossSourceResolve(song, quality, cause = null)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().isActive.takeUnless { it }
                ?.let { throw e }
            null
        } ?: return null
        putWithDowngradeAlias("${song.source.name}|${song.id}", quality, cached)
        return cached
    }

    /** 跨平台匹配同曲并逐个候选尝试解析。 */
    private suspend fun crossSourceResolve(
        song: Song,
        quality: AudioQuality,
        cause: Throwable?,
        claimTail: Boolean = false,
        presetCandidates: List<CrossSourceCandidate>? = null,
    ): CachedUrl? {
        val song = song.takeUnless {
            it.isLocalFile() || it.title.isBlank()
        } ?: return null
        val songKey = "${song.source.name}|${song.id}"
        // 自动尾部（claimTail）每平台只看前 5 条且吃 60s 软截止；手动直达不截、不吃截止。查找缓存按自动/手动分键，
        // 手动不吃自动的截断结果，自动也不借手动的全量结果绕截断。
        val findCacheKey = songKey + when (claimTail) {
            true -> "|auto"
            false -> "|manual"
        }
        val tailStartedAtMs = System.currentTimeMillis()
        // 续试队列时候选已定，不重复搜索
        val found = presetCandidates?.let {
            CrossSourceFinder.Result(it, emptyList(), emptyList())
        } ?: cachedCrossFind(findCacheKey) ?: try {
            crossSourceFinder.find(song, auto = claimTail).also {
                // 有平台搜索失败的结果不进负缓存：瞬时网络失败（断连/DNS 抖动）会被缓存成「没匹配到」毒化 10 分钟，
                // 期间自愈链每次换源都直接放弃。全部平台都搜过且确实没候选才缓存负结果。
                it.takeIf { result -> result.failedPlatforms.isEmpty() }
                    ?.let { result -> putCrossFind(findCacheKey, result) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            // 搜索层抛 Error 也只是「这次没找到候选」，不连带整场解析
            return null
        }
        // 换源最多试 3 个候选：再多就是拿等待时间换成功率，不值
        val auto = found.candidates
            .filter { it.assessment.autoAcceptable }
            .take(MAX_AUTO_CROSS_TRIES)
        // 尾部真正试到候选才算走过一遍：搜索瞬时失败/无候选不消耗名额，网络恢复后下一次解析还能走尾部；
        // 已走过则直接放弃尾部（降档梯子不重复打候选网关）。手动换源不占名额，用户点了就试。
        auto.takeIf {
            claimTail && it.isNotEmpty() && !claimCrossTail(songKey)
        }?.let { return null }
        // 候选串行逐个试（旧版一次一请求口径）：并行竞速时三个候选同时走通道链、各自再打网关梯子，
        // 一首歌瞬时十几个网关请求直接触发限流。串行按匹配排名试，成功即停；撞上限流立刻停手，不拿后面候选继续打网关。
        val tried = mutableListOf<String>()
        for ((candidateIndex, candidate) in auto.withIndex()) {
            // 尾部 60s 软截止：开新候选前检查，到点不再开新候选；
            // 在飞候选（含网关）不打断、等它自己返回/失败
            if (crossTailDeadlineExceeded(
                    tailStartedAtMs, System.currentTimeMillis(), claimTail,
                )
            ) {
                tried += "跨平台尾部已达 60 秒软截止，未再开新候选"
                break
            }
            val resolved = try {
                // 不套候选预算（旧版口径）：等候选通道链自己返回/
                // 失败；调用方显式传的总预算由外层 withTimeout 封顶
                provider.resolveCandidate(candidate.song, quality)
            } catch (e: CancellationException) {
                currentCoroutineContext().isActive.takeUnless { it }
                    ?.let { throw e }
                tried += "${candidate.song.source.label}：超时未返回"
                continue
            } catch (e: VirtualMachineError) {
                throw e
            } catch (e: Throwable) {
                tried += "${candidate.song.source.label}：" +
                    (e.message ?: e.javaClass.simpleName)
                if (DefinitiveResolveFailure.isRateLimited(e.message)) break
                continue
            }
            val note = buildString {
                append(song.source.label)
                append(
                    cause?.let { "无法播放，已换源：" }
                        ?: "播放失败，已换源：",
                )
                append(candidate.song.source.label)
                candidate.assessment.takeIf {
                    it.downgrades.isNotEmpty()
                }?.let {
                    append("（")
                    append(it.label)
                    append("）")
                }
            }
            val cached = CachedUrl(
                url = resolved.url,
                headers = resolved.headers,
                expiresAtMs = resolved.expiresAtMs,
                encrypted = resolved.encrypted,
                fallbackUrl = resolved.fallbackUrl,
                actualQuality = resolved.actualQuality,
                backupUrl = resolved.backupUrl,
                actualSource = candidate.song.source,
                sourceSwitchNote = note,
                attempt = resolved.attempt,
                ekey = resolved.ekey,
            )
            // 候选自己的键也存一份（带 attempt 身份）：之后直接播
            // 候选版本不用再解析，流失败按候选自己的计划续走
            putWithDowngradeAlias(
                "${candidate.song.source.name}|${candidate.song.id}",
                quality,
                cached.copy(sourceSwitchNote = null),
            )
            // 剩余候选入队：这条链拉流死了播放器续试下一个，谁能出声放谁
            synchronized(this) {
                crossQueues[songKey] = auto.drop(candidateIndex + 1)
            }
            // 回原曲键的条目 attempt 置空：候选身份不属于原曲计划，流失败走候选队列续试
            return cached.copy(attempt = null)
        }
        cause?.takeIf { found.searchedPlatforms.isNotEmpty() }
            ?.let { cause ->
            val summary = when {
                auto.isEmpty() && found.candidates.isNotEmpty() ->
                    "其他平台有疑似同曲但置信不足，未换源，可在歌曲菜单手动换源"
                auto.isEmpty() ->
                    "已在${found.searchedPlatforms.joinToString("、") { it.label }}" +
                        "找过同名同歌手版本，未匹配到"
                else ->
                    "已尝试换源但均失败（${tried.joinToString("；")}）"
            }
            throw IllegalStateException("${cause.message ?: "解析失败"}；$summary", cause)
            }
        return null
    }

    /** 流失败计划走完后的跨平台尾部：原平台拿到链但播不出（解密后
     * 仍非音频/拉流死）时走同曲候选，同一回合只走一遍（claim 名额），
     * 限流/换服务关时不走。成功写回原曲键，候选队列续试照旧。 */
    suspend fun resolveCrossTail(
        song: Song,
        quality: AudioQuality,
    ): CachedUrl? {
        provider.failurePolicy().switchServiceActive.takeUnless { it }
            ?.let { return null }
        val songKey = "${song.source.name}|${song.id}"
        val cached = crossSourceResolve(
            song, quality, cause = null, claimTail = true,
        ) ?: return null
        putWithDowngradeAlias(songKey, quality, cached)
        return cached
    }

    /** 候选链拉流失败续试队列下一个候选；队列空/全失败返回 null，
     * 播放器如实收尾（不假播、不重走坏链）。成功结果写回原曲键。 */
    suspend fun resolveNextCandidate(
        song: Song,
        quality: AudioQuality,
    ): CachedUrl? {
        val songKey = "${song.source.name}|${song.id}"
        val remaining = synchronized(this) { crossQueues.remove(songKey) }
            ?.takeIf { it.isNotEmpty() } ?: return null
        val cached = crossSourceResolve(
            song, quality, cause = null, presetCandidates = remaining,
        ) ?: return null
        putWithDowngradeAlias(songKey, quality, cached)
        return cached
    }

    /** 降档结果双写缓存：请求档键 + 实际档键各一份同一条目，之后按实际档请求直接命中不重打网络。只降档别名（实际
     * 档高于请求档不向上别名，避免高档键被低请求的结果污染）；实际档未知/等于请求档只写请求档键。 */
    @Synchronized
    private fun putWithDowngradeAlias(
        songKey: String,
        requested: AudioQuality,
        cached: CachedUrl,
    ) {
        put(keyOf(songKey, requested), cached)
        cached.actualQuality
            ?.takeIf { it.ordinal < requested.ordinal }
            ?.let { put(keyOf(songKey, it), cached) }
    }

    /** [songKey] 形如 "NETEASE|123"，与 resolve 的键一致（带平台）。双失效：
     * 请求档条目与它的实际档别名一起失效（反向亦然），两键代次都涨——坏链不能借别名复活，在飞解析也不能写回任一键。 */
    fun invalidate(songKey: String, quality: AudioQuality) {
        val targetKey = keyOf(songKey, quality)
        val keysToRemove = synchronized(this) {
            val targetActual = cache[targetKey]?.actualQuality
            // 遍历 entries 直接读条目值：cache 是 access-order LinkedHashMap，
            // 迭代 keys 时再 cache[key] 取值会重排链表（结构修改）抛 CME
            cache.entries.filter { (key, entry) ->
                key == targetKey ||
                    (key.startsWith("$songKey|") &&
                        entry.actualQuality == quality) ||
                    (targetActual != null && key == keyOf(songKey, targetActual))
            }.map { it.key }.toSet() + targetKey
        }
        keysToRemove.forEach { key ->
            keyGenerations.merge(key, 1L) { a, b -> a + b }
            put(key, null)
        }
    }

    /** 清空全部直链缓存（设置页「清空播放链接缓存」用；直链本来就不该长期存着） */
    @Synchronized
    fun clearAll() {
        clearGeneration++
        crossTailTried.clear()
        crossQueues.clear()
        cache.clear()
        headersByUrl.clear()
        backupByUrl.clear()
        ekeyByUrl.clear()
        // 不清 locks：在飞请求还握着旧锁，清掉会让新请求建新锁并行打两次网络。
        // 锁条目在 refs 归零时自回收，不会无界增长。
    }

    /** 当前缓存条数（设置页显示用） */
    @Synchronized
    fun size(): Int = cache.size

    /** 预取下一批（失败静默：预取只是优化，不该影响播放） */
    fun prefetch(scope: CoroutineScope, songs: List<Song>, quality: AudioQuality) {
        // 去重 + 上限：预取只是优化，不能一口气起一队协程打网络
        for (song in songs.distinctBy { "${it.source.name}|${it.id}" }.take(PREFETCH_MAX)) {
            scope.launch {
                try {
                    // 预取只走基础尝试：优化动作不放大请求量
                    resolve(song, quality, scope = CandidateScope.PREFETCH)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: VirtualMachineError) {
                    throw e
                } catch (_: Throwable) {
                    // 预取失败静默（Error 也不许炸掉播放协程）
                }
            }
        }
    }

    @Synchronized
    fun put(key: String, value: CachedUrl?) {
        val old = cache[key]
        old?.takeIf { it.url != value?.url }?.let {
            headersByUrl.remove(it.url)
            backupByUrl.remove(it.url)
            ekeyByUrl.remove(it.url)
        }
        value?.let { entry ->
            cache[key] = entry
            entry.headers.takeIf { it.isNotEmpty() }?.let { headers ->
                headersByUrl[entry.url] = headers
                // 备用链同请求头口径：切过去时按备用 URL 也查得到头
                entry.backupUrl?.let { headersByUrl[it] = headers }
                Unit
            } ?: headersByUrl.remove(entry.url)
            entry.backupUrl
                ?.takeIf { it.isNotBlank() && it != entry.url }
                ?.let { backupByUrl[entry.url] = it }
                ?: backupByUrl.remove(entry.url)
            entry.ekey
                ?.takeIf { it.isNotBlank() }
                ?.let { ekey ->
                    ekeyByUrl[entry.url] = ekey
                    entry.backupUrl?.let { backup -> ekeyByUrl[backup] = ekey }
                    Unit
                }
                ?: ekeyByUrl.remove(entry.url)
            Unit
        } ?: run {
            cache.remove(key)
            old?.let {
                headersByUrl.remove(it.url)
                backupByUrl.remove(it.url)
                ekeyByUrl.remove(it.url)
            }
        }
    }

    internal fun isExpired(entry: CachedUrl, nowMs: Long): Boolean =
        // 智能离线缓存的本地文件没有直链寿命，不按 TTL 过期
        entry.takeUnless { it.url.startsWith("file:") }?.let {
            // 兜底上限从入缓存时刻算：服务端给多久都最多信 SAFE_TTL
            val deadline = minOf(
                it.expiresAtMs ?: Long.MAX_VALUE,
                it.cachedAtMs + SAFE_TTL_MS,
            )
            nowMs >= deadline
        } ?: false

    companion object {
        // runCatching：JVM 单测里 android.util.Log 是 Stub 会抛，
        // 日志绝不能成为解析失败的新原因
        private fun logInfo(message: String) {
            runCatching { Log.i(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        private fun logWarn(message: String) {
            runCatching { Log.w(LogRedactor.PLAYBACK_LOG_TAG, message) }
        }

        const val CAPACITY = 64

        /** 兜底 TTL：即使服务端说 30 分钟，也只信 5 分钟。依据是协议文档「直链寿命几十分钟且与请求者相关，
         * 禁止缓存超过 5 分钟」。 */
        const val SAFE_TTL_MS = 5 * 60 * 1000L

        const val PREFETCH_MAX = 4

        /** 换源单次最多尝试的候选数（上限防手动换源拖长） */
        const val MAX_AUTO_CROSS_TRIES = 3

        /** 自动跨平台尾部软截止：到点不再开新候选（在飞不打断） */
        const val CROSS_TAIL_SOFT_DEADLINE_MS = 60_000L

        /** 尾部名额有效期：同回合不重复跨，过期后用户再点可再跨 */
        const val CROSS_TAIL_CLAIM_TTL_MS = 90_000L

        /** 尾部软截止判定（纯函数，单测守）：仅自动尾部吃截止，手动换源不吃；从尾部开始（含搜索）满 60s 即到点。 */
        fun crossTailDeadlineExceeded(
            startedAtMs: Long,
            nowMs: Long,
            auto: Boolean,
        ): Boolean = auto && nowMs - startedAtMs >= CROSS_TAIL_SOFT_DEADLINE_MS

        /** 换源查找结果缓存：容量与 TTL（负结果也缓存，防反复搜） */
        const val CROSS_CACHE_CAPACITY = 32
        const val CROSS_CACHE_TTL_MS = 10 * 60 * 1000L

        /** [songKey] 应带平台，如 "NETEASE|123" */
        fun keyOf(songKey: String, quality: AudioQuality): String = "$songKey|${quality.name}"
    }
}
