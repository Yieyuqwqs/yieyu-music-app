package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：串行逐个尝试，任一成功即用、立即停，全部失败才
 * 报错（错误信息汇总各通道原因）。哪条通道
 * 对哪个平台真能用由平台能力标记决定，不能用的不进计划、
 * 不白打请求；永不并行竞速。
 *
 * - [DIRECT]：客户端直连平台官方接口解析（平台直连模块实现
 *   [ChannelPlayUrlProvider] 并以 Hilt @IntoSet 注册后自动入链；
 *   未注册时该通道在链上跳过，不假装能解析）
 * - [GATEWAY]：第三方解析服务（BASE_URL 网关，现行默认通道）
 * - [CUSTOM]：JS 自定义音源脚本（自定义源模块同上注册；未就绪时跳过）
 */
enum class ResolveChannel(
    val label: String,
    /**
     * 通道内部自带降档梯子：一次调用从请求档逐档往下试完
     * （网关 ResolveClient.resolveLadder、脚本 CustomSourceResolver
     * 的音质梯子）。计划展开音质维度时这类通道只出现一次
     * （请求档），否则计划与通道内梯子重复打同一档、请求放大。
     * 直连按单档取链（QQ 三档是同一次请求的文件名档位选择，
     * 不是逐档请求），计划里逐档保留。
     */
    val internalLadder: Boolean = false,
) {
    DIRECT("平台直连"),
    GATEWAY("解析网关", internalLadder = true),
    CUSTOM("自定义音源", internalLadder = true),
    ;

    /**
     * 通道在排序持久化里的槽位 id（新 id 序）：直连槽位恒写
     * direct-anon——账号候选入列时占的就是这个槽位，排序是
     * 平台无关的用户偏好，不随登录态漂移（见 [ResolverOrder]）。
     */
    val slotId: String
        get() = when (this) {
            DIRECT -> ResolverIds.DIRECT_ANON
            GATEWAY -> ResolverIds.GATEWAY
            CUSTOM -> ResolverIds.SCRIPT
        }

    companion object {
        fun fromName(name: String?): ResolveChannel? =
            entries.firstOrNull { it.name == name }

        /**
         * 持久化字符串 → 完整顺序：新 id 序与旧三通道枚举名都认
         * （迁移口径见 [ResolverOrder.parse]），缺项补齐、重复去重。
         */
        fun parseOrder(raw: String?): List<ResolveChannel> =
            ResolverOrder.parse(raw)

        /** 默认序（用户从没排过）：直连/网关/自定义 */
        val DEFAULT_ORDER: List<ResolveChannel> get() = entries
    }
}

/**
 * 解析顺序的持久化形态与迁移：新写 resolver 槽位 id 序
 * （direct-anon/gateway/script），旧三通道枚举名
 * （DIRECT/GATEWAY/CUSTOM，含旧备份）照样可读；具体 id
 * （account:qq/script:<id>）归一到所属槽位，不丢序。
 * 认不出的 token 忽略、缺项按默认序补齐——顺序读脏了也不能
 * 丢通道，丢了就永远轮不到那个解析器。
 */
object ResolverOrder {

    /** 一个 token（旧枚举名/槽位 id/具体 id）→ 通道；认不出为 null */
    fun channelOfToken(token: String): ResolveChannel? =
        ResolveChannel.fromName(token) ?: ResolverIds.channelOf(token)

    fun parse(raw: String?): List<ResolveChannel> =
        complete(raw.orEmpty().split(',').map { it.trim() })

    /** 备份形态（字符串列表）：旧备份是枚举名、新备份是槽位 id，都认 */
    fun parseList(raw: List<String>?): List<ResolveChannel>? =
        raw?.let { complete(it.map { token -> token.trim() }) }

    private fun complete(tokens: List<String>): List<ResolveChannel> {
        val parsed = tokens.mapNotNull { channelOfToken(it) }.distinct()
        return parsed + ResolveChannel.entries.filter { it !in parsed }
    }

