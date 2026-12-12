package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：播放取直链时串行逐个尝试，任一成功即用、立即停，
 * 全部失败才报错（错误信息汇总各通道原因）。默认序是例外：
 * 用户没排过序时只走网关旧路，不拿直连/自定义兜底（见 [ResolvePlan]）。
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
 * 一次解析的通道执行计划（纯函数，组装层照此跑、单测守语义）：
 * [channels] 就是串行执行序，逐个尝试、成功即停，永不并行竞速。
 *
 * 顺序语义：
 * - 默认序（用户从没排过，或拖回默认序）：只走网关一条旧路
 *   （旧接口串行、无预算封顶、等它跑完），失败直接抛网关错误。
 *   直连/自定义不兜底——旧版能播靠的就是这条单路，后加的兜底
 *   竞速只会放大断连、把慢响应掐死、掩盖网关的真实错误。
 * - 用户明确排过序（顺序 ≠ 默认序）：尊重排序，启用中的通道
 *   按用户序串行逐个试（含网关在它被排到的位置走旧路），
 *   成功即停，全失败才汇总报错。
 * - 网关被关掉：其余启用通道按当前顺序串行逐个试；默认序下
 *   即直连 → 自定义。
 */
data class ResolvePlan(
    /** 串行执行序：逐个尝试、成功即停 */
    val channels: List<ResolveChannel>,
) {
    companion object {
        fun of(
            order: List<ResolveChannel>,
            disabled: Set<ResolveChannel>,
        ): ResolvePlan {
            val enabled = order.distinct().filter { it !in disabled }
            if (order == ResolveChannel.DEFAULT_ORDER &&
                ResolveChannel.GATEWAY in enabled
            ) {
                // 默认序旧路：只有网关，失败不兜底
                return ResolvePlan(listOf(ResolveChannel.GATEWAY))
            }
            return ResolvePlan(enabled)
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
