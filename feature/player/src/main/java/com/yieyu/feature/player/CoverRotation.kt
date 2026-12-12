package com.yieyu.feature.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import kotlin.math.exp

/**
 * 圆形封面黑胶旋转的唯一出处：首页迷你播放器圆封面与播放页大圆
 * 共用同一套转速/启停手感，不各写一份（此前只有播放页接了旋转，
 * 首页圆封面是静态 CoverImage，所以首页看着「不会动」）。
 *
 * - 播放时匀速转，启停转速指数缓升/缓降（唱机感），不瞬间全速/急停；
 * - 暂停停在当前角度不回跳，恢复从原角度、原转速续转；
 * - 切歌不重置角度/转速：状态不按歌曲 key，封面图在旋转层内换，
 *   盘面连续转过切歌瞬间；
 * - 角度只写 [FloatState]、调用方只在 graphicsLayer 里读，逐帧只
 *   失效图层不重组子树，跟手拖动（迷你条横滑/上滑）不受影响；
 * - 暂停转速衰减到零后帧循环退出，不再逐帧请求 Choreographer。
 *
 * [isPlaying] 传播放意图（playWhenReady）：点播放立刻起转、点暂停
 * 立刻缓停，与播放/暂停图标同一口径，缓冲中也转（意图在播）。
 */
@Composable
internal fun rememberCoverRotation(isPlaying: Boolean): FloatState {
    val spin = remember { DiscSpinState() }
    val angle = remember { mutableFloatStateOf(spin.angleDeg) }
    // 单个 effect 同时管转速与角度积分：旧播放页实现是两个
    // LaunchedEffect(isPlaying) 分别驱动 spinSpeed Animatable 与帧
    // 循环，靠两者启动顺序默契配合；合成为一个后启停/快速连点
    // 播放暂停都只有一条状态线，没有竞态面。
    LaunchedEffect(isPlaying) {
        var lastMs = -1L
        while (isPlaying || spin.isSpinning) {
            val frameMs = withFrameMillis { it }
            if (lastMs >= 0L) {
                angle.floatValue = spin.advance(frameMs - lastMs, isPlaying)
            }
            lastMs = frameMs
        }
    }
    return angle
}

/**
 * 唱盘旋转状态机（纯计算，可单测）：角度 + 当前转速（0..1，
 * 1 = 全速）。所有访问都在主线程（帧回调）。
 */
internal class DiscSpinState {

    /** 当前角度，恒在 [0, 360)，整圈归零避免无限累积丢精度 */
    var angleDeg: Float = 0f
        private set

    /** 当前转速比例 0..1，启停时指数趋近目标，不跳变 */
    var speed: Float = 0f
        private set

    val isSpinning: Boolean get() = speed > STOP_EPSILON

    /**
     * 按一帧的真实间隔推进：转速先向目标（播放 1 / 暂停 0）缓动，
     * 角度按本帧平均转速积分。返回推进后的角度。
     *
     * [dtMs] 钳到 [MAX_FRAME_DT_MS]：卡顿一帧或切后台回来间隔再大，
     * 也只按一帧的量走，盘面不瞬移补转。
     */
    fun advance(dtMs: Long, playing: Boolean): Float {
        val dt = dtMs.coerceIn(0L, MAX_FRAME_DT_MS).toFloat()
        if (dt == 0f) return angleDeg
        val target = if (playing) 1f else 0f
        val before = speed
        speed += (target - speed) * (1f - exp(-dt / SPIN_TAU_MS))
        // 指数衰减永远到不了 0：低于阈值直接停稳，帧循环才能退出
        if (!playing && speed <= STOP_EPSILON) speed = 0f
        val averageSpeed = (before + speed) / 2f
        angleDeg = (angleDeg + dt * 360f / REVOLUTION_MS * averageSpeed) % 360f
        return angleDeg
    }

    companion object {
        /** 一圈时长：真 33 转太快看不清封面，取慢转的观感速度 */
        const val REVOLUTION_MS = 9_000f

        /** 转速缓动时间常数：约 3τ（≈480ms）到 95% 全速/停稳 */
        const val SPIN_TAU_MS = 160f

        /** 单帧最大推进间隔，防卡顿/回前台时角度跳变 */
        const val MAX_FRAME_DT_MS = 50L

        /** 停稳阈值：1% 转速直接停稳，剩余转角 < 0.07° 肉眼不可见，
         *  暂停约 0.7s 内彻底停住，不拖着帧循环空转一秒 */
        const val STOP_EPSILON = 0.01f
    }
}
