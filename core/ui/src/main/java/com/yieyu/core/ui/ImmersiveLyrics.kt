package com.yieyu.core.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.util.LyricTiming
import kotlinx.coroutines.delay

/** 间奏呼吸点在歌词 LazyColumn 里的 item key（播放页歌词窗共用同一 key） */
const val INTERLUDE_PRELUDE_KEY = "interlude-prelude"

/** 一个字块的时间轴（逐字歌词）；为空表示这行只有行级时间 */
@Immutable
data class LyricWordUi(val text: String, val startMs: Long, val durationMs: Long = 0L)

@Immutable
data class LyricLineUi(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
    /** 音译（罗马音）；null = 这首没有 */
    val roma: String? = null,
    val words: List<LyricWordUi> = emptyList(),
)

/**
 * 全屏沉浸歌词。
 *
 * 动效（强度/开关在设置里，见 ThemeSettings.lyricAnimation*）：
 * 逐字平滑上色、当前行弹簧缩放、非当前行景深模糊（行距越远越糊，
 * 换行对焦过渡，手动滚动时临时取消）、按距离衰减透明度、译文/音译淡入、
 * 间奏呼吸点、切歌入场、点行 seek、手动滚动暂停跟随并顺滑恢复。
 * 动画只走 graphicsLayer / Animatable，逐字上色只重组当前行叶子节点。
 *
 * 颜色默认走主题令牌（自定义背景图上也可读）；调用方传 [highlight] 可覆盖高亮色，
 * 非高亮色仍按令牌的 onBackground 派生，不写死白色。
 */