    /** 写出新 id 序（逗号分隔槽位 id） */
    fun toRaw(order: List<ResolveChannel>): String =
        toIdList(order).joinToString(",")

    /** 写出新 id 序（备份列表形态） */
    fun toIdList(order: List<ResolveChannel>): List<String> =
        order.distinct().map { it.slotId }
}

/**
 * 计划里的一个解析候选：具体解析器 id × 执行通道。
 *
 * 直连槽位恒一个候选——已登录且凭据用途允许解析时是
 * `account:<platform>`，否则 `direct-anon:<platform>`；执行层
 * 仍走现有 DirectPlayResolver 一次调用（不拆匿名/账号二期再做），
 * 账号入列只显式化身份、不多打一次请求。脚本槽位 id 带首个
 * 启用且声明该平台的脚本 id（执行仍在通道内串行试全部脚本），
 * 无脚本时为聚合 id `script`。
 */
data class ResolverCandidate(
    val resolverId: String,
    val channel: ResolveChannel,
)

/** 通道在某平台/登录态下的具体候选（纯函数，计划生成唯一入口） */
fun ResolveChannel.candidate(
    platform: MusicPlatform,
    accountCanResolve: Boolean = false,
    scriptId: String? = null,
): ResolverCandidate = ResolverCandidate(
    resolverId = when (this) {
        ResolveChannel.DIRECT ->
            if (accountCanResolve && platform.directPlay) {
                ResolverIds.account(platform)
            } else {
                ResolverIds.directAnon(platform)
            }
        ResolveChannel.GATEWAY -> ResolverIds.GATEWAY
        ResolveChannel.CUSTOM ->
            scriptId?.let { ResolverIds.script(it) } ?: ResolverIds.SCRIPT
    },
    channel = this,
)

/**
 * 自定义音源一次解析（全部脚本 × 音质梯子）的总预算，单一事实源：
 * 沙箱侧的脚本总超时与组装层给自定义通道的串行预算都从这里推导。
 * 两处各写一个数必然漂移——此前通道预算只有约 10.5 秒、脚本总预算
 * 30 秒，梯子多档/多脚本时脚本还没跑完就被通道预算掐死，导入成功
 * 却永远解析不出链。通道预算 = 本值 + 余量（见 player 的 ResolveRace）。
 */
const val CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS = 30_000L

/**
 * 这个平台在某条通道上到底有没有实现：直连看 [MusicPlatform.directPlay]，
 * 网关看 [MusicPlatform.resolvable]（IKUN/LX 映射），脚本看
 * [MusicPlatform.scriptResolvable]（落雪码）。没有实现的通道进计划
 * 只会白打请求/报假错（哔哩/JOOX 走网关恒「不在支持平台里」）。
 */
fun MusicPlatform.supportsChannel(channel: ResolveChannel): Boolean = when (channel) {
    ResolveChannel.DIRECT -> directPlay
    ResolveChannel.GATEWAY -> resolvable
    ResolveChannel.CUSTOM -> scriptResolvable
}

/**
 * 一次解析的通道执行计划（纯函数，组装层照此跑、单测守语义）：
 * [channels] 就是串行执行序，逐个尝试、成功即停，永不并行竞速。
 *
 * 顺序语义（能用的接着用，不能用的才换下一条）：
 * - 先按平台能力过滤：该平台没有实现的通道不进计划
 *   （网易云/酷我无直连、哔哩/JOOX 无网关无脚本、番茄全无→空计划，
 *   组装层如实报未接入，搜索/歌词不受解析计划影响）。
 * - 默认序（用户从没排过，或拖回默认序）：该平台实测能用的打头——
 *   有直连的平台直连第一（QQ 登录/酷狗免费/汽水/哔哩/JOOX，
 *   这是它们原本能听的链，不许改成网关单路把直连截走），
 *   无直连的网易云/酷我网关第一（旧路原样，成功即停、零额外请求）；
 *   其余能用通道按网关→脚本串行随后（直连不行换网关，
 *   网关不行换脚本），全部失败才汇总报错。脚本在默认序必须
 *   进计划——只走单路时导入的音源脚本根本轮不到、等于用不了。
 * - 汽水网关直链实测 CENC 加密不可播，默认链不带网关，
 *   不白打一整条梯子再回直连；用户排过序则尊重其排序。
 * - 用户明确排过序（顺序 ≠ 默认序）：尊重排序，能用且启用的通道
 *   按用户序串行逐个试，成功即停（想让脚本打头就拖它到第一）。
 * - 关掉的通道一律跳过；全关/全不能用→空计划。
 */
