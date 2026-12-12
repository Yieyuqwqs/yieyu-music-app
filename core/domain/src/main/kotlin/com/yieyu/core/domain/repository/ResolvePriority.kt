package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：播放取直链时串行逐个尝试，任一成功即用、立即停，
 * 全部失败才报错（错误信息汇总各通道原因）。哪条通道对哪个平台
 * 真能用由平台能力标记决定（见 [ResolvePlan]），不能用的不进计划、
 * 不白打请求；能用的接着用，成功即停、不并行竞速。
 *
 * - [DIRECT]：客户端直连平台官方接口解析（平台直连模块实现
 *   [ChannelPlayUrlProvider] 并以 Hilt @IntoSet 注册后自动入链；
 *   未注册时该通道在链上跳过，不假装能解析）
 * - [GATEWAY]：第三方解析服务（BASE_URL 网关，现行默认通道）
 * - [CUSTOM]：JS 自定义音源脚本（自定义源模块同上注册；未就绪时跳过）
 */
enum class ResolveChannel(val label: String) {
    DIRECT("平台直连"),
    GATEWAY("解析网关"),
    CUSTOM("自定义音源"),
    ;

    companion object {
        fun fromName(name: String?): ResolveChannel? =
            entries.firstOrNull { it.name == name }

        /** 持久化字符串（逗号分隔枚举名）→ 完整顺序：缺项按默认序补齐、重复去重 */
        fun parseOrder(raw: String?): List<ResolveChannel> {
            val parsed = raw.orEmpty().split(',')
                .mapNotNull { fromName(it.trim()) }
                .distinct()
            return parsed + entries.filter { it !in parsed }
        }

        /** 默认序（用户从没排过）：直连/网关/自定义 */
        val DEFAULT_ORDER: List<ResolveChannel> get() = entries
    }
}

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
 * 顺序语义（能用的接着用，不行才轮到下一条）：
 * - 先按平台能力过滤：该平台没有实现的通道不进计划
 *   （网易云/酷我无直连、哔哩/JOOX 无网关无脚本、番茄全无→空计划，
 *   组装层如实报未接入，搜索/歌词不受解析计划影响）。
 * - 默认序（用户从没排过，或拖回默认序）：该平台实测能用的排第一——
 *   有直连的平台直连第一（QQ 登录/酷狗免费/汽水/哔哩/JOOX），
 *   无直连的网易云/酷我网关第一（旧路原样，成功即停、零额外请求）；
 *   其余能用通道按网关→脚本串行随后（直连不行走本地网关，
 *   网关不行走脚本），全部失败才汇总报错。
 * - 例外：用户亲手配了本机/局域网网关（[localGateway]）时网关打头。
 *   那台网关是用户为秒播自建的（缓存命中近乎零延迟），QQ/酷狗却
 *   先串行等一整趟直连（付费曲目注定失败、预算上限 10.5 秒）才
 *   轮到它，等于把最快的路堵在慢通道后面——真机「网关不秒播」
 *   即此。直连退为兜底（网关不行仍能播），云端默认网关不享受
 *   此例外（QQ/酷狗经它实测 403，直连打头不变）。汽水也不例外：
 *   网关给它的直链实测 CENC 加密不可播、LX 网关更无汽水映射，
 *   网关打头只会白打一整条梯子再回直连。
 * - 用户明确排过序（顺序 ≠ 默认序）：尊重排序，能用且启用的通道
 *   按用户序串行逐个试，成功即停。
 * - 关掉的通道一律跳过；全关/全不能用→空计划。
 */
data class ResolvePlan(
    /** 串行执行序：逐个尝试、成功即停 */
    val channels: List<ResolveChannel>,
) {
    companion object {
        fun of(
            order: List<ResolveChannel>,
            disabled: Set<ResolveChannel>,
            platform: MusicPlatform,
            localGateway: Boolean = false,
        ): ResolvePlan {
            val enabled = order.distinct()
                .filter { it !in disabled && platform.supportsChannel(it) }
            if (order != ResolveChannel.DEFAULT_ORDER) return ResolvePlan(enabled)
            // 默认序：能用的第一，其余网关→直连→脚本串行随后；
            // 自建本机/局域网网关打头（汽水除外，见类注释）
            val primary = when {
                localGateway && platform != MusicPlatform.QISHUI &&
                    platform.supportsChannel(ResolveChannel.GATEWAY) ->
                    ResolveChannel.GATEWAY
                platform.directPlay -> ResolveChannel.DIRECT
                else -> ResolveChannel.GATEWAY
            }
            val rest = listOf(
                ResolveChannel.GATEWAY, ResolveChannel.DIRECT, ResolveChannel.CUSTOM,
            ).filter { it != primary }
            return ResolvePlan((listOf(primary) + rest).filter { it in enabled })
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

/** 本地歌曲 id 前缀：id = "local:" + SAF content Uri 字符串，解析层短路直达文件 */
const val LOCAL_SONG_ID_PREFIX = "local:"

fun Song.isLocalFile(): Boolean = id.startsWith(LOCAL_SONG_ID_PREFIX)

fun Song.localUriString(): String? =
    id.removePrefix(LOCAL_SONG_ID_PREFIX).takeIf { isLocalFile() && it.isNotBlank() }
