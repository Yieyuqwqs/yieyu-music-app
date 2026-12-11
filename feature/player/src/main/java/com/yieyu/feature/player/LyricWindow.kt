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
import androidx.compose.runtime.State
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
import com.yieyu.core.ui.activeLineIndex
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.lyricFocusLayer
import com.yieyu.core.ui.lyricEntrance
import com.yieyu.core.ui.lyricTypeScale
import com.yieyu.core.ui.rememberLyricDisplay
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.rememberPinyinLine
import com.yieyu.core.domain.util.DuetVoice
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
    positionState: State<Long>,
    modifier: Modifier = Modifier,
    height: androidx.compose.ui.unit.Dp = 150.dp,
    onLineClick: ((Long) -> Unit)? = null,
    /** 歌手名（合唱双色判定用） */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val typeScale = settings.lyricTypeScale()
    val lyricFontFamily = rememberLyricFontFamily(settings)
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

    // 与沉浸歌词同一套：单一时钟 + derivedStateOf 换行才重组 + 首帧落在当前行
    val uiLines = remember(lines) {
        lines.map { LyricLineUi(it.timeMs, it.text, it.translation, it.roma) }
    }
    // 译文/罗马音/拼音/合唱双色四开关与沉浸歌词同一判定
    val display = rememberLyricDisplay(uiLines, artist)
    val activeIndex by remember(uiLines) {
        derivedStateOf { activeLineIndex(uiLines, positionState.value) }
    }
    val lyricKey = remember(lines) { lines.firstOrNull()?.let { "${it.timeMs}|${it.text}" } }
    val listState = androidx.compose.runtime.key(lyricKey) {
        rememberLazyListState(
            initialFirstVisibleItemIndex = (activeIndex - 1).coerceAtLeast(0),
        )
    }

    // **停手后**才起 3 秒跟随计时：手指按住看歌词时跟随绝不抢滚动
    var followPausedUntil by remember(lyricKey) { mutableLongStateOf(0L) }
    var programmaticScroll by remember { mutableStateOf(false) }
    var fingerDown by remember { mutableStateOf(false) }
    var scrollInProgress by remember { mutableStateOf(false) }
    // 手动滚动中冻结模糊半径，程序跟随滚动中半径直接落档（见 lyricFocusLayer）
    val manualScrolling by remember {
        derivedStateOf { fingerDown || (scrollInProgress && !programmaticScroll) }
    }
    val programmaticScrolling = scrollInProgress && !manualScrolling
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
            if (settings.lyricAnimationEnabled &&
                kotlin.math.abs(target - listState.firstVisibleItemIndex) <= 6
            ) {
                listState.animateScrollToItem(target)
            } else {
                listState.scrollToItem(target)
            }
        } finally {
            programmaticScroll = false
        }
    }

    val showInterlude by remember(lines, activeIndex) {
        derivedStateOf {
            val nextLine = lines.getOrNull(activeIndex + 1)
            val currentLine = lines.getOrNull(activeIndex)
            val currentEndMs = currentLine?.let { line ->
                line.words.lastOrNull()?.let { last ->
                    LyricTiming.wordEndMs(last.startMs, last.durationMs, null)
                } ?: nextLine?.timeMs
            }
            LyricTiming.isInterlude(positionState.value, currentEndMs, nextLine?.timeMs)
        }
    }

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
            val scale = animateFloatAsState(
                targetValue = if (isActive && settings.lyricAnimationEnabled) {
                    1f + 0.08f * settings.lyricAnimationIntensity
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
            val alpha = animateFloatAsState(
                targetValue = LyricTiming.depthAlpha(distance),
                animationSpec = tween(if (settings.lyricAnimationEnabled) 320 else 0),
                label = "lyric-window-alpha",
            )
            val voice = display.voiceAt(index)
            val voiceColor = when (voice) {
                DuetVoice.FIRST, DuetVoice.BOTH -> tokens.accent
                DuetVoice.SECOND -> display.secondVoiceColor
            }
            val lineAlign = when (voice) {
                DuetVoice.FIRST -> TextAlign.Start
                DuetVoice.SECOND -> TextAlign.End
                DuetVoice.BOTH -> TextAlign.Center
            }
            val displayText = display.displayText(index, line.text)
            val pinyin = rememberPinyinLine(displayText, display.showPinyin)
            Column(
                horizontalAlignment = when (voice) {
                    DuetVoice.FIRST -> Alignment.Start
                    DuetVoice.SECOND -> Alignment.End
                    DuetVoice.BOTH -> Alignment.CenterHorizontally
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onLineClick != null) {
                            Modifier.clickable { onLineClick(line.timeMs) }
                        } else {
                            Modifier
                        },
                    )
                    // 焦点层（模糊+alpha+缩放一个 graphicsLayer）放 padding 外层
                    .lyricFocusLayer(
                        distance = distance,
                        alpha = alpha,
                        scale = scale,
                        holdRadius = manualScrolling,
                        instantRadius = programmaticScrolling,
                    )
                    .padding(
                        start = if (voice == DuetVoice.SECOND) 56.dp else 8.dp,
                        end = if (voice == DuetVoice.FIRST) 56.dp else 8.dp,
                        top = (3.5f * typeScale.lineSpacing).dp,
                        bottom = (3.5f * typeScale.lineSpacing).dp,
                    ),
            ) {
                pinyin?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
                        fontFamily = lyricFontFamily,
                        color = tokens.onBackground.copy(
                            alpha = if (isActive) 0.75f else 0.55f,
                        ),
                        textAlign = lineAlign,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isActive && line.words.isNotEmpty()) {
                    WordByWordText(
                        words = line.words.map {
                            LyricWordUi(it.text, it.startMs, it.durationMs)
                        },
                        positionState = positionState,
                        activeColor = voiceColor,
                        dimColor = tokens.onBackground.copy(alpha = 0.5f),
                        fontSize = typeScale.windowActiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = lyricFontFamily,
                    )
                } else {
                    Text(
                        text = displayText,
                        fontSize = (if (isActive) {
                            typeScale.windowActiveSp
                        } else {
                            typeScale.windowInactiveSp
                        }).sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = lyricFontFamily,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                        color = when {
                            isActive -> voiceColor
                            voice == DuetVoice.BOTH -> tokens.onBackground
                            else -> voiceColor.copy(alpha = 0.8f)
                        },
                        textAlign = lineAlign,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (display.showTranslation) line.translation?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.translationSp - 3f).coerceAtLeast(10f).sp,
                        fontFamily = lyricFontFamily,
                        color = tokens.onBackground.copy(alpha = if (isActive) 0.85f else 0.62f),
                        textAlign = lineAlign,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (display.showRoma) line.roma?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
                        fontFamily = lyricFontFamily,
                        color = tokens.onBackground.copy(alpha = if (isActive) 0.7f else 0.55f),
                        textAlign = lineAlign,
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
