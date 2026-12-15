package com.yieyu.feature.player

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.EqPresetStore
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.domain.util.LyricMessages
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.NowPlayingLyricStore
import com.yieyu.core.player.ReverbIr
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val lyricStore: NowPlayingLyricStore,
    private val favorites: FavoriteRepository,
    private val eqPresetStore: EqPresetStore,
    private val audioEffectSettings: AudioEffectSettings,
    private val themeSettingsRepository: ThemeSettingsRepository,
    private val library: LibraryRepository,
    private val downloads: DownloadRepository,
    private val musicRepository: com.yieyu.core.domain.repository.MusicRepository,
) : MviViewModel<PlayerUiState, PlayerIntent, PlayerEffect>(PlayerUiState()) {

    /** 「更多 > 歌曲 > 换源」展开时找其他平台同曲候选；全平台搜索失败抛给面板如实呈现 */
    suspend fun loadCrossSource(
        song: Song,
    ): List<com.yieyu.core.domain.util.CrossSourceCandidate> {
        val finder = com.yieyu.core.domain.usecase.CrossSourceFinder { platform, keyword ->
            musicRepository.search(keyword, page = 1, pageSize = 20, platform = platform)
        }
        val result = finder.find(song)
        return result.takeUnless {
            it.candidates.isEmpty() && it.failedPlatforms.isNotEmpty() &&
                it.failedPlatforms.size == it.searchedPlatforms.size
        }?.candidates ?: throw IllegalStateException(
            "其他平台搜索都失败了（${result.failedPlatforms.joinToString("、") { it.label }}），检查网络后再试",
        )
    }


    override val reducer: Reducer<PlayerUiState, PlayerIntent> = PlayerReducer

    /** EQ 绘制的整条曲线同步下发引擎（reduce 之后、process 之前）：走 process 协程排队的话，
     * 手指划过去声音慢半拍；这里同帧生效才跟手。 */
    override fun onDispatch(intent: PlayerIntent, before: PlayerUiState, after: PlayerUiState) {
        (intent as? PlayerIntent.EqGainsChanged)
            ?.takeIf { it.gains.size == EQ_BAND_HZ.size }
            ?.let {
                player.setEq(
                    true,
                    after.eqGains,
                    presetName = null,
                    customName = null,
                    persist = it.commit,
                )
            }
    }

    override fun shouldProcess(
        intent: PlayerIntent,
        before: PlayerUiState,
        after: PlayerUiState,
    ): Boolean = intent !is PlayerIntent.EqGainsChanged

    /** 频谱单独走一条 flow（约 20fps）。以前它被塞进 [PlayerUiState]，
     * 导致整个播放页（400+ 行）每秒重组 20 次；现在只有 [SpectrumBars] 订阅它。 */
    val spectrum: kotlinx.coroutines.flow.StateFlow<FloatArray> = player.spectrum

    /** 节拍脉冲 0..1（与频谱同节拍）：只有频谱叶子收集，驱动脉冲缩放 */
    val beatPulse: kotlinx.coroutines.flow.StateFlow<Float> = player.beatPulse

    /** 逐 tick 进度独立流：只有进度条/歌词叶子收集。以前 positionMs 塞在 PlaybackState 里，
     * 整页跟着 tick 重组。 */
    val positionMs: kotlinx.coroutines.flow.StateFlow<Long> = player.positionMs

    /** 波形独立流（1Hz）：只有进度条叶子收集 */
    val waveform: kotlinx.coroutines.flow.StateFlow<com.yieyu.core.player.WaveformState> =
        player.waveform

    /** 外观偏好（封面形态/频谱样式）：与设置页同一份，任一处改两边同步 */
    val themeSettings: kotlinx.coroutines.flow.StateFlow<ThemeSettings> =
        themeSettingsRepository.settings

    /** 播放页内切换封面形态：直接落盘到主题偏好（设置页 segmented 同步） */
    fun setCoverStyle(style: CoverStyle) {
        themeSettingsRepository.update { it.copy(coverStyle = style) }
    }

    /** 播放页更多>显示里切频谱样式：与设置页同一份偏好 */
    fun setSpectrumStyle(style: SpectrumStyle) {
        themeSettingsRepository.update { it.copy(spectrumStyle = style) }
    }

    /** 播放页更多>显示里开关歌词动画：与设置页同一份偏好 */
    fun setLyricAnimationEnabled(enabled: Boolean) {
        themeSettingsRepository.update { it.copy(lyricAnimationEnabled = enabled) }
    }

    /** EQ 预设文件导入：逐条存进自存曲线（同名覆盖，与手存同规则），
     * 返回实际存下的条数。存储是 SharedPreferences 同步写，条数上限已在解析层卡住，这里同步完成好让界面如实报数。 */
    fun importEqCurves(curves: List<EqCurve>): Int {
        val saved = curves.count { curve ->
            runCatching { eqPresetStore.save(curve) }.getOrDefault(false)
        }
        saved.takeIf { it > 0 }?.let {
            eqLoadGen++
            runCatching { eqPresetStore.all() }.getOrNull()?.let { loaded ->
                dispatch(PlayerIntent.EqCustomLoaded(loaded))
            }
        }
        return saved
    }

    /** 已提示过歌词失败的歌曲键：同一首失败只 Toast 一次 */
    private var lyricFailedToastKey: String? = null

    /** 已查询过收藏状态的歌曲键 */
    private var favoriteSongKey: String? = null

    /** 混响上一个房间：reducer 已把新 preset 写进状态，process 里比状态恒为"没换" */
    private var lastReverbPreset: Int =
        TuningStateStore.restoreInto(PlayerUiState(), audioEffectSettings.options()).reverbPreset

    /** EQ 上一份确定生效的状态，预设表拿不到时回滚到这里 */
    private var lastGoodEq: Triple<EqPreset, FloatArray, Boolean>? = null
    private var lastVocalMode: Int = -1

    /** 耳机校正上一次开关+型号：reducer 已写新状态，比状态恒为"没换"，故单独记 */
    private var lastHeadphoneKey: Pair<Boolean, Int>? = null
    private var lastMultibandKey: Pair<Boolean, Int>? = null
    private var lastExpanderKey: Pair<Boolean, Int>? = null

    /** 自定义曲线加载代次：init 的慢加载不能覆盖保存/删除后的新列表 */
    private var eqLoadGen = 0L

    /** 推子合并下发：每类一个 Job，拖动时只发最后一个值 */
    private val sliderJobs = mutableMapOf<String, Job>()

    private fun songKey(song: Song?): String? = song?.let { "${it.source.name}|${it.id}" }

    /** 开关/模式变了立刻下发（听感即时）；同键推子拖动合并 50ms 只发最后一个值 */
    private fun dispatchImmediateOrSlider(
        keyChanged: Boolean,
        sliderKey: String,
        action: () -> Unit,
    ) {
        keyChanged.takeIf { it }?.let { action() }
            ?: dispatchSlider(sliderKey, action)
    }

    private fun dispatchSlider(key: String, action: () -> Unit) {
        sliderJobs[key]?.cancel()
        sliderJobs[key] = viewModelScope.launch {
            delay(50)
            action()
        }
    }

    init {
        // 恢复调音状态：native 效果还在响（或冷启动已按偏好恢复），UI 不能回默认装作没开
        reduce { TuningStateStore.restoreInto(it, audioEffectSettings.options()) }
        viewModelScope.launch {
            player.state.collect { dispatch(PlayerIntent.PlaybackUpdated(it)) }
        }
        // 自建歌单回流：加入歌单面板读 state.playlists，不在 UI 层直连仓库
        viewModelScope.launch {
            library.snapshot.collect { dispatch(PlayerIntent.PlaylistsLoaded(it.playlists)) }
        }
        // 歌词由共享的 NowPlayingLyricStore 统一拉取（桌面歌词读同一份，
        // 不重复请求接口）；这里只把快照转成 intent 进状态
        viewModelScope.launch {
            lyricStore.snapshot.collect { snapshot ->
                when {
                    snapshot.failed -> {
                        dispatch(PlayerIntent.LyricFailed(snapshot.songKey))
                        (lyricFailedToastKey != snapshot.songKey).takeIf { it }?.let {
                            lyricFailedToastKey = snapshot.songKey
                            sendEffect(
                                PlayerEffect.ShowMessage(LyricMessages.LOAD_FAILED),
                            )
                        }
                    }
                    else -> {
                        lyricFailedToastKey =
                            lyricFailedToastKey.takeIf { it == snapshot.songKey }
                        dispatch(
                            PlayerIntent.LyricLoaded(snapshot.songKey, snapshot.lyric),
                        )
                    }
                }
            }
        }
        // 用户自存曲线：SharedPreferences 读取是同步的，但放到 IO 线程避免首帧卡顿
        val gen = eqLoadGen
        viewModelScope.launch {
            val curves = withContext(Dispatchers.IO) {
                runCatching { eqPresetStore.all() }.getOrNull()
            }
            // 读取失败不 dispatch 空列表（会把已有曲线全清掉）；期间有保存/删除也不覆盖
            curves?.takeIf { gen == eqLoadGen }?.let {
                dispatch(PlayerIntent.EqCustomLoaded(it))
            }
        }
    }

    override suspend fun process(intent: PlayerIntent) {
        when (intent) {
            PlayerIntent.TogglePlay -> player.toggle()
            PlayerIntent.Next -> player.next()
            PlayerIntent.Previous -> player.previous()
            is PlayerIntent.SeekCommit -> player.seekTo(intent.positionMs)
            is PlayerIntent.PlaybackUpdated -> {
                syncFavorite(intent.playback.currentSong)
            }
            is PlayerIntent.ToggleFavorite -> syncFavoriteToggle(intent.song)
            PlayerIntent.Retry -> player.retryCurrent()
            PlayerIntent.RetryLyric -> lyricStore.retry()
            PlayerIntent.CyclePlayMode -> player.setPlayMode(currentState().playMode)
            is PlayerIntent.QualityChanged -> player.setQuality(intent.quality)
            is PlayerIntent.GainChanged -> dispatchSlider("gain") { player.setGain(intent.gain) }
            is PlayerIntent.ReverbChanged -> {
                /* 换房间 vs 拖推子要分开处理：换房间：用这间房校准好的干湿量（老项目也是点了房间推子自己跳到位）拖推子：
                 * 用用户给的值两者都下发到播放器，区别只在"用谁的值"。 */
                val roomChanged = intent.preset != lastReverbPreset
                lastReverbPreset = intent.preset
                val room = roomChanged.takeIf { it }?.let { ReverbIr.room(intent.preset) }
                val wetGain = room?.wet ?: (intent.wet * 2.4f)
                val dry = room?.dry ?: currentState().reverbDry
                // IR 由播放器自己从 assets 读（core/player/ReverbIr）：界面只显示结果
                player.setReverb(intent.preset, (wetGain / 2.4f).coerceIn(0f, 1f))
                player.setReverbMix(dry, wetGain)
                // MviViewModel 的 _state 是私有的；改状态一律走 protected 的 reduce
                reduce {
                    it.copy(
                        reverbDry = dry,
                        reverbWet = (wetGain / 2.4f).coerceIn(0f, 1f),
                        reverbIrReady = player.reverbIrReady,
                    )
                }
            }
            is PlayerIntent.ReverbWetChanged ->
                dispatchSlider("reverbWet") { player.setReverbWet(intent.wet) }
            is PlayerIntent.ReverbDryChanged -> {
                val wet = currentState().reverbWet * 2.4f
                dispatchSlider("reverbDry") { player.setReverbMix(intent.dry, wet) }
            }
            is PlayerIntent.SurroundChanged ->
                dispatchSlider("surround") {
                    player.setSurround(intent.mode, intent.amount, intent.speedHz)
                }

            is PlayerIntent.EqPresetChanged -> {
                intent.preset.gainsOrNull()?.let { gains ->
                    player.setEq(
                        intent.preset.enabled,
                        gains,
                        presetName = intent.preset.name,
                        customName = null,
                    )
                    lastGoodEq = Triple(intent.preset, gains.copyOf(), intent.preset.enabled)
                } ?: run {
                    // so 表拿不到：如实提示并回滚选中态，不假装平坦曲线生效
                    sendEffect(PlayerEffect.ShowMessage("EQ 曲线表不可用，预设未生效"))
                    lastGoodEq?.let { (preset, oldGains, enabled) ->
                        reduce {
                            it.copy(
                                eqPreset = preset,
                                eqGains = oldGains.copyOf(),
                                eqEnabled = enabled,
                            )
                        }
                    } ?: reduce { it.copy(eqPreset = EqPreset.OFF, eqEnabled = false) }
                }
            }

            is PlayerIntent.EqCustomSaveRequested -> {
                // 存的是"当前这条曲线"，不是某个内置预设
                val curve = EqCurve(name = intent.name, gainsDb = currentState().eqGains.toList())
                val ok = withContext(Dispatchers.IO) {
                    runCatching { eqPresetStore.save(curve) }.getOrDefault(false)
                }
                ok.takeIf { it }?.let {
                    eqLoadGen++
                    withContext(Dispatchers.IO) {
                        runCatching { eqPresetStore.all() }.getOrNull()
                    }?.let { curves -> dispatch(PlayerIntent.EqCustomLoaded(curves)) }
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            "已存为「${com.yieyu.core.domain.model.EqCurves.sanitizeName(intent.name)}」",
                        ),
                    )
                } ?: sendEffect(
                    PlayerEffect.ShowMessage("存不下这条曲线：名字不能为空，且必须正好 31 段"),
                )
            }

            is PlayerIntent.EqCustomApplied -> {
                currentState().customEqPresets.firstOrNull { it.name == intent.name }
                    ?.let { curve ->
                        player.setEq(
                            true,
                            curve.gainsDb.toFloatArray(),
                            presetName = null,
                            customName = curve.name,
                        )
                    } ?: sendEffect(PlayerEffect.ShowMessage("这条曲线已经不存在了"))
            }

            is PlayerIntent.EqCustomDeleted -> {
                val removed = withContext(Dispatchers.IO) {
                    runCatching { eqPresetStore.delete(intent.name) }.getOrDefault(false)
                }
                eqLoadGen++
                // 无论成功失败都以存储为准重载：reducer 已乐观移除，失败时要恢复列表
                val curves = withContext(Dispatchers.IO) {
                    runCatching { eqPresetStore.all() }.getOrNull()
                }
                curves?.let { dispatch(PlayerIntent.EqCustomLoaded(it)) }
                removed.takeUnless { it }?.let {
                    sendEffect(PlayerEffect.ShowMessage("没找到这条曲线"))
                }
            }

            is PlayerIntent.EqEnabledChanged -> {
                val current = currentState()
                player.setEq(
                    intent.enabled,
                    current.eqGains,
                    presetName = current.eqPreset.name,
                    customName = current.eqCustomName,
                )
            }
            PlayerIntent.ResetEqGains ->
                player.setEq(false, FloatArray(31), presetName = EqPreset.OFF.name, customName = null)
            is PlayerIntent.HiresChanged -> {
                player.setHiresTarget(intent.targetRate)
                reduce { it.copy(hiresTarget = intent.targetRate) }
            }
            is PlayerIntent.HrtfToggled -> {

                // setHrtf 的返回值就是"这轮到底能不能用"。不可用时保持关闭并如实标记，
                // 界面据此显示"不可用（没链上 Steam Audio）"，绝不假装打开了。
                val ok = player.setHrtf(intent.enabled)
                reduce { state ->
                    state.copy(
                        hrtfEnabled = intent.enabled && ok,
                        // 关闭时 setHrtf(false) 的返回值不代表不可用
                        hrtfAvailable = intent.enabled.takeIf { it }
                            ?.let { ok } ?: state.hrtfAvailable,
                    )
                }
            }
            is PlayerIntent.VinylToggled -> player.setVinyl(

                enabled = intent.enabled,
                amount = currentState().vinylAmount,
                tube = true,
                noise = true,
                wow = true,
            )
            is PlayerIntent.VinylAmountChanged -> {
                val enabled = currentState().vinylEnabled
                dispatchSlider("vinyl") {
                    player.setVinyl(
                        enabled = enabled,
                        amount = intent.amount,
                        tube = true,
                        noise = true,
                        wow = true,
                    )
                }
            }
            is PlayerIntent.SpeedChanged ->
                dispatchSlider("speed") { player.setSpeed(intent.speed) }
            is PlayerIntent.PitchChanged -> player.setPitchSemitones(intent.semitones)
            is PlayerIntent.HqStretchToggled -> player.setHqStretch(intent.enabled)
            is PlayerIntent.MultibandChanged -> {
                // 开关/换预设立刻下发（听感即时）；推子拖动合并 50ms
                val key = intent.enabled to intent.preset
                val keyChanged = key != lastMultibandKey
                lastMultibandKey = key
                dispatchImmediateOrSlider(keyChanged, "multiband") {
                    player.setMultiband(
                        intent.enabled, intent.preset, intent.gainDb,
                        intent.thresholdDb, intent.ratio, intent.exciter,
                    )
                }
            }
            is PlayerIntent.ExpanderChanged -> {
                // 开关/换模式立刻下发（听感即时）；推子拖动合并 50ms
                val key = intent.enabled to intent.mode
                val keyChanged = key != lastExpanderKey
                lastExpanderKey = key
                dispatchImmediateOrSlider(keyChanged, "expander") {
                    player.setExpander(
                        intent.enabled, intent.mode, intent.thresholdDb,
                        intent.ratio, intent.attackMs, intent.releaseMs,
                    )
                }
            }
            is PlayerIntent.AirChanged ->
                dispatchSlider("air") { player.setAir(intent.enabled, intent.amount) }
            is PlayerIntent.CrossfadeChanged -> player.setCrossfadeMs(intent.ms)
            is PlayerIntent.GaplessToggled -> player.setGaplessEnabled(intent.enabled)
            is PlayerIntent.LoudnessChanged ->
                dispatchSlider("loudness") {
                    player.setLoudness(intent.enabled, intent.targetDb)
                }
            is PlayerIntent.VocalChanged -> {
                // 模式切换立刻下发（听感即时）；强度拖动合并 50ms
                val modeChanged = intent.mode != lastVocalMode
                lastVocalMode = intent.mode
                dispatchImmediateOrSlider(modeChanged, "vocal") {
                    player.setVocal(intent.mode, intent.strength)
                }
            }
            is PlayerIntent.HeadphoneEqChanged -> {
                // 开关/换型号立刻下发（听感即时）；强度拖动合并 50ms
                val key = intent.enabled to intent.profile
                val keyChanged = key != lastHeadphoneKey
                lastHeadphoneKey = key
                dispatchImmediateOrSlider(keyChanged, "headphone") {
                    player.setHeadphoneEq(intent.enabled, intent.profile, intent.strength)
                }
            }
            is PlayerIntent.CrossfeedChanged ->
                player.setCrossfeed(intent.strength)
            is PlayerIntent.Orbit8dChanged ->
                dispatchSlider("orbit8d") {
                    player.setOrbit8d(intent.enabled, intent.speedHz, intent.strength)
                }
            is PlayerIntent.RestoreChanged -> player.setRestore(
                intent.declipEnabled, intent.declipStrength,
                intent.denoiseEnabled, intent.denoiseStrength,
            )
            is PlayerIntent.SilenceTrimToggled ->
                player.setSilenceTrim(intent.enabled)
            is PlayerIntent.SleepTimerSet -> {
                player.setSleepTimer(intent.minutes, intent.stopAfterCurrent)
                sendEffect(
                    PlayerEffect.ShowMessage(
                        when {
                            intent.stopAfterCurrent -> "播完这首就停"
                            intent.minutes != null -> "定时关闭：${intent.minutes} 分钟后暂停"
                            else -> "定时已取消"
                        },
                    ),
                )
            }
            PlayerIntent.SleepTimerCancelled -> player.cancelSleepTimer()
            PlayerIntent.AbLoopSetA -> player.setAbLoopA()
            PlayerIntent.AbLoopSetB -> player.setAbLoopB()
            PlayerIntent.AbLoopCleared -> player.clearAbLoop()
            is PlayerIntent.AddToPlaylist -> {
                intent.song?.let { song ->
                    val name = library.playlist(intent.playlistId)?.name ?: "歌单"
                    val added = runCatching {
                        library.addToPlaylist(intent.playlistId, song)
                    }.getOrDefault(false)
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            listOf(
                                "「$name」里已经有这首歌了",
                                "已加入「$name」",
                            )[added.compareTo(false)],
                        ),
                    )
                }
            }
            is PlayerIntent.CreatePlaylistAndAdd -> {
                intent.song?.let { song ->
                    val created = runCatching { library.createPlaylist(intent.name) }
                        .getOrNull()
                    val added = created != null && runCatching {
                        library.addToPlaylist(created.id, song)
                    }.getOrDefault(false)
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            when {
                                created == null -> "歌单没建起来：名字不能为空，或歌单数量已达上限"
                                added -> "已新建「${created.name}」并加入"
                                else -> "已新建「${created.name}」，但这首歌没加进去"
                            },
                        ),
                    )
                }
            }
            is PlayerIntent.DownloadCurrent -> {
                intent.song?.let { song ->
                    val added = runCatching { downloads.enqueue(listOf(song)) }
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            when {
                                added.isFailure ->
                                    "加入下载队列失败：" +
                                        (added.exceptionOrNull()?.message ?: "未知错误")
                                added.getOrDefault(0) == 0 -> "这首已经在下载队列里了"
                                !downloads.hasTargetDir ->
                                    "已加入下载队列（" +
                                        DownloadRepository.MSG_NO_DOWNLOAD_DIR +
                                        "，去下载页选好目录后开始）"
                                else -> "已加入下载队列"
                            },
                        ),
                    )
                }
            }
            is PlayerIntent.ChannelBalanceChanged ->
                dispatchSlider("balance") {
                    player.setChannelBalance(intent.balance, intent.monoMode)
                }
            is PlayerIntent.PodcastModeChanged -> {
                player.setPodcastMode(intent.enabled, intent.skipSilence)
                intent.enabled.takeIf { it }?.let {
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            "播客模式开：跳过静音 + 本地/已下载进度记忆，" +
                                "倍速已切高质量（人声更清晰）",
                        ),
                    )
                }
            }
            PlayerIntent.PodcastBookmarkAdd -> {
                val added = player.addPodcastBookmark()
                sendEffect(
                    PlayerEffect.ShowMessage(
                        listOf(
                            "书签没加上：只有本地/已下载内容能加，" +
                                "或附近 1 秒内已有书签",
                            "书签已加",
                        )[added.compareTo(false)],
                    ),
                )
            }
            is PlayerIntent.PodcastBookmarkRemove ->
                player.removePodcastBookmark(intent.positionMs)
            is PlayerIntent.PodcastBookmarkJump -> player.seekTo(intent.positionMs)
            is PlayerIntent.PodcastChapterAdd -> {
                val added = player.addPodcastChapter(intent.title)
                sendEffect(
                    PlayerEffect.ShowMessage(
                        listOf(
                            "章节没加上：只有本地/已下载内容能加，" +
                                "或附近 1 秒内已有章节",
                            "章节已加",
                        )[added.compareTo(false)],
                    ),
                )
            }
            is PlayerIntent.PodcastChapterRemove ->
                player.removePodcastChapter(intent.startMs)
            is PlayerIntent.PodcastChapterJump -> player.seekToChapter(intent.startMs)
            PlayerIntent.PodcastChapterPrevious -> {
                val chapters = currentState().podcastChapters
                player.seekToChapter(
                    com.yieyu.core.domain.model.PodcastLogic
                        .previousChapterTargetMs(chapters, player.positionMs.value),
                )
            }
            PlayerIntent.PodcastChapterNext -> {
                val chapters = currentState().podcastChapters
                val target = com.yieyu.core.domain.model.PodcastLogic
                    .nextChapterTargetMs(chapters, player.positionMs.value)
                target?.let { player.seekToChapter(it) }
            }
            PlayerIntent.ReverseToggle -> toggleReverse()
            // 渲染进度/进出倒放是 VM 内部回流，无副作用
            is PlayerIntent.ReverseRenderProgress -> Unit
            is PlayerIntent.ReverseEntered -> Unit
            PlayerIntent.ReverseExited -> Unit
            is PlayerIntent.PlayCrossSource -> {
                player.replaceCurrent(intent.candidate.song)
                sendEffect(
                    PlayerEffect.ShowMessage(
                        "已换源：${intent.candidate.song.source.label} · ${intent.candidate.song.title}",
                    ),
                )
            }
            else -> Unit
        }
        // 只在调音类 intent 后存快照，播放 tick 不做无谓拷贝
        when (intent) {
            is PlayerIntent.PlaybackUpdated,
            is PlayerIntent.LyricLoaded,
            is PlayerIntent.LyricFailed,
            is PlayerIntent.PlaylistsLoaded -> Unit
            else -> TuningStateStore.save(currentState())
        }
    }

    /** 倒放开关。进入：本地文件直接渲染；在线流先找已下载文件（下载完成任务 + SAF 文档 Uri），找不到如实提示先下载。退出：
     * 按进度映射回原曲同一内容点。队列其余曲目不变，当前下标原地替换成倒放版/原曲。 */
    private suspend fun toggleReverse() {
        val state = currentState()
        val current = state.song ?: run {
            sendEffect(PlayerEffect.ShowMessage("先播一首歌再倒放"))
            return
        }
        val playback = player.state.value
        val queue = playback.queue.ifEmpty { listOf(current) }
        val index = playback.index.takeIf { it in queue.indices } ?: 0
        val durationMs = playback.durationMs.takeIf { it > 0L } ?: current.durationMs
        val positionMs = player.positionMs.value

        // 倒放状态机：已在倒放→退出；渲染中→忽略；倒放版文件→提示；否则进入渲染
        when {
            state.reverseOriginal != null -> {
                val original = state.reverseOriginal ?: return
                val targetQueue = queue.toMutableList().apply { this[index] = original }
                val targetPosition = com.yieyu.core.domain.util.ReversePlaybackLogic
                    .toOriginalPositionMs(positionMs, durationMs)
                dispatch(PlayerIntent.ReverseExited)
                player.playAtPosition(original, targetQueue, targetPosition)
                sendEffect(PlayerEffect.ShowMessage("已退出倒放，回到原曲同一位置"))
            }
            state.reverseRendering != null -> Unit
            com.yieyu.core.domain.util.ReversePlaybackLogic
                .isReversedTitle(current.title) -> sendEffect(
                PlayerEffect.ShowMessage(
                    "这首已经是倒放版文件了（原曲关系在重启后不保留），" +
                        "去本地列表播原曲即可",
                ),
            )
            else -> {
                // 找可渲染的本地源：本身是本地文件，或已下载完成的同一首
                val localSource = current.takeIf { it.isLocalFile() }
                    ?: withContext(Dispatchers.IO) { downloadedLocalVariant(current) }
                    ?: run {
                        sendEffect(
                            PlayerEffect.ShowMessage(
                                "在线流不能直接倒放：先下载这首歌（下载完成后会自动用" +
                                    "下载文件倒放），或选本地文件",
                            ),
                        )
                        return
                    }
                dispatch(PlayerIntent.ReverseRenderProgress(0f))
                try {
                    var lastReported = -1f
                    val reversed = player.renderReversed(localSource) { progress ->
                        // 节流：解码块很密，每 2% 才回流一次，免得状态流被刷爆
                        (progress >= 1f || progress - lastReported >= 0.02f)
                            .takeIf { it }?.let {
                                lastReported = progress
                                dispatch(PlayerIntent.ReverseRenderProgress(progress))
                            }
                    }
                    // 渲染期间用户切了歌：不劫持新歌的播放
                    (currentState().song?.let { songKey(it) } != songKey(current))
                        .takeIf { it }?.let {
                            dispatch(PlayerIntent.ReverseRenderProgress(null))
                            sendEffect(
                                PlayerEffect.ShowMessage(
                                    "倒放版已渲染好并缓存，切回这首歌再开倒放即可",
                                ),
                            )
                            return
                        }
                    val targetQueue = queue.toMutableList().apply { this[index] = reversed }
                    val targetPosition = com.yieyu.core.domain.util.ReversePlaybackLogic
                        .toReversedPositionMs(positionMs, durationMs)
                    dispatch(PlayerIntent.ReverseEntered(current))
                    player.playAtPosition(reversed, targetQueue, targetPosition)
                    sendEffect(
                        PlayerEffect.ShowMessage("倒放中：整首已翻转，进度条走的是倒放时间线"),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    dispatch(PlayerIntent.ReverseRenderProgress(null))
                    throw e
                } catch (e: Exception) {
                    dispatch(PlayerIntent.ReverseRenderProgress(null))
                    sendEffect(
                        PlayerEffect.ShowMessage(
                            e.message ?: "倒放渲染失败",
                        ),
                    )
                }
            }
        }
    }

    /** 已下载完成的同一首 → 本地 Song 变体（SAF 文档 Uri）；没有返回 null */
    private fun downloadedLocalVariant(song: Song): Song? {
        val task = downloads.tasks.value.firstOrNull { candidate ->
            candidate.state == com.yieyu.core.domain.model.DownloadState.DONE &&
                candidate.song.source == song.source &&
                candidate.song.id == song.id
        } ?: return null
        val info = downloads.downloadedFiles()
            .firstOrNull { it.taskId == task.id && it.exists }
            ?: return null
        val documentUri = info.documentUri ?: return null
        return song.copy(
            id = com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX + documentUri,
        )
    }

    private fun syncFavoriteToggle(clickedSong: Song?) {
        // 按点击时快照收藏：连点/切歌竞态下不收藏错歌
        val song = clickedSong ?: return
        // 复合键版：跨平台同 id 不串收藏
        favorites.toggle(song)
        dispatch(PlayerIntent.FavoriteLoaded(songKey(song), favorites.isFavorite(song)))
    }

    private fun syncFavorite(song: Song?) {
        val key = songKey(song)
        key.takeUnless { it == favoriteSongKey }?.let {
            favoriteSongKey = key
            dispatch(
                PlayerIntent.FavoriteLoaded(
                    key,
                    song != null && favorites.isFavorite(song),
                ),
            )
        }
    }
}
