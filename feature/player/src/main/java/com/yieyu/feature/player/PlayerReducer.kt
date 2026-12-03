package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

/** 纯函数：不碰播放器、不碰网络 */
internal object PlayerReducer : Reducer<PlayerUiState, PlayerIntent> {

    override fun reduce(current: PlayerUiState, intent: PlayerIntent): PlayerUiState = when (intent) {
        is PlayerIntent.PlaybackUpdated -> current.copy(
            song = intent.playback.currentSong,
            isPlaying = intent.playback.isPlaying,
            isBuffering = intent.playback.isBuffering,
            hasNext = intent.playback.hasNext,
            hasPrevious = intent.playback.hasPrevious,
            positionMs = intent.playback.positionMs,
            durationMs = intent.playback.durationMs,
            error = intent.playback.error,
            playMode = intent.playback.playMode,
            quality = intent.playback.quality,
            gain = intent.playback.gain,
            audioDebug = intent.playback.audioDebug,
            losslessLabel = intent.playback.losslessLabel,
            seekProgressMs = if (current.isSeeking) {
                current.seekProgressMs
            } else {
                intent.playback.positionMs
            },
        )

        is PlayerIntent.LyricLoaded -> current.copy(lyric = intent.lyric)

        is PlayerIntent.SeekPreview -> current.copy(
            isSeeking = true,
            seekProgressMs = intent.positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(0L)),
        )

        is PlayerIntent.SeekCommit -> current.copy(
            isSeeking = false,
            positionMs = intent.positionMs,
        )

        is PlayerIntent.QualityChanged -> current.copy(quality = intent.quality)

        is PlayerIntent.GainChanged -> current.copy(gain = intent.gain)

        PlayerIntent.ToggleTuning -> current.copy(showTuning = !current.showTuning)

        is PlayerIntent.EqPresetChanged -> current.copy(
            eqPreset = intent.preset,
            eqGains = intent.preset.gains(),
            eqEnabled = intent.preset.enabled,
            // 选了内置预设就不再算"自定义曲线"，否则界面会同时高亮两个
            eqCustomName = null,
        )

        is PlayerIntent.EqCustomLoaded -> current.copy(customEqPresets = intent.curves)

        is PlayerIntent.EqCustomSaveRequested -> current.copy(eqSaveDialogOpen = false)

        is PlayerIntent.EqCustomApplied -> {
            val curve = current.customEqPresets.firstOrNull { it.name == intent.name }
            if (curve == null) {
                current
            } else {
                current.copy(
                    eqGains = curve.gainsDb.toFloatArray(),
                    eqEnabled = true,
                    eqCustomName = curve.name,
                )
            }
        }

        is PlayerIntent.EqCustomRequestDelete -> current.copy(eqDeleteCandidate = intent.name)

        is PlayerIntent.EqCustomDeleted -> current.copy(
            eqDeleteCandidate = null,
            customEqPresets = current.customEqPresets.filterNot { it.name == intent.name },
            // 删掉的正好是当前曲线：声音不跟着变（用户没要求改声音），只取消高亮
            eqCustomName = if (current.eqCustomName == intent.name) null else current.eqCustomName,
        )

        PlayerIntent.ToggleEqSaveDialog -> current.copy(eqSaveDialogOpen = !current.eqSaveDialogOpen)

        is PlayerIntent.EqEnabledChanged -> current.copy(eqEnabled = intent.enabled)

        is PlayerIntent.ReverbChanged -> current.copy(
            reverbPreset = intent.preset,
            reverbWet = intent.wet,
        )

        is PlayerIntent.ReverbDryChanged -> current.copy(reverbDry = intent.dry)

        is PlayerIntent.SurroundChanged -> current.copy(

            surroundMode = intent.mode,
            surroundAmount = intent.amount,
            surroundSpeed = intent.speedHz,
        )


        is PlayerIntent.EqGainChanged -> {
            // 数组要复制：直接改原数组不会产生新对象，Compose 不会重组
            val next = current.eqGains.copyOf()
            if (intent.index in next.indices) next[intent.index] = intent.db
            current.copy(eqGains = next, eqEnabled = true)
        }

        PlayerIntent.ResetEqGains -> current.copy(eqGains = FloatArray(EQ_BAND_HZ.size))

        PlayerIntent.ToggleEqEditor -> current.copy(showEqEditor = !current.showEqEditor)

        is PlayerIntent.HiresChanged -> current.copy(hiresTarget = intent.targetRate)
        is PlayerIntent.HrtfToggled -> current.copy(

            // 真的开上了才算 enabled；SDK 缺失时如实保持关闭，不假装
            hrtfEnabled = intent.enabled,
            hrtfAvailable = current.hrtfAvailable,
        )
        is PlayerIntent.VinylToggled -> current.copy(vinylEnabled = intent.enabled)


        is PlayerIntent.VinylAmountChanged -> current.copy(
            vinylAmount = intent.amount.coerceIn(0f, 1f),
            vinylEnabled = true,
        )

        is PlayerIntent.FavoriteLoaded -> current.copy(isFavorite = intent.isFavorite)

        PlayerIntent.ToggleFavorite -> current.copy(isFavorite = !current.isFavorite)

        PlayerIntent.CyclePlayMode -> current
        PlayerIntent.TogglePlay -> current
        PlayerIntent.Next -> current
        PlayerIntent.Previous -> current
    }
}
