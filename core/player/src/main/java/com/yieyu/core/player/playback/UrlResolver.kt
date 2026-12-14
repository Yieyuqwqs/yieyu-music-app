package com.yieyu.core.player.playback

import android.util.Log
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EncryptionInfo
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.ResolveAttempt
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.domain.util.LogRedactor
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
    /**
     * 同流备用 CDN 直链（见 ResolvedSource.backupUrl 约定）：主链
     * open/read 失败时 DataSource 层自动切换，请求头与主链同口径。
     */
    val backupUrl: String? = null,
    /**
     * 这条直链实际来自哪个平台。跨平台换源时与歌曲自己的平台不同，
     * 界面据此如实标注（不冒充原平台）；普通解析等于歌曲平台。
     */
    val actualSource: MusicPlatform? = null,
    /** 换源说明（原平台为何没播成、换到了哪）；没换源为 null */
    val sourceSwitchNote: String? = null,
    /** 出链尝试身份（通道 × 请求档）：流失败续走计划用，见 ResolvedSource.attempt */
    val attempt: ResolveAttempt? = null,
    /**
     * 加密信息（ekey 值）：只住内存 LRU，随直链 TTL 一起过期淘汰，
     * 绝不落盘（本缓存无持久化）、绝不进日志。有它必有
     * [encrypted]=true。
     */
    val encryption: EncryptionInfo? = null,
) {
    init {
        require(encryption == null || encrypted) {
            "有 EncryptionInfo 时 encrypted 必须为 true"
        }
    }
}

/**
 * 多通道并行竞速：所有通道同时跑，先到先得，败者取消。
 *
 * 为什么不能串行逐个试（秒播的根因）：串行链的成功延迟 =
 * 前面每个失败/慢通道的耗时之和。直连卡 8 秒超时才轮到网关时，
 * 网关本身 1 秒能回，用户也要等 9 秒——慢通道把快通道堵在门外。
 * 竞速后成功延迟 ≈ 最快成功通道的耗时，与慢通道无关；
 * 全部失败才等最慢的那个（且各通道自带预算封顶）。
 *
 * 胜出规则（不牺牲音质与用户排的优先级）：
 * - 结果按（实际音质封顶到请求档，通道优先级）排序：音质高者胜，
 *   同音质用户排前面的通道胜（登录态直连排前面就不会被网关抢走）。
 *   超过请求档不加分——用户要 320k 时不为 Master 多等、也不抢优先级。
 * - 首个成功若已「完美」（达请求音质且没有更高优先级通道待定）
 *   立即胜出，零宽限等待；否则开宽限窗口，窗口内到达的更好结果
 *   替换之，窗口一过就用已到结果，绝不为「可能更好」无限等。
 *   宽限按降档程度延长（见 [graceMsFor]）：降得越多、待定通道
 *   带着请求音质翻盘的价值越大，值得多等一档一个步长；但从首个
 *   成功起总宽限封顶 [MAX_GRACE_MS]，续期（更好但仍降档的结果
 *   到达）也不突破封顶。完美结果零等待不变。
 * - 失败/无结果通道只记录明细、不阻塞；全部失败抛 [AllFailed]，
 *   明细按优先级序汇总（与串行链的报错格式一致）。单通道抛
 *   Error/Throwable（如自定义源脚本引擎 LinkageError）同样只记
 *   该通道失败：绝不挂死竞速、绝不连带跳过其余通道与换源。
 *
 * 败者取消：决策后取消全部通道协程且不 join 等待——阻塞在
 * socket 读上的败者协程取消停不下（靠底层 callTimeout 封顶），
 * 若 join 等它，秒播又被慢通道拖住。通道跑在挂于调用方 Job 的
 * SupervisorJob 下：调用方取消（切歌）照样传导到全部通道，
 * 单通道异常不连带调用方。通道任务须自带预算（withTimeout），
 * 其超时被记为该通道失败而不是整场取消。
 */
object ResolveRace {

    /** 首个成功后的基础宽限：够同级通道「差一点就到」时翻盘，又不拖秒播 */
    const val DEFAULT_GRACE_MS = 250L

    /** 降一档多给的宽限步长：降档结果先到时保音质/优先级的翻盘窗口 */
    const val DOWNGRADE_GRACE_PER_TIER_MS = 350L

