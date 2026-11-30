package com.yieyu.feature.player

import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.usecase.GetLyricUseCase
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.mvi.MviViewModel
import com.yieyu.core.mvi.Reducer
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.ReverbIr
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val getLyric: GetLyricUseCase,
    private val favorites: FavoriteRepository,
) : MviViewModel<PlayerUiState, PlayerIntent, PlayerEffect>(PlayerUiState()) {


    override val reducer: Reducer<PlayerUiState, PlayerIntent> = PlayerReducer

    /**
     * 频谱单独走一条 flow（约 20fps）。
     *
     * 以前它被塞进 [PlayerUiState]，导致整个播放页（400+ 行）每秒重组 20 次；
     * 现在只有 [SpectrumBars] 订阅它。
     */
    val spectrum: kotlinx.coroutines.flow.StateFlow<FloatArray> = player.spectrum

    /** 已经拉过歌词的歌曲 id，避免每 500ms tick 重复请求 */
    private var lyricSongId: String? = null

    /** 已查询过收藏状态的歌曲 id */
    private var favoriteSongId: String? = null

    init {
        viewModelScope.launch {
            player.state.collect { dispatch(PlayerIntent.PlaybackUpdated(it)) }
        }
    }

    override suspend fun process(intent: PlayerIntent) {
        when (intent) {
            PlayerIntent.TogglePlay -> player.toggle()
            PlayerIntent.Next -> player.next()
            PlayerIntent.Previous -> player.previous()
            is PlayerIntent.SeekCommit -> player.seekTo(intent.positionMs)
            is PlayerIntent.PlaybackUpdated -> {
                syncLyric(intent.playback.currentSong)
                syncFavorite(intent.playback.currentSong)
            }
            PlayerIntent.ToggleFavorite -> syncFavoriteToggle()
            PlayerIntent.CyclePlayMode -> player.setPlayMode(currentState().playMode.next())
            is PlayerIntent.QualityChanged -> player.setQuality(intent.quality)
            is PlayerIntent.GainChanged -> player.setGain(intent.gain)
            is PlayerIntent.ReverbChanged -> {
                /*
                 * 换房间 vs 拖推子要分开处理：
                 * - 换房间：用这间房校准好的干湿量（老项目也是点了房间推子自己跳到位）
                 * - 拖推子：用用户给的值
                 * 两者都下发到播放器，区别只在"用谁的值"。
                 */
                val roomChanged = intent.preset != currentState().reverbPreset
                val room = if (roomChanged) ReverbIr.room(intent.preset) else null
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
            is PlayerIntent.ReverbDryChanged -> {
                player.setReverbMix(intent.dry, currentState().reverbWet * 2.4f)
            }
            is PlayerIntent.SurroundChanged ->
                player.setSurround(intent.mode, intent.amount, intent.speedHz)

            is PlayerIntent.EqPresetChanged -> player.setEq(intent.preset.enabled, intent.preset.gains())

            is PlayerIntent.EqEnabledChanged -> player.setEq(intent.enabled, currentState().eqGains)
            is PlayerIntent.EqGainChanged -> {
                val next = currentState().eqGains.copyOf()
                if (intent.index in next.indices) next[intent.index] = intent.db
                player.setEq(true, next)
            }
            PlayerIntent.ResetEqGains -> player.setEq(false, FloatArray(31))
            is PlayerIntent.HiresChanged -> {
                player.setHiresTarget(intent.targetRate)
                reduce { it.copy(hiresTarget = intent.targetRate) }
            }
            is PlayerIntent.HrtfToggled -> {

                // setHrtf 的返回值就是"这轮到底能不能用"。不可用时保持关闭并如实标记，
                // 界面据此显示"不可用（没链上 Steam Audio）"，绝不假装打开了。
                val ok = player.setHrtf(intent.enabled)
                reduce { it.copy(hrtfEnabled = intent.enabled && ok, hrtfAvailable = ok) }
            }
            is PlayerIntent.VinylToggled -> player.setVinyl(

                enabled = intent.enabled,
                amount = currentState().vinylAmount,
                tube = true,
                noise = true,
                wow = true,
            )
            is PlayerIntent.VinylAmountChanged -> player.setVinyl(
                enabled = true,
                amount = intent.amount,
                tube = true,
                noise = true,
                wow = true,
            )
            else -> Unit
        }
    }

    private fun syncFavoriteToggle() {
        val song = currentState().song ?: return
        favorites.toggle(song)
        dispatch(PlayerIntent.FavoriteLoaded(favorites.isFavorite(song.id)))
    }

    private fun syncFavorite(song: Song?) {
        if (song?.id == favoriteSongId) return
        favoriteSongId = song?.id
        dispatch(PlayerIntent.FavoriteLoaded(song != null && favorites.isFavorite(song.id)))
    }

    private suspend fun syncLyric(song: Song?) {
        if (song?.id == lyricSongId) return
        lyricSongId = song?.id

        // 切歌先清空，避免旧歌词串台
        dispatch(PlayerIntent.LyricLoaded(Lyric.EMPTY))
        if (song == null) return

        getLyric(song.id)
            .onSuccess { dispatch(PlayerIntent.LyricLoaded(it)) }
            .onFailure { sendEffect(PlayerEffect.ShowMessage("歌词加载失败")) }
    }
}
