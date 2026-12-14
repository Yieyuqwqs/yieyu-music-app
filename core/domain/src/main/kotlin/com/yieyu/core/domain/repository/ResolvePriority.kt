package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/** 解析通道：串行逐个尝试，任一成功即用、立即停，全部失败才报错（错误信息汇总各通道原因）。哪条通道对哪个平台真
 * 能用由平台能力标记决定，不能用的不进计划、不白打请求；永不并行竞速。 */
enum class ResolveChannel(
    val label: String,
    /** 通道内部自带降档梯子：一次调用从请求档逐档往下试完（网关 ResolveClient.resolveLadder、
     * 脚本 CustomSourceResolver 的音质梯子）。 */
    val internalLadder: Boolean = false,
) {
    DIRECT("平台直连"),
    GATEWAY("解析网关", internalLadder = true),
    CUSTOM("自定义音源", internalLadder = true),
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

/** 自定义音源一次解析（全部脚本 × 音质梯子）的总预算，单一事实源：
 * 沙箱侧的脚本总超时与组装层给自定义通道的串行预算都从这里推导。 */
const val CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS = 30_000L

/** 这个平台在某条通道上到底有没有实现：直连看 [MusicPlatform.directPlay]，
 * 网关看 [MusicPlatform.resolvable]（IKUN/LX 映射）。 */
fun MusicPlatform.supportsChannel(channel: ResolveChannel): Boolean = when (channel) {
    ResolveChannel.DIRECT -> directPlay
    ResolveChannel.GATEWAY -> resolvable
    ResolveChannel.CUSTOM -> scriptResolvable
}

/** 一次解析的通道执行计划（纯函数，组装层照此跑、单测守语义）：[channels] 就是串行执行序，逐个尝试、成功即停，
 * 永不并行竞速。 */
data class ResolvePlan(
    /** 串行执行序：逐个尝试、成功即停 */
    val channels: List<ResolveChannel>,
) {
    companion object {
        fun of(
            order: List<ResolveChannel>,
            disabled: Set<ResolveChannel>,
            platform: MusicPlatform,
            /** 第三方解析总开关：关时网关/脚本不参与，个人账号直连不受影响 */
            thirdPartyEnabled: Boolean = true,
        ): ResolvePlan {
            val effectiveDisabled = disabled + when (thirdPartyEnabled) {
                true -> emptySet()
                false -> setOf(ResolveChannel.GATEWAY, ResolveChannel.CUSTOM)
            }
            val enabled = order.distinct()
                .filter {
                    it !in effectiveDisabled && platform.supportsChannel(it)
                }
            if (order != ResolveChannel.DEFAULT_ORDER) return ResolvePlan(enabled)
            // 默认序：能用的打头，其余网关→直连→脚本串行随后；
            // 汽水网关链加密不可播，默认链剔除（用户序不受此限）
            val primary = when {
                platform.directPlay -> ResolveChannel.DIRECT
                else -> ResolveChannel.GATEWAY
            }
            val rest = listOf(
                ResolveChannel.GATEWAY, ResolveChannel.DIRECT, ResolveChannel.CUSTOM,
            ).filter { it != primary }
            val chain = (listOf(primary) + rest).filter { it in enabled }
            return ResolvePlan(
                chain.filterNot {
                    platform == MusicPlatform.QISHUI && it == ResolveChannel.GATEWAY
                },
            )
        }
    }
}

/** 非网关通道的解析实现接口：直连/自定义源模块实现后以 Hilt multibinding（@IntoSet）注册，
 * 组装层按用户排序调用。 */
interface ChannelPlayUrlProvider {
    val channel: ResolveChannel
    suspend fun resolve(song: Song, quality: AudioQuality): PlayUrl?
}


/** JS 自定义音源的歌词/封面动作（落雪 lyric/pic）：脚本声明了就真调用，
 * 不只记录。返回 null = 没有启用且声明该动作的脚本，或脚本试了没给出；歌词返回 LRC 原文（或逐字原文），封面返回图片地址。 */
interface ScriptContentProvider {
    suspend fun lyric(song: Song): String?
    suspend fun pic(song: Song): String?
}

/** 本地歌曲 id 前缀：id = "local:" + SAF content Uri 字符串，解析层短路直达文件 */
const val LOCAL_SONG_ID_PREFIX = "local:"

fun Song.isLocalFile(): Boolean = id.startsWith(LOCAL_SONG_ID_PREFIX)

fun Song.localUriString(): String? =
    id.removePrefix(LOCAL_SONG_ID_PREFIX).takeIf { isLocalFile() && it.isNotBlank() }