    /** 从首个成功起宽限总封顶（含续期）：再等就不是秒播了 */
    const val MAX_GRACE_MS = 1_200L

    /** 加密直链的竞速评分：低于最低音质档，任何明文链都能翻盘 */
    const val ENCRYPTED_SCORE = -1

    /**
     * 底层单请求硬超时（network 侧 ResolveClient/PlatformHttp 的
     * callTimeout 同为 10 秒；改那边必须同步改这里，反之亦然）。
     * 通道预算与它对齐的规则见 [alignedBudgetMs]。
     */
    const val UNDERLYING_CALL_TIMEOUT_MS = 10_000L

    /** 预算高出 callTimeout 的余量：让在飞请求自己超时报真实原因 */
    const val LANE_BUDGET_SLACK_MS = 500L

    /**
     * 平台直连通道预算：哔哩 pagelist→playurl、酷狗 playInfo→wwwapi
     * 都是两跳串行请求，每跳 callTimeout 10 秒；预算只给一跳时
     * 两跳各 6 秒（各自正常）也会被通道预算掐死、本可成功的直连
     * 被截走。预算容两跳 + 余量。
     */
    const val DIRECT_LANE_BUDGET_MS =
        2 * UNDERLYING_CALL_TIMEOUT_MS + LANE_BUDGET_SLACK_MS

    /**
     * 自定义音源通道预算：与脚本总预算（全部脚本 × 音质梯子，
     * domain 的 [CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS] 单一事实源）对齐
     * 再加余量。此前按单请求 callTimeout 给约 10.5 秒，梯子多档时
     * 脚本总预算还没用完就被通道预算掐死——导入成功、解析永远超时。
     * 脚本内是多请求、单请求超时由沙箱自己钳（上限 20 秒），取消
     * 真关 socket 也是沙箱侧职责，故 lane 不再套单请求 callTimeout 对齐。
     */
    const val CUSTOM_LANE_BUDGET_MS =
        CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS + LANE_BUDGET_SLACK_MS

    /**
     * 通道预算与底层 callTimeout 对齐：预算不小于
     * callTimeout + [LANE_BUDGET_SLACK_MS]。
     *
     * 为什么：预算比 callTimeout 还短时，通道先被预算掐死报
     * 「超时未返回」，底层 socket 却还占着连接等自己的 callTimeout
     * （阻塞读取消停不下时最明显），几次慢请求就把连接池/线程
     * 占满，后面的解析跟着排队——预算制造了它想防的堵塞。
     * 对齐后单请求要么在预算内回来、要么自己 callTimeout 报
     * 真实网络原因并释放连接。成功路径不受影响（先到先得、
     * 败者取消），变长的只有「全部失败」的判定上限。
     * [callTimeoutMs] 为 null（底层无单请求硬超时/多请求通道
     * 靠取消关 socket）时预算原样。
     */
    fun alignedBudgetMs(budgetMs: Long, callTimeoutMs: Long?): Long =
        if (callTimeoutMs == null) budgetMs
        else maxOf(budgetMs, callTimeoutMs + LANE_BUDGET_SLACK_MS)

    /**
     * 首个/更优成功到达时的宽限窗口（纯函数，单测守）：
     * 达请求音质只给基础宽限（保优先级）；每降一档多一个步长
     * （保音质），封顶 [MAX_GRACE_MS]；调用方显式给了更大
     * [baseGraceMs] 时尊重调用方，不被封顶反向砍小。
     */
    fun graceMsFor(scoreOrdinal: Int, requestedOrdinal: Int, baseGraceMs: Long): Long {
        val gap = (requestedOrdinal - scoreOrdinal).coerceAtLeast(0)
        val tiered = DEFAULT_GRACE_MS + gap * DOWNGRADE_GRACE_PER_TIER_MS
        return maxOf(baseGraceMs, minOf(tiered, MAX_GRACE_MS))
    }

