package com.yieyu.feature.player

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlaybackState

/** 播放页唯一状态源 */
data class PlayerUiState(
    val song: Song? = null,
    val isPlaying: Boolean = false,
    /** 用户意图：缓冲中 isPlaying=false 但 playWhenReady=true，图标/无障碍按它判 */
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
    /** 歌词（C 解析器产出，失败时由 Kotlin 兜底） */
    val lyric: Lyric = Lyric.EMPTY,
    /** 当前曲歌词加载失败（同曲不自动重试，界面给手动重试入口） */
    val lyricFailed: Boolean = false,
    /** 早到歌词暂存：歌词先于切歌状态到达时先存这，切到对应歌再启用 */
    val pendingLyric: PendingLyric? = null,
    /** 播放模式 */
    val playMode: PlayMode = PlayMode.LIST_LOOP,
    /** 音质档位 */
    val quality: AudioQuality = AudioQuality.HIGH,
    /** 解析服务回报的实际音质（可能低于请求档）；null = 未知 */
    val actualQuality: AudioQuality? = null,
    /** 实际在播的来源平台；与歌曲平台不同 = 已跨平台换源，界面如实标注 */
    val actualSource: com.yieyu.core.domain.repository.MusicPlatform? = null,
    /** 换源说明；没换源为 null */
    val sourceSwitchNote: String? = null,
    /** 音质切换中（新档位未落地），调音面板显示指示并禁用连点 */
    val isQualitySwitching: Boolean = false,
    /** 省流量正在封顶（计费网络）：[quality] 是用户档位，实际解析按上限走 */
    val dataSaverActive: Boolean = false,
    val dataSaverQuality: AudioQuality = AudioQuality.STANDARD,
    /** C 层主增益（1.0 = 原样） */
    val gain: Float = 1f,
    /** 音质小面板是否展开（原整页调音面板已拆成更多里的板块，音质单独成面板） */
    val showTuning: Boolean = false,
    /** 自建歌单（LibraryRepository 快照回流，加入歌单面板用） */
    val playlists: List<UserPlaylist> = emptyList(),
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
    /** null = 还没探测过，不能宣称不可用 */
    val hrtfAvailable: Boolean? = null,
    /** 上次关 App 时 HRTF 开着、重启未自动恢复：提示手动打开 */
    val hrtfPendingRestore: Boolean = false,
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
    /** 倍速（保调）0.5-2.0 */
    val speed: Float = 1f,
    /** 变调（半音）-6..+6 */
    val pitchSemitones: Int = 0,
    /** 高质量变速/变调（相位声码器；关 = Sonic） */
    val hqStretch: Boolean = false,
    /** 切歌淡入淡出 ms，0 = 关 */
    val crossfadeMs: Int = 0,
    val gaplessEnabled: Boolean = true,
    val loudnessEnabled: Boolean = false,
    val loudnessTargetDb: Float = -16f,
    /** 响度均衡当前施加增益 dB（null = 关/未测出） */
    val loudnessGainDb: Float? = null,
    /** 人声：0=原唱 1=伴奏 2=人声增强；强度 0..1 */
    val vocalMode: Int = 0,
    val vocalStrength: Float = 0.8f,
    /** 四段压缩：开关 / 预设（0 平坦 1 低音 2 人声 3 空气 4 自定义） */
    val multibandEnabled: Boolean = false,
    val multibandPreset: Int = 0,
    /** 每段增益/阈值/压缩比（低/中低/中高/高，恒 4 个）与激励量 0..1 */
    val multibandGainDb: List<Float> = List(4) { 0f },
    val multibandThresholdDb: List<Float> = List(4) { 0f },
    val multibandRatio: List<Float> = List(4) { 1f },
    val multibandExciter: Float = 0f,
    /** 动态范围扩展：开关 / 模式（0 向下 1 向上）/ 阈值 / 比率 / attack / release */
    val expanderEnabled: Boolean = false,
    val expanderMode: Int = 0,
    val expanderThresholdDb: Float = -24f,
    val expanderRatio: Float = 2f,
    val expanderAttackMs: Float = 5f,
    val expanderReleaseMs: Float = 150f,
    /** 空气感激励：开关 + 强度 0..1（默认关） */
    val airEnabled: Boolean = false,
    val airAmount: Float = 0.5f,
    /** 卷积 IR 来源：0 内置房间 1 合成场馆 2 用户导入（IR 库在设置页管理）；非 0 时混响房间芯片不高亮，
     * [irLabel] 显示当前 IR 名。 */
    val irSourceKind: Int = 0,
    val irLabel: String? = null,
    /** 耳机校正 EQ：开关 / 型号 id / 强度 0..1 */
    val headphoneEqEnabled: Boolean = false,
    val headphoneProfile: Int = 0,
    val headphoneStrength: Float = 1f,
    /** Crossfeed 串音强度 0..1（0 = 关） */
    val crossfeedStrength: Float = 0f,
    /** 8D 旋转：开关 / 速度 Hz / 强度 */
    val orbit8dEnabled: Boolean = false,
    val orbit8dSpeedHz: Float = 0.08f,
    val orbit8dStrength: Float = 0.8f,
    /** 修复：去削波开关+强度、降噪开关+强度（链首，延迟约 46ms） */
    val declipEnabled: Boolean = false,
    val declipStrength: Float = 0.7f,
    val denoiseEnabled: Boolean = false,
    val denoiseStrength: Float = 0.5f,
    /** R128 实测 Integrated LUFS / 真峰值 dBTP；null = 未测出 */
    val loudnessMeasuredLufs: Float? = null,
    val truePeakDbtp: Float? = null,
    /** 假无损判定摘要；null = 还没开始分析 */
    val losslessSummary: String? = null,
    /** 当前曲 BPM/调性/能量（本地分析或缓存；null = 还没开始分析） */
    val audioFeatures: SongAudioFeatures? = null,
    /** BPM / 调性摘要（歌曲信息展示；null = 还没开始分析） */
    val tempoSummary: String? = null,
    val keySummary: String? = null,
    /** 当前和弦（本地短时色度估计）；null = 未识别，如实显示 */
    val chordLabel: String? = null,
    val chordSummary: String? = null,
    val silenceTrimEnabled: Boolean = false,
    /** 定时关闭剩余 ms */
    val sleepRemainingMs: Long? = null,
    val sleepAfterCurrent: Boolean = false,
    val abLoopA: Long? = null,
    val abLoopB: Long? = null,
    /** 左右平衡 -1..1 与单耳混音 */
    val channelBalance: Float = 0f,
    val monoMode: com.yieyu.core.domain.model.MonoMode =
        com.yieyu.core.domain.model.MonoMode.OFF,
    /** 播客/有声书模式、跳过静音、当前曲书签与章节 */
    val podcastMode: Boolean = false,
    val podcastSkipSilence: Boolean = true,
    val podcastBookmarks: List<com.yieyu.core.domain.model.PodcastBookmark> =
        emptyList(),
    val podcastChapters: List<com.yieyu.core.domain.model.PodcastChapter> =
        emptyList(),
    /** 倒放中时原曲（退出倒放保内容点回它）；null = 没在倒放 */
    val reverseOriginal: Song? = null,
    /** 倒放渲染进度 0..1；null = 没在渲染 */
    val reverseRendering: Float? = null,
) : UiState {

    // 拖进度是 ProgressSection 的本地状态（松手才 SeekCommit），
    // 不进 UiState：逐帧派发 intent 只会让整页跟着手指重组
    val progress: Float
        get() = durationMs.takeIf { it > 0L }?.let {
            (positionMs.toFloat() / it).coerceIn(0f, 1f)
        } ?: 0f

    val hasMedia: Boolean get() = song != null
}

