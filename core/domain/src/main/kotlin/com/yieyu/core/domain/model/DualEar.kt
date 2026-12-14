package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteCoerceIn

/** 双耳双歌：左耳一首、右耳一首，两首不同的歌同时播。实现形态：两个独立播放器，
 * 各自把立体声下混为单声道后只送一侧声道（[mixToEar]）。 */
enum class EarSide(val label: String) {
    LEFT("左耳"),
    RIGHT("右耳");

    val other: EarSide get() = entries[(ordinal + 1) % entries.size]
}

object DualEarLogic {

    /** 单耳音量范围：0..1（两首歌叠在一起，各自别顶满） */
    const val MIN_VOLUME = 0f
    const val MAX_VOLUME = 1f
    const val DEFAULT_VOLUME = 0.8f

    fun clampVolume(volume: Float): Float =
        volume.finiteCoerceIn(MIN_VOLUME, MAX_VOLUME, DEFAULT_VOLUME)

    /** PCM16 一帧下混到目标耳：输入 1 声道（单声道）或 2 声道，输出恒立体声一帧 [left, right]，
     * 非目标侧为 0。(L+R)/2 用 Int 运算防溢出；结果钳回 Short 范围。 */
    fun mixFrameToEar(left: Short, right: Short, side: EarSide): IntArray {
        val mono = ((left.toInt() + right.toInt()) / 2)
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        return IntArray(2).also { it[side.ordinal] = mono }
    }

    /** 单声道一帧送到目标耳 */
    fun mixMonoFrameToEar(sample: Short, side: EarSide): IntArray =
        IntArray(2).also { it[side.ordinal] = sample.toInt() }

    /** 左右两首是不是同一首（同一首双耳播没有意义，界面应提示换一首；判定用复合身份 平台+id，
     * 与全 App 一致）。 */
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

/** 双耳每只耳朵自己的队列逻辑（纯逻辑）：队列从哪来、播完下一首是谁、手动下一首是谁、通知栏写什么、
 * 通知动作怎么解析。播放器与前台服务在 core:player，这里不碰 Android。 */
object DualEarQueueLogic {

    data class EarQueue(val songs: List<Song>, val index: Int)

    /** 给一只耳朵组队列：来源池（收藏/歌单/最近并集）去重后整池作队列，选中的歌为当前下标，播完顺着池子续播；
     * 选的歌不在池里（如刚搜到就选）则单曲成队，如实只有一首、不编造续播来源。 */
    fun buildQueue(pool: List<Song>, picked: Song): EarQueue {
        val seen = HashSet<Pair<String, String>>()
        val songs = pool.filter { song ->
            song.id.isNotBlank() && seen.add(song.source.apiValue to song.id)
        }
        val index = songs.indexOfFirst {
            it.source == picked.source && it.id == picked.id
        }
        return songs.takeIf { index >= 0 }
            ?.let { EarQueue(it, index) }
            ?: EarQueue(listOf(picked), 0)
    }

    /** 播完自动下一首的下标；null = 这只耳朵播完了（顺序模式到队尾）。SHUFFLE 的随机候选由调用方给，判定可复现；
     * 候选撞当前曲顺延。 */
    fun autoNextIndex(
        currentIndex: Int,
        queueSize: Int,
        mode: DualEarPlayMode,
        shuffleCandidate: Int = -1,
    ): Int? = queueSize.takeIf { it > 0 }?.let { size ->
        val current = currentIndex.coerceIn(0, size - 1)
        when (mode) {
            DualEarPlayMode.SINGLE_LOOP -> current
            DualEarPlayMode.SEQUENCE ->
                (current + 1).takeIf { it < size }
            DualEarPlayMode.LIST_LOOP -> (current + 1) % size
            DualEarPlayMode.SHUFFLE -> shuffleIndex(current, size, shuffleCandidate)
        }
    }

    /** 手动点「下一首」：单曲循环下手动切也要真的换歌（不是重播本首）；顺序模式队尾手动切绕回队首（用户明确点了，
     * 不装死）。队列只有一首时返回当前下标（重播本首）。 */
    fun manualNextIndex(
        currentIndex: Int,
        queueSize: Int,
        mode: DualEarPlayMode,
        shuffleCandidate: Int = -1,
    ): Int? = queueSize.takeIf { it > 0 }?.let { size ->
        val current = currentIndex.coerceIn(0, size - 1)
        when (mode) {
            DualEarPlayMode.SHUFFLE -> shuffleIndex(current, size, shuffleCandidate)
            else -> (current + 1) % size
        }
    }

    private fun shuffleIndex(current: Int, queueSize: Int, candidate: Int): Int {
        // 撞当前曲顺延一位；queueSize == 1 时 picked == current == 0，
        // (0 + 1) % 1 == 0 自然落回本首，不必单设分叉
        val picked = candidate.mod(queueSize)
        return (picked + (picked == current).asBit()) % queueSize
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
        val state = listOf("已暂停", "播放中")[ear.isPlaying.asBit()]
        val queue = "（队列 ${ear.queueIndex + 1}/${ear.queueSize} · ${ear.mode.label}）"
            .takeIf { ear.queueSize > 1 && ear.queueIndex in 0 until ear.queueSize }
            .orEmpty()
        return "${side.label}：${song.title} · ${song.artist}（$state）$queue"
    }

    /** 通知内容指纹：只有它变了才重发通知。进度逐 tick 变化不进指纹——通知不刷进度，省电不闪烁。 */
    fun contentKey(left: EarLine, right: EarLine): String =
        listOf(left, right).joinToString("|") { ear ->
            "${ear.song?.source?.apiValue}:${ear.song?.id}:${ear.isPlaying}:" +
                "${ear.queueIndex}/${ear.queueSize}:${ear.mode.name}"
        }
}
