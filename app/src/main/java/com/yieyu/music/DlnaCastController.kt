package com.yieyu.music

import android.content.Context
import android.os.SystemClock
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.util.DlnaProtocol
import com.yieyu.core.domain.util.DlnaQueueLogic
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlayMode
import com.yieyu.core.player.PlayUrlProvider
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.random.Random

/** 投屏会话状态（进程级单例持有，离开设置页投屏与续播都不停） */
data class DlnaCastState(
    val renderer: DlnaProtocol.Renderer? = null,
    /** 投屏队列快照（投屏开始时从主队列复制，之后本机队列变化不影响它） */
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val remoteState: DlnaProtocol.TransportState =
        DlnaProtocol.TransportState.UNKNOWN,
    /** 远程进度/时长 ms；-1 = 渲染器没给，如实显示未知 */
    val remotePositionMs: Long = -1L,
    val remoteDurationMs: Long = -1L,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val volumePercent: Float = 50f,
    /** 连续轮询失败次数（电视关机/断网时涨，恢复后清零） */
    val pollFailures: Int = 0,
) {
    val currentSong: Song? get() = queue.getOrNull(index)
    val isCasting: Boolean get() = renderer != null
}

/**
 * DLNA 队列连续投屏控制器（单例，进程级 scope）：
 * 投当前队列 → 轮询远程状态（间隔按离播完远近节流，省电）→
 * 播完判定（[DlnaQueueLogic.EndDetector] 防误跳/防重复跳）→
 * 按主播放器播放模式续播下一首（失效曲有界跳过并明示）→
 * 停投时把本机对齐回远程曲目/进度（误差如实标注）。
 *
 * 投屏开始暂停本机（两边同响不是投屏）；投屏失败恢复本机原播放意图。
 * 页面退出不停投：状态与轮询都在这里，不在 ViewModel 里；
 * 进程被杀则投屏会话结束（电视会播完当前曲停下），不假装能恢复。
 */