data class ResolvePlan(
    /** 串行执行序：逐个候选尝试、成功即停 */
    val candidates: List<ResolverCandidate>,
) {
    /** 候选的通道序（执行层口径，与旧计划逐格一致） */
    val channels: List<ResolveChannel> get() = candidates.map { it.channel }

    companion object {
        /**
         * [accountCanResolve] 由 canResolve 单点派生（已登录 &&
         * allowResolve && 有直连）：为真时账号候选占直连槽位入列，
         * 为假回落匿名直连；通道序两种情况完全一致，网关位置
         * 与不封顶语义零变化。[scriptId] 为首个启用且声明该
         * 平台的脚本 id（组装层给），只显式化脚本槽位身份。
         */
        fun of(
            order: List<ResolveChannel>,
            disabled: Set<ResolveChannel>,
            platform: MusicPlatform,
            accountCanResolve: Boolean = false,
            scriptId: String? = null,
        ): ResolvePlan {
            val enabled = order.distinct()
                .filter { it !in disabled && platform.supportsChannel(it) }
            val channels = if (order != ResolveChannel.DEFAULT_ORDER) {
                enabled
            } else {
                // 默认序：能用的打头，其余网关→直连→脚本串行随后；
                // 汽水网关链加密不可播，默认链剔除（用户序不受此限）
                val primary = when {
                    platform.directPlay -> ResolveChannel.DIRECT
                    else -> ResolveChannel.GATEWAY
                }
                val rest = listOf(
                    ResolveChannel.GATEWAY,
                    ResolveChannel.DIRECT,
                    ResolveChannel.CUSTOM,
                ).filter { it != primary }
                (listOf(primary) + rest).filter { it in enabled }.filterNot {
                    platform == MusicPlatform.QISHUI &&
                        it == ResolveChannel.GATEWAY
                }
            }
            return ResolvePlan(
                channels.map {
                    it.candidate(platform, accountCanResolve, scriptId)
                },
            )
        }
    }
}

/**
 * 非网关通道的解析实现接口：直连/自定义源模块实现后以
 * Hilt multibinding（@IntoSet）注册，组装层按用户排序调用。
 * 返回 null = 本通道对这首歌无能为力（继续下一通道）；
 * 抛异常 = 本通道失败（记录原因后继续下一通道）。
 */
interface ChannelPlayUrlProvider {
    val channel: ResolveChannel
    suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl?
}


/**
 * JS 自定义音源的歌词/封面动作（落雪 lyric/pic）：脚本声明了就真调用，
 * 不只记录。返回 null = 没有启用且声明该动作的脚本，或脚本试了没给出；
 * 歌词返回 LRC 原文（或逐字原文），封面返回图片地址。
 * 实现以 Hilt @IntoSet 注册，歌词链在本平台无词时用它兜底。
 */
interface ScriptContentProvider {
    suspend fun lyric(song: Song): String?
    suspend fun pic(song: Song): String?
}

/** 本地歌曲 id 前缀：id = "local:" + SAF content Uri 字符串，解析层短路直达文件 */
const val LOCAL_SONG_ID_PREFIX = "local:"

fun Song.isLocalFile(): Boolean = id.startsWith(LOCAL_SONG_ID_PREFIX)

fun Song.localUriString(): String? =
    id.removePrefix(LOCAL_SONG_ID_PREFIX).takeIf { isLocalFile() && it.isNotBlank() }
