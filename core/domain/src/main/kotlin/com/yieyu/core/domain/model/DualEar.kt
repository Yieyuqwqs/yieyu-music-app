package com.yieyu.core.domain.model

/**
 * 双耳双歌：左耳一首、右耳一首，两首不同的歌同时播。
 *
 * 实现形态：两个独立播放器，各自把立体声下混为单声道后只送一侧
 * 声道（[mixToEar]）。下混而不是只取一侧声道——只取左声道会把
 * 右声道里的乐器整段丢掉，听感是残的；下混 (L+R)/2 两边内容都在。
 *
 * 纯逻辑（混音数学/音量钳制/左右互换）放 domain 单测；
 * 播放器与声道处理器在 core:player。
 */
enum class EarSide(val label: String) {
    LEFT("左耳"),
    RIGHT("右耳");

    val other: EarSide get() = if (this == LEFT) RIGHT else LEFT
}

object DualEarLogic {

    /** 单耳音量范围：0..1（两首歌叠在一起，各自别顶满） */
    const val MIN_VOLUME = 0f
    const val MAX_VOLUME = 1f
    const val DEFAULT_VOLUME = 0.8f

    fun clampVolume(volume: Float): Float =
        if (volume.isFinite()) volume.coerceIn(MIN_VOLUME, MAX_VOLUME) else DEFAULT_VOLUME

    /**
     * PCM16 一帧下混到目标耳：输入 1 声道（单声道）或 2 声道，
     * 输出恒立体声一帧 [left, right]，非目标侧为 0。
     * (L+R)/2 用 Int 运算防溢出；结果钳回 Short 范围。
     */
    fun mixFrameToEar(left: Short, right: Short, side: EarSide): IntArray {
        val mono = ((left.toInt() + right.toInt()) / 2)
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        return if (side == EarSide.LEFT) intArrayOf(mono, 0) else intArrayOf(0, mono)
    }

    /** 单声道一帧送到目标耳 */
    fun mixMonoFrameToEar(sample: Short, side: EarSide): IntArray =
        if (side == EarSide.LEFT) {
            intArrayOf(sample.toInt(), 0)
        } else {
            intArrayOf(0, sample.toInt())
        }

    /**
     * 左右两首是不是同一首（同一首双耳播没有意义，界面应提示换一首；
     * 判定用复合身份 平台+id，与全 App 一致）。
     */
    fun isSameSong(a: Song?, b: Song?): Boolean =
        a != null && b != null && a.source == b.source && a.id == b.id
}

/** 单耳续播模式：顺序播完停 / 列表循环 / 单曲循环 / 随机（语义对齐主播放器） */
enum class DualEarPlayMode(val label: String) {
    SEQUENCE("顺序"),
    LIST_LOOP("列表循环"),
    SINGLE_LOOP("单曲循环"),
    SHUFFLE("随机");

    fun next(): DualEarPlayMode = entries[(ordinal + 1) % entries.size]
}

/**
 * 双耳每只耳朵自己的队列逻辑（纯逻辑）：队列从哪来、播完下一首是谁、
 * 手动下一首是谁、通知栏写什么、通知动作怎么解析。
 * 播放器与前台服务在 core:player，这里不碰 Android。
 */
object DualEarQueueLogic {

    data class EarQueue(val songs: List<Song>, val index: Int)

    /**
     * 给一只耳朵组队列：来源池（收藏/歌单/最近并集）去重后整池作队列，
     * 选中的歌为当前下标，播完顺着池子续播；选的歌不在池里
     * （如刚搜到就选）则单曲成队，如实只有一首、不编造续播来源。
     */
    fun buildQueue(pool: List<Song>, picked: Song): EarQueue {
        val seen = HashSet<Pair<String, String>>()
        val songs = pool.filter { song ->
            song.id.isNotBlank() && seen.add(song.source.apiValue to song.id)
        }
        val index = songs.indexOfFirst {
            it.source == picked.source && it.id == picked.id
        }
        return if (index >= 0) {
            EarQueue(songs, index)
        } else {
            EarQueue(listOf(picked), 0)
        }
    }

