package com.yieyu.core.domain.repository

import com.yieyu.core.domain.util.finiteCoerceIn
import com.yieyu.core.domain.util.finiteOr

/** 音效调音参数（EQ / 混响 / 环绕 / Vinyl / Hi-Res / 主增益 / HRTF 意图）。 */
data class AudioEffectOptions(
    /** EQ 开关（与预设独立，允许自定义曲线时开着但预设为 OFF） */
    val eqEnabled: Boolean = false,
    /** 内置 EQ 预设名（EqPreset 枚举名，如 "BASS"）；null/OFF = 没选内置预设 */
    val eqPresetName: String? = null,
    /** 当前曲线是用户自存曲线时记名字（仅界面高亮）；选内置/手改后清空 */
    val eqCustomName: String? = null,
    /** 31 段增益 dB，恒 31 个（不足补 0、超出截断，见 [normalized]） */
    val eqGainsDb: List<Float> = List(EQ_BAND_COUNT) { 0f },
    /** 混响房间：0 = 关，1..13 对应 ReverbIr.ROOMS */
    val reverbPreset: Int = 0,
    /** 效果量推子 0..1（界面值；下发 C 层时换算成 [reverbWetGain]） */
    val reverbWet: Float = 0.35f,
    /** 原声音量 0..2（老项目的「原声音量」推子） */
    val reverbDry: Float = 1f,
    /** 效果音量 0..2.4（240%）；与 [reverbWet] 分开存，避免换算浮点漂移 */
    val reverbWetGain: Float = 0.84f,
    /** 环绕：0 = 关 1 = 声场 2 = 沉浸 3 = 旋转 */
    val surroundMode: Int = 0,
    val surroundAmount: Float = 0.35f,
    val surroundSpeedHz: Float = 0.12f,
    /** Vinyl（黑胶/胆机）开关与含量；三个子项界面暂无独立开关，恒开但仍存，免得以后加开关时丢状态 */
    val vinylEnabled: Boolean = false,
    val vinylAmount: Float = 0.35f,
    val vinylTube: Boolean = true,
    val vinylNoise: Boolean = true,
    val vinylWow: Boolean = true,
    /** 人声：0=原唱 1=伴奏 2=人声增强（STFT 中置软掩蔽，非 AI 分离） */
    val vocalMode: Int = 0,
    /** 人声强度 0..1 */
    val vocalStrength: Float = 0.8f,
    /** 四段压缩开关（LR4 分频 + 激励 + 软限幅，EQ 后混响前） */
    val multibandEnabled: Boolean = false,
    /** 多段压缩预设：0 平坦 1 低音增强 2 人声清晰 3 高频空气感 4 自定义。预设只是参数的来源标记（高亮用），
     * 声音由下面四组显式参数决定，手改任一推子后变自定义，重启恢复的曲线与选预设时逐值一致。 */
    val multibandPreset: Int = 0,
    /** 每段 makeup 增益 dB（低/中低/中高/高，恒 4 个，±12） */
    val multibandGainDb: List<Float> = List(MULTIBAND_BANDS) { 0f },
    /** 每段压缩阈值 dB（恒 4 个，-48..0） */
    val multibandThresholdDb: List<Float> = List(MULTIBAND_BANDS) { 0f },
    /** 每段压缩比（恒 4 个，1..20；由预设给出，手动界面不单独调） */
    val multibandRatio: List<Float> = List(MULTIBAND_BANDS) { 1f },
    /** 激励器谐波量 0..1 */
    val multibandExciter: Float = 0f,
    /** 耳机校正 EQ 开关（AutoEq 参数曲线，型号见 [headphoneProfile]） */
    val headphoneEqEnabled: Boolean = false,
    /** 耳机型号 id（native 曲线表下标，目录见 NativeHeadphoneEq.PROFILES）。表只许往后追加，
     * id 含义永不变；越界值由 native 拒绝、界面不选。 */
    val headphoneProfile: Int = 0,
    /** 耳机校正强度 0..1（缩放全部增益，1 = 原样曲线） */
    val headphoneStrength: Float = 1f,
    /** Crossfeed 串音强度 0..1（0 = 关；弱/中/强 = 0.35/0.65/1.0） */
    val crossfeedStrength: Float = 0f,
    /** 8D 旋转开关（声源绕头双耳渲染；与环绕旋转二选一更干净） */
    val orbit8dEnabled: Boolean = false,
    /** 8D 旋转速度 Hz（0.02..0.5，一圈 2..50 秒） */
    val orbit8dSpeedHz: Float = 0.08f,
    /** 8D 强度 0..1 */
    val orbit8dStrength: Float = 0.8f,
    /** 去削波开关（时域平台检测+Hermite 修复，链首；开启湿声留约 1.7dB 余量） */
    val declipEnabled: Boolean = false,
    /** 去削波强度 0..1（检测门限贴峰值程度 + 修复混合比） */
    val declipStrength: Float = 0.7f,
    /** 降噪开关（MCRA 噪声估计 + 谱减，链首；恒定底噪有效，非 AI 降噪） */
    val denoiseEnabled: Boolean = false,
    /** 降噪强度 0..1（谱减过减因子与最大压制深度） */
    val denoiseStrength: Float = 0.5f,
    /** 升频目标率：0 = 关，96000 / 192000 */
    val hiresTarget: Int = 0,
    /** 上次 HRTF 开关意图；重启只提示手动开，不自动开启（理由见类注释） */
    val hrtfWanted: Boolean = false,
    /** 主增益（1.0 = 原样）。null = 这份偏好里从没存过：老版本主增益只存在播放快照里，
     * 首次升级时播放器会从快照迁移过来再落盘，之后以这里为准（快照只在有队列时才写，空队列改增益以前根本存不下）。 */
    val masterGain: Float? = null,
    /** 头部追踪上次开关意图（与 [hrtfWanted] 同理：重启不自动开传感器，界面提示手动打开；
     * 默认关零耗电）。灵敏度 0.5–1.5 正常持久化恢复。 */
    val headTrackingWanted: Boolean = false,
    val headTrackingSensitivity: Float = 1f,
    /** 个人 HRTF（参数化近似）开关；A/B：true = 个人档案，false = 通用档案 */
    val personalHrtfEnabled: Boolean = false,
    val personalHrtfAbPersonal: Boolean = true,
    /** 个人档案：头围 cm / 耳高 mm / 耳宽 mm（范围见 PersonalHrtfProfile） */
    val personalHrtfHeadCircumferenceCm: Float = 57f,
    val personalHrtfEarHeightMm: Float = 65f,
    val personalHrtfEarWidthMm: Float = 32f,
    /** 左右平衡 -1..1（-1 全左，+1 全右；只衰减对侧，居中逐样本原样） */
    val channelBalance: Float = 0f,
    /** 单耳混音：0 关 1 只左耳 2 只右耳 3 双耳单声道（MonoMode 序数） */
    val monoMode: Int = 0,
    /** USB DAC 直通意图：设备不在场时不生效（不旁路音效），插上自动生效 */
    val usbBitPerfectEnabled: Boolean = false,
    /** DoP 意图：仅直通生效且 DAC 报告载波率+24bit 时真正启用 */
    val dopEnabled: Boolean = false,
    /** 动态范围扩展开关（EQ 后、多段压缩前；与多段压缩方向相反可共存） */
    val expanderEnabled: Boolean = false,
    /** 扩展模式：0 向下扩展（压低阈值以下） 1 向上扩展（抬高阈值以上） */
    val expanderMode: Int = 0,
    /** 扩展阈值 dB（-60..0） */
    val expanderThresholdDb: Float = -24f,
    /** 扩展比率（1..10；1 = 不扩展） */
    val expanderRatio: Float = 2f,
    /** 扩展包络 attack ms（0.1..100） */
    val expanderAttackMs: Float = 5f,
    /** 扩展包络 release ms（10..1000） */
    val expanderReleaseMs: Float = 150f,
    /** 空气感激励开关（默认关；侧链高通+饱和+谱折叠补高频亮度，不是无损还原） */
    val airEnabled: Boolean = false,
    /** 空气感强度 0..1（满强度混回上限 20%，动态高频保护自动退让） */
    val airAmount: Float = 0.5f,
    /** 房间声学修正开关（扫频测量生成的校正曲线，链尾独立 EQ31 实例） */
    val roomEqEnabled: Boolean = false,
    /** 当前应用的房间档案名（仅界面标识；声音由 [roomEqGainsDb] 决定） */
    val roomEqProfileName: String? = null,
    /** 房间校正 31 段增益 dB（恒 31 个，提升 ≤+6、衰减 ≥-12，防爆音限幅） */
    val roomEqGainsDb: List<Float> = List(EQ_BAND_COUNT) { 0f },
    /** 房间校正强度 0..1（缩放全部校正增益，1 = 全额） */
    val roomEqStrength: Float = 1f,
    /** 卷积 IR 来源：0 内置房间（[reverbPreset]） 1 合成场馆（[irSynthId]） 2
     * 用户导入（[irImportedId]）。 */
    val irSourceKind: Int = IR_SOURCE_BUILTIN,
    /** 合成场馆 id（IrLibrary.SYNTH_VENUES 的 id） */
    val irSynthId: String? = null,
    /** 导入 IR 的 id（IrLibraryStore 的文件 id） */
    val irImportedId: String? = null,
    /** 导入 IR 的显示名（重启后界面标识用） */
    val irImportedName: String? = null,
) {
    /** 钳制全部数值：持久化被写脏 / NaN 时回退安全值，绝不把非法值喂给 native */
    fun normalized(): AudioEffectOptions = copy(
        eqPresetName = eqPresetName?.takeIf { it.isNotBlank() }?.take(MAX_NAME_LENGTH),
        eqCustomName = eqCustomName?.takeIf { it.isNotBlank() }?.take(MAX_NAME_LENGTH),
        eqGainsDb = List(EQ_BAND_COUNT) { index ->
            val db = eqGainsDb.getOrNull(index) ?: 0f
            db.finiteCoerceIn(-EQ_MAX_DB, EQ_MAX_DB, 0f)
        },
        reverbPreset = reverbPreset.coerceIn(0, MAX_REVERB_PRESET),
        reverbWet = reverbWet.finiteOr(0.35f).coerceIn(0f, 1f),
        reverbDry = reverbDry.finiteOr(1f).coerceIn(0f, 2f),
        reverbWetGain = reverbWetGain.finiteOr(0.84f).coerceIn(0f, 2.4f),
        surroundMode = surroundMode.coerceIn(0, 3),
        surroundAmount = surroundAmount.finiteOr(0.35f).coerceIn(0f, 1f),
        surroundSpeedHz = surroundSpeedHz.finiteOr(0.12f).coerceIn(0f, 2f),
        vinylAmount = vinylAmount.finiteOr(0.35f).coerceIn(0f, 1f),
        vocalMode = vocalMode.coerceIn(0, 2),
        vocalStrength = vocalStrength.finiteOr(0.8f).coerceIn(0f, 1f),
        multibandPreset = multibandPreset.coerceIn(0, MULTIBAND_PRESET_CUSTOM),
        multibandGainDb = List(MULTIBAND_BANDS) { i ->
            (multibandGainDb.getOrNull(i) ?: 0f).finiteOr(0f).coerceIn(-12f, 12f)
        },
        multibandThresholdDb = List(MULTIBAND_BANDS) { i ->
            (multibandThresholdDb.getOrNull(i) ?: 0f).finiteOr(0f).coerceIn(-48f, 0f)
        },
        multibandRatio = List(MULTIBAND_BANDS) { i ->
            (multibandRatio.getOrNull(i) ?: 1f).finiteOr(1f).coerceIn(1f, 20f)
        },
        multibandExciter = multibandExciter.finiteOr(0f).coerceIn(0f, 1f),
        headphoneProfile = headphoneProfile.coerceIn(0, MAX_HEADPHONE_PROFILE),
        headphoneStrength = headphoneStrength.finiteOr(1f).coerceIn(0f, 1f),
        crossfeedStrength = crossfeedStrength.finiteOr(0f).coerceIn(0f, 1f),
        orbit8dSpeedHz = orbit8dSpeedHz.finiteOr(0.08f).coerceIn(0.02f, 0.5f),
        orbit8dStrength = orbit8dStrength.finiteOr(0.8f).coerceIn(0f, 1f),
        declipStrength = declipStrength.finiteOr(0.7f).coerceIn(0f, 1f),
        denoiseStrength = denoiseStrength.finiteOr(0.5f).coerceIn(0f, 1f),
        hiresTarget = when (hiresTarget) { 96_000, 192_000 -> hiresTarget else -> 0 },
        masterGain = masterGain?.finiteCoerceIn(MIN_MASTER_GAIN, MAX_MASTER_GAIN, 1f),
        headTrackingSensitivity = com.yieyu.core.domain.model.HeadTrackingLogic
            .clampSensitivity(headTrackingSensitivity),
        personalHrtfHeadCircumferenceCm = personalHrtfHeadCircumferenceCm.finiteOr(57f)
            .coerceIn(50f, 65f),
        personalHrtfEarHeightMm = personalHrtfEarHeightMm.finiteOr(65f)
            .coerceIn(52f, 78f),
        personalHrtfEarWidthMm = personalHrtfEarWidthMm.finiteOr(32f)
            .coerceIn(24f, 42f),
        channelBalance = com.yieyu.core.domain.model.ChannelBalanceLogic
            .clampBalance(channelBalance),
        monoMode = monoMode.coerceIn(0, 3),
        expanderMode = expanderMode.coerceIn(0, 1),
        expanderThresholdDb = expanderThresholdDb.finiteOr(-24f)
            .coerceIn(-60f, 0f),
        expanderRatio = expanderRatio.finiteOr(2f).coerceIn(1f, 10f),
        expanderAttackMs = expanderAttackMs.finiteOr(5f)
            .coerceIn(0.1f, 100f),
        expanderReleaseMs = expanderReleaseMs.finiteOr(150f)
            .coerceIn(10f, 1000f),
        airAmount = airAmount.finiteOr(0.5f).coerceIn(0f, 1f),
        roomEqProfileName = roomEqProfileName
            ?.takeIf { it.isNotBlank() }?.take(MAX_NAME_LENGTH),
        roomEqGainsDb = List(EQ_BAND_COUNT) { index ->
            val db = roomEqGainsDb.getOrNull(index) ?: 0f
            // 与 RoomCorrection 的校正限幅一致：脏数据也不能把增益推过防爆线
            db.finiteCoerceIn(-12f, 6f, 0f)
        },
        roomEqStrength = roomEqStrength.finiteOr(1f).coerceIn(0f, 1f),
        irSourceKind = irSourceKind.coerceIn(
            IR_SOURCE_BUILTIN, IR_SOURCE_IMPORTED,
        ),
        irSynthId = irSynthId?.takeIf { it.isNotBlank() }
            ?.take(MAX_NAME_LENGTH),
        irImportedId = irImportedId?.takeIf { it.isNotBlank() }
            ?.take(MAX_NAME_LENGTH),
        irImportedName = irImportedName?.takeIf { it.isNotBlank() }
            ?.take(MAX_NAME_LENGTH),
    )

    companion object {
        const val EQ_BAND_COUNT = 31
        const val MULTIBAND_BANDS = 4
        /** 多段压缩预设上限：4 = 自定义（0..3 为内核预设表） */
        const val MULTIBAND_PRESET_CUSTOM = 4
        /** 持久化钳制 ±16dB：比调音面板推子（±12dB）宽一档，因为 C 层内置预设最高到 12.5dB，
         * 钳到 12 会让恢复的曲线和选预设时不一样。native 侧另有 ±48 的硬钳。 */
        const val EQ_MAX_DB = 16f
        const val MAX_REVERB_PRESET = 13
        /** 型号 id 的持久化上限（防脏值；真实表长以 native 目录为准） */
        const val MAX_HEADPHONE_PROFILE = 63
        /** 卷积 IR 来源（见 [irSourceKind]） */
        const val IR_SOURCE_BUILTIN = 0
        const val IR_SOURCE_SYNTH = 1
        const val IR_SOURCE_IMPORTED = 2
        const val MIN_MASTER_GAIN = 0.1f
        const val MAX_MASTER_GAIN = 4f
        private const val MAX_NAME_LENGTH = 64

    }
}

interface AudioEffectSettings {
    fun options(): AudioEffectOptions
    fun update(options: AudioEffectOptions)
}