    /**
     * 一条竞速通道：[priority] 越小越优先（用户排序的下标）；
     * 任务回 null = 无可用解析。[budgetMs] 非空时竞速层统一
     * withTimeout 封顶（与 [callTimeoutMs] 对齐后），任务内部
     * 不要再套一层更短的 withTimeout 把对齐顶掉；为空时任务
     * 须自带预算（旧调用方兼容）。
     */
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
        // 加密直链（ekey 非空、本机可能解不开）不算「成功胜出」：
        // 它先到时只作全场兜底，评分压到最低档之下，宽限窗开满等
        // 明文链翻盘；以前只看音质，加密链能以请求音质「完美胜出」
        // 并取消还在路上的明文通道，播放器拿到解不开的链只能报错。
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
                    val value = if (budget == null) {
                        lane.task()
                    } else {
                        withTimeout(budget) { lane.task() }
                    }
                    value?.let { Outcome.Success(index, it) }
                        ?: Outcome.Failure(index, "${lane.label}：暂无可用解析")
                } catch (e: TimeoutCancellationException) {
                    // 通道预算超时 vs 整场被取消：后者上下文已 inactive，原样上抛
                    if (!currentCoroutineContext().isActive) throw e
                    Outcome.Failure(index, "${lane.label}：超时未返回")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Error 也只算这一条通道失败：脚本引擎 LinkageError、
                    // 解析库 AssertionError 之类不能挂死整场竞速，
                    // 更不能让上层连换源都跳过。记录类名+原因继续。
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
                        val score = if (encrypted) {
                            ENCRYPTED_SCORE
                        } else {
                            minOf(
                                reported ?: requestedQuality.ordinal,
                                requestedQuality.ordinal,
                            )
                        }
                        val current = best
                        val improved = current == null || score > current.qualityScore ||
                            (score == current.qualityScore && lane.priority < current.priority)
                        if (improved) {
                            best = Scored(outcome.value, score, lane.priority, lane.label)
                        }
                        val now = System.nanoTime()
                        if (firstSuccessNanos == null) firstSuccessNanos = now
                        // 宽限：首个成功开窗；更优但仍降档的结果到达可续期
                        // （它证明待定通道在陆续回来，请求音质可能还在路上），
                        // 但总窗从首个成功起封顶，绝不无限续。完美结果在
                        // 下面立刻 break，根本走不到等宽限这一步。
                        if (graceDeadlineNanos == null || improved) {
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

/**
 * 「这首歌在原平台明确没有可用直链」的失败判定（纯函数，单测守）。
 *
 * 用途：播放失败自愈链据此快速失败——试听拦截/无版权/下架/404
 * 这类歌级无链，逐档降音质再解析也还是无链（各通道内部梯子
 * 早已把档位试完），白白把跳歌拖成几十秒。判定命中就停降档
 * 梯子，直接收尾跳歌/报错（不自动换源，旧版口径）。
 *
 * 判定口径宁漏勿误：只认歌级无链的明确文案。超时/网络/403
 * （直链过期重解析可能就好）、加密直链（降档能拿明文）、
 * 需登录（低档可能免登录）都不算——那些降档/重试真有机会，
 * 误判快速失败等于砍掉本可播成的路径。
 */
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

    /** 独立出现的 404（前后非数字，防歌 id 里的数字串误伤） */
    private val CODE_404 = Regex("""(?<![0-9])404(?![0-9])""")

    /**
     * 网关限流判定：自愈/手动换源据此停手——限流时逐档降档、
     * 换候选都只会多打网关请求把限流打狠，
     * 退避冷却在网关层（ResolveClient），这里只负责不再连环试。
     */
    fun isRateLimited(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val text = message.lowercase()
        return listOf(
            "过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
            "too many requests", "rate limit",
        ).any { it in text }
    }

    fun isDefinitive(message: String?): Boolean {
        // 限流也算「再试无用」：自愈梯子快速失败，不连环重试
        if (isRateLimited(message)) return true
        if (message.isNullOrBlank()) return false
        if (MARKERS.any { it in message }) return true
        // 404 只在带失败语境时认：裸数字可能来自 id/时长等无关字段
        return CODE_404.containsMatchIn(message) &&
            listOf("不存在", "无此", "找不到", "not found", "Not Found").any { it in message }
    }
}

/** 一次解析走多长的候选序列：播放全序列，预取只基础尝试 */
enum class CandidateScope { FULL, PREFETCH }

/**
 * 播放地址缓存：LRU + TTL + single-flight。
 *
 * 为什么要有这一层：
 * 1. 直链有寿命（解析服务给 `_cacheTTL` / 网关给 `ext.expi`，通常十几分钟），过期必须重新解析；
 *    协议文档也要求「不要缓存直链超过 5 分钟」「不要跨设备分发」。
 * 2. 播放器每次 open 都会问地址（含 seek/重试），必须 O(1) 命中，不能让它等网络。
 * 3. 同一首歌可能被「预取」和「正在播」同时请求，single-flight 保证只打一次网络。
 *
 * 候选序列（2026-12-14 夜雨拍板按落雪结构重排）：一次解析就是
 * 一条序列逐个试、成功即停——原平台通道计划（直连/网关/脚本，
 * 网关不封顶等它跑完）→ 智能离线缓存 → 跨平台同曲候选尾部
 * （同名+同歌手+时长接近，[CrossSourceFinder] 严格判定，最多
 * 试 [MAX_AUTO_CROSS_TRIES] 个、串行、撞限流停、同一首只走
 * 一遍尾部）。跨平台结果带 [CachedUrl.actualSource] 与说明
 * 如实标注，不冒充原平台。预取只走基础尝试
 * （[CandidateScope.PREFETCH]：首选通道 × 请求档），不拿优化
 * 动作放大网关请求；用户手动换源走 [resolveViaCrossSource] 直达尾部。
 */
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

    /**
     * 换源查找结果缓存（songKey → 结果+时刻）：手动换源反复触发时
     * 同一首歌不必反复搜五个平台。缓存 10 分钟（含「没匹配到」
     * 的负结果），重试只复用候选逐个试解析，不重复搜索。
     */
    private val crossFindCache =
        object : LinkedHashMap<String, Pair<Long, CrossSourceFinder.Result>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Pair<Long, CrossSourceFinder.Result>>?,
            ): Boolean = size > CROSS_CACHE_CAPACITY
        }

    @Synchronized
    private fun cachedCrossFind(songKey: String): CrossSourceFinder.Result? {
        val hit = crossFindCache[songKey] ?: return null
        if (System.currentTimeMillis() - hit.first > CROSS_CACHE_TTL_MS) {
            crossFindCache.remove(songKey)
            return null
        }
        return hit.second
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

    /**
     * 只查直链缓存，给播放器的 DataSource 用（绝不阻塞、绝不联网）。
     * 智能离线缓存不在这里顶替：peek 命中离线文件会让播放器绕过
     * 联网解析直接播本地文件（旧版口径是联网直链优先）。离线文件
     * 只由 [resolve] 在联网解析失败后作兜底返回，且不写进本缓存，
     * 下次播放仍先联网。
     */
    @Synchronized
    fun peek(key: String): CachedUrl? {
        val hit = cache[key] ?: return null
        if (isExpired(hit, System.currentTimeMillis())) {
            cache.remove(key)
            // 不删 headers/backup 登记：真实直链可能已进 MediaItem
            // （首曲/无缝下一首），过期判定发生在切歌 peek 时删头，
            // 随后 DataSource 按 URL 查不到 Referer/UA 直接 403——
            // 链还没播就被自己把头冲掉。登记表 LRU 自淘汰，与
            // HeaderRegistry「空登记保留旧头」同口径。
            return null
        }
        return hit
    }

    /** 离线条目 → CachedUrl（文件不在了返回 null，不给假地址） */
    private fun offlineCachedUrl(
        entry: com.yieyu.core.domain.model.SmartCacheEntry,
    ): CachedUrl? {
        val store = offlineCache ?: return null
        val file = store.fileFor(entry)
        if (!file.isFile || file.length() <= 0L) return null
        return CachedUrl(
            url = file.toURI().toString(),
            headers = emptyMap(),
            expiresAtMs = null,
            actualQuality = entry.quality,
            actualSource = entry.song.source,
            sourceSwitchNote = "已用智能离线缓存（${entry.quality.label}），断网也能播",
        )
    }

    /**
     * 解析（命中缓存直接返回）。同一 key 并发只打一次网络。
     *
     * [scope]：候选序列长度。默认 [CandidateScope.FULL] 全序列
     * （原平台计划 → 离线 → 跨平台尾部）；预取传
     * [CandidateScope.PREFETCH] 只走基础尝试（首选通道 × 请求档，
     * 不展开计划、不走尾部），优化动作不放大请求。
     * [timeoutMs]：显式传入才给本次解析套总预算；默认 null =
     * 不套 withTimeout，等通道链自己返回/失败（旧版口径：
     * 解析总超时封顶会把慢但能回的网关响应掐死）。各通道内部
     * 自带的单请求/脚本预算不受影响。
     * 智能离线缓存不优先于联网直链：先联网解析，失败才用离线
     * 文件兜底（见下方 catch），断网常听歌照样能播。
     */
    suspend fun resolve(
        song: Song,
        quality: AudioQuality,
        force: Boolean = false,
        scope: CandidateScope = CandidateScope.FULL,
        timeoutMs: Long? = null,
        resumeAfter: ResolveAttempt? = null,
    ): CachedUrl {
        // 键带平台：网易云与 QQ 同数字 id 不能命中对方的直链
        val key = keyOf("${song.source.name}|${song.id}", quality)
        if (!force) peek(key)?.let { return it }
        val startedAt = System.currentTimeMillis()
        val genAtStart = clearGeneration
        val keyGenAtStart = keyGenerations[key] ?: 0L

        val entry = synchronized(locks) {
            locks.getOrPut(key) { LockEntry() }.also { it.refs++ }
        }
        try {
            // 默认不套解析总超时（旧版口径）：等 single-flight 锁 +
            // 通道链 +（显式允许时的）换源都等到自己返回/失败，
            // 不把慢但能回的响应掐成「解析超时」。只有调用方显式
            // 传了 timeoutMs 才封顶；超时转成普通失败异常上抛，
            // 父协程取消仍原样上抛。
            val locked: suspend () -> CachedUrl = {
            entry.mutex.withLock {
                val hit = peek(key)
                // force 时 file: 条目不算「刚刷新过」：离线兜底不进
                // 本缓存，但防御性排除，免得坏文件堵住 force 重解析
                if (hit != null && (!force ||
                        (hit.cachedAtMs >= startedAt && !hit.url.startsWith("file:"))
                    )
                ) {
                    // 非 force 命中直接用；force 时若等待期间别人刚刷新过，也不用再打一次
                    return@withLock hit
                }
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
                        encryption = resolved.encryption,
                        fallbackUrl = resolved.fallbackUrl,
                        actualQuality = resolved.actualQuality,
                        backupUrl = resolved.backupUrl,
                        actualSource = song.source,
                        attempt = resolved.attempt,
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
                    // 序列走到尾部：跨平台同曲候选逐个试（有界、
                    // 同一首只走一遍）；预取段
                    // 到此为止抛原错误。尾部也全失败把原因并进
                    // 原错误如实抛，全失败不假播由播放器收尾。
                    // 跨平台尾部是「换服务」步的一部分：该步关掉或排在
                    // 跳歌后面时不走尾部（手动换源入口不受影响）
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
                // 缓存门单点：解析期间被 invalidate/clearAll 的结果
                // 不能写回复活；预取基础尝试只打了首选通道，拿到
                // 的加密链不钉死缓存（正式播放仍跑全计划找明文，
                // 明文预取照常钉）；交付时已过期的链不进缓存。
                // 不进缓存的结果照常给调用方用、照常登记请求头。
                val cacheable = genAtStart == clearGeneration &&
                    keyGenAtStart == (keyGenerations[key] ?: 0L) &&
                    (scope != CandidateScope.PREFETCH || !cached.encrypted) &&
                    !isExpired(cached, System.currentTimeMillis())
                if (cacheable) {
                    put(key, cached)
                } else if (cached.headers.isNotEmpty()) {
                    // 不写缓存也要登记请求头：调用方拿到的是裸 URL
                    // （CachedUrlRef 只带 url），头只走这张旁表进
                    // DataSource；不登记哔哩/酷狗类直链必 403，
                    // 表现为「拿到链播不出」。
                    synchronized(this@UrlResolver) {
                        headersByUrl[cached.url] = cached.headers
                        cached.backupUrl?.let { headersByUrl[it] = cached.headers }
                    }
                }
                cached
            }
            }
            return if (timeoutMs == null) {
                locked()
            } else {
                withTimeout(timeoutMs.coerceAtLeast(1L)) { locked() }
            }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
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
                if (entry.refs <= 0) locks.remove(key, entry)
            }
        }
    }

    /**
     * 已走过跨平台尾部的歌（songKey）：降档梯子逐档重解析时
     * 尾部只走一遍，不拿每一档重复打候选平台的网关请求。
     * 原平台解析成功、用户手动重试（[resetCrossTail]）、
     * 清缓存时解除。容量有界，满了整体清（只是防放大，
     * 清掉最坏多走一遍尾部）。
     */
    private val crossTailTried = mutableSetOf<String>()

    /** 用户手动重试：允许这一首再走一遍跨平台尾部 */
    @Synchronized
    fun resetCrossTail(songKey: String) {
        crossTailTried.remove(songKey)
    }

    @Synchronized
    private fun claimCrossTail(songKey: String): Boolean {
        if (crossTailTried.size >= CAPACITY) crossTailTried.clear()
        return crossTailTried.add(songKey)
    }

    /**
     * 强制跨平台换源解析（不先试原平台）：**手动换源**入口
     * （用户在歌曲菜单主动换版本）。播放失败自愈不再自动调用它
     * （旧版口径）。成功则写入原曲缓存键并返回；无可换候选/
     * 候选也失败返回 null。
     * [timeoutMs] 显式传入才套总预算，默认不套（同 [resolve]）。
     */
    suspend fun resolveViaCrossSource(
        song: Song,
        quality: AudioQuality,
        timeoutMs: Long? = null,
    ): CachedUrl? {
        val cached = try {
            if (timeoutMs == null) {
                crossSourceResolve(song, quality, cause = null)
            } else {
                withTimeout(timeoutMs.coerceAtLeast(1L)) {
                    crossSourceResolve(song, quality, cause = null)
                }
            }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        } ?: return null
        put(keyOf("${song.source.name}|${song.id}", quality), cached)
        return cached
    }

    /**
     * 跨平台匹配同曲并逐个候选尝试解析。只自动用
     * [com.yieyu.core.domain.util.MatchAssessment.autoAcceptable] 的候选
     * （高置信，或仅缺时长没法校验）；中置信其余情况留给手动换源。
     * 全部失败时若 [cause] 非空，把换源结论并进它的消息再抛
     * （用户要知道「试过换源了」而不是只看到原平台的错）。
     */
    private suspend fun crossSourceResolve(
        song: Song,
        quality: AudioQuality,
        cause: Throwable?,
        claimTail: Boolean = false,
    ): CachedUrl? {
        if (song.isLocalFile() || song.title.isBlank()) return null
        val songKey = "${song.source.name}|${song.id}"
        val found = cachedCrossFind(songKey) ?: try {
            crossSourceFinder.find(song).also {
                // 有平台搜索失败的结果不进负缓存：瞬时网络失败
                // （断连/DNS 抖动）会被缓存成「没匹配到」毒化
                // 10 分钟，期间自愈链每次换源都直接放弃。
                // 全部平台都搜过且确实没候选才缓存负结果。
                if (it.failedPlatforms.isEmpty()) putCrossFind(songKey, it)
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
        // 尾部真正试到候选才算走过一遍：搜索瞬时失败/无候选
        // 不消耗名额，网络恢复后下一次解析还能走尾部；
        // 已走过则直接放弃尾部（降档梯子不重复打候选网关）。
        // 手动换源不占名额，用户点了就试。
        if (claimTail && auto.isNotEmpty() && !claimCrossTail(songKey)) {
            return null
        }
        // 候选串行逐个试（旧版一次一请求口径）：并行竞速时三个
        // 候选同时走通道链、各自再打网关梯子，一首歌瞬时十几个
        // 网关请求直接触发限流。串行按匹配排名试，成功即停；
        // 撞上限流立刻停手，不拿后面候选继续打网关。
        val tried = mutableListOf<String>()
        for (candidate in auto) {
            val resolved = try {
                // 不套候选预算（旧版口径）：等候选通道链自己返回/
                // 失败；调用方显式传的总预算由外层 withTimeout 封顶
                provider.resolvePlan(candidate.song, quality, resumeAfter = null)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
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
                append(if (cause == null) "播放失败，已换源：" else "无法播放，已换源：")
                append(candidate.song.source.label)
                if (candidate.assessment.downgrades.isNotEmpty()) {
                    append("（")
                    append(candidate.assessment.label)
                    append("）")
                }
            }
            val cached = CachedUrl(
                url = resolved.url,
                headers = resolved.headers,
                expiresAtMs = resolved.expiresAtMs,
                encrypted = resolved.encrypted,
                encryption = resolved.encryption,
                fallbackUrl = resolved.fallbackUrl,
                actualQuality = resolved.actualQuality,
                backupUrl = resolved.backupUrl,
                actualSource = candidate.song.source,
                sourceSwitchNote = note,
                attempt = resolved.attempt,
            )
            // 候选自己的键也存一份（带 attempt 身份）：之后直接播
            // 候选版本不用再解析，流失败按候选自己的计划续走
            put(
                keyOf("${candidate.song.source.name}|${candidate.song.id}", quality),
                cached.copy(sourceSwitchNote = null),
            )
            // 回原曲键的条目 attempt 置空：候选身份不属于原曲计划，
            // 流失败不拿它去 resumeAfter 砍原计划剩余尝试；
            // 无 attempt 的失败由播放器直接收尾判定（不重走坏链）
            return cached.copy(attempt = null)
        }
        if (cause != null && found.searchedPlatforms.isNotEmpty()) {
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

    /** [songKey] 形如 "NETEASE|123"，与 resolve 的键一致（带平台） */
    fun invalidate(songKey: String, quality: AudioQuality) {
        val key = keyOf(songKey, quality)
        keyGenerations.merge(key, 1L) { a, b -> a + b }
        put(key, null)
    }

    /** 清空全部直链缓存（设置页「清空播放链接缓存」用；直链本来就不该长期存着） */
    @Synchronized
    fun clearAll() {
        clearGeneration++
        crossTailTried.clear()
        cache.clear()
        headersByUrl.clear()
        backupByUrl.clear()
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
        if (old != null && old.url != value?.url) {
            headersByUrl.remove(old.url)
            backupByUrl.remove(old.url)
        }
        if (value == null) {
            cache.remove(key)
            if (old != null) {
                headersByUrl.remove(old.url)
                backupByUrl.remove(old.url)
            }
        } else {
            cache[key] = value
            if (value.headers.isNotEmpty()) {
                headersByUrl[value.url] = value.headers
                // 备用链同请求头口径：切过去时按备用 URL 也查得到头
                value.backupUrl?.let { headersByUrl[it] = value.headers }
            } else {
                headersByUrl.remove(value.url)
            }
            val backup = value.backupUrl?.takeIf { it.isNotBlank() && it != value.url }
            if (backup != null) {
                backupByUrl[value.url] = backup
            } else {
                backupByUrl.remove(value.url)
            }
        }
    }

    internal fun isExpired(entry: CachedUrl, nowMs: Long): Boolean {
        // 智能离线缓存的本地文件没有直链寿命，不按 TTL 过期
        if (entry.url.startsWith("file:")) return false
        // 兜底上限从入缓存时刻算：服务端给多久都最多信 SAFE_TTL
        val deadline = minOf(entry.expiresAtMs ?: Long.MAX_VALUE, entry.cachedAtMs + SAFE_TTL_MS)
        return nowMs >= deadline
    }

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

        /**
         * 兜底 TTL：即使服务端说 30 分钟，也只信 5 分钟。
         * 依据是协议文档「直链寿命几十分钟且与请求者相关，禁止缓存超过 5 分钟」。
         */
        const val SAFE_TTL_MS = 5 * 60 * 1000L

        const val PREFETCH_MAX = 4

        /** 换源单次最多尝试的候选数（上限防手动换源拖长） */
        const val MAX_AUTO_CROSS_TRIES = 3

        /** 换源查找结果缓存：容量与 TTL（负结果也缓存，防反复搜） */
        const val CROSS_CACHE_CAPACITY = 32
        const val CROSS_CACHE_TTL_MS = 10 * 60 * 1000L

        /** [songKey] 应带平台，如 "NETEASE|123" */
        fun keyOf(songKey: String, quality: AudioQuality): String = "$songKey|${quality.name}"
    }
}