/** 早到暂存的歌词（带所属歌的 key，启用前不渲染） */
data class PendingLyric(val songKey: String, val lyric: Lyric)

sealed interface PlayerIntent : MviIntent {
    data object TogglePlay : PlayerIntent
    data object Next : PlayerIntent
    data object Previous : PlayerIntent
    data class SeekCommit(val positionMs: Long) : PlayerIntent
    data class PlaybackUpdated(val playback: PlaybackState) : PlayerIntent
    /** [songKey] = source|id，reducer 校验仍是当前歌才收，旧歌词不覆盖新歌 */
    data class LyricLoaded(val songKey: String?, val lyric: Lyric) : PlayerIntent
    data class LyricFailed(val songKey: String?) : PlayerIntent
    /** 手动重试当前曲歌词（失败后同曲不自动重试，只有这个入口/切歌才再请求） */
    data object RetryLyric : PlayerIntent
    /** 播放错误重试当前曲（重新解析） */
    data object Retry : PlayerIntent
    data object CyclePlayMode : PlayerIntent
    data object ToggleTuning : PlayerIntent
    /** 收藏切换带点击时歌曲快照：连点/切歌竞态下收藏的是点到的那首，不是 process 协程跑起来时恰好在播的那
     * 首。 */
    data class ToggleFavorite(val song: Song?) : PlayerIntent
    data class FavoriteLoaded(val songKey: String?, val isFavorite: Boolean) : PlayerIntent
    data class QualityChanged(val quality: AudioQuality) : PlayerIntent
    data class GainChanged(val gain: Float) : PlayerIntent
    data class EqPresetChanged(val preset: EqPreset) : PlayerIntent
    data class EqEnabledChanged(val enabled: Boolean) : PlayerIntent

