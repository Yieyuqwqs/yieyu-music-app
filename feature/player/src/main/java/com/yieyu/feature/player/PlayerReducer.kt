package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

/** 纯函数：不碰播放器、不碰网络 */
internal object PlayerReducer : Reducer<PlayerUiState, PlayerIntent> {

    override fun reduce(current: PlayerUiState, intent: PlayerIntent): PlayerUiState = when (intent) {
        is PlayerIntent.PlaybackUpdated -> {
            val songChanged = current.song?.let { "${it.source.name}|${it.id}" } !=
                intent.playback.currentSong?.let { "${it.source.name}|${it.id}" } ||
                current.song == null && intent.playback.currentSong != null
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
                lyricFailed = if (songChanged) false else current.lyricFailed,
                gain = intent.playback.gain,
                // 拖进度期间切歌：旧歌的 seek 状态作废，松手不能把新歌 seek 到旧位置
                isSeeking = if (songChanged) false else current.isSeeking,
                seekProgressMs = if (current.isSeeking && !songChanged) {
                    current.seekProgressMs
                } else {
                    intent.playback.positionMs
                },
                isFavorite = if (songChanged) false else current.isFavorite,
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
                // 手动切到别的歌后倒放关系作废（倒放版被切走，原曲映射无意义）；
                // 切入倒放版本身时 reverseOriginal 由 ReverseEntered 先行设置，
                // 当前歌是倒放版（标题后缀）则保留
                reverseOriginal = if (songChanged &&
                    intent.playback.currentSong?.title?.endsWith("（倒放）") != true
                ) {
                    null
                } else {
                    current.reverseOriginal
                },
            )
        }

        is PlayerIntent.LyricLoaded ->
            if (intent.songKey == current.song?.let { "${it.source.name}|${it.id}" }) {
                current.copy(lyric = intent.lyric, lyricFailed = false)
            } else {
                current
            }

        is PlayerIntent.LyricFailed ->
            if (intent.songKey == current.song?.let { "${it.source.name}|${it.id}" }) {
                current.copy(lyricFailed = true)
            } else {
                current
            }

        PlayerIntent.RetryLyric -> current.copy(lyricFailed = false)
        PlayerIntent.Retry -> current.copy(error = null, isBuffering = true)

