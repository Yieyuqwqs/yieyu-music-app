package com.yieyu.feature.player

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.mvi.Reducer

/** 纯函数：不碰播放器、不碰网络 */
internal object PlayerReducer : Reducer<PlayerUiState, PlayerIntent> {

    override fun reduce(current: PlayerUiState, intent: PlayerIntent): PlayerUiState = when (intent) {
        is PlayerIntent.PlaybackUpdated -> {
            val newSongKey = intent.playback.currentSong
                ?.let { "${it.source.name}|${it.id}" }
            val songChanged = current.song?.let { "${it.source.name}|${it.id}" } !=
                newSongKey ||
                current.song == null && intent.playback.currentSong != null
            val pending = current.pendingLyric
            current.copy(
                song = intent.playback.currentSong,
                isPlaying = intent.playback.isPlaying,
                playWhenReady = intent.playback.playWhenReady,
                isBuffering = intent.playback.isBuffering,
                hasNext = intent.playback.hasNext,
                hasPrevious = intent.playback.hasPrevious,
                positionMs = intent.playback.positionMs,
                durationMs = intent.playback.durationMs,
                error = intent.playback.error,
                playMode = intent.playback.playMode,
                quality = intent.playback.quality,
                actualQuality = intent.playback.actualQuality,
                actualSource = intent.playback.actualSource,
                sourceSwitchNote = intent.playback.sourceSwitchNote,
                isQualitySwitching = intent.playback.isQualitySwitching,
                dataSaverActive = intent.playback.dataSaverActive,
                dataSaverQuality = intent.playback.dataSaverQuality,
                // 切歌先清旧歌词不串歌；早到暂存正好是新歌的就直接启用
                lyric = when {
                    newSongKey != null && pending?.songKey == newSongKey ->
                        pending.lyric
                    songChanged -> Lyric.EMPTY
                    else -> current.lyric
                },
                lyricFailed = current.lyricFailed && !songChanged,
                // 暂存只等它那首歌：切到别处即作废，不留过期歌词
                pendingLyric = pending.takeUnless { songChanged },
                gain = intent.playback.gain,
                isFavorite = current.isFavorite && !songChanged,
                speed = intent.playback.speed,
                pitchSemitones = intent.playback.pitchSemitones,
                hqStretch = intent.playback.hqStretch,
                crossfadeMs = intent.playback.crossfadeMs,
                gaplessEnabled = intent.playback.gaplessEnabled,
                loudnessEnabled = intent.playback.loudnessEnabled,
                loudnessTargetDb = intent.playback.loudnessTargetDb,
                loudnessGainDb = intent.playback.loudnessGainDb,
                vocalMode = intent.playback.vocalMode,
                vocalStrength = intent.playback.vocalStrength,
                multibandEnabled = intent.playback.multibandEnabled,
                multibandPreset = intent.playback.multibandPreset,
                multibandGainDb = intent.playback.multibandGainDb,
                multibandThresholdDb = intent.playback.multibandThresholdDb,
                multibandRatio = intent.playback.multibandRatio,
                multibandExciter = intent.playback.multibandExciter,
                headphoneEqEnabled = intent.playback.headphoneEqEnabled,
                headphoneProfile = intent.playback.headphoneProfile,
                headphoneStrength = intent.playback.headphoneStrength,
                crossfeedStrength = intent.playback.crossfeedStrength,
                orbit8dEnabled = intent.playback.orbit8dEnabled,
                orbit8dSpeedHz = intent.playback.orbit8dSpeedHz,
                orbit8dStrength = intent.playback.orbit8dStrength,
                declipEnabled = intent.playback.declipEnabled,
                declipStrength = intent.playback.declipStrength,
                denoiseEnabled = intent.playback.denoiseEnabled,
                denoiseStrength = intent.playback.denoiseStrength,
                loudnessMeasuredLufs = intent.playback.loudnessMeasuredLufs,
                truePeakDbtp = intent.playback.truePeakDbtp,
                losslessSummary = intent.playback.losslessSummary,
                audioFeatures = intent.playback.audioFeatures,
                tempoSummary = intent.playback.tempoSummary,
                keySummary = intent.playback.keySummary,
                chordLabel = intent.playback.chordLabel,
                chordSummary = intent.playback.chordSummary,
                silenceTrimEnabled = intent.playback.silenceTrimEnabled,
                sleepRemainingMs = intent.playback.sleepRemainingMs,
                sleepAfterCurrent = intent.playback.sleepAfterCurrent,
                abLoopA = intent.playback.abLoopA,
                abLoopB = intent.playback.abLoopB,
                hrtfPendingRestore = intent.playback.hrtfPendingRestore,
                channelBalance = intent.playback.channelBalance,
                monoMode = intent.playback.monoMode,
                podcastMode = intent.playback.podcastMode,
                podcastSkipSilence = intent.playback.podcastSkipSilence,
                podcastBookmarks = intent.playback.podcastBookmarks,
                podcastChapters = intent.playback.podcastChapters,
                // 手动切到别的歌后倒放关系作废（倒放版被切走，原曲映射无意义）；切入倒放版本身时
                // reverseOriginal 由 ReverseEntered 先行设置，当前歌是倒放版（标题后缀）则保留
                reverseOriginal = current.reverseOriginal.takeUnless {
                    songChanged &&
                        intent.playback.currentSong?.title?.endsWith("（倒放）") != true
                },
            )
        }

        is PlayerIntent.LyricLoaded -> when {
            intent.songKey != null && intent.songKey == current.songKey() ->
                current.copy(
                    lyric = intent.lyric,
                    lyricFailed = false,
                    pendingLyric = current.pendingLyric
                        ?.takeUnless { it.songKey == intent.songKey },
                )
            // 早到（切歌状态还没跟上）先暂存，等 PlaybackUpdated 切到它再启用，不丢
            intent.songKey != null -> current.copy(
                pendingLyric = PendingLyric(intent.songKey, intent.lyric),
            )
            else -> current
        }

        is PlayerIntent.LyricFailed ->
            current.takeIf { intent.songKey == it.songKey() }
                ?.let { it.copy(lyricFailed = true) } ?: current

        PlayerIntent.RetryLyric -> current.copy(lyricFailed = false)
        PlayerIntent.Retry -> current.copy(error = null, isBuffering = true)

        is PlayerIntent.SeekCommit -> current.copy(
            positionMs = intent.positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(0L)),
        )