    /**
     * 播完自动下一首的下标；null = 这只耳朵播完了（顺序模式到队尾）。
     * SHUFFLE 的随机候选由调用方给，判定可复现；候选撞当前曲顺延。
     */
    fun autoNextIndex(
        currentIndex: Int,
        queueSize: Int,
        mode: DualEarPlayMode,
        shuffleCandidate: Int = -1,
    ): Int? {
        if (queueSize <= 0) return null
        val current = currentIndex.coerceIn(0, queueSize - 1)
        return when (mode) {
            DualEarPlayMode.SINGLE_LOOP -> current
            DualEarPlayMode.SEQUENCE ->
                if (current < queueSize - 1) current + 1 else null
            DualEarPlayMode.LIST_LOOP -> (current + 1) % queueSize
            DualEarPlayMode.SHUFFLE -> shuffleIndex(current, queueSize, shuffleCandidate)
        }
    }

    /**
     * 手动点「下一首」：单曲循环下手动切也要真的换歌（不是重播本首）；
     * 顺序模式队尾手动切绕回队首（用户明确点了，不装死）。
     * 队列只有一首时返回当前下标（重播本首）。
     */
    fun manualNextIndex(
        currentIndex: Int,
        queueSize: Int,
        mode: DualEarPlayMode,
        shuffleCandidate: Int = -1,
    ): Int? {
        if (queueSize <= 0) return null
        val current = currentIndex.coerceIn(0, queueSize - 1)
        return when (mode) {
            DualEarPlayMode.SHUFFLE -> shuffleIndex(current, queueSize, shuffleCandidate)
            else -> (current + 1) % queueSize
        }
    }

    private fun shuffleIndex(current: Int, queueSize: Int, candidate: Int): Int {
        if (queueSize == 1) return current
        val picked = candidate.mod(queueSize)
        return if (picked == current) (picked + 1) % queueSize else picked
    }
}

/** 双耳通知动作（通知按钮 → 显式广播 action 字符串，纯解析可测） */
enum class DualEarAction(val action: String, val side: EarSide?) {
    LEFT_TOGGLE("com.yieyu.action.dual_ear.LEFT_TOGGLE", EarSide.LEFT),
    LEFT_NEXT("com.yieyu.action.dual_ear.LEFT_NEXT", EarSide.LEFT),
    RIGHT_TOGGLE("com.yieyu.action.dual_ear.RIGHT_TOGGLE", EarSide.RIGHT),
    RIGHT_NEXT("com.yieyu.action.dual_ear.RIGHT_NEXT", EarSide.RIGHT),
    STOP_ALL("com.yieyu.action.dual_ear.STOP_ALL", null);

    val isNext: Boolean get() = this == LEFT_NEXT || this == RIGHT_NEXT

    companion object {
        fun fromAction(action: String?): DualEarAction? =
            entries.firstOrNull { it.action == action }
    }
}

/** 双耳前台通知文案（左右曲目 + 各自播停状态，一眼分清哪只耳朵） */
object DualEarNotificationLogic {

    data class EarLine(
        val song: Song?,
        val isPlaying: Boolean,
        val queueIndex: Int = -1,
        val queueSize: Int = 0,
        val mode: DualEarPlayMode = DualEarPlayMode.LIST_LOOP,
    )

    data class Content(val title: String, val text: String, val bigText: String)

    fun content(left: EarLine, right: EarLine): Content {
        val leftText = line(EarSide.LEFT, left)
        val rightText = line(EarSide.RIGHT, right)
        return Content(
            title = "双耳双歌",
            text = "$leftText · $rightText",
            bigText = "$leftText\n$rightText",
        )
    }

    private fun line(side: EarSide, ear: EarLine): String {
        val song = ear.song ?: return "${side.label}：未选歌"
        val state = if (ear.isPlaying) "播放中" else "已暂停"
        val queue = if (ear.queueSize > 1 && ear.queueIndex in 0 until ear.queueSize) {
            "（队列 ${ear.queueIndex + 1}/${ear.queueSize} · ${ear.mode.label}）"
        } else {
            ""
        }
        return "${side.label}：${song.title} · ${song.artist}（$state）$queue"
    }

    /**
     * 通知内容指纹：只有它变了才重发通知。
     * 进度逐 tick 变化不进指纹——通知不刷进度，省电不闪烁。
     */
    fun contentKey(left: EarLine, right: EarLine): String =
        listOf(left, right).joinToString("|") { ear ->
            "${ear.song?.source?.apiValue}:${ear.song?.id}:${ear.isPlaying}:" +
                "${ear.queueIndex}/${ear.queueSize}:${ear.mode.name}"
        }
}
