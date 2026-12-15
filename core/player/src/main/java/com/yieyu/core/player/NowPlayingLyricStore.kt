package com.yieyu.core.player

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.usecase.GetLyricUseCase
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 当前曲歌词快照：播放页、桌面歌词悬浮窗共用这一份，不各拉各的 */
data class NowPlayingLyric(
    val song: Song? = null,
    /** 已套歌词校准（整体/逐行偏移）的歌词，所有显示/推送都读这份 */
    val lyric: Lyric = Lyric.EMPTY,
    /** 未校准的原始歌词：只有歌词校准工具读它显示原始时间 */
    val rawLyric: Lyric = Lyric.EMPTY,
    /** 正在拉取（切歌后旧歌词已清空，界面显示空/加载中而不是串台） */
    val loading: Boolean = false,
    /** 拉取失败；同曲不自动重试，[NowPlayingLyricStore.retry] 或切歌才再请求 */
    val failed: Boolean = false,
) {
    /** source|id 复合键，跨平台同 id 不串歌 */
    val songKey: String? get() = song?.let { "${it.source.name}|${it.id}" }
}

/** 歌词的唯一拉取者（此前只有 PlayerViewModel 拉，桌面歌词没开过播放页就没歌词）。 */
@Singleton
class NowPlayingLyricStore @Inject constructor(
    private val player: MusicPlayer,
    private val getLyric: GetLyricUseCase,
    private val calibrationStore: LyricCalibrationStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _snapshot = MutableStateFlow(NowPlayingLyric())
    val snapshot: StateFlow<NowPlayingLyric> = _snapshot.asStateFlow()

    /** 已经拉过（或正在拉/失败保留）的歌曲键 */
    private var lyricSongKey: String? = null
    private var lyricJob: Job? = null

    init {
        // 校准拖动/重置：拿原始歌词按新偏移重算快照，显示与推送即时跟随
        scope.launch {
            calibrationStore.revision.collect {
                val current = _snapshot.value
                current.takeIf { it.rawLyric.lines.isNotEmpty() }?.let {
                    _snapshot.value = it.copy(
                        lyric = calibrationStore
                            .calibrationFor(it.songKey)
                            .applyTo(it.rawLyric),
                    )
                }
            }
        }
        scope.launch {
            player.state
                .map { it.currentSong }
                .distinctUntilChanged { old, new -> songKey(old) == songKey(new) }
                .collect { song -> syncLyric(song) }
        }
        // 车载歌词：按进度算当前行推送给播放器写进会话 metadata。
        scope.launch {
            combine(
                _snapshot,
                player.positionMs,
                player.state.map { it.carLyricMode }.distinctUntilChanged(),
            ) { snapshot, positionMs, mode ->
                mode.takeUnless { it == CarLyricMode.OFF }?.let {
                    snapshot.lyric.lineAt(positionMs)?.text to snapshot.songKey
                } ?: (null to null)
            }.distinctUntilChanged().collect { (line, key) ->
                player.setCarLyricLine(line, key)
            }
        }
    }

    /** 手动重试当前曲歌词（失败后唯一入口，切歌也会自动拉新歌的） */
    fun retry() {
        syncLyric(player.state.value.currentSong, force = true)
    }

    private fun songKey(song: Song?): String? = song?.let { "${it.source.name}|${it.id}" }

    private fun syncLyric(song: Song?, force: Boolean = false) {
        val key = songKey(song)
        Unit.takeIf { force || key != lyricSongKey } ?: return
        lyricSongKey = key
        lyricJob?.cancel()
        // 切歌先清空，避免旧歌词串台
        // 本地文件没有在线歌词接口：直接给空歌词，不拿 local: id 去平台查
        val isLocal = song?.id?.startsWith(
            com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX,
        ) == true
        _snapshot.value = NowPlayingLyric(song = song, loading = song != null && !isLocal)
        val song = song?.takeUnless { isLocal } ?: return
        lyricJob = scope.launch {
            try {
                getLyric(song)
                    .onSuccess { lyric ->
                        key.takeIf { it == lyricSongKey }?.let {
                            _snapshot.value = NowPlayingLyric(
                                song = song,
                                lyric = calibrationStore
                                    .calibrationFor(it)
                                    .applyTo(lyric),
                                rawLyric = lyric,
                            )
                        }
                    }
                    .onFailure {
                        key.takeIf { it == lyricSongKey }?.let {
                            // 失败**保留 key**：同曲不再循环重试，界面给手动重试入口
                            _snapshot.value =
                                NowPlayingLyric(song = song, failed = true)
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }
}
