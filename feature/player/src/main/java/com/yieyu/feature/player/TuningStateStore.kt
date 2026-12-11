package com.yieyu.feature.player

/**
 * 调音状态的进程内保留。
 *
 * PlayerViewModel 是导航条目作用域，返回播放页就销毁；但 native 侧的
 * EQ/混响/环绕/味精/Hi-Res/HRTF 效果还响着。状态只存在 UiState 里时，
 * 重新进播放页 UI 全部回默认、与实际音效不一致，拖一下推子还会用默认值
 * 覆盖原设置。这里在进程内留一份快照，VM 初始化时恢复、每次调音后更新。
 */
internal object TuningStateStore {

    @Volatile
    private var snapshot: PlayerUiState? = null

    fun save(state: PlayerUiState) {
        snapshot = state.copy(eqGains = state.eqGains.copyOf())
    }

    /** 把快照里的调音字段套到 [state] 上；没有快照就原样返回 */
    fun restoreInto(state: PlayerUiState): PlayerUiState {
        val saved = snapshot ?: return state
        return state.copy(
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
        )
    }
}
