package com.yieyu.feature.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.util.LyricTiming
import com.yieyu.core.ui.INTERLUDE_PRELUDE_KEY
import com.yieyu.core.ui.InterludeDots
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.WordByWordText
import com.yieyu.core.ui.lyricDepthBlur
import com.yieyu.core.ui.lyricEntrance
import com.yieyu.core.ui.lyricTypeScale
import com.yieyu.core.ui.toComposeFontFamily
import kotlinx.coroutines.delay

/**
 * 播放页滚动歌词窗：当前行居中高亮，逐字平滑上色。
 *
 * 颜色走主题令牌（不再用浅色主题色压深色底，对比度 ~2:1 的老问题）；
 * 动效与沉浸歌词共用一套设置：行缩放弹簧、非当前行景深模糊
 * （行距越远越糊，手动滚动时临时取消）、间奏呼吸点、点行 seek、
 * 手动滚动暂停跟随几秒后顺滑恢复、切歌入场。
 */
@Composable
fun LyricWindow(
    lyric: Lyric,
    positionMs: Long,
    modifier: Modifier = Modifier,
    height: androidx.compose.ui.unit.Dp = 150.dp,
    isPlaying: Boolean = true,
    onLineClick: ((Long) -> Unit)? = null,
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val typeScale = settings.lyricTypeScale()
    val lyricFontFamily = settings.lyricFontFamily.toComposeFontFamily()
    val lines = lyric.lines

    if (lines.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
            Text(
                text = "暂无歌词",
                fontSize = 13.sp,
                color = tokens.onBackgroundVariant,
            )
        }
        return
    }

    val activeIndex = remember(positionMs, lines) {
        lines.indexOfLast { it.timeMs <= positionMs }
    }
    val lyricKey = remember(lines) { lines.firstOrNull()?.let { "${it.timeMs}|${it.text}" } }
    val listState = androidx.compose.runtime.key(lyricKey) { rememberLazyListState() }

    // **停手后**才起 3 秒跟随计时：手指按住看歌词时跟随绝不抢滚动
    var followPausedUntil by remember(lyricKey) { mutableLongStateOf(0L) }
    var programmaticScroll by remember { mutableStateOf(false) }
    var fingerDown by remember { mutableStateOf(false) }
    var scrollInProgress by remember { mutableStateOf(false) }
    // 手动滚动中（手指按住或惯性滑动）临时取消景深模糊，停稳后恢复
    val manualScrolling by remember {
        derivedStateOf { fingerDown || (scrollInProgress && !programmaticScroll) }
    }
    LaunchedEffect(listState, lyricKey) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrollInProgress = it }
    }
    LaunchedEffect(listState, lyricKey) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> fingerDown = true
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    fingerDown = false
                    followPausedUntil = System.currentTimeMillis() + MANUAL_SCROLL_PAUSE_MS
                }
                else -> Unit
            }
        }
    }

    LaunchedEffect(activeIndex, lyricKey, followPausedUntil, fingerDown) {
        if (fingerDown) return@LaunchedEffect
        val waitMs = followPausedUntil - System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs)
        if (fingerDown) return@LaunchedEffect
        programmaticScroll = true
        try {
            val target = (activeIndex - 1).coerceAtLeast(0)
            if (settings.lyricAnimationEnabled) {
                listState.animateScrollToItem(target)
            } else {
                listState.scrollToItem(target)
            }
        } finally {
            programmaticScroll = false
        }
    }

    val nextLine = lines.getOrNull(activeIndex + 1)
    val currentLine = lines.getOrNull(activeIndex)
    val currentEndMs = currentLine?.let { line ->
        line.words.lastOrNull()?.let { last ->
            LyricTiming.wordEndMs(last.startMs, last.durationMs, null)
        } ?: nextLine?.timeMs
    }
    val showInterlude = LyricTiming.isInterlude(positionMs, currentEndMs, nextLine?.timeMs)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth().height(height).lyricEntrance(lyricKey ?: "lyric"),
        contentPadding = PaddingValues(vertical = 52.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showInterlude && activeIndex < 0) {
            item(key = INTERLUDE_PRELUDE_KEY) {
                InterludeDots(color = tokens.accent)
            }
        }
        itemsIndexed(lines, key = { index, line -> "$index|${line.timeMs}" }) { index, line ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val isActive = index == activeIndex
            val scale by animateFloatAsState(
                targetValue = if (isActive && settings.lyricAnimationEnabled) {
                    1f + 0.10f * settings.lyricAnimationIntensity
                } else {
                    1f
                },
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                label = "lyric-window-scale",
            )
            val distance = kotlin.math.abs(index - activeIndex)
            val alpha by animateFloatAsState(
                targetValue = when {
                    isActive -> 1f
                    distance == 1 -> 0.80f
                    distance == 2 -> 0.66f
                    else -> 0.52f
                },
                animationSpec = tween(if (settings.lyricAnimationEnabled) 300 else 0),
                label = "lyric-window-alpha",
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onLineClick != null) {
                            Modifier.clickable { onLineClick(line.timeMs) }
                        } else {
                            Modifier
                        },
                    )
                    // 景深模糊放在 padding 外层，模糊溢出有空间、不被行边界切掉
                    .lyricDepthBlur(distance = distance, suppressed = manualScrolling)
                    .padding(horizontal = 8.dp, vertical = (3.5f * typeScale.lineSpacing).dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    },
            ) {
                if (isActive && line.words.isNotEmpty()) {
                    WordByWordText(
                        words = line.words.map {
                            LyricWordUi(it.text, it.startMs, it.durationMs)
                        },
                        positionMs = positionMs,
                        isPlaying = isPlaying,
                        activeColor = tokens.accent,
                        dimColor = tokens.onBackground.copy(alpha = 0.5f),
                        fontSize = typeScale.windowActiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = lyricFontFamily,
                    )
                } else {
                    Text(
                        text = line.text,
                        fontSize = (if (isActive) {
                            typeScale.windowActiveSp
                        } else {
                            typeScale.windowInactiveSp
                        }).sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = lyricFontFamily,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isActive) tokens.accent else tokens.onBackground,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                line.translation?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.translationSp - 3f).coerceAtLeast(10f).sp,
                        fontFamily = lyricFontFamily,
                        color = tokens.onBackground.copy(alpha = if (isActive) 0.85f else 0.62f),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                line.roma?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
                        fontFamily = lyricFontFamily,
                        color = tokens.onBackground.copy(alpha = if (isActive) 0.7f else 0.55f),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (showInterlude && index == activeIndex) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    InterludeDots(color = tokens.accent)
                }
            }
            }
        }
    }
}

private const val MANUAL_SCROLL_PAUSE_MS = 3_000L
