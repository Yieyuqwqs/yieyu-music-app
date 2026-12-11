package com.yieyu.core.player.audio

/**
 * USB DAC「直通」（bit-perfect 意图）的纯逻辑：能力判定与如实标注文案。
 *
 * ## 能力边界（先说清，再谈功能）
 * Android 公开 API 里**没有**把 USB 音频设备从系统混音器（AudioFlinger）
 * 手里独占出来的通道：AudioTrack 永远是共享混音的一路输入，别的 App
 * 出声、系统提示音都可能混进来，采样率最终由系统按设备能力协商，
 * App 只能「请求」偏好设备与原采样率，不能保证硬件独占。
 * 真正的独占需要自己走 USB UAC isochronous 端点直驱 DAC（要 USB 权限、
 * 自己做时钟/反馈端点/热插拔），不在本批范围，界面必须明说。
 *
 * 所以本功能能真做到的、也只宣称这些：
 * 1. 检测 USB 音频输出设备并读它向系统报告的采样率/声道/编码能力；
 * 2. 把播放路由偏好钉到该设备（ExoPlayer.setPreferredAudioDevice）；
 * 3. 旁路本 App 自己的全部音效链（EQ/混响/升频/平衡/空间/倍速变调/
 *    静音跳过/主增益/响度/听力上限/淡化包络），样本逐字节直通到 sink，
 *    24bit 源不再被抽头截成 16bit 再补回去；
 * 4. 源采样率在 DAC 报告能力内时不主动重采样；不在时如实显示
 *    「系统将重采样到 X，因为 DAC 未报告支持 Y」；
 * 5. 实时显示当前送进 sink 的格式（采样率/位深/声道，探针实测，
 *    不是拿源文件标签冒充）。
 *
 * 判定与文案都在这里纯函数化，单测钉住；Android 侧只负责
 * 枚举设备（UsbDacMonitor）与把判定落到播放器上（ExoMusicPlayer）。
 */

/** USB 音频设备向系统报告的能力快照（空列表 = 系统未报告具体值，不是「全支持」） */
data class UsbDacCapability(
    /** AudioDeviceInfo.id（路由偏好用）；纯逻辑测试可填任意值 */
    val deviceId: Int,
    /** 设备名（productName / USB productName，拿不到时由枚举层给兜底名） */
    val name: String,
    /** 是否 USB 耳机形态（TYPE_USB_HEADSET）而非独立 DAC（TYPE_USB_DEVICE） */
    val isHeadset: Boolean = false,
    /** 报告支持的采样率；空 = 未报告 */
    val sampleRates: List<Int> = emptyList(),
    /** 报告支持的声道数；空 = 未报告 */
    val channelCounts: List<Int> = emptyList(),
    /** 报告支持的 PCM 位深（16/24/32，float 记 32 并在文案里区分不了时不冒充）；空 = 未报告 */
    val pcmBitDepths: List<Int> = emptyList(),
    /** USB VID:PID 文本（如 "2972:0047"）；枚举不到为 null，不编造 */
    val usbIdText: String? = null,
) {
    val maxSampleRate: Int? get() = sampleRates.maxOrNull()
}

/** 当前送进 AudioSink 的实测格式（探针在处理器链尾 configure 时记录） */
data class OutputFormat(
    val sampleRate: Int,
    /** PCM 位深：16/24/32；float 记 -32 以便文案区分（显示 Float32） */
    val bitDepth: Int,
    val channelCount: Int,
) {
    val label: String
        get() = buildString {
            append(BitPerfectLogic.formatSampleRate(sampleRate))
            append(" · ")
            append(if (bitDepth < 0) "Float${-bitDepth}" else "${bitDepth}bit")
            append(" · ")
            append(
                when (channelCount) {
                    1 -> "单声道"
                    2 -> "立体声"
                    else -> "${channelCount}声道"
                },
            )
        }
}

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

/**
 * 一次判定的完整结果：播放器按 [effectsBypassed]/[routeToDevice] 落地，
 * 界面直接显示 [headline]/[detail]，文案口径只有这一处。
 */
data class BitPerfectDecision(
    val status: BitPerfectStatus,
    /** 音效链是否应旁路（只有设备真在场时才旁路） */
    val effectsBypassed: Boolean,
    /** 是否应把路由偏好钉到 USB 设备 */
    val routeToDevice: Boolean,
    /** 系统预计重采样到的采样率（仅 WILL_RESAMPLE 时非空） */
    val resampleTargetRate: Int? = null,
    val headline: String,
    val detail: String,
)

/**
 * 对外状态（进 PlaybackState，设置页/播放页共用一份）：
 * 开关意图、设备、实测输出格式、判定文案、DoP 可用性。
 */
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

object BitPerfectLogic {

    /** 采样率显示：44100 → 44.1kHz，192000 → 192kHz，2822400 → 2.8224MHz */
    fun formatSampleRate(rate: Int): String = when {
        rate <= 0 -> "未知采样率"
        rate >= 1_000_000 -> {
            val mhz = rate / 1_000_000.0
            "${trimDecimal(mhz, 4)}MHz"
        }
        rate % 1000 == 0 -> "${rate / 1000}kHz"
        else -> "${trimDecimal(rate / 1000.0, 1)}kHz"
    }