@Singleton
class DlnaCastController @Inject constructor(
    @ApplicationContext context: Context,
    private val player: MusicPlayer,
    private val playUrlProvider: PlayUrlProvider,
) {
    private val client = DlnaClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(DlnaCastState())
    val state: StateFlow<DlnaCastState> = _state.asStateFlow()

    /** 代次：换曲/停投后旧轮询与旧解析结果作废，防串台重复跳曲 */
    private var generation = 0L
    private var pollJob: Job? = null
    private val endDetector = DlnaQueueLogic.EndDetector()
    private var trackStartedElapsedMs = 0L
    private var lastSampleElapsedMs = 0L
    private var warnedLocalPlaying = false

    init {
        // 投屏中用户在本机点了播放：两边会同响，明示一次不擅自停任何一边
        scope.launch {
            player.state.collect { local ->
                val casting = _state.value.isCasting
                if (casting && local.isPlaying && !warnedLocalPlaying) {
                    warnedLocalPlaying = true
                    _state.update {
                        it.copy(
                            message = "本机已开始播放，会与电视同时出声；" +
                                "需要时暂停本机或停止投屏",
                        )
                    }
                } else if (!casting || !local.isPlaying) {
                    warnedLocalPlaying = false
                }
            }
        }
    }

    /** 把当前队列投到渲染器（从当前曲开始），成功后暂停本机并开始续播轮询 */
    fun cast(renderer: DlnaProtocol.Renderer) {
        if (_state.value.busy) return
        val local = player.state.value
        val song = local.currentSong
        if (song == null) {
            _state.update { it.copy(error = "当前没有歌曲，先播放一首再投屏") }
            return
        }
        val queue = local.queue.ifEmpty { listOf(song) }
        val index = local.index.takeIf { it in queue.indices }
            ?: queue.indexOfFirst { it.source == song.source && it.id == song.id }
                .coerceAtLeast(0)
        val gen = ++generation
        val wasPlaying = local.playWhenReady || local.isPlaying
        _state.update { it.copy(busy = true, error = null, message = null) }
        player.pause()
        scope.launch {
            val ok = castTrack(gen, renderer, queue, index)
            if (!ok && gen == generation && wasPlaying) {
                // 投屏没成：本机恢复原播放意图，不因失败把音乐停掉
                player.resume()
            }
        }
    }

    /** 投屏队列里点播某一首（立即切到电视上播那首） */
    fun castQueueIndex(index: Int) {
        val current = _state.value
        val renderer = current.renderer ?: return
        if (current.busy || index !in current.queue.indices) return
        val gen = ++generation
        pollJob?.cancel()
        _state.update { it.copy(busy = true, error = null) }
        scope.launch { castTrack(gen, renderer, current.queue, index) }
    }

    fun pauseRenderer() = rendererAction("已暂停渲染器") { it.pause(rendererOf()) }

    fun resumeRenderer() = rendererAction("已恢复渲染器播放") { it.play(rendererOf()) }

    /**
     * 停止投屏并回本机：先尽力采一次新鲜远程进度，再停渲染器，
     * 本机对齐到远程曲目/进度（远程在播则本机续播，远程暂停则本机
     * 保持暂停）；采样年龄与缓冲误差写进提示，不假装帧级对齐。
     */
    fun stopCast() {
        val current = _state.value
        val renderer = current.renderer ?: return
        if (current.busy) return
        val gen = ++generation
        pollJob?.cancel()
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            val fresh = runCatching { client.positionInfo(renderer) }.getOrNull()
            val freshTransport =
                runCatching { client.transportInfo(renderer) }.getOrNull()
            val positionMs = fresh?.positionMs?.takeIf { it >= 0L }
                ?: current.remotePositionMs
            val sampleAgeMs = if (fresh != null) {
                0L
            } else {
                (SystemClock.elapsedRealtime() - lastSampleElapsedMs)
                    .coerceAtLeast(0L)
            }
            val remotePlaying = (freshTransport?.state ?: current.remoteState) ==
                DlnaProtocol.TransportState.PLAYING
            val stopError = runCatching { client.stop(renderer) }
                .exceptionOrNull()?.message
            if (gen != generation) return@launch
            val song = current.currentSong
            val note = if (song != null) {
                player.playAtPosition(
                    song,
                    current.queue,
                    positionMs.coerceAtLeast(0L),
                )
                if (!remotePlaying) player.pause()
                DlnaQueueLogic.handoffNote(
                    title = song.title,
                    positionMs = positionMs,
                    sampleAgeMs = sampleAgeMs,
                    resumeLocal = remotePlaying,
                )
            } else {
                "已停止投屏"
            }
            _state.value = DlnaCastState(
                volumePercent = current.volumePercent,
                message = note + if (stopError != null) {
                    "；但渲染器停止指令失败（$stopError），" +
                        "电视可能还在响，请用遥控器停"
                } else {
                    ""
                },
            )
        }
    }

    /** 拖动中只更新本地值，松手才发 SOAP，避免拖动事件率打爆渲染器 */
    fun previewVolume(percent: Float) {
        _state.update { it.copy(volumePercent = percent) }
    }

    fun setVolume(percent: Float) {
        _state.update { it.copy(volumePercent = percent) }
        val renderer = _state.value.renderer ?: return
        scope.launch {
            runCatching { client.setVolume(renderer, percent.toInt()) }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            error = "调音量失败：${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
        }
    }

    fun pauseLocal() = player.pause()

    // ------------------------------------------------------------ 内部

    private fun rendererOf(): DlnaProtocol.Renderer =
        checkNotNull(_state.value.renderer) { "没有正在投屏的渲染器" }

    private fun rendererAction(
        successMessage: String,
        action: suspend (DlnaClient) -> Unit,
    ) {
        if (_state.value.renderer == null || _state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            runCatching { action(client) }
                .onSuccess {
                    _state.update { it.copy(busy = false, message = successMessage) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(
                            busy = false,
                            error = "操作失败：${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
        }
    }

    /**
     * 投队列第 [startIndex] 首；解析/格式/渲染器拒绝时顺延下一首，
     * 最多试遍整队（有界，不无限跳），跳过的曲目在提示里明示。
     * 成功返回 true 并启动轮询；全军覆没返回 false 并把原因写进状态。
     */
    private suspend fun castTrack(
        gen: Long,
        renderer: DlnaProtocol.Renderer,
        queue: List<Song>,
        startIndex: Int,
    ): Boolean {
        val skipped = mutableListOf<String>()
        var lastError: String? = null
        var index = startIndex.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
        repeat(queue.size.coerceAtLeast(1)) {
            if (gen != generation) return false
            val song = queue.getOrNull(index) ?: return false
            val result = runCatching {
                val resolved = playUrlProvider.resolve(
                    song,
                    player.state.value.effectiveQuality,
                )
                val warning = DlnaQueueLogic.castWarning(
                    resolved.url,
                    resolved.headers.isNotEmpty(),
                )
                warning.blockedReason?.let { throw IllegalStateException(it) }
                client.cast(
                    renderer = renderer,
                    url = resolved.url,
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    durationMs = song.durationMs,
                    coverUrl = song.coverUrl,
                )
                warning.caution
            }
            if (gen != generation) return false
            val caution = result.getOrNull()
            if (result.isSuccess) {
                endDetector.reset()
                trackStartedElapsedMs = SystemClock.elapsedRealtime()
                lastSampleElapsedMs = trackStartedElapsedMs
                _state.update {
                    it.copy(
                        renderer = renderer,
                        queue = queue,
                        index = index,
                        remoteState = DlnaProtocol.TransportState.UNKNOWN,
                        remotePositionMs = -1L,
                        remoteDurationMs = song.durationMs
                            .takeIf { ms -> ms > 0L } ?: -1L,
                        busy = false,
                        pollFailures = 0,
                        error = null,
                        message = buildString {
                            append("正在投屏到「${renderer.name}」：《${song.title}》")
                            append("（队列 ${index + 1}/${queue.size}，播完自动下一首）")
                            if (skipped.isNotEmpty()) {
                                append("；跳过了无法投屏的")
                                append(skipped.joinToString("、") { "《$it》" })
                            }
                            caution?.let { append("。注意：$it") }
                        },
                    )
                }
                startPolling(gen)
                return true
            }
            lastError = result.exceptionOrNull()?.message
            skipped += song.title
            index = (index + 1) % queue.size
        }
        if (gen == generation) {
            _state.update {
                it.copy(
                    busy = false,
                    error = "投屏失败：${lastError ?: "队列里没有能投的歌曲"}" +
                        if (skipped.size > 1) {
                            "（已试 ${skipped.size} 首）"
                        } else {
                            ""
                        },
                )
            }
            // 重投全失败但旧会话还留在电视上（点播/续播/换渲染器失败）：
            // 旧轮询已被代次作废，不恢复的话远程状态冻结、播完也不再续播。
            // 续播失败时 EndDetector 已闩锁，恢复轮询只刷新状态不重复跳曲。
            _state.value.renderer?.let { startPolling(gen) }
        }
        return false
    }

    /** 远程播完 → 按主播放器模式续播；队列播完明示停住，不假装还在播 */
    private fun advance(gen: Long) {
        val current = _state.value
        val renderer = current.renderer ?: return
        val mode = when (player.state.value.playMode) {
            PlayMode.LIST_LOOP -> DlnaQueueLogic.CastPlayMode.LIST_LOOP
            PlayMode.SINGLE_LOOP -> DlnaQueueLogic.CastPlayMode.SINGLE_LOOP
            PlayMode.SHUFFLE -> DlnaQueueLogic.CastPlayMode.SHUFFLE
        }
        val next = DlnaQueueLogic.nextIndex(
            currentIndex = current.index,
            queueSize = current.queue.size,
            mode = mode,
            shuffleCandidate = if (current.queue.isEmpty()) {
                -1
            } else {
                Random.nextInt(current.queue.size)
            },
        )
        if (next == null) {
            _state.update {
                it.copy(
                    remoteState = DlnaProtocol.TransportState.STOPPED,
                    message = "投屏队列已播完（停在最后一首），" +
                        "可点队列重播或停止投屏回本机",
                )
            }
            return
        }
        val nextGen = ++generation
        _state.update { it.copy(busy = true) }
        scope.launch { castTrack(nextGen, renderer, current.queue, next) }
    }

    /**
     * 续播轮询：间隔由 [DlnaQueueLogic.pollIntervalMs] 节流
     * （离播完远查得稀、暂停最稀），连续失败退避并明示可能断开；
     * 只在投屏激活时跑，停投/换曲即取消，不常驻耗电。
     */
    private fun startPolling(gen: Long) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var failures = 0
            while (gen == generation && _state.value.isCasting) {
                val snapshot = _state.value
                val interval = if (
                    failures >= DlnaQueueLogic.POLL_FAILURE_NOTICE_THRESHOLD
                ) {
                    DlnaQueueLogic.POLL_FAILURE_BACKOFF_MS
                } else {
                    DlnaQueueLogic.pollIntervalMs(
                        snapshot.remoteState,
                        snapshot.remotePositionMs,
                        snapshot.remoteDurationMs,
                    )
                }
                delay(interval)
                if (gen != generation) break
                val renderer = _state.value.renderer ?: break
                val transport = runCatching { client.transportInfo(renderer) }
                    .getOrNull()
                if (gen != generation) break
                if (transport == null) {
                    failures++
                    val notice = failures ==
                        DlnaQueueLogic.POLL_FAILURE_NOTICE_THRESHOLD
                    _state.update {
                        it.copy(
                            pollFailures = failures,
                            error = if (notice) {
                                "连续轮询渲染器失败，电视可能已关机/断网；" +
                                    "投屏状态保留，可手动停止投屏回本机"
                            } else {
                                it.error
                            },
                        )
                    }
                    continue
                }
                // 个别渲染器不支持 GetPositionInfo：进度未知如实 -1，
                // 不把查询失败误报成断开
                val position = runCatching { client.positionInfo(renderer) }
                    .getOrNull()
                if (gen != generation) break
                failures = 0
                lastSampleElapsedMs = SystemClock.elapsedRealtime()
                val positionMs = position?.positionMs ?: -1L
                val durationMs = position?.durationMs?.takeIf { it > 0L }
                    ?: _state.value.remoteDurationMs
                _state.update {
                    it.copy(
                        remoteState = transport.state,
                        remotePositionMs = positionMs,
                        remoteDurationMs = durationMs,
                        pollFailures = 0,
                        error = if (it.pollFailures > 0) null else it.error,
                    )
                }
                val decision = endDetector.onSample(
                    DlnaQueueLogic.RemoteSample(
                        state = transport.state,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        trackAgeMs = SystemClock.elapsedRealtime() -
                            trackStartedElapsedMs,
                    ),
                )
                if (decision == DlnaQueueLogic.AdvanceDecision.ADVANCE) {
                    advance(gen)
                    break
                }
            }
        }
    }
}
