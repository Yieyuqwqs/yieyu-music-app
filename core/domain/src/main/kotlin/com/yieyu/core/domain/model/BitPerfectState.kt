package com.yieyu.core.domain.model

/** 直通判定状态：界面据此显示，绝不把「请求了」说成「已独占」 */
enum class BitPerfectStatus {
    /** 开关关：正常音效链 */
    OFF,

    /** 开关开但没检测到 USB 音频设备：不生效，音效不旁路（不为不存在的 DAC 降级外放） */
    NO_DEVICE,

    /** 设备在、源格式未知（还没起播）：已旁路音效并钉路由，格式等起播后实测 */
    WAITING_FORMAT,

    /** 源采样率/声道在 DAC 报告能力内：系统混音直通（仍非硬件独占） */
    DIRECT,

    /** 源采样率不在 DAC 报告能力内：系统必然重采样，如实显示目标与原因 */
    WILL_RESAMPLE,

    /** DAC 未报告采样率列表：无法确认是否重采样，如实说不知道 */
    UNKNOWN_CAPABILITY,
}

/** 对外状态（进 PlaybackState，设置页/播放页共用一份）：开关意图、设备、实测输出格式、判定文案、
 * DoP 可用性。 */
data class BitPerfectState(
    /** 用户开关意图（持久化）；设备不在场时只是意图，不等于生效 */
    val enabled: Boolean = false,
    /** DoP 开关意图（持久化）；可用性见 [dopAvailable]/[dopDetail] */
    val dopEnabled: Boolean = false,
    val deviceName: String? = null,
    val devicePresent: Boolean = false,
    /** 直通是否真在生效（开关开 + 设备在场） */
    val active: Boolean = false,
    val effectsBypassed: Boolean = false,
    val status: BitPerfectStatus = BitPerfectStatus.OFF,
    /** 当前实测输出格式标签；还没起播/探针没数据为 null，界面显示「未起播」不编造 */
    val outputFormatLabel: String? = null,
    /** DAC 能力一行摘要（采样率范围/位深）；无设备为 null */
    val capabilityLabel: String? = null,
    val headline: String = "USB DAC 直通未开启",
    val detail: String = "",
    /** DoP 现在能不能开（直通生效 + DAC 报告载波率与 24bit + 系统版本够） */
    val dopAvailable: Boolean = false,
    /** DoP 不可用/可用的一句话原因，界面原样显示 */
    val dopDetail: String = "",
)