    private fun trimDecimal(value: Double, digits: Int): String {
        val raw = String.format(java.util.Locale.US, "%.${digits}f", value)
        return raw.trimEnd('0').trimEnd('.')
    }

    /** DAC 能力摘要：只报系统报告过的值，未报告明说 */
    fun capabilityLabel(device: UsbDacCapability): String {
        val rates = device.sampleRates.sorted()
        val rateText = when {
            rates.isEmpty() -> "采样率未报告"
            rates.size == 1 -> formatSampleRate(rates[0])
            else -> "${formatSampleRate(rates.first())}–${formatSampleRate(rates.last())}"
        }
        val depthText = if (device.pcmBitDepths.isEmpty()) {
            "位深未报告"
        } else {
            device.pcmBitDepths.sorted().joinToString("/") { "${it}bit" }
        }
        val channelText = if (device.channelCounts.isEmpty()) {
            "声道未报告"
        } else {
            "声道 ${device.channelCounts.sorted().joinToString("/")}"
        }
        val idText = device.usbIdText?.let { " · USB $it" } ?: ""
        return "$rateText · $depthText · $channelText$idText"
    }

    /**
     * 核心判定。[output] 是探针实测的 sink 输入格式（null = 还没起播）。
     * 注意口径：探针测的是「本 App 送进 sink 的格式」；系统混音器之后
     * 是否再重采样，公开 API 读不到，只能按 DAC 报告能力推断并明说推断。
     */
    fun decide(
        enabled: Boolean,
        device: UsbDacCapability?,
        output: OutputFormat?,
    ): BitPerfectDecision {
        if (!enabled) {
            return BitPerfectDecision(
                status = BitPerfectStatus.OFF,
                effectsBypassed = false,
                routeToDevice = false,
                headline = "USB DAC 直通未开启",
                detail = if (device != null) {
                    "已检测到 ${device.name}，开启后旁路全部音效并把路由钉到它。"
                } else {
                    "未检测到 USB 音频设备。"
                },
            )
        }
        if (device == null) {
            return BitPerfectDecision(
                status = BitPerfectStatus.NO_DEVICE,
                effectsBypassed = false,
                routeToDevice = false,
                headline = "未检测到 USB DAC，直通未生效",
                detail = "开关已开但没有 USB 音频设备在场：音效不旁路、路由不改，" +
                    "插上 DAC 后自动生效。不会假装在直通。",
            )
        }
        val baseDetail = "音效链已全部旁路（EQ/混响/升频/平衡/空间/倍速变调/" +
            "主增益/响度/听力上限/淡化），路由已钉到 ${device.name}。"
        if (output == null || output.sampleRate <= 0) {
            return BitPerfectDecision(
                status = BitPerfectStatus.WAITING_FORMAT,
                effectsBypassed = true,
                routeToDevice = true,
                headline = "直通待起播 · ${device.name}",
                detail = "$baseDetail 起播后这里显示实测输出格式。" + EXCLUSIVE_NOTE,
            )
        }
        if (device.sampleRates.isEmpty()) {
            return BitPerfectDecision(
                status = BitPerfectStatus.UNKNOWN_CAPABILITY,
                effectsBypassed = true,
                routeToDevice = true,
                headline = "系统混音直通（能力未报告）· ${output.label}",
                detail = "$baseDetail 但这台设备没有向系统报告采样率列表，" +
                    "无法确认系统是否在重采样，只能保证本 App 不动样本。" + EXCLUSIVE_NOTE,
            )
        }
        if (output.sampleRate in device.sampleRates) {
            val channelNote = if (device.channelCounts.isNotEmpty() &&
                output.channelCount !in device.channelCounts
            ) {
                "注意：DAC 未报告支持 ${output.channelCount} 声道，系统可能做声道混音。"
            } else {
                ""
            }
            val depthNote = if (device.pcmBitDepths.isNotEmpty() && output.bitDepth > 0 &&
                output.bitDepth !in device.pcmBitDepths
            ) {
                "注意：DAC 未报告支持 ${output.bitDepth}bit，系统可能转换位深。"
            } else {
                ""
            }
            return BitPerfectDecision(
                status = BitPerfectStatus.DIRECT,
                effectsBypassed = true,
                routeToDevice = true,
                headline = "系统混音直通 · ${output.label}",
                detail = "$baseDetail 源采样率 ${formatSampleRate(output.sampleRate)} " +
                    "在 DAC 报告能力内，本 App 与系统都不需要重采样。" +
                    channelNote + depthNote + EXCLUSIVE_NOTE,
            )
        }
        val target = nearestRate(device.sampleRates, output.sampleRate)
        return BitPerfectDecision(
            status = BitPerfectStatus.WILL_RESAMPLE,
            effectsBypassed = true,
            routeToDevice = true,
            resampleTargetRate = target,
            headline = "将由系统重采样 · ${output.label} → ${formatSampleRate(target)}",
            detail = "$baseDetail 但 DAC 未报告支持 ${formatSampleRate(output.sampleRate)}" +
                "（报告范围 ${capabilityLabel(device)}），系统混音器会把它重采样到 " +
                "${formatSampleRate(target)} 附近再送出——这一步在本 App 控制之外，" +
                "所以这一首不是 bit-perfect。" + EXCLUSIVE_NOTE,
        )
    }

