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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 最近一次续播的记录：依据逐首可见，界面展示「为什么续这些」 */
data class SmartRadioExtension(
    val seedTitle: String,
    val tracks: List<RadioTrack>,
    val atMs: Long,
    val automatic: Boolean,
)

/** 智能续播电台控制器：开关默认关（关时不挂轮询、零常驻开销）。 */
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

    /** 构建+入队串行化：手动连点与自动触发并发构建时，两批会读到同一份 extendedKeys 把同一批歌续两遍
     * 。 */
    private val extendMutex = Mutex()

    fun start() {
        started.takeIf { it }?.let { _ -> return }
        started = true
        _enabled.value.takeIf { it }?.let { startWatching() }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabled.value = enabled
        started.takeUnless { it }?.let { _ -> return }
        enabled.takeIf { it }?.let { startWatching() } ?: stopWatching()
    }

    private fun startWatching() {
        (watchJob?.isActive == true).takeIf { it }?.let { _ -> return }
        // 事件驱动 + 播放中轮询：剩余窗口靠位置推进、只能轮询，但暂停/播完/没歌时不每秒醒来。
        // playWhenReady 落下时补查一次，覆盖「队列播完（isCompleted）」的触发。
        watchJob = scope.launch {
            var pollJob: Job? = null
            player.state.map { it.playWhenReady }.distinctUntilChanged()
                .collect { playing ->
                    pollJob?.cancel()
                    pollJob = playing.takeIf { it }?.let {
                        launch {
                            while (true) {
                                checkTrigger()
                                delay(CHECK_INTERVAL_MS)
                            }
                        }
                    } ?: run {
                        checkTrigger()
                        null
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
        state.sleepAfterCurrent.takeIf { it }?.let { _ -> return }
        state.isCompleted.takeIf { it }?.let { _ ->
            // 队列真播完了（非常规路径）：有依据才接上，没有就停着
            val mark = "done|${seed.source.name}|${seed.id}|${state.queue.size}"
            (mark == lastTriggerMark).takeIf { it }?.let { _ -> return }
            lastTriggerMark = mark
            extendMutex.withLock {
                val result = buildFor(seed)
                // 构建是挂起的：期间用户可能已切歌/重播，旧种子的结果
                // 不能抢播；仍停在原种子且队列已播完才接上
                val now = player.state.value
                val stillSeed = now.currentSong?.let {
                    it.source == seed.source && it.id == seed.id
                } == true
                result.tracks.firstOrNull()
                    ?.takeIf { stillSeed && now.isCompleted }
                    ?.let { first ->
                        player.play(first.song, result.tracks.map { it.song })
                        recordExtension(seed, result, automatic = true)
                    }
            }
            return
        }
        (state.playMode != PlayMode.LIST_LOOP).takeIf { it }?.let { _ -> return }
        (!state.playWhenReady || state.queue.isEmpty()).takeIf { it }?.let { _ -> return }
        (state.index != state.queue.lastIndex).takeIf { it }?.let { _ -> return }
        val duration = state.durationMs
        (duration <= 0L).takeIf { it }?.let { _ -> return }
        val remaining = duration - player.positionMs.value
        (remaining !in TRIGGER_MIN_REMAINING_MS..TRIGGER_MAX_REMAINING_MS).takeIf { it }?.let { _ -> return }
        val mark = "tail|${seed.source.name}|${seed.id}|${state.queue.size}"
        (mark == lastTriggerMark).takeIf { it }?.let { _ -> return }
        lastTriggerMark = mark
        extend(seed, automatic = true)
    }

    /** 预览：按当前歌算一批候选（不入队），界面展示依据 */
    suspend fun preview(): SmartRadioResult? {
        val seed = player.state.value.currentSong ?: return null
        // 与续播共用同一把锁：buildFor 要读 extendedKeys，
        // 不能与 recordExtension 的写入并发迭代同一个集合
        return extendMutex.withLock { buildFor(seed) }
    }

    /** 手动立即续播：按当前歌挑一批追加队尾，返回结果（可能为空，如实展示） */
    suspend fun extendNow(): SmartRadioResult? {
        val seed = player.state.value.currentSong ?: return null
        return extend(seed, automatic = false)
    }

    private suspend fun extend(seed: Song, automatic: Boolean): SmartRadioResult =
        extendMutex.withLock {
            val built = buildFor(seed)
            // 构建挂起期间用户可能已切歌：旧种子的续播不再入队，
            // 如实返回空批而不是把歌塞进新队列
            val now = player.state.value
            val stillSeed = now.currentSong?.let {
                it.source == seed.source && it.id == seed.id
            } == true
            // 入队前按此刻的队列+已续播再去重：构建期间用户手动
            // 入队的同曲不能被续播再塞一遍
            val taken = now.queue.map { it.source.name to it.id }.toSet() +
                extendedKeys
            val fresh = built.tracks.filterNot {
                (it.song.source.name to it.song.id) in taken
            }
            val result = built.copy(
                tracks = fresh.takeIf { stillSeed }.orEmpty(),
            )
            result.tracks.forEach { player.enqueue(it.song) }
            result.tracks.firstOrNull()?.let {
                recordExtension(seed, result, automatic)
            }
            result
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