@Composable
fun ImmersiveLyrics(
    lines: List<LyricLineUi>,
    positionState: State<Long>,
    modifier: Modifier = Modifier,
    highlight: Color? = null,
    onLineClick: ((Long) -> Unit)? = null,
    /** 歌手名（合唱双色判定用）；不传则只认歌词自带标记 */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val activeColor = highlight ?: tokens.accent
    val baseColor = tokens.onBackground

    val sortedLines = remember(lines) { lines.sortedBy { it.timeMs } }
    val display = rememberLyricDisplay(sortedLines, artist)
    val linesKey = remember(sortedLines) { sortedLines.hashCode() }
    // 高亮行用 derivedStateOf 读单一时钟：时钟逐帧走，这里只在换行时重组。
    // 旧实现 positionMs 是 Long 参数，tick 每 250ms 让整列+所有可见行重组，
    // 且高亮比插值后的进度条晚最多一个 tick。
    val activeIndex by remember(sortedLines) {
        derivedStateOf { activeLineIndex(sortedLines, positionState.value) }
    }
    // 首帧就落在当前行附近：旧实现从第 0 行 animateScroll 过来，
    // 进页面/切歌时歌词要滑半天才对齐。linesKey 变（切歌/歌词后到）重建。
    val listState = key(linesKey) {
        rememberLazyListState(
            initialFirstVisibleItemIndex = (activeIndex - 1).coerceAtLeast(0),
        )
    }

    // 手动滑动后暂停自动跟随，**停手后**才起 3 秒计时再顺滑滑回当前行。
    // 旧实现滚动一开始就计时：手指按住看歌词超过 3 秒，跟随会跟手指抢滚动。
    var followPausedUntil by remember(linesKey) { mutableLongStateOf(0L) }
    var programmaticScroll by remember { mutableStateOf(false) }
    var fingerDown by remember { mutableStateOf(false) }
    var scrollInProgress by remember { mutableStateOf(false) }
    // 手动滚动中（手指按住或惯性滑动）临时取消景深模糊，停稳后恢复
    val manualScrolling by remember {
        derivedStateOf { fingerDown || (scrollInProgress && !programmaticScroll) }
    }
    // 程序跟随滚动中：模糊半径直接落档，不与滚动动画叠逐帧 effect 切换
    val programmaticScrolling = scrollInProgress && !manualScrolling
    LaunchedEffect(listState, linesKey) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrollInProgress = it }
    }
    LaunchedEffect(listState, linesKey) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> fingerDown = true
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    fingerDown = false
                    // 停手这一刻才起跟随计时
                    followPausedUntil = System.currentTimeMillis() + MANUAL_SCROLL_PAUSE_MS
                }
                else -> Unit
            }
        }
    }

    // 当前行居中：scrollOffset 是相对「内容起点（含 contentPadding）」的，
    // 旧实现 -viewport/3 没扣 180dp 顶部 padding，当前行实际落在约 60% 高度
    // （真机截图）。正确偏移 = -(视口一半 - 行高一半 - 顶部 padding)。
    val density = LocalDensity.current
    val topPaddingPx = with(density) { LYRIC_CONTENT_PADDING_DP.dp.roundToPx() }
    var firstFollowDone by remember(linesKey) { mutableStateOf(false) }
    LaunchedEffect(linesKey, activeIndex, followPausedUntil, fingerDown) {
        if (sortedLines.isEmpty() || fingerDown) return@LaunchedEffect
        val waitMs = followPausedUntil - System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs)
        // 等待期间手指又按上了：本 effect 会因 fingerDown 变化重启，
        // 这里再兜一层，避免 delay 刚结束与重启之间的竞态抢滚动
        if (fingerDown) return@LaunchedEffect
        programmaticScroll = true
        try {
            val target = activeIndex.coerceAtLeast(0)
            val viewport = listState.layoutInfo.viewportSize.height
            // 以可见项实际 offset 为准校正居中，不猜 scrollOffset 与
            // contentPadding 的叠加语义（旧 -viewport/3 落在约 60% 高度）
            fun centerDelta(): Float? {
                val item = listState.layoutInfo.visibleItemsInfo
                    .firstOrNull { it.index == target } ?: return null
                return (item.offset - (viewport / 2 - item.size / 2)).toFloat()
            }
            val firstVisible = listState.firstVisibleItemIndex
            val animate = firstFollowDone && settings.lyricAnimationEnabled &&
                kotlin.math.abs(target - firstVisible) <= 6
            if (centerDelta() == null) {
                // 目标不在可见区：先粗落点（估算偏移），再按实际 offset 校正
                val itemHeight = with(density) { 64.dp.roundToPx() }
                listState.scrollToItem(
                    target,
                    scrollOffset = -(viewport / 2 - itemHeight / 2 - topPaddingPx),
                )
            }
            centerDelta()?.let { delta ->
                if (kotlin.math.abs(delta) > 1f) {
                    if (animate) {
                        listState.animateScrollBy(delta, tween(durationMillis = 380))
                    } else {
                        listState.scrollBy(delta)
                    }
                }
            }
            firstFollowDone = true
        } finally {
            programmaticScroll = false
        }
    }

    if (sortedLines.isEmpty()) {
        Box(modifier.fillMaxSize(), Alignment.Center) {
            Text("暂无歌词", color = baseColor.copy(alpha = 0.65f))
        }
        return
    }

    val showInterlude by remember(sortedLines, activeIndex) {
        derivedStateOf {
            val nextLine = sortedLines.getOrNull(activeIndex + 1)
            val currentLine = sortedLines.getOrNull(activeIndex)
            val currentEndMs = currentLine?.let { line ->
                line.words.lastOrNull()?.let { last ->
                    LyricTiming.wordEndMs(last.startMs, last.durationMs, null)
                } ?: nextLine?.timeMs
            }
            LyricTiming.isInterlude(
                positionMs = positionState.value,
                currentLineEndMs = currentEndMs,
                nextLineStartMs = nextLine?.timeMs,
            )
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().lyricEntrance(linesKey),
        // 左对齐大字（对齐参考截图）；顶部 180dp 内边距保证首行避开状态栏/顶栏
        contentPadding = PaddingValues(vertical = LYRIC_CONTENT_PADDING_DP.dp),
        horizontalAlignment = Alignment.Start,
        // 行间间距随行距设置缩放（基准行距 1.45 时 ≈ 原 18dp）
        verticalArrangement = Arrangement.spacedBy(
            (12.5f * settings.lyricLineSpacing).dp,
        ),
    ) {
        if (showInterlude && activeIndex < 0) {
            // 前奏：呼吸点在第一行上方
            item(key = INTERLUDE_PRELUDE_KEY) {
                Box(
                    Modifier.fillMaxWidth().padding(start = 24.dp, bottom = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    InterludeDots(color = activeColor)
                }
            }
        }
        itemsIndexed(sortedLines, key = { index, line -> "${line.timeMs}#$index" }) { index, line ->
            Column(horizontalAlignment = Alignment.Start) {
            val isActive = index == activeIndex
            val distance = kotlin.math.abs(index - activeIndex)
            val currentOnLineClick by rememberUpdatedState(onLineClick)
            LyricLineItem(
                line = line,
                displayText = display.displayText(index, line.text),
                voice = display.voiceAt(index),
                secondVoiceColor = display.secondVoiceColor,
                showTranslation = display.showTranslation,
                showRoma = display.showRoma,
                showPinyin = display.showPinyin,
                isActive = isActive,
                distance = distance,
                positionState = positionState,
                activeColor = activeColor,
                baseColor = baseColor,
                animationEnabled = settings.lyricAnimationEnabled,
                intensity = settings.lyricAnimationIntensity,
                typeScale = settings.lyricTypeScale(),
                fontFamily = rememberLyricFontFamily(settings),
                holdRadius = manualScrolling,
                instantRadius = programmaticScrolling,
                onClick = if (onLineClick != null) {
                    remember(line.timeMs) { { currentOnLineClick?.invoke(line.timeMs) } }
                } else {
                    null
                },
            )
            if (showInterlude && index == activeIndex) {
                // 间奏：呼吸点跟在刚唱完的当前行之后、下一行之前
                Box(
                    Modifier.fillMaxWidth().padding(start = 24.dp, top = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    InterludeDots(color = activeColor)
                }
            }
            }
        }
    }
}

@Composable
private fun LyricLineItem(
    line: LyricLineUi,
    displayText: String,
    voice: com.yieyu.core.domain.util.DuetVoice,
    secondVoiceColor: Color,
    showTranslation: Boolean,
    showRoma: Boolean,
    showPinyin: Boolean,
    isActive: Boolean,
    distance: Int,
    positionState: State<Long>,
    activeColor: Color,
    baseColor: Color,
    animationEnabled: Boolean,
    intensity: Float,
    typeScale: LyricTypeScale,
    fontFamily: FontFamily,
    holdRadius: Boolean,
    instantRadius: Boolean,
    onClick: (() -> Unit)?,
) {
    // Apple Music 焦点梯度：当前行缩放约 1.08、alpha=1；邻行 0.5、d2=0.35、远行 0.25。
    // alpha/scale 以 State 传给焦点层，只在 graphicsLayer 阶段读，不重组行内容。
    val targetScale = if (isActive) 1f + 0.08f * intensity else 1f
    val scale = animateFloatAsState(
        targetValue = if (animationEnabled) targetScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "lyric-scale",
    )
    val alpha = animateFloatAsState(
        targetValue = LyricTiming.depthAlpha(distance),
        animationSpec = tween(durationMillis = if (animationEnabled) 320 else 0),
        label = "lyric-alpha",
    )

    // 合唱双色：第一声部左对齐用强调色，第二声部右对齐用派生色，
    // 合唱行（BOTH）保持原左对齐。非当前行也带声部色（弱化），
    // 一眼能看出接下来谁唱；当前行声部色全亮。
    val isSecondVoice = voice == com.yieyu.core.domain.util.DuetVoice.SECOND
    val voiceColor = when (voice) {
        com.yieyu.core.domain.util.DuetVoice.FIRST -> activeColor
        com.yieyu.core.domain.util.DuetVoice.SECOND -> secondVoiceColor
        com.yieyu.core.domain.util.DuetVoice.BOTH -> activeColor
    }
    val textAlign = if (isSecondVoice) TextAlign.End else TextAlign.Start
    val pinyin = rememberPinyinLine(displayText, showPinyin)

    Column(
        horizontalAlignment = if (isSecondVoice) Alignment.End else Alignment.Start,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.highlightClickable(shape = YieYuShapes.medium, clip = false, onClick = onClick)
                } else {
                    Modifier
                },
            )
            // 焦点层（模糊+alpha+缩放一个 graphicsLayer）放在 padding 外层，
            // 模糊溢出有空间、不被行边界切掉
            .lyricFocusLayer(
                distance = distance,
                alpha = alpha,
                scale = scale,
                holdRadius = holdRadius,
                instantRadius = instantRadius,
            )
            .padding(
                start = if (isSecondVoice) 64.dp else 24.dp,
                top = 4.dp,
                end = if (isSecondVoice) 24.dp else 28.dp,
                bottom = 4.dp,
            ),
    ) {
        // 拼音注音在汉字行上方小字；表外字保留原字，无可注汉字时整行不出现
        pinyin?.let { text ->
            Text(
                text = text,
                fontSize = typeScale.romaSp.sp,
                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                fontFamily = fontFamily,
                color = baseColor.copy(alpha = if (isActive) 0.75f else 0.55f),
                textAlign = textAlign,
            )
        }
        if (isActive && line.words.isNotEmpty()) {
            WordByWordText(
                words = line.words,
                positionState = positionState,
                activeColor = voiceColor,
                dimColor = baseColor.copy(alpha = 0.45f),
                fontSize = typeScale.immersiveSp.sp,
                lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                fontFamily = fontFamily,
            )
        } else {
            Text(
                text = displayText,
                fontSize = typeScale.immersiveSp.sp,
                lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                fontFamily = fontFamily,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    isActive -> voiceColor
                    voice == com.yieyu.core.domain.util.DuetVoice.BOTH -> baseColor
                    else -> voiceColor.copy(alpha = 0.8f)
                },
                textAlign = textAlign,
            )
        }
        // 译文 / 音译只在当前行展开，淡入 + 纵向展开，不挤跳版式；
        // 开关关掉时整段不出现（缺译文的行本来就不显示，不编造）
        AnimatedVisibility(
            visible = isActive && showTranslation && line.translation != null,
            enter = fadeIn(tween(300)) + expandVertically(tween(300)),
            exit = fadeOut(tween(200)) + shrinkVertically(tween(200)),
        ) {
            Text(
                text = line.translation.orEmpty(),
                fontSize = typeScale.translationSp.sp,
                lineHeight = typeScale.lineHeightSp(typeScale.translationSp).sp,
                fontFamily = fontFamily,
                color = voiceColor.copy(alpha = 0.82f),
                textAlign = textAlign,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        AnimatedVisibility(
            visible = isActive && showRoma && line.roma != null,
            enter = fadeIn(tween(300)) + expandVertically(tween(300)),
            exit = fadeOut(tween(200)) + shrinkVertically(tween(200)),
        ) {
            Text(
                text = line.roma.orEmpty(),
                fontSize = typeScale.romaSp.sp,
                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                fontFamily = fontFamily,
                color = baseColor.copy(alpha = 0.68f),
                textAlign = textAlign,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
        // 非当前行也保留译文的弱提示，避免滚动时信息忽有忽无
        if (!isActive && showTranslation) {
            line.translation?.let { text ->
                Text(
                    text = text,
                    fontSize = typeScale.romaSp.sp,
                    lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                    fontFamily = fontFamily,
                    color = baseColor.copy(alpha = 0.55f),
                    textAlign = textAlign,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

private const val MANUAL_SCROLL_PAUSE_MS = 3_000L

/** 歌词列表上下内边距：首/末行也能滚到视口中部；居中偏移计算要扣它 */
private const val LYRIC_CONTENT_PADDING_DP = 180

/** 当前行二分查找：derivedStateOf 每帧求值，不能线性扫全表 */
fun activeLineIndex(lines: List<LyricLineUi>, positionMs: Long): Int {
    var lo = 0
    var hi = lines.size - 1
    var result = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].timeMs <= positionMs) {
            result = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return result
}
