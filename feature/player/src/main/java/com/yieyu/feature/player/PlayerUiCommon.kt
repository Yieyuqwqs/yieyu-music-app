package com.yieyu.feature.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlinx.coroutines.flow.StateFlow

/**
 * 长标题跑马灯：装得下时静止单行，装不下才滚动（basicMarquee 自带判断）。
 * 播放页/MiniPlayer 共用，避免长歌名被省略号吃掉一半。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MarqueeText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
) {
    Text(
        text = text,
        style = style,
        color = color,
        fontWeight = fontWeight,
        textAlign = textAlign,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.basicMarquee(
            animationMode = MarqueeAnimationMode.Immediately,
            initialDelayMillis = 900,
            repeatDelayMillis = 1_400,
        ),
    )
}

/**
 * 单一播放时钟：把 250ms 一帧的 position tick 外推成帧级连续位置。
 *
 * 旧实现三处各写一份 Animatable 外推且参数不一致：进度条 target+250/250ms、
 * 逐字上色 target+260/520ms（外推速度只有一半，稳态滞后约 260ms）、
 * 歌词高亮/滚动直接用原始 tick（最多晚 250ms）。三者时钟源不同，
 * 切歌/换页时必然错位。现在播放页只建一个时钟，进度条、歌词高亮、
 * 逐字上色、间奏判定全部读同一个 [State]；MiniPlayer 用同一实现。
 *
 * 原理：锚点（采样位置 + 采样时刻 uptime）+ 帧时钟外推
 * display = anchor + (frameTime - anchorTime) * speed。
 * 每 tick 与播放器真实位置校准：小漂移只修正 65%（剩余下个 tick 继续收敛，
 * 不产生可见跳变），大漂移（seek/切歌/重播，>600ms）直接落点。
 * 暂停/缓冲（isPlaying=false）冻结在采样值不外推；倍速进外推公式，
 * 变速时先按旧速率结算锚点再换速率，不跳变。
 *
 * 收集 tick 在 LaunchedEffect 里做、不进组合：调用方（整页）不因 tick 重组，
 * 只有真正读 [State.value] 的叶子（进度条/当前歌词行）逐帧重组；
 * 歌词高亮行用 derivedStateOf 读它，只在换行时重组。
 *
 * @param resetKey 切歌标识（source|id）：变化时立即以新歌 tick 落点，
 *   不等漂移判定，避免新歌首帧还显示旧歌位置。
 */
@Composable
internal fun rememberSmoothPositionState(
    positionFlow: StateFlow<Long>,
    isPlaying: Boolean,
    speed: Float,
    resetKey: Any?,
): State<Long> {
    val clock = remember { PositionClock(positionFlow.value, SystemClock.uptimeMillis()) }
    val display = remember { mutableLongStateOf(positionFlow.value) }

    // tick 校准：resetKey 变化先落点再继续收集（collect 会立刻回放最新值）
    LaunchedEffect(positionFlow, resetKey) {
        clock.snapTo(positionFlow.value, SystemClock.uptimeMillis())
        display.longValue = positionFlow.value
        positionFlow.collect { sample ->
            val now = SystemClock.uptimeMillis()
            if (clock.calibrate(sample, now)) {
                display.longValue = clock.positionAt(now)
            }
        }
    }
    // 播放/暂停/变速：先按旧参数结算锚点，再换参数，位置连续
    LaunchedEffect(isPlaying, speed) {
        val now = SystemClock.uptimeMillis()
        clock.rebase(now, playing = isPlaying, speed = speed)
        display.longValue = clock.positionAt(now)
    }
    // 帧级外推：只在播放时请求帧，暂停不空转 Choreographer
    LaunchedEffect(isPlaying) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            withFrameMillis { frameTime ->
                display.longValue = clock.positionAt(frameTime)
            }
        }
    }
    return display
}

/** 锚点时钟本体（纯计算，可单测）；所有访问都在主线程（组合/帧回调） */
internal class PositionClock(initialMs: Long, nowUptimeMs: Long) {
    private var anchorPosMs: Double = initialMs.toDouble()
    private var anchorUptimeMs: Long = nowUptimeMs
    private var playing: Boolean = false
    private var speed: Float = 1f

    fun positionAt(uptimeMs: Long): Long {
        val pos = if (playing) {
            anchorPosMs + (uptimeMs - anchorUptimeMs) * speed.toDouble()
        } else {
            anchorPosMs
        }
        return pos.toLong().coerceAtLeast(0L)
    }

    /** 直接落点（切歌/seek/暂停采样） */
    fun snapTo(positionMs: Long, uptimeMs: Long) {
        anchorPosMs = positionMs.toDouble()
        anchorUptimeMs = uptimeMs
    }

    /**
     * 用播放器真实采样校准。返回是否需要立刻刷新显示
     * （暂停落点/大漂移落点时为 true；小漂移修正锚点后由帧外推自然带出）。
     */
    fun calibrate(sampleMs: Long, uptimeMs: Long): Boolean {
        if (!playing) {
            snapTo(sampleMs, uptimeMs)
            return true
        }
        val predicted = anchorPosMs + (uptimeMs - anchorUptimeMs) * speed.toDouble()
        val error = sampleMs - predicted
        return if (abs(error) > SNAP_THRESHOLD_MS) {
            snapTo(sampleMs, uptimeMs)
            true
        } else {
            // 只修正一部分：采样本身带几 ms 传输延迟，全量修正会把延迟抖动
            // 原样放大成显示抖动；65% 收敛两三个 tick 就贴回真实位置
            anchorPosMs = predicted + error * CORRECTION_RATIO
            anchorUptimeMs = uptimeMs
            false
        }
    }

    /** 播放状态/倍速变化：按旧参数结算到此刻，再切换参数 */
    fun rebase(uptimeMs: Long, playing: Boolean, speed: Float) {
        anchorPosMs = if (this.playing) {
            anchorPosMs + (uptimeMs - anchorUptimeMs) * this.speed.toDouble()
        } else {
            anchorPosMs
        }
        anchorUptimeMs = uptimeMs
        this.playing = playing
        this.speed = if (speed.isFinite() && speed > 0f) speed else 1f
    }

    private companion object {
        /** 超过这个漂移视为 seek/切歌，直接落点不平滑 */
        const val SNAP_THRESHOLD_MS = 600.0
        const val CORRECTION_RATIO = 0.65
    }
}

/** 缓冲 spinner（播放键/MiniPlayer/队列当前行共用同一视觉） */
@Composable
internal fun BufferingSpinner(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
) {
    CircularProgressIndicator(
        modifier = modifier.size(size),
        color = color,
        strokeWidth = 2.5.dp,
    )
}
