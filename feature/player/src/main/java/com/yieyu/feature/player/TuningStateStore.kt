package com.yieyu.feature.player

import com.yieyu.core.domain.repository.AudioEffectOptions

/**
 * 调音状态的恢复来源（两层）：
 *
 * 1. **进程内快照**：PlayerViewModel 是导航条目作用域，返回播放页就销毁；
 *    但 native 侧的 EQ/混响/环绕/味精/Hi-Res/HRTF 效果还响着。状态只存在
 *    UiState 里时，重新进播放页 UI 全部回默认、与实际音效不一致，拖一下
 *    推子还会用默认值覆盖原设置。这里在进程内留一份快照，VM 初始化时
 *    恢复、每次调音后更新。
 * 2. **持久化音效参数**（[AudioEffectOptions]）：进程死了快照也没了，
 *    冷启动后播放器已按偏好恢复 native 效果，UI 必须按同一份偏好恢复，
 *    否则又会出现「声音是调好的、面板显示全关」。HRTF 例外：重启不自动
 *    开，UI 显示关 + 待手动恢复提示（hrtfPendingRestore 走播放器状态）。
 */
internal object TuningStateStore {

    @Volatile
    private var snapshot: PlayerUiState? = null

    fun save(state: PlayerUiState) {
        snapshot = state.copy(eqGains = state.eqGains.copyOf())
    }

    /**
     * 把调音字段套到 [state] 上：进程内快照优先（它含 HRTF 实际开关等
     * 运行时信息），没有快照（冷启动）才用持久化参数 [persisted]。
     */
    fun restoreInto(state: PlayerUiState, persisted: AudioEffectOptions? = null): PlayerUiState {
        val saved = snapshot
        if (saved != null) {
            val restored = state.copy(
                eqPreset = saved.eqPreset,
                eqGains = saved.eqGains.copyOf(),
                eqEnabled = saved.eqEnabled,
                eqCustomName = saved.eqCustomName,
                vinylEnabled = saved.vinylEnabled,
                vinylAmount = saved.vinylAmount,
                reverbPreset = saved.reverbPreset,
                reverbWet = saved.reverbWet,
                reverbDry = saved.reverbDry,
                reverbIrReady = saved.reverbIrReady,
                surroundMode = saved.surroundMode,
                surroundAmount = saved.surroundAmount,
                surroundSpeed = saved.surroundSpeed,
                hiresTarget = saved.hiresTarget,
                hrtfEnabled = saved.hrtfEnabled,
                hrtfAvailable = saved.hrtfAvailable,
                vocalMode = saved.vocalMode,
                vocalStrength = saved.vocalStrength,
                multibandEnabled = saved.multibandEnabled,
                multibandPreset = saved.multibandPreset,
                multibandGainDb = saved.multibandGainDb,
                multibandThresholdDb = saved.multibandThresholdDb,
                multibandRatio = saved.multibandRatio,
                multibandExciter = saved.multibandExciter,
                expanderEnabled = saved.expanderEnabled,
                expanderMode = saved.expanderMode,
                expanderThresholdDb = saved.expanderThresholdDb,
                expanderRatio = saved.expanderRatio,
                expanderAttackMs = saved.expanderAttackMs,
                expanderReleaseMs = saved.expanderReleaseMs,
                headphoneEqEnabled = saved.headphoneEqEnabled,
                headphoneProfile = saved.headphoneProfile,
                headphoneStrength = saved.headphoneStrength,
                crossfeedStrength = saved.crossfeedStrength,
                orbit8dEnabled = saved.orbit8dEnabled,
                orbit8dSpeedHz = saved.orbit8dSpeedHz,
                orbit8dStrength = saved.orbit8dStrength,
                channelBalance = saved.channelBalance,
                monoMode = saved.monoMode,
                declipEnabled = saved.declipEnabled,
                declipStrength = saved.declipStrength,
                denoiseEnabled = saved.denoiseEnabled,
                denoiseStrength = saved.denoiseStrength,
                irSourceKind = saved.irSourceKind,
                irLabel = saved.irLabel,
            )
            // IR 来源由设置页（IR 库）拥有、每次切换都落盘：快照可能
            // 是切换前留下的，以持久化为准覆盖，避免面板显示旧 IR。
            val options = persisted ?: return restored
            return restored.copy(
                irSourceKind = options.irSourceKind,
                irLabel = when (options.irSourceKind) {
                    1 -> com.yieyu.core.domain.util.IrLibrary
                        .venue(options.irSynthId)?.label
                    2 -> options.irImportedName
                    else -> null
                },
                // 自定义 IR 时干湿以持久化为准（设置页切换时套了校准值）
                reverbWet = if (options.irSourceKind != 0) {
                    options.reverbWet
                } else {
                    restored.reverbWet
                },
                reverbDry = if (options.irSourceKind != 0) {
                    options.reverbDry
                } else {
                    restored.reverbDry
                },
            )
        }
        val options = persisted ?: return state
        return state.copy(
            eqPreset = EqPreset.entries.firstOrNull { it.name == options.eqPresetName }
                ?: EqPreset.OFF,
            eqGains = options.eqGainsDb.toFloatArray(),
            eqEnabled = options.eqEnabled,
            eqCustomName = options.eqCustomName,
            vinylEnabled = options.vinylEnabled,
            vinylAmount = options.vinylAmount,
            reverbPreset = options.reverbPreset,
            reverbWet = options.reverbWet,
            reverbDry = options.reverbDry,
            surroundMode = options.surroundMode,
            surroundAmount = options.surroundAmount,
            surroundSpeed = options.surroundSpeedHz,
            hiresTarget = options.hiresTarget,
            // HRTF 重启不自动开：开关显示关，提示走 hrtfPendingRestore
            hrtfEnabled = false,
            vocalMode = options.vocalMode,
            vocalStrength = options.vocalStrength,
            multibandEnabled = options.multibandEnabled,
            multibandPreset = options.multibandPreset,
            multibandGainDb = options.multibandGainDb,
            multibandThresholdDb = options.multibandThresholdDb,
            multibandRatio = options.multibandRatio,
            multibandExciter = options.multibandExciter,
            expanderEnabled = options.expanderEnabled,
            expanderMode = options.expanderMode,
            expanderThresholdDb = options.expanderThresholdDb,
            expanderRatio = options.expanderRatio,
            expanderAttackMs = options.expanderAttackMs,
            expanderReleaseMs = options.expanderReleaseMs,
            irSourceKind = options.irSourceKind,
            irLabel = when (options.irSourceKind) {
                1 -> com.yieyu.core.domain.util.IrLibrary
                    .venue(options.irSynthId)?.label
                2 -> options.irImportedName
                else -> null
            },
            headphoneEqEnabled = options.headphoneEqEnabled,
            headphoneProfile = options.headphoneProfile,
            headphoneStrength = options.headphoneStrength,
            crossfeedStrength = options.crossfeedStrength,
            orbit8dEnabled = options.orbit8dEnabled,
            orbit8dSpeedHz = options.orbit8dSpeedHz,
            orbit8dStrength = options.orbit8dStrength,
            channelBalance = options.channelBalance,
            monoMode = com.yieyu.core.domain.model.MonoMode
                .fromOrdinal(options.monoMode),
            declipEnabled = options.declipEnabled,
            declipStrength = options.declipStrength,
            denoiseEnabled = options.denoiseEnabled,
            denoiseStrength = options.denoiseStrength,
        )
    }
}