    /** 整条曲线一次下发（EQ 页横滑绘制：一划扫过很多段，逐段发 intent 会排队滞后）。[commit] =
     * false 是拖动中的实时预览（只下发引擎、不落盘），松手时以 true 提交落盘。 */
    data class EqGainsChanged(val gains: FloatArray, val commit: Boolean) : PlayerIntent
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

    /** 只调效果量（合成/导入 IR 激活时用，不换 IR） */
    data class ReverbWetChanged(val wet: Float) : PlayerIntent

    /** 环绕变化：mode/amount/speed 一起改，避免拆成三个 intent 各发一次 */

    data class SurroundChanged(
        val mode: Int,
        val amount: Float,
        val speedHz: Float,
    ) : PlayerIntent

    data class SpeedChanged(val speed: Float) : PlayerIntent
    data class PitchChanged(val semitones: Int) : PlayerIntent
    /** 高质量变速/变调开关（声码器 ↔ Sonic，入口仍是倍速/变调） */
    data class HqStretchToggled(val enabled: Boolean) : PlayerIntent
    data class CrossfadeChanged(val ms: Int) : PlayerIntent
    data class GaplessToggled(val enabled: Boolean) : PlayerIntent
    data class LoudnessChanged(val enabled: Boolean, val targetDb: Float) : PlayerIntent
    data class VocalChanged(val mode: Int, val strength: Float) : PlayerIntent
    /** 四段压缩：开关/预设/四段参数/激励一起改，避免拆开各发一次 */
    data class MultibandChanged(
        val enabled: Boolean,
        val preset: Int,
        val gainDb: List<Float>,
        val thresholdDb: List<Float>,
        val ratio: List<Float>,
        val exciter: Float,
    ) : PlayerIntent
    /** 动态范围扩展：开关/模式/阈值/比率/attack/release 一起改 */
    data class ExpanderChanged(
        val enabled: Boolean,
        val mode: Int,
        val thresholdDb: Float,
        val ratio: Float,
        val attackMs: Float,
        val releaseMs: Float,
    ) : PlayerIntent
    /** 空气感：开关/强度一起改 */
    data class AirChanged(val enabled: Boolean, val amount: Float) : PlayerIntent
    /** 耳机校正：开关/型号/强度一起改，避免拆开各发一次 */
    data class HeadphoneEqChanged(
        val enabled: Boolean,
        val profile: Int,
        val strength: Float,
    ) : PlayerIntent
    data class CrossfeedChanged(val strength: Float) : PlayerIntent

