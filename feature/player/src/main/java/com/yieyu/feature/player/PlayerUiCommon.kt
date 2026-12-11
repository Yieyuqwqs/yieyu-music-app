package com.yieyu.feature.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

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
 * 把 250ms 一帧的进度 tick 插值成连续进度（进度条/时间标签用）。
 *
 * 只有调用它的叶子节点读动画值逐帧重组；seek/切歌（差值过大）直接落点，
 * 暂停时 snap 到真实位置不外推。
 */
@Composable
internal fun rememberInterpolatedPositionMs(positionMs: Long, isPlaying: Boolean): Long {
    val animated = remember { Animatable(positionMs.toFloat()) }
    LaunchedEffect(positionMs, isPlaying) {
        val target = positionMs.toFloat()
        when {
            !isPlaying -> animated.snapTo(target)
            abs(animated.value - target) > SEEK_SNAP_MS -> animated.snapTo(target)
            else -> animated.animateTo(
                targetValue = target + TICK_MS,
                animationSpec = tween(durationMillis = TICK_MS.toInt(), easing = LinearEasing),
            )
        }
    }
    return animated.value.toLong().coerceAtLeast(0L)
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

private const val TICK_MS = 250f
private const val SEEK_SNAP_MS = 1_500f
