package com.yieyu.music

import android.content.Context
import com.yieyu.core.domain.model.RadioTrack
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.SmartRadio
import com.yieyu.core.domain.model.SmartRadioResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlayMode
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 最近一次续播的记录：依据逐首可见，界面展示「为什么续这些」 */
data class SmartRadioExtension(
    val seedTitle: String,
    val tracks: List<RadioTrack>,
    val atMs: Long,
    val automatic: Boolean,
)

/**
 * 智能续播电台控制器：开关默认关（关时不挂轮询、零常驻开销）。
 *
 * 触发时机：列表循环模式下播到队列最后一首、剩余约 20 秒内时，
 * 按最后一首的风格（同歌手 / BPM / 调性 / 能量，见 [SmartRadio]）
 * 从资料库挑一批相似曲追加到队尾——在播完之前接上，不等绕回第一首
 * 才补救。单曲循环/随机模式不自动触发（随机下「最后一首」不是播放
 * 顺序的末尾，硬触发会乱续），界面如实说明；手动「立即续播」不限模式。
 *
 * 没有真实依据就不续：种子歌没分析数据且资料库里没有同歌手时，
 * [SmartRadio.build] 返回空，队列照常绕回，不拿随机歌冒充相似。
 * 续播只从用户自己的资料库（收藏+歌单+最近）选，不联网、不编推荐。
 */
@Singleton
class SmartRadioController @Inject constructor(
    @ApplicationContext context: Context,
    private val player: MusicPlayer,
    private val library: LibraryRepository,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _lastExtension = MutableStateFlow<SmartRadioExtension?>(null)
    val lastExtension: StateFlow<SmartRadioExtension?> = _lastExtension.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watchJob: Job? = null
    private var started = false

    /** 本次进程已续播过的歌曲键，防同一批歌反复续 */
    private val extendedKeys = mutableSetOf<Pair<String, String>>()

    /** 已触发过的「种子+队列长度」，防剩余窗口内每秒重复触发 */
    private var lastTriggerMark: String? = null

    fun start() {
        if (started) return
        started = true
        if (_enabled.value) startWatching()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabled.value = enabled
        if (!started) return
        if (enabled) startWatching() else stopWatching()
    }

    private fun startWatching() {
        if (watchJob?.isActive == true) return
        // 事件驱动 + 播放中轮询：剩余窗口靠位置推进、只能轮询，
        // 但暂停/播完/没歌时不每秒醒来。playWhenReady 落下时补查
        // 一次，覆盖「队列播完（isCompleted）」的触发。
        watchJob = scope.launch {
            var pollJob: Job? = null
            player.state.map { it.playWhenReady }.distinctUntilChanged()
                .collect { playing ->
                    pollJob?.cancel()
                    if (playing) {
                        pollJob = launch {
                            while (true) {
                                checkTrigger()
                                delay(CHECK_INTERVAL_MS)
                            }
                        }
                    } else {
                        pollJob = null
                        checkTrigger()
                    }
                }
        }
    }

    private fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
    }

    private suspend fun checkTrigger() {
        val state = player.state.value
        val seed = state.currentSong ?: return
        if (state.sleepAfterCurrent) return
        if (state.isCompleted) {
            // 队列真播完了（非常规路径）：有依据才接上，没有就停着
            val mark = "done|${seed.source.name}|${seed.id}|${state.queue.size}"
            if (mark == lastTriggerMark) return
            lastTriggerMark = mark
            val result = buildFor(seed)
            val first = result.tracks.firstOrNull() ?: return
            player.play(first.song, result.tracks.map { it.song })
            recordExtension(seed, result, automatic = true)
            return
        }
        if (state.playMode != PlayMode.LIST_LOOP) return
        if (!state.playWhenReady || state.queue.isEmpty()) return
        if (state.index != state.queue.lastIndex) return
        val duration = state.durationMs
        if (duration <= 0L) return
        val remaining = duration - player.positionMs.value
        if (remaining !in TRIGGER_MIN_REMAINING_MS..TRIGGER_MAX_REMAINING_MS) return
        val mark = "tail|${seed.source.name}|${seed.id}|${state.queue.size}"
        if (mark == lastTriggerMark) return
        lastTriggerMark = mark
        extend(seed, automatic = true)
    }

    /** 预览：按当前歌算一批候选（不入队），界面展示依据 */
    suspend fun preview(): SmartRadioResult? {
        val seed = player.state.value.currentSong ?: return null
        return buildFor(seed)
    }

    /** 手动立即续播：按当前歌挑一批追加队尾，返回结果（可能为空，如实展示） */
    suspend fun extendNow(): SmartRadioResult? {
        val seed = player.state.value.currentSong ?: return null
        return extend(seed, automatic = false)
    }

    private suspend fun extend(seed: Song, automatic: Boolean): SmartRadioResult {
        val result = buildFor(seed)
        if (result.tracks.isNotEmpty()) {
            result.tracks.forEach { player.enqueue(it.song) }
            recordExtension(seed, result, automatic)
        }
        return result
    }

    private fun recordExtension(
        seed: Song,
        result: SmartRadioResult,
        automatic: Boolean,
    ) {
        extendedKeys += result.tracks.map { it.song.source.name to it.song.id }
        _lastExtension.value = SmartRadioExtension(
            seedTitle = seed.title,
            tracks = result.tracks,
            atMs = System.currentTimeMillis(),
            automatic = automatic,
        )
    }

    private suspend fun buildFor(seed: Song): SmartRadioResult {
        val features = player.audioFeaturesSnapshot()
        val queueKeys = player.state.value.queue
            .map { it.source.name to it.id }.toSet()
        val pool = SmartPlaylists.pool(library.snapshot.value)
        return withContext(Dispatchers.Default) {
            SmartRadio.build(
                seed = seed,
                pool = pool,
                featuresByKey = features,
                exclude = queueKeys + extendedKeys,
            )
        }
    }

    private companion object {
        const val PREFS = "smart_radio"
        const val KEY_ENABLED = "enabled"
        const val CHECK_INTERVAL_MS = 1_000L
        const val TRIGGER_MIN_REMAINING_MS = 3_000L
        const val TRIGGER_MAX_REMAINING_MS = 20_000L
    }
}
