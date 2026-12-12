package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：用户排过序时串行逐个尝试，任一成功即用、立即停，
 * 全部失败才报错（错误信息汇总各通道原因）。默认序是例外：
 * 只走旧单路，不拿其它通道排队兜底（见 [ResolvePlan]）。哪条通道
 * 对哪个平台真能用由平台能力标记决定，不能用的不进计划、
 * 不白打请求；永不并行竞速。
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
 * 顺序语义（恢复旧路，不再改能听的链）：
 * - 默认序（用户从没排过，或拖回默认序）：只走一条旧单路——
 *   网关有可用映射的平台（网易云/QQ/酷狗/酷我）只走网关，
 *   直连/脚本不排在前面、也不在后面兜底；失败直接抛网关错误。
 *   旧版能播靠的就是这条单路，后加的多通道串行会先等直连、
 *   或被「成功但播不出」的直链成功即停截走，网关永远轮不到。
 * - 网关无映射（哔哩/JOOX）或网关直链加密不可播（汽水）的平台，
 *   默认只走原本能用的直连单路，不为了恢复旧路把能播的打回去；
 *   番茄全无实现→空计划，组装层如实报未接入。
 * - 用户明确排过序（顺序 ≠ 默认序）：尊重排序，能用且启用的通道
 *   按用户序串行逐个试，成功即停。
 * - 默认单路被用户明确关掉：其余能用且启用的通道按默认序串行
 *   顶上；全关/全不能用→空计划。搜索/歌词不受解析计划影响。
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
        ): ResolvePlan {
            val enabled = order.distinct()
                .filter { it !in disabled && platform.supportsChannel(it) }
            val defaultLane = when {
                platform.supportsChannel(ResolveChannel.GATEWAY) &&
                    platform != MusicPlatform.QISHUI -> ResolveChannel.GATEWAY
                platform.directPlay -> ResolveChannel.DIRECT
                else -> null
            }
            return when {
                order == ResolveChannel.DEFAULT_ORDER &&
                    defaultLane != null && defaultLane in enabled ->
                    ResolvePlan(listOf(defaultLane))
                else -> ResolvePlan(enabled)
            }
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
