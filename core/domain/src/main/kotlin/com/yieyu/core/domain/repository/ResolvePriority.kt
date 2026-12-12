package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/**
 * 解析通道：播放取直链时按用户排的顺序逐个尝试，任一成功即用，
 * 全部失败才报错（错误信息汇总各通道原因）。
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
 * 沙箱侧的脚本总超时与组装层给自定义通道的竞速预算都从这里推导。
 * 两处各写一个数必然漂移——此前通道预算只有约 10.5 秒、脚本总预算
 * 30 秒，梯子多档/多脚本时脚本还没跑完就被通道预算掐死，导入成功
 * 却永远解析不出链。通道预算 = 本值 + 余量（见 player 的 ResolveRace）。
 */
const val CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS = 30_000L

/**
 * 一次解析的通道执行计划（纯函数，组装层照此跑、单测守语义）。
 *
 * 网关是特殊通道：它走旧接口串行路径（无竞速预算、成功即播），
 * 不能塞进竞速 lane 与别人并行（并行放大网关断连、慢响应被预算
 * 掐死，真机已验证）。其余通道（直连/自定义）按阶段竞速。
 *
 * 顺序语义：
 * - 默认序（用户从没排过）：保持旧行为——网关串行优先，失败后
 *   直连/自定义竞速兜底。默认序里直连名义排在网关前，但旧路
 *   就是网关先走，改它等于让直连的慢失败堵住秒播的网关。
 * - 用户排过序：尊重排序。排在网关前的通道先竞速（自定义排
 *   第一就先走自定义，成功即播、不打网关），全失败才走网关
 *   旧路，再失败才轮到排在网关后的通道竞速兜底。
 * - 网关被关掉：其余通道按用户序竞速（优先级即排序下标）。
 */
data class ResolvePlan(
    /** 网关之前先竞速的通道（按用户序） */
    val beforeGateway: List<ResolveChannel>,
    /** 网关是否启用（启用则在 before 全失败后串行走旧路） */
    val gatewayEnabled: Boolean,
    /** 网关之后竞速兜底的通道（按用户序） */
    val afterGateway: List<ResolveChannel>,
) {
    companion object {
        fun of(
            order: List<ResolveChannel>,
            disabled: Set<ResolveChannel>,
        ): ResolvePlan {
            val enabled = order.distinct().filter { it !in disabled }
            val gatewayEnabled = ResolveChannel.GATEWAY in enabled
            if (!gatewayEnabled) {
                return ResolvePlan(enabled, gatewayEnabled = false, emptyList())
            }
            if (order == ResolveChannel.DEFAULT_ORDER) {
                // 默认序旧路：网关串行优先，其余竞速兜底（不回归）
                return ResolvePlan(
                    beforeGateway = emptyList(),
                    gatewayEnabled = true,
                    afterGateway = enabled.filter { it != ResolveChannel.GATEWAY },
                )
            }
            val gatewayIndex = enabled.indexOf(ResolveChannel.GATEWAY)
            return ResolvePlan(
                beforeGateway = enabled.subList(0, gatewayIndex),
                gatewayEnabled = true,
                afterGateway = enabled.subList(gatewayIndex + 1, enabled.size),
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

/** 本地歌曲 id 前缀：id = "local:" + SAF content Uri 字符串，解析层短路直达文件 */
const val LOCAL_SONG_ID_PREFIX = "local:"

fun Song.isLocalFile(): Boolean = id.startsWith(LOCAL_SONG_ID_PREFIX)

fun Song.localUriString(): String? =
    id.removePrefix(LOCAL_SONG_ID_PREFIX).takeIf { isLocalFile() && it.isNotBlank() }