        is PlayerIntent.SeekPreview -> current.copy(
            isSeeking = true,
            seekProgressMs = intent.positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(0L)),
        )

        is PlayerIntent.SeekCommit -> {
            val target = intent.positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(0L))
            current.copy(isSeeking = false, positionMs = target, seekProgressMs = target)
        }

        is PlayerIntent.QualityChanged -> current.copy(
            quality = intent.quality,
            // 乐观亮起切换指示，不等播放器回派；同档位/无歌不亮
            isQualitySwitching = intent.quality != current.quality && current.song != null,
            actualQuality = if (intent.quality != current.quality) null else current.actualQuality,
        )

        is PlayerIntent.GainChanged -> current.copy(
            gain = if (intent.gain.isFinite()) intent.gain.coerceIn(0.1f, 4f) else 1f,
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
            reverbWet = if (intent.wet.isFinite()) intent.wet.coerceIn(0f, 1f) else current.reverbWet,
            // 选内置房间 = 切回内置 IR 来源（合成/导入让位）
            irSourceKind = 0,
            irLabel = null,
        )

        is PlayerIntent.ReverbWetChanged -> current.copy(
            reverbWet = if (intent.wet.isFinite()) {
                intent.wet.coerceIn(0f, 1f)
            } else {
                current.reverbWet
            },
        )

        is PlayerIntent.ReverbDryChanged -> current.copy(
            reverbDry = if (intent.dry.isFinite()) intent.dry.coerceIn(0f, 2f) else current.reverbDry,
        )

        is PlayerIntent.SurroundChanged -> current.copy(
            surroundMode = intent.mode,
            surroundAmount = if (intent.amount.isFinite()) {
                intent.amount.coerceIn(0f, 1f)
            } else {
                current.surroundAmount
            },
            surroundSpeed = if (intent.speedHz.isFinite()) {
                intent.speedHz.coerceAtLeast(0f)
            } else {
                current.surroundSpeed
            },
        )


        is PlayerIntent.EqGainChanged -> {
            // 数组要复制：直接改原数组不会产生新对象，Compose 不会重组
            val next = current.eqGains.copyOf()
            if (intent.index in next.indices) {
                next[intent.index] = if (intent.db.isFinite()) intent.db else 0f
            }
            // 手动改过就不再是预设/自定义曲线原样，高亮必须失效
            current.copy(
                eqGains = next,
                eqEnabled = true,
                eqPreset = EqPreset.OFF,
                eqCustomName = null,
            )
        }

        is PlayerIntent.EqGainsChanged -> {
            // 整条曲线替换：段数不对就整条拒绝（少一段后面全错位，不能猜）
            if (intent.gains.size != EQ_BAND_HZ.size) {
                current
            } else {
                current.copy(
                    eqGains = FloatArray(EQ_BAND_HZ.size) { i ->
                        val db = intent.gains[i]
                        if (db.isFinite()) db.coerceIn(-12f, 12f) else 0f
                    },
                    eqEnabled = true,
                    eqPreset = EqPreset.OFF,
                    eqCustomName = null,
                )
            }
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
            vinylAmount = if (intent.amount.isFinite()) intent.amount.coerceIn(0f, 1f) else current.vinylAmount,
            // 拖含量不擅自打开开关
        )

        is PlayerIntent.FavoriteLoaded ->
            if (intent.songKey == current.song?.let { "${it.source.name}|${it.id}" }) {
                current.copy(isFavorite = intent.isFavorite)
            } else {
                current
            }

        is PlayerIntent.ToggleFavorite ->
            // 只乐观翻转当前曲的收藏态；点的是已切走的旧歌快照时不污染新歌 UI
            if (intent.song != null &&
                intent.song.let { "${it.source.name}|${it.id}" } ==
                current.song?.let { "${it.source.name}|${it.id}" }
            ) {
                current.copy(isFavorite = !current.isFavorite)
            } else {
                current
            }

        // 乐观推进：连点两次前进两档
        PlayerIntent.CyclePlayMode -> current.copy(playMode = current.playMode.next())
        PlayerIntent.TogglePlay -> current
        PlayerIntent.Next -> current
        PlayerIntent.Previous -> current

        // 播放功能：乐观更新，播放器状态回流再对齐
        is PlayerIntent.SpeedChanged -> current.copy(
            speed = if (intent.speed.isFinite()) intent.speed.coerceIn(0.5f, 2f) else 1f,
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
            multibandExciter = if (intent.exciter.isFinite()) {
                intent.exciter.coerceIn(0f, 1f)
            } else {
                current.multibandExciter
            },
        )
        is PlayerIntent.ExpanderChanged -> current.copy(
            expanderEnabled = intent.enabled,
            expanderMode = intent.mode.coerceIn(0, 1),
            expanderThresholdDb = if (intent.thresholdDb.isFinite()) {
                intent.thresholdDb.coerceIn(-60f, 0f)
            } else {
                current.expanderThresholdDb
            },
            expanderRatio = if (intent.ratio.isFinite()) {
                intent.ratio.coerceIn(1f, 10f)
            } else {
                current.expanderRatio
            },
            expanderAttackMs = if (intent.attackMs.isFinite()) {
                intent.attackMs.coerceIn(0.1f, 100f)
            } else {
                current.expanderAttackMs
            },
            expanderReleaseMs = if (intent.releaseMs.isFinite()) {
                intent.releaseMs.coerceIn(10f, 1000f)
            } else {
                current.expanderReleaseMs
            },
        )
        is PlayerIntent.CrossfadeChanged -> current.copy(
            crossfadeMs = intent.ms.coerceIn(0, 12_000),
        )
        is PlayerIntent.GaplessToggled -> current.copy(gaplessEnabled = intent.enabled)
        is PlayerIntent.LoudnessChanged -> current.copy(
            loudnessEnabled = intent.enabled,
            loudnessTargetDb = if (intent.targetDb.isFinite()) {
                intent.targetDb.coerceIn(-20f, -12f)
            } else {
                current.loudnessTargetDb
            },
            loudnessGainDb = if (intent.enabled) current.loudnessGainDb else null,
        )
        is PlayerIntent.VocalChanged -> current.copy(
            vocalMode = intent.mode.coerceIn(0, 2),
            vocalStrength = if (intent.strength.isFinite()) {
                intent.strength.coerceIn(0f, 1f)
            } else {
                current.vocalStrength
            },
        )
        is PlayerIntent.HeadphoneEqChanged -> current.copy(
            headphoneEqEnabled = intent.enabled,
            headphoneProfile = intent.profile.coerceAtLeast(0),
            headphoneStrength = if (intent.strength.isFinite()) {
                intent.strength.coerceIn(0f, 1f)
            } else {
                current.headphoneStrength
            },
        )
        is PlayerIntent.CrossfeedChanged -> current.copy(
            crossfeedStrength = if (intent.strength.isFinite()) {
                intent.strength.coerceIn(0f, 1f)
            } else {
                current.crossfeedStrength
            },
        )
        is PlayerIntent.Orbit8dChanged -> current.copy(
            orbit8dEnabled = intent.enabled,
            orbit8dSpeedHz = if (intent.speedHz.isFinite()) {
                intent.speedHz.coerceIn(0.02f, 0.5f)
            } else {
                current.orbit8dSpeedHz
            },
            orbit8dStrength = if (intent.strength.isFinite()) {
                intent.strength.coerceIn(0f, 1f)
            } else {
                current.orbit8dStrength
            },
        )
        is PlayerIntent.RestoreChanged -> current.copy(
            declipEnabled = intent.declipEnabled,
            declipStrength = if (intent.declipStrength.isFinite()) {
                intent.declipStrength.coerceIn(0f, 1f)
            } else {
                current.declipStrength
            },
            denoiseEnabled = intent.denoiseEnabled,
            denoiseStrength = if (intent.denoiseStrength.isFinite()) {
                intent.denoiseStrength.coerceIn(0f, 1f)
            } else {
                current.denoiseStrength
            },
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
            podcastBookmarks = if (intent.enabled) current.podcastBookmarks else emptyList(),
            podcastChapters = if (intent.enabled) current.podcastChapters else emptyList(),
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
    val value = values.getOrNull(i) ?: fallback
    if (value.isFinite()) value.coerceIn(min, max) else fallback
}
