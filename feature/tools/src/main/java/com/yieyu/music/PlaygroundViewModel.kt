package com.yieyu.music

import com.yieyu.core.ui.ListeningDiaryStore

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.DiaryEntry
import com.yieyu.core.domain.model.EarSide
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningDiaryLogic
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Mood
import com.yieyu.core.domain.model.MoodRadio
import com.yieyu.core.domain.model.MoodRadioResult
import com.yieyu.core.domain.model.SceneKind
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.model.TimeMachine
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.player.DualEarPlayer
import com.yieyu.core.player.DualEarState
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.yieyu.core.ui.NowPlaying
import com.yieyu.core.ui.identityKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 玩法大板块的 ViewModel：情绪电台 / 时光机 / 双耳双歌 /听歌日记 / 蓝牙场景。纯组单逻辑都在 domain，
 * 这里只接数据。 */
@HiltViewModel
class PlaygroundViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val stats: ListeningStatsRepository,
    private val dualEar: DualEarPlayer,
    private val diaryStore: ListeningDiaryStore,
    val sceneController: DeviceSceneController,
) : ViewModel() {

    val playbackState: StateFlow<PlaybackState> = player.state

    /** 列表高亮三件事：原 rememberNowPlaying 的映射搬进 VM，feature 不认 app 部件 */
    val nowPlaying: StateFlow<NowPlaying> = player.state.map { state ->
        NowPlaying(
            key = state.currentSong?.identityKey(),
            active = state.isPlaying || state.playWhenReady,
            buffering = state.isBuffering,
        )
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NowPlaying())
    val librarySnapshot: StateFlow<LibrarySnapshot> = library.snapshot
    val statsSnapshot: StateFlow<ListeningStatsSnapshot> = stats.snapshot
    val dualEarState: StateFlow<DualEarState> = dualEar.state
    val diaryEntries: StateFlow<List<DiaryEntry>> = diaryStore.entries

    /** 资料库并集（收藏+歌单+最近），电台/时光机/双耳选歌共用 */
    fun pool(): List<Song> = SmartPlaylists.pool(library.snapshot.value)

    fun playFrom(list: List<Song>, song: Song) = player.play(song, list)

    fun playAll(list: List<Song>) {
        list.firstOrNull()?.let { player.play(it, list) }
    }

    // ---------------------------------------------------------- 情绪电台

    private val _features = MutableStateFlow<Map<String, SongAudioFeatures>?>(null)

    /** null = 还在读分析缓存；读完是真表（可能为空，如实降级） */
    val features: StateFlow<Map<String, SongAudioFeatures>?> = _features.asStateFlow()

    fun refreshFeatures() {
        viewModelScope.launch {
            _features.value = player.audioFeaturesSnapshot()
        }
    }

    fun moodRadio(mood: Mood, seed: Int): MoodRadioResult? {
        val table = _features.value ?: return null
        return MoodRadio.build(
            mood = mood,
            pool = pool(),
            featuresByKey = table,
            random = Random(seed),
        )
    }

    /** 无分析数据时的诚实降级：最近常听垫一垫，明确标注未按情绪筛 */
    fun fallbackRecent(): List<Song> = SmartPlaylists.recentlyMostPlayed(
        stats = stats.snapshot.value,
        snapshot = library.snapshot.value,
        nowMs = System.currentTimeMillis(),
        limit = MoodRadio.DEFAULT_LIMIT,
    )

    // ---------------------------------------------------------- 时光机

    fun timeMachine(): TimeMachine.Result = TimeMachine.groupByDecade(pool())

    /** 有歌的年份 + 每年首数（新→旧），时光机年份选择器用 */
    fun timeMachineYears(): List<Pair<Int, Int>> = TimeMachine.yearCounts(pool())

    /** 某一年的歌，点年份进详情用 */
    fun timeMachineSongsOfYear(year: Int): List<Song> =
        TimeMachine.songsOfYear(pool(), year)

    // ---------------------------------------------------------- 双耳双歌

    /** 选歌带资料库池作这只耳朵的队列，播完自动续播 */
    fun dualPlay(side: EarSide, song: Song) = dualEar.play(side, song, pool())
    fun dualNext(side: EarSide) = dualEar.next(side)
    fun dualCycleMode(side: EarSide) = dualEar.cycleMode(side)
    fun dualToggle(side: EarSide) = dualEar.toggle(side)
    fun dualPlayBoth() = dualEar.playBoth()
    fun dualPauseBoth() = dualEar.pauseBoth()
    fun dualSwap() = dualEar.swap()
    fun dualStop() = dualEar.stopAll()
    fun dualSetVolume(side: EarSide, volume: Float) = dualEar.setVolume(side, volume)
    fun dualSeek(side: EarSide, positionMs: Long) = dualEar.seekTo(side, positionMs)

    // ---------------------------------------------------------- 听歌日记

    /** 今天的自动汇总（还没保存的草稿数） */
    fun todaySummary(): DiaryEntry {
        val (start, next) = dayBounds(System.currentTimeMillis())
        return ListeningDiaryLogic.summarize(
            dayStartMs = start,
            nextDayStartMs = next,
            stats = stats.snapshot.value,
            recents = library.snapshot.value.recents,
        )
    }

    fun saveDiary(note: String) {
        val summary = todaySummary()
        val existing = diaryStore.entries.value
            .firstOrNull { it.dayStartMs == summary.dayStartMs }
        diaryStore.save(
            summary.copy(
                moodNote = note,
                // 当天最常听以最新汇总为准；汇总没有时保留旧的，
                // 免得最近播放窗口滑走后把已记下的歌抹掉
                topSongTitle = summary.topSongTitle ?: existing?.topSongTitle,
                topSongArtist = summary.topSongArtist ?: existing?.topSongArtist,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    fun removeDiary(dayStartMs: Long) = diaryStore.remove(dayStartMs)

    // ---------------------------------------------------------- 蓝牙场景

    fun sceneSetAutoSwitch(enabled: Boolean) =
        sceneController.setAutoSwitch(enabled)

    fun sceneAssign(deviceName: String, kind: SceneKind) =
        sceneController.assignBluetooth(deviceName, kind)

    fun sceneUnassign(deviceName: String) =
        sceneController.unassignBluetooth(deviceName)

    fun sceneSaveCurrentAs(kind: SceneKind) =
        sceneController.saveCurrentAs(kind)

    fun sceneApplyNow(kind: SceneKind) = sceneController.applyNow(kind)

    fun sceneSetGain(kind: SceneKind, gain: Float) =
        sceneController.setSceneGain(kind, gain)

    // 每设备专属档案（优先级高于场景归类）
    fun deviceSaveCurrentProfile(): Boolean =
        sceneController.saveCurrentAsDeviceProfile()

    fun deviceDeleteProfile(deviceKey: String) =
        sceneController.deleteDeviceProfile(deviceKey)

    fun deviceSetGain(deviceKey: String, gain: Float) =
        sceneController.setDeviceGain(deviceKey, gain)

    fun deviceApplyProfileNow(deviceKey: String) =
        sceneController.applyDeviceProfileNow(deviceKey)

    companion object {
        /** 本地时区当天 [00:00, 次日00:00)；不用固定 86400000，夏令时日不是 24 小时 */
        fun dayBounds(nowMs: Long): Pair<Long, Long> {
            val calendar = Calendar.getInstance()
            calendar.timeInMillis = nowMs
            calendar.set(Calendar.HOUR_OF_DAY, 0)
            calendar.set(Calendar.MINUTE, 0)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)
            val start = calendar.timeInMillis
            calendar.add(Calendar.DAY_OF_YEAR, 1)
            return start to calendar.timeInMillis
        }
    }
}
