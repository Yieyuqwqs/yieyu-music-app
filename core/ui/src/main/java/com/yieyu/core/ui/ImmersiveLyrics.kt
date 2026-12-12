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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.util.LyricTiming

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
 * 当前行对齐**屏幕正中心**（量根布局高与列表位置换算，见
 * [rememberLyricFollowState]），手动滚离时出现「回到当前行」按钮。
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
    val hasPreludeItem = showInterlude && activeIndex < 0
    val targetIndex = lyricLazyIndex(activeIndex, hasPreludeItem)

    // 当前行居中到屏幕正中心：先量视口，再量列表在根布局（窗口）中的
    // 位置，把屏幕中心换算进列表坐标。旧实现按视口中心居中，顶栏把
    // 视口往下推，当前行恒在屏幕中心下方约半个顶栏；180dp 内边距
    // 又小于半个视口，首/末行被滚动范围钳住根本到不了中心。
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val viewportDp = if (maxHeight.value.isFinite()) maxHeight else 360.dp
        val viewportPx = with(density) { viewportDp.toPx() }
        // 量到真实位置前先按视口中心，量到后跟随逻辑自动补正到屏幕中心
        var desiredCenterPx by remember(linesKey) { mutableFloatStateOf(-1f) }
        var measuredViewportPx by remember { mutableIntStateOf(0) }
        var measuredRootPx by remember { mutableIntStateOf(0) }
        val effectiveCenterPx =
            if (desiredCenterPx < 0f) viewportPx / 2f else desiredCenterPx
        val contentPaddingPx = lyricContentPaddingPx(viewportPx, effectiveCenterPx)
        val follow = rememberLyricFollowState(
            linesKey = linesKey,
            activeIndex = activeIndex,
            targetIndex = targetIndex,
            viewportPx = viewportPx,
            desiredCenterPx = effectiveCenterPx,
            contentPaddingPx = contentPaddingPx,
            estimatedItemPx = with(density) { 64.dp.toPx() },
            offCenterThresholdPx = with(density) { 20.dp.toPx() },
            animationEnabled = settings.lyricAnimationEnabled,
        )

        if (sortedLines.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("暂无歌词", color = baseColor.copy(alpha = 0.65f))
            }
            return@BoxWithConstraints
        }

        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { coordinates ->
                    val rootHeightPx = coordinates.findRootCoordinates().size.height
                    val listHeightPx = coordinates.size.height
                    // 只认结构性变化（首测/旋转/顶栏增减改了视口或根高）：
                    // 下拉收起、横滑分页的位移变换不改尺寸，不能让居中
                    // 目标跟着手指跑、跟页面位移反向抢滚动
                    if (desiredCenterPx < 0f ||
                        listHeightPx != measuredViewportPx ||
                        rootHeightPx != measuredRootPx
                    ) {
                        measuredViewportPx = listHeightPx
                        measuredRootPx = rootHeightPx
                        desiredCenterPx = lyricScreenCenterInListPx(
                            rootHeightPx = rootHeightPx,
                            listTopInRootPx = coordinates.positionInRoot().y,
                            viewportPx = listHeightPx.toFloat(),
                        )
                    }
                },
        ) {
            LazyColumn(
                state = follow.listState,
                modifier = Modifier.fillMaxSize().lyricEntrance(linesKey),
                // 左对齐大字（对齐参考截图）；上下内边距给足半屏量级，
                // 首/末行也能滚到屏幕正中心（见 lyricContentPaddingPx）
                contentPadding = PaddingValues(
                    vertical = with(density) { contentPaddingPx.toDp() },
                ),
                horizontalAlignment = Alignment.Start,
                // 行间间距随行距设置缩放（基准行距 1.45 时 ≈ 原 18dp）
                verticalArrangement = Arrangement.spacedBy(
                    (12.5f * settings.lyricLineSpacing).dp,
                ),
            ) {
                if (hasPreludeItem) {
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
                        holdRadius = follow.manualScrolling,
                        instantRadius = follow.programmaticScrolling,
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
            // 手动滚离当前行时出现：点按把当前行滚回屏幕正中心并恢复跟随；
            // 底部留白避开歌词模式底部控制区（状态槽+进度+控制行约 164dp）
            ReturnToCurrentLineButton(
                visible = follow.showReturnButton,
                onClick = follow::requestReturn,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 20.dp, bottom = 176.dp),
            )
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
