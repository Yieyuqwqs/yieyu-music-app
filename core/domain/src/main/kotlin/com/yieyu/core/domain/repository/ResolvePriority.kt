package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.PlayUrl
import com.yieyu.core.domain.model.Song

/** 解析通道：单通道不串，启用哪条只走哪条。哪条通道对哪个平台真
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

/** 解析计划（纯函数，组装层照此跑、单测守语义）。金标单通道冻结
 * （2026-12-17 夜雨拍板，以后不许动）：启用网关只走网关、启用
 * 脚本只走脚本、启用直连只用直连，[channels] 永远只一条，
 * 拿到链立刻播停请求，失败也不串别的通道，中间没人能否决。
 * 默认序网关优先；用户排过序取排第一的启用通道。永不竞速。 */
data class ResolvePlan(
    /** 唯一通道：单通道不串 */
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
            // 用户序取排第一的启用通道；默认序网关→直连→脚本优先，
            // 汽水网关链加密不可播剔除（用户序不受此限）
            val preferred = when (order) {
                ResolveChannel.DEFAULT_ORDER -> listOf(
                    ResolveChannel.GATEWAY, ResolveChannel.DIRECT,
                    ResolveChannel.CUSTOM,
                ).filter { it in enabled }
                    .filterNot {
                        platform == MusicPlatform.QISHUI &&
                            it == ResolveChannel.GATEWAY
                    }
                else -> enabled
            }
            return ResolvePlan(preferred.take(1))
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
