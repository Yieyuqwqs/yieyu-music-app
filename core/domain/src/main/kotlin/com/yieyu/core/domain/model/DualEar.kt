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