        is PlayerIntent.QualityChanged -> current.copy(
            quality = intent.quality,
            // 乐观亮起切换指示，不等播放器回派；同档位/无歌不亮
            isQualitySwitching = intent.quality != current.quality && current.song != null,
            actualQuality = current.actualQuality.takeUnless { intent.quality != current.quality },
        )

        is PlayerIntent.GainChanged -> current.copy(
            gain = intent.gain.finiteCoerced(0.1f, 4f, 1f),
        )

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
            current.customEqPresets.firstOrNull { it.name == intent.name }
                ?.let { curve ->
                    current.copy(
                        eqGains = curve.gainsDb.toFloatArray(),
                        eqEnabled = true,
                        eqCustomName = curve.name,
                    )
                } ?: current
        }

        is PlayerIntent.EqCustomRequestDelete -> current.copy(eqDeleteCandidate = intent.name)

        is PlayerIntent.EqCustomDeleted -> current.copy(
            eqDeleteCandidate = null,
            customEqPresets = current.customEqPresets.filterNot { it.name == intent.name },
            // 删掉的正好是当前曲线：声音不跟着变（用户没要求改声音），只取消高亮
            eqCustomName = current.eqCustomName.takeUnless { it == intent.name },
        )

        PlayerIntent.ToggleEqSaveDialog -> current.copy(eqSaveDialogOpen = !current.eqSaveDialogOpen)

        is PlayerIntent.EqEnabledChanged -> current.copy(eqEnabled = intent.enabled)

        is PlayerIntent.ReverbChanged -> current.copy(
            reverbPreset = intent.preset,
            reverbWet = intent.wet.finiteCoerced(0f, 1f, current.reverbWet),
            // 选内置房间 = 切回内置 IR 来源（合成/导入让位）
            irSourceKind = 0,
            irLabel = null,
        )

        is PlayerIntent.ReverbWetChanged -> current.copy(
            reverbWet = intent.wet.finiteCoerced(0f, 1f, current.reverbWet),
        )

        is PlayerIntent.ReverbDryChanged -> current.copy(
            reverbDry = intent.dry.finiteCoerced(0f, 2f, current.reverbDry),
        )

        is PlayerIntent.SurroundChanged -> current.copy(
            surroundMode = intent.mode,
            surroundAmount = intent.amount.finiteCoerced(0f, 1f, current.surroundAmount),
            surroundSpeed = intent.speedHz.finiteCoerced(0f, Float.MAX_VALUE, current.surroundSpeed),
        )

        is PlayerIntent.EqGainsChanged -> {
            // 整条曲线替换：段数不对就整条拒绝（少一段后面全错位，不能猜）
            intent.gains.takeIf { it.size == EQ_BAND_HZ.size }
                ?.let { gains ->
                    current.copy(
                        eqGains = FloatArray(EQ_BAND_HZ.size) { i ->
                            gains[i].finiteCoerced(-12f, 12f, 0f)
                        },
                        eqEnabled = true,
                        eqPreset = EqPreset.OFF,
                        eqCustomName = null,
                    )
                } ?: current
        }

        PlayerIntent.ResetEqGains -> current.copy(
            eqGains = FloatArray(EQ_BAND_HZ.size),
            eqEnabled = false,
            eqPreset = EqPreset.OFF,
            eqCustomName = null,
        )

        PlayerIntent.ToggleEqEditor -> current.copy(showEqEditor = !current.showEqEditor)

        is PlayerIntent.HiresChanged -> current.copy(hiresTarget = intent.targetRate)
        // enabled 由 VM 拿到 setHrtf 返回值后 reduce，reducer 不假装生效
        is PlayerIntent.HrtfToggled -> current
        is PlayerIntent.VinylToggled -> current.copy(vinylEnabled = intent.enabled)


        is PlayerIntent.VinylAmountChanged -> current.copy(
            vinylAmount = intent.amount.finiteCoerced(0f, 1f, current.vinylAmount),
            // 拖含量不擅自打开开关
        )

        is PlayerIntent.FavoriteLoaded ->
            current.takeIf { intent.songKey == it.songKey() }
                ?.let { it.copy(isFavorite = intent.isFavorite) } ?: current

        is PlayerIntent.ToggleFavorite ->
            // 只乐观翻转当前曲的收藏态；点的是已切走的旧歌快照时不污染新歌 UI
            current.takeIf {
                intent.song?.let { song -> "${song.source.name}|${song.id}" }?.equals(it.songKey()) == true
            }?.copy(isFavorite = !current.isFavorite) ?: current

        // 乐观推进：连点两次前进两档
        PlayerIntent.CyclePlayMode -> current.copy(playMode = current.playMode.next())
        PlayerIntent.TogglePlay -> current
        PlayerIntent.Next -> current
        PlayerIntent.Previous -> current

        // 播放功能：乐观更新，播放器状态回流再对齐
        is PlayerIntent.SpeedChanged -> current.copy(
            speed = intent.speed.finiteCoerced(0.5f, 2f, 1f),
        )
        is PlayerIntent.PitchChanged -> current.copy(
            pitchSemitones = intent.semitones.coerceIn(-6, 6),
        )
        is PlayerIntent.HqStretchToggled -> current.copy(
            hqStretch = intent.enabled,
        )
        is PlayerIntent.MultibandChanged -> current.copy(
            multibandEnabled = intent.enabled,
            multibandPreset = intent.preset.coerceIn(0, 4),
            multibandGainDb = sanitizeBandList(intent.gainDb, 0f, -12f, 12f),
            multibandThresholdDb = sanitizeBandList(
                intent.thresholdDb, 0f, -48f, 0f,
            ),
            multibandRatio = sanitizeBandList(intent.ratio, 1f, 1f, 20f),
            multibandExciter = intent.exciter.finiteCoerced(0f, 1f, current.multibandExciter),
        )
        is PlayerIntent.ExpanderChanged -> current.copy(
            expanderEnabled = intent.enabled,
            expanderMode = intent.mode.coerceIn(0, 1),
            expanderThresholdDb = intent.thresholdDb.finiteCoerced(-60f, 0f, current.expanderThresholdDb),
            expanderRatio = intent.ratio.finiteCoerced(1f, 10f, current.expanderRatio),
            expanderAttackMs = intent.attackMs.finiteCoerced(0.1f, 100f, current.expanderAttackMs),
            expanderReleaseMs = intent.releaseMs.finiteCoerced(10f, 1000f, current.expanderReleaseMs),
        )
        is PlayerIntent.AirChanged -> current.copy(
            airEnabled = intent.enabled,
            airAmount = intent.amount.finiteCoerced(0f, 1f, current.airAmount),
        )
        is PlayerIntent.CrossfadeChanged -> current.copy(
            crossfadeMs = intent.ms.coerceIn(0, 12_000),
        )
        is PlayerIntent.GaplessToggled -> current.copy(gaplessEnabled = intent.enabled)
        is PlayerIntent.LoudnessChanged -> current.copy(
            loudnessEnabled = intent.enabled,
            loudnessTargetDb = intent.targetDb.finiteCoerced(-20f, -12f, current.loudnessTargetDb),
            loudnessGainDb = current.loudnessGainDb.takeIf { intent.enabled },
        )
        is PlayerIntent.VocalChanged -> current.copy(
            vocalMode = intent.mode.coerceIn(0, 2),
            vocalStrength = intent.strength.finiteCoerced(0f, 1f, current.vocalStrength),
        )
        is PlayerIntent.HeadphoneEqChanged -> current.copy(
            headphoneEqEnabled = intent.enabled,
            headphoneProfile = intent.profile.coerceAtLeast(0),
            headphoneStrength = intent.strength.finiteCoerced(0f, 1f, current.headphoneStrength),
        )
        is PlayerIntent.CrossfeedChanged -> current.copy(
            crossfeedStrength = intent.strength.finiteCoerced(0f, 1f, current.crossfeedStrength),
        )
        is PlayerIntent.Orbit8dChanged -> current.copy(
            orbit8dEnabled = intent.enabled,
            orbit8dSpeedHz = intent.speedHz.finiteCoerced(0.02f, 0.5f, current.orbit8dSpeedHz),
            orbit8dStrength = intent.strength.finiteCoerced(0f, 1f, current.orbit8dStrength),
        )
        is PlayerIntent.RestoreChanged -> current.copy(
            declipEnabled = intent.declipEnabled,
            declipStrength = intent.declipStrength.finiteCoerced(0f, 1f, current.declipStrength),
            denoiseEnabled = intent.denoiseEnabled,
            denoiseStrength = intent.denoiseStrength.finiteCoerced(0f, 1f, current.denoiseStrength),
        )
        is PlayerIntent.SilenceTrimToggled ->
            current.copy(silenceTrimEnabled = intent.enabled)
        is PlayerIntent.SleepTimerSet -> current.copy(
            sleepAfterCurrent = intent.stopAfterCurrent,
            sleepRemainingMs = intent.minutes?.takeIf { it > 0 }?.times(60_000L),
        )
        PlayerIntent.SleepTimerCancelled -> current.copy(
            sleepAfterCurrent = false,
            sleepRemainingMs = null,
        )
        // A/B 点以播放器回流为准（reducer 不知道当前进度）
        PlayerIntent.AbLoopSetA -> current
        PlayerIntent.AbLoopSetB -> current
        PlayerIntent.AbLoopCleared -> current.copy(abLoopA = null, abLoopB = null)
        is PlayerIntent.PlaylistsLoaded -> current.copy(playlists = intent.playlists)
        // 加入歌单/下载是副作用，结果走 Toast effect；歌单列表变化由快照回流
        is PlayerIntent.AddToPlaylist -> current
        is PlayerIntent.CreatePlaylistAndAdd -> current
        is PlayerIntent.DownloadCurrent -> current
        // 换源播放是副作用，结果由 PlaybackUpdated 回流
        is PlayerIntent.PlayCrossSource -> current
        is PlayerIntent.ChannelBalanceChanged -> current.copy(
            channelBalance = com.yieyu.core.domain.model.ChannelBalanceLogic
                .clampBalance(intent.balance),
            monoMode = intent.monoMode,
        )
        is PlayerIntent.PodcastModeChanged -> current.copy(
            podcastMode = intent.enabled,
            podcastSkipSilence = intent.skipSilence,
            // 关播客立刻清书签/章节展示，不等播放器回流
            podcastBookmarks = current.podcastBookmarks.takeIf { intent.enabled }.orEmpty(),
            podcastChapters = current.podcastChapters.takeIf { intent.enabled }.orEmpty(),
        )
        // 书签/章节增删跳都是副作用，结果由 PlaybackUpdated 回流
        PlayerIntent.PodcastBookmarkAdd -> current
        is PlayerIntent.PodcastBookmarkRemove -> current
        is PlayerIntent.PodcastBookmarkJump -> current
        is PlayerIntent.PodcastChapterAdd -> current
        is PlayerIntent.PodcastChapterRemove -> current
        is PlayerIntent.PodcastChapterJump -> current
        PlayerIntent.PodcastChapterPrevious -> current
        PlayerIntent.PodcastChapterNext -> current
        PlayerIntent.ReverseToggle -> current
        is PlayerIntent.ReverseRenderProgress -> current.copy(
            reverseRendering = intent.progress,
        )
        is PlayerIntent.ReverseEntered -> current.copy(
            reverseOriginal = intent.original,
            reverseRendering = null,
        )
        PlayerIntent.ReverseExited -> current.copy(
            reverseOriginal = null,
            reverseRendering = null,
        )
    }
}

/** 四段参数表钳制：恒 4 个，非有限回退 [fallback]，有限钳到 [min, max] */
private fun sanitizeBandList(
    values: List<Float>,
    fallback: Float,
    min: Float,
    max: Float,
): List<Float> = List(4) { i ->
    (values.getOrNull(i) ?: fallback).finiteCoerced(min, max, fallback)
}

/** 有限值钳制：非有限（NaN/±Inf）回退 [fallback]，有限钳到 [min, max] */
private fun Float.finiteCoerced(min: Float, max: Float, fallback: Float): Float =
    takeIf { it.isFinite() }?.coerceIn(min, max) ?: fallback

private fun PlayerUiState.songKey(): String? =
    song?.let { "${it.source.name}|${it.id}" }
