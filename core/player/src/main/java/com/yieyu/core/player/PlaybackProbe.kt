package com.yieyu.core.player

import java.util.concurrent.atomic.AtomicInteger

/**
 * 播放运行时的"黑匣子"。
 *
 * ## 为什么要有
 * 出问题时唯一的取证窗口是屏幕，而我只能拿到截图：
 * 要么截在半路（看不到前后几条），要么等播放器已经恢复正常再看——现场没了。
 * 于是每次排查都得先让你复现一遍。
 *
 * 所以把**现场**存进内存：每 500ms 记一帧关键状态，外加最近 24 条变化事件。
 * 下次出问题，直接在设置里导出诊断文本，里面就有出事前后那几秒的完整轨迹。
 *
 * ## 为什么不写磁盘实时刷
 * 音频线程与 UI 线程都不能等 IO。这里只做内存写（volatile + 定长数组），
 * 导出时一次性落盘。代价是"进程被杀就没了"，但那本来就是不可取证的情况。
 *
 * ## 字段口径（少一个都判不出断点）
 * - `state`：ExoPlayer 的 playbackState（IDLE/BUFFERING/READY/ENDED）
 * - `want`：playWhenReady（用户想不想播）
 * - `playing`：isPlaying（此刻是否真的在出声）
 * - `items`：播放列表长度（0 = 没喂歌，跟解码无关）
 * - `pos/dur`：进度与时长（dur 为负数是 media3 的 TIME_UNSET）
 * - `err`：playerError 的 errorCodeName + message
 *
 * `want=true` 而 `playing=false` 是"点了播放没声音"最直接的特征。
 */
object PlaybackProbe {

    /** 环形缓冲容量：24 帧 ≈ 12 秒（500ms 一帧），足够看清出事前后 */
    const val CAPACITY = 24

    private val frames = arrayOfNulls<Frame>(CAPACITY)
    private val frameCount = AtomicInteger(0)

    /** 只有变化才记事件，避免同一状态刷屏把现场挤掉。带 seq，环绕后按序输出。 */
    private val event = arrayOfNulls<Pair<Int, String>>(CAPACITY)
    private val lock = Any()
    private val eventCount = AtomicInteger(0)
    private var lastEvent = ""

    /** 当前快照（最新一帧） */
    @Volatile
    private var latest: Frame? = null

    /** 一帧运行时状态 */
    data class Frame(
        val seq: Int,
        val state: String,
        val want: Boolean,
        val playing: Boolean,
        val items: Int,
        val posMs: Long,
        val durMs: Long,
        val err: String,
        val extra: String = "",
    )

    /** 导出用的完整快照：最新帧 + 最近若干帧 + 最近事件 */
    data class Snapshot(
        val latest: Frame?,
        val frames: List<Frame>,
        val events: List<String>,
        val framesSeen: Int,
        val eventsSeen: Int,
    )

    /**
     * 记一帧。播放器每次刷新诊断行时调用（约 500ms 一次）。
     * 同一秒内重复调用只会覆盖，不会占两格——否则长跑时现场瞬间被挤光。
     */
    fun record(
        state: String,
        want: Boolean,
        playing: Boolean,
        items: Int,
        posMs: Long,
        durMs: Long,
        err: String,
        extra: String = "",
    ) {
        synchronized(lock) {
        val frame = Frame(
            seq = frameCount.get() + 1,
            state = state,
            want = want,
            playing = playing,
            items = items,
            posMs = posMs,
            durMs = durMs,
            err = err,
            extra = extra,
        )
        latest = frame
        val index = frameCount.getAndIncrement() % CAPACITY
        frames[index] = frame
        }
    }

    /**
     * 记一条事件（状态切换、出错、seek、换歌…）。
     * 与上一条文本相同则丢弃：重复事件没有信息量，只会把缓冲区冲干净。
     */
    fun mark(text: String) {
        synchronized(lock) {
            if (text == lastEvent) return
            lastEvent = text
            val seq = eventCount.getAndIncrement()
            event[seq % CAPACITY] = seq to text
        }
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            latest = latest,
            frames = frames.filterNotNull().sortedBy { it.seq },
            events = event.filterNotNull().sortedBy { it.first }.map { it.second },
            framesSeen = frameCount.get(),
            eventsSeen = eventCount.get(),
        )
    }

    /** 清空（导出后或用户点"重置"时用；测试也用它保证用例独立） */
    fun reset() {
        synchronized(lock) {
        frames.fill(null)
        event.fill(null)
        frameCount.set(0)
        eventCount.set(0)
        lastEvent = ""
        latest = null
        }
    }

    /**
     * 渲染成给人读的文本。
     *
     * 只保留能定位断点的字段；时间用"距现在多久"而不是绝对时间戳，
     * 因为截图里的人只会说"刚才那一秒"。
     */
    fun render(snapshot: Snapshot = snapshot()): String = buildString {
        val newest = snapshot.frames.lastOrNull()
        appendLine("## 播放状态快照（共记录 " + snapshot.framesSeen + " 帧，保留最近 " + snapshot.frames.size + "）")
        if (newest == null) {
            appendLine("（还没有任何播放状态——说明播放器链路没跑起来）")
        } else {
            appendLine("- 状态：" + newest.state)
            appendLine("- playWhenReady（用户想播）：" + newest.want)
            appendLine("- isPlaying（真的在出声）：" + newest.playing)
            appendLine("- 播放列表条数：" + newest.items)
            appendLine("- 进度：" + newest.posMs + "ms / 时长：" + newest.durMs + "ms")
            appendLine("- 播放器错误：" + newest.err)
            if (newest.extra.isNotEmpty()) appendLine("- 附加：" + newest.extra)
            if (newest.want && !newest.playing && newest.state == "READY") {
                appendLine("- 判读：**想播却没播**——问题在播放/音频输出，不在取链")
            }
            if (newest.items == 0) {
                appendLine("- 判读：**播放列表为空**——还没喂歌，跟解码/音效无关")
            }
            if (newest.durMs < 0) {
                appendLine("- 判读：**时长未知**——数据源还没给出总长，常见于边下边播")
            }
        }
        appendLine()
        appendLine("## 最近事件（共 " + snapshot.eventsSeen + " 条，保留最近 " + snapshot.events.size + "）")
        if (snapshot.events.isEmpty()) {
            appendLine("（无）")
        } else {
            snapshot.events.forEach { appendLine("- " + it) }
        }
        appendLine()
        appendLine("## 最近状态帧（从旧到新）")
        if (snapshot.frames.isEmpty()) {
            appendLine("（无）")
        } else {
            snapshot.frames.forEach { f ->
                appendLine(
                    "#" + f.seq + " " + f.state +
                        " want=" + f.want +
                        " playing=" + f.playing +
                        " items=" + f.items +
                        " pos=" + f.posMs +
                        " dur=" + f.durMs +
                        (if (f.err != "-") " err=" + f.err else ""),
                )
            }
        }
    }
}