    /** 8D 旋转变化：开关/速度/强度一起改 */
    data class Orbit8dChanged(
        val enabled: Boolean,
        val speedHz: Float,
        val strength: Float,
    ) : PlayerIntent
    data class RestoreChanged(
        val declipEnabled: Boolean,
        val declipStrength: Float,
        val denoiseEnabled: Boolean,
        val denoiseStrength: Float,
    ) : PlayerIntent
    data class SilenceTrimToggled(val enabled: Boolean) : PlayerIntent
    /** 定时关闭：minutes 非空到时停；stopAfterCurrent 播完本曲停 */
    data class SleepTimerSet(val minutes: Int?, val stopAfterCurrent: Boolean) : PlayerIntent
    data object SleepTimerCancelled : PlayerIntent
    data object AbLoopSetA : PlayerIntent
    data object AbLoopSetB : PlayerIntent
    data object AbLoopCleared : PlayerIntent
    /** 自建歌单快照回流（LibraryRepository.snapshot） */
    data class PlaylistsLoaded(val playlists: List<UserPlaylist>) : PlayerIntent
    /** 加入已有歌单；[song] 是点击时快照，防切歌竞态加错歌 */
    data class AddToPlaylist(val playlistId: String, val song: Song?) : PlayerIntent
    /** 新建歌单并加入当前歌 */
    data class CreatePlaylistAndAdd(val name: String, val song: Song?) : PlayerIntent
    /** 下载当前歌（DownloadRepository 入队）；[song] 是点击时快照 */
    data class DownloadCurrent(val song: Song?) : PlayerIntent

    /** 手动换源选定其他平台同曲版本：原地替换当前曲保队列保进度 */
    data class PlayCrossSource(
        val candidate: com.yieyu.core.domain.util.CrossSourceCandidate,
    ) : PlayerIntent

    /** 左右平衡 + 单耳混音一起改（滑杆拖动合并下发） */
    data class ChannelBalanceChanged(
        val balance: Float,
        val monoMode: com.yieyu.core.domain.model.MonoMode,
    ) : PlayerIntent

    /** 播客模式 + 跳过静音 */
    data class PodcastModeChanged(
        val enabled: Boolean,
        val skipSilence: Boolean,
    ) : PlayerIntent

    data object PodcastBookmarkAdd : PlayerIntent
    data class PodcastBookmarkRemove(val positionMs: Long) : PlayerIntent
    data class PodcastBookmarkJump(val positionMs: Long) : PlayerIntent
    data class PodcastChapterAdd(val title: String) : PlayerIntent
    data class PodcastChapterRemove(val startMs: Long) : PlayerIntent
    data class PodcastChapterJump(val startMs: Long) : PlayerIntent
    data object PodcastChapterPrevious : PlayerIntent
    data object PodcastChapterNext : PlayerIntent

    /** 倒放开关：本地/已下载整首渲染翻转；在线流如实提示先下载 */
    data object ReverseToggle : PlayerIntent

    /** 渲染进度回流（VM 内部投递） */
    data class ReverseRenderProgress(val progress: Float?) : PlayerIntent

    /** 已进入倒放（VM 内部投递，带原曲） */
    data class ReverseEntered(val original: Song) : PlayerIntent

    /** 已退出倒放（VM 内部投递） */
    data object ReverseExited : PlayerIntent

}

sealed interface PlayerEffect : MviEffect {
    data class ShowMessage(val text: String) : PlayerEffect
}
