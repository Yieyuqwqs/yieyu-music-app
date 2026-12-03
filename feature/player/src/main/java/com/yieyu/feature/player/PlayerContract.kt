package com.yieyu.feature.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState

/** 播放页唯一状态源 */
data class PlayerUiState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isSeeking: Boolean = false,
    val seekProgressMs: Long = 0L,
    val error: String? = null,
    /** 歌词（C 解析器产出，失败时由 Kotlin 兜底） */
    val lyric: Lyric = Lyric.EMPTY,
    /** 播放模式 */
    val playMode: PlayMode = PlayMode.LIST_LOOP,
    /** 音质档位 */
    val quality: AudioQuality = AudioQuality.HIGH,
    /** C 层主增益（1.0 = 原样） */
    val gain: Float = 1f,
    /** 音频抽头自检（最近一条）。没有 adb/logcat 时，这就是唯一能看见的现场证据 */
    val audioDebug: String? = null,
    /** 无损鉴别的人话结论（C++ 实时统计）；null = 还没数据 */
    val losslessLabel: String? = null,
    /** 调音面板是否展开 */
    val showTuning: Boolean = false,
    /** 31 段 EQ 预设 */
    val eqPreset: EqPreset = EqPreset.OFF,
    /** 31 段各自的增益（dB），长度 31 */
    val eqGains: FloatArray = FloatArray(EQ_BAND_HZ.size),
    /** EQ 是否启用（与预设独立，允许自定义曲线） */
    val eqEnabled: Boolean = false,
    /** 味精（黑胶/胆机）开关与含量 */
    val vinylEnabled: Boolean = false,
    val vinylAmount: Float = 0.35f,
    /** 混响：preset 0=关 1=电话 2=教室 3=大厅 4=电影院 5=卫生间 */
    val reverbPreset: Int = 0,
    val reverbWet: Float = 0.35f,
    /** IR 是否真的装上了（false = 走算法内核，界面要如实说明） */
    val reverbIrReady: Boolean = false,
    /** 原声音量（0~1）：老项目那个「原声音量」推子 */
    val reverbDry: Float = 1f,
    /** 环绕：mode 0=关 1=声场 2=沉浸 3=旋转 */
    val surroundMode: Int = 0,

    val surroundAmount: Float = 0.35f,
    val surroundSpeed: Float = 0.12f,


    /** 升频目标率：0 = 关，96000 / 192000 */
    val hiresTarget: Int = 0,
    /** 头追空间音频：开关与"真的可用吗"必须分开存 —— 不可用时界面要如实说明 */

    val hrtfEnabled: Boolean = false,
    val hrtfAvailable: Boolean = false,
    /** 31 段编辑面板是否展开 */
    val showEqEditor: Boolean = false,
    /** 用户自存的曲线（保存顺序；同名后者在前者之后覆盖） */
    val customEqPresets: List<EqCurve> = emptyList(),
    /** 当前用的是哪条自定义曲线（选内置预设时清空，仅用于界面高亮） */
    val eqCustomName: String? = null,
    /** "存当前曲线"对话框是否打开 */
    val eqSaveDialogOpen: Boolean = false,
    /** 正等着确认删除的曲线名（null = 没有待确认的删除） */
    val eqDeleteCandidate: String? = null
,
    /** 是否已收藏 */
    val isFavorite: Boolean = false,
) : UiState {

    /** 拖拽中以手指位置为准，避免被播放器进度回弹 */
    val displayPositionMs: Long get() = if (isSeeking) seekProgressMs else positionMs

    val progress: Float
        get() = if (durationMs > 0L) {
            (displayPositionMs.toFloat() / durationMs).coerceIn(0f, 1f)
        } else {
            0f
        }

    val hasMedia: Boolean get() = song != null
}

sealed interface PlayerIntent : MviIntent {
    data object TogglePlay : PlayerIntent
    data object Next : PlayerIntent
    data object Previous : PlayerIntent
    data class SeekPreview(val positionMs: Long) : PlayerIntent
    data class SeekCommit(val positionMs: Long) : PlayerIntent
    data class PlaybackUpdated(val playback: PlaybackState) : PlayerIntent
    data class LyricLoaded(val lyric: Lyric) : PlayerIntent
    data object CyclePlayMode : PlayerIntent
    data object ToggleTuning : PlayerIntent
    data object ToggleFavorite : PlayerIntent
    data class FavoriteLoaded(val isFavorite: Boolean) : PlayerIntent
    data class QualityChanged(val quality: AudioQuality) : PlayerIntent
    data class GainChanged(val gain: Float) : PlayerIntent
    data class EqPresetChanged(val preset: EqPreset) : PlayerIntent
    data class EqEnabledChanged(val enabled: Boolean) : PlayerIntent
    data class EqGainChanged(val index: Int, val db: Float) : PlayerIntent
    data object ResetEqGains : PlayerIntent

    /** 把当前 31 段曲线存成用户预设（存盘失败会提示，不会装作成功） */
    data class EqCustomSaveRequested(val name: String) : PlayerIntent
    /** 应用某条用户预设 */
    data class EqCustomApplied(val name: String) : PlayerIntent
    /** 请求删除某条用户预设（先弹确认，真正删除走 EqCustomDeleted） */
    data class EqCustomRequestDelete(val name: String?) : PlayerIntent
    /** 删除某条用户预设 */
    data class EqCustomDeleted(val name: String) : PlayerIntent
    /** 打开/关闭"存当前曲线"对话框 */
    data object ToggleEqSaveDialog : PlayerIntent
    /** 存储层读出来的用户预设（启动时投递一次） */
    data class EqCustomLoaded(val curves: List<EqCurve>) : PlayerIntent
    data object ToggleEqEditor : PlayerIntent
    data class HiresChanged(val targetRate: Int) : PlayerIntent

    data class HrtfToggled(val enabled: Boolean) : PlayerIntent


    data class VinylToggled(val enabled: Boolean) : PlayerIntent

    data class VinylAmountChanged(val amount: Float) : PlayerIntent
    /** 混响变化 */
    data class ReverbChanged(val preset: Int, val wet: Float) : PlayerIntent

    /** 原声音量（混响的"干声"一侧） */
    data class ReverbDryChanged(val dry: Float) : PlayerIntent

    /** 环绕变化：mode/amount/speed 一起改，避免拆成三个 intent 各发一次 */

    data class SurroundChanged(
        val mode: Int,
        val amount: Float,
        val speedHz: Float,
    ) : PlayerIntent

}

sealed interface PlayerEffect : MviEffect {
    data class ShowMessage(val text: String) : PlayerEffect
}