    /** 最近的支持采样率：优先不低于源的最小值（少丢高频），没有再取最大值 */
    fun nearestRate(supported: List<Int>, sourceRate: Int): Int {
        val sorted = supported.filter { it > 0 }.sorted()
        require(sorted.isNotEmpty()) { "supported 不能为空" }
        return sorted.firstOrNull { it >= sourceRate } ?: sorted.last()
    }

    /**
     * DoP 可用性判定。DoP 把 DSD 装进 24bit PCM 帧（载波率 = DSD 率/16，
     * DSD64 → 176.4kHz/24bit），DAC 靠标记字节识别。前提缺一不可：
     * 直通生效（音效/增益动一个样本标记就毁）、DAC 报告支持载波率与
     * 24bit、系统 AudioTrack 能原样送 24bit（Android 12+ 才有
     * ENCODING_PCM_24BIT_PACKED 的公开保证）。任何一环确认不了就不给开，
     * 因为认不出的 DoP 送到 DAC 就是满幅噪声，不是「音质差一点」。
     *
     * [carrierRate] 为 null 表示当前没在播 DSD / 不知道载波率，此时只按
     * 「最高载波」口径给设置页一个总判定（文案里说明按曲目再确认）。
     */
    fun dopAvailability(
        bitPerfectActive: Boolean,
        device: UsbDacCapability?,
        carrierRate: Int?,
        sdkInt: Int,
    ): Pair<Boolean, String> {
        if (!bitPerfectActive || device == null) {
            return false to "DoP 需要先开启 USB DAC 直通且 DAC 在场：" +
                "音效或软件增益只要动一个样本，DAC 就认不出 DoP 标记。"
        }
        if (sdkInt < 31) {
            return false to "DoP 不可用：Android 12 以下系统不保证 AudioTrack " +
                "原样送出 24bit PCM，标记会被截断，DAC 收到的是噪声。"
        }
        if (24 !in device.pcmBitDepths) {
            return false to "DoP 不可用：${device.name} 未向系统报告 24bit PCM 支持" +
                "（报告位深：${if (device.pcmBitDepths.isEmpty()) "未报告" else device.pcmBitDepths.sorted().joinToString("/") { "${it}bit" }}），" +
                "无法确认 DoP 标记能原样到达 DAC。"
        }
        if (carrierRate != null && carrierRate !in device.sampleRates) {
            return false to "DoP 不可用：当前 DSD 的载波率 ${formatSampleRate(carrierRate)}" +
                "不在 DAC 报告的采样率内，系统一重采样标记就毁。"
        }
        if (carrierRate == null && device.sampleRates.none { it >= 176_400 }) {
            return false to "DoP 不可用：DAC 报告的最高采样率低于 DoP 最低载波率 176.4kHz。"
        }
        return true to "DoP 可用：DSD 将以 24bit PCM 帧原样送给 DAC 解码" +
            (carrierRate?.let { "（载波 ${formatSampleRate(it)}/24bit）" } ?: "") +
            "。先把音量调低再开：若 DAC 实际不支持 DoP，听到的是噪声，立刻关掉。"
    }

    /** 能力边界固定文案：每个生效状态都带，不让「直通」被误读成「独占」 */
    const val EXCLUSIVE_NOTE: String =
        "边界：这是系统混音直通，不是硬件独占——Android 公开 API 拿不到 " +
            "USB 独占通道（真独占需 UAC 端点直驱，超出本批范围），" +
            "其他 App/系统提示音仍可能混入；音量由系统媒体音量控制" +
            "（DAC 支持硬件音量时系统音量键会映射过去，取决于机型与 DAC），" +
            "本 App 不做软件衰减。"

    /** 组装对外状态（播放器每次设备/格式/开关变化时调用） */
    fun state(
        enabled: Boolean,
        dopEnabled: Boolean,
        device: UsbDacCapability?,
        output: OutputFormat?,
        dopCarrierRate: Int?,
        sdkInt: Int,
    ): BitPerfectState {
        val decision = decide(enabled, device, output)
        val active = decision.effectsBypassed
        val (dopAvailable, dopDetail) = dopAvailability(
            bitPerfectActive = active,
            device = device,
            carrierRate = dopCarrierRate,
            sdkInt = sdkInt,
        )
        return BitPerfectState(
            enabled = enabled,
            dopEnabled = dopEnabled,
            deviceName = device?.name,
            devicePresent = device != null,
            active = active,
            effectsBypassed = decision.effectsBypassed,
            status = decision.status,
            outputFormatLabel = output?.label,
            capabilityLabel = device?.let { capabilityLabel(it) },
            headline = decision.headline,
            detail = decision.detail,
            dopAvailable = dopAvailable,
            dopDetail = dopDetail,
        )
    }
}
