package com.yieyu.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricScrollAlignRule
import com.yieyu.core.domain.model.LyricTextAlign
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.util.DuetVoice
import com.yieyu.core.domain.util.LyricTiming

/** 间奏呼吸点槽位标识（锚点列槽位 0，播放页歌词窗共用口径） */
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

/** 全屏沉浸歌词。 */
@Composable
fun ImmersiveLyrics(
    lines: List<LyricLineUi>,
    positionState: State<Long>,
    modifier: Modifier = Modifier,
    highlight: Color? = null,
    onLineClick: ((Long) -> Unit)? = null,
    /** 双击歌词切播放/暂停；设置关掉时不挂双击手势 */
    onDoubleTapToggle: (() -> Unit)? = null,
    /** 歌手名（合唱双色判定用）；不传则只认歌词自带标记 */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    // 换行重组时不重算词色：只随令牌/高亮覆盖变化
    val wordColors = remember(tokens, highlight) {
        settings.lyricWordColors(tokens.accent, tokens.onBackground, highlight)
    }
    val activeColor = wordColors.sung
    val baseColor = tokens.onBackground
    val lyricFontFamily = rememberLyricFontFamily(settings)

    // 全局偏移叠加在播放位置上（正=歌词提前）：当前行/间奏/逐字共用同一偏移时钟
    val offsetPositionState = remember(positionState, settings.lyricGlobalOffsetMs) {
        derivedStateOf {
            lyricOffsetPositionMs(positionState.value, settings.lyricGlobalOffsetMs)
        }
    }
    val sortedLines = remember(lines) { lines.sortedBy { it.timeMs } }
    val display = rememberLyricDisplay(sortedLines, artist)
    val linesKey = remember(sortedLines) { sortedLines.hashCode() }
    // 高亮行用 derivedStateOf 读单一时钟：时钟逐帧走，这里只在换行时重组。
    val activeIndex by remember(sortedLines) {
        derivedStateOf { activeLineIndex(sortedLines, offsetPositionState.value) }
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
                positionMs = offsetPositionState.value,
                currentLineEndMs = currentEndMs,
                nextLineStartMs = nextLine?.timeMs,
            )
        }
    }
    // 前奏槽位恒占锚点列槽位 0（恒高）：间奏点出现/消失只改透明度，
    // 不插入/移除槽位把整列上下推
    val doubleTapToggle = onDoubleTapToggle
        ?.takeIf { display.doubleTapToggleEnabled }

    // 当前行落点：先量视口，再量列表在根布局（窗口）中的位置，参照中心与偏移基准的策略换算见
    // lyricDesiredCenterPx。
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        var measuredViewportPx by remember { mutableIntStateOf(0) }
        var measuredRootPx by remember { mutableIntStateOf(0) }
        var listTopInRootPx by remember { mutableFloatStateOf(0f) }
        val viewportDp = when {
            maxHeight.value.isFinite() -> maxHeight
            else -> 360.dp
        }
        // 视口高以实测列表高为准（与 listTop/root 同一次测量、同一坐标系），约束高只作首帧未测量时的兜底：
        // 两套口径不一致时目标中心钳制/内边距会按错的视口算，当前行落点整体偏掉一截还查不出公式问题
        val viewportPx = measuredViewportPx.takeIf { it > 0 }?.toFloat()
            ?: with(density) { viewportDp.toPx() }
        val desiredCenterPx = lyricDesiredCenterPx(
            basis = settings.lyricCenterBasis,
            reference = settings.lyricCenterReference,
            offsetPercent = settings.lyricCenterOffsetPercent,
            viewportPx = viewportPx,
            rootHeightPx = measuredRootPx,
            listTopInRootPx = listTopInRootPx,
        )
        // 行间间距随行距设置缩放（基准行距 1.45 时 ≈ 原 18dp），
        // 喂锚点列累加 tops[]，与行内排版同一数值不漂移
        val itemSpacingDp = (12.5f * settings.lyricLineSpacing).dp
        // 手动浏览状态由锚点列回报：浏览清晰（模糊清零/透明拉满）用
        var manualScrolling by remember(linesKey) { mutableStateOf(false) }
        val browsingClear = manualScrolling && settings.lyricBrowseClearEnabled

        when {
            sortedLines.isEmpty() -> {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("暂无歌词", color = baseColor.copy(alpha = 0.65f))
                }
                return@BoxWithConstraints
            }
            else -> Unit
        }

        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { coordinates ->
                    val rootHeightPx = coordinates.findRootCoordinates().size.height
                    val listHeightPx = coordinates.size.height
                    val listTopPx = coordinates.positionInRoot().y
                    // 测量必须自愈、不能首测锁死：旧守卫只在尺寸变化时更新 listTop，首测若落在分页缩放/入场位移期间，
                    // 之后尺寸不变就永远用着错位的 listTop，屏幕中心换算长期偏一截、当前行不在正中心。
                    when {
                        listHeightPx != measuredViewportPx ||
                            rootHeightPx != measuredRootPx ||
                            kotlin.math.abs(listTopPx - listTopInRootPx) > 1f -> {
                            measuredViewportPx = listHeightPx
                            measuredRootPx = rootHeightPx
                            listTopInRootPx = listTopPx
                        }
                        else -> Unit
                    }
                },
        ) {
            LyricAnchorColumn(
                linesKey = linesKey,
                lineCount = sortedLines.size,
                activeIndex = activeIndex,
                anchorPx = desiredCenterPx,
                viewportPx = viewportPx,
                estimatedLinePx = with(density) { 64.dp.toPx() },
                preludeHeightPx = with(density) { 22.dp.toPx() },
                itemSpacingPx = with(density) { itemSpacingDp.toPx() },
                animationEnabled = settings.lyricAnimationEnabled,
                scrollDurationMs = settings.lyricScrollDurationMs,
                staggerEnabled = settings.lyricStaggerScrollEnabled,
                staggerDelayMs = settings.lyricStaggerDelayMs,
                modifier = Modifier.fillMaxSize()
                    .lyricEntrance(linesKey, surface = "immersive"),
                onManualScrollingChanged = { manualScrolling = it },
                preludeContent = {
                    Box(
                        Modifier.fillMaxWidth().height(22.dp)
                            .padding(start = 24.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val preludeAlpha by animateFloatAsState(
                            targetValue = when {
                                showInterlude && activeIndex < 0 -> 1f
                                else -> 0f
                            },
                            animationSpec = tween(300),
                            label = "prelude-dots",
                        )
                        Box(Modifier.graphicsLayer { alpha = preludeAlpha }) {
                            InterludeDots(color = activeColor, visible = preludeAlpha > 0f)
                        }
                    }
                },
            ) { index, manual, programmatic ->
                val line = sortedLines[index]
                Column(horizontalAlignment = Alignment.Start) {
                    val isActive = index == activeIndex
                    val currentOnLineClick by rememberUpdatedState(onLineClick)
                    val currentDoubleTap by rememberUpdatedState(doubleTapToggle)
                    LyricLineItem(
                        line = line,
                        displayText = display.displayText(index, line.text),
                        display = display,
                        voice = display.voiceAt(index),
                        isActive = isActive,
                        distance = kotlin.math.abs(index - activeIndex),
                        positionState = offsetPositionState,
                        activeColor = activeColor,
                        unsungColor = wordColors.unsung,
                        baseColor = baseColor,
                        typeScale = settings.lyricTypeScale(),
                        fontFamily = lyricFontFamily,
                        holdRadius = manual,
                        instantRadius = programmatic,
                        browsingClear = browsingClear,
                        onSeek = onLineClick?.let {
                            remember(line.timeMs) {
                                { currentOnLineClick?.invoke(line.timeMs) }
                            }
                        },
                        onDoubleTapToggle = doubleTapToggle?.let {
                            remember { { currentDoubleTap?.invoke() } }
                        },
                    )
                    // 间奏呼吸点不占布局高：恒高槽位并入行高会让锚点对齐的行中心偏上半个槽位。零高溢出绘制在行间距里，
                    // 只淡入淡出不推行
                    Box(
                        Modifier.fillMaxWidth().height(0.dp)
                            .padding(start = 24.dp),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        val dotsAlpha by animateFloatAsState(
                            targetValue = when {
                                showInterlude && isActive -> 1f
                                else -> 0f
                            },
                            animationSpec = tween(300),
                            label = "interlude-dots",
                        )
                        Box(Modifier.graphicsLayer { alpha = dotsAlpha }) {
                            InterludeDots(color = activeColor, visible = dotsAlpha > 0f)
                        }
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
    display: LyricDisplayState,
    voice: DuetVoice,
    isActive: Boolean,
    distance: Int,
    positionState: State<Long>,
    activeColor: Color,
    unsungColor: Color,
    baseColor: Color,
    typeScale: LyricTypeScale,
    fontFamily: FontFamily,
    holdRadius: Boolean,
    instantRadius: Boolean,
    browsingClear: Boolean,
    onSeek: (() -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
) {
    val settings = LocalYieYuTokens.current.settings
    // Apple Music 焦点梯度：当前行缩放约 1.08、alpha=1；邻行 0.5、d2=0.35、
    // 远行 0.25。
    val scale = animateFloatAsState(
        targetValue = when {
            isActive && settings.lyricAnimationEnabled ->
                1f + 0.08f * settings.lyricAnimationIntensity
            else -> 1f
        },
        // 无过冲 tween：弹簧回弹会让当前行放大后又缩回去，看着像回跳；
        // 级联延迟与锚点 ripple 同口径，远行晚出发不叠第二层位移
        animationSpec = tween(
            durationMillis = when {
                settings.lyricAnimationEnabled -> 320
                else -> 0
            },
            delayMillis = lyricRippleDelayMs(
                distance = distance,
                staggerDelayMs = settings.lyricStaggerDelayMs,
                enabled = settings.lyricAnimationEnabled &&
                    settings.lyricStaggerScrollEnabled && !browsingClear,
            ).toInt(),
        ),
        label = "lyric-scale",
    )
    val alpha = animateFloatAsState(
        targetValue = when {
            browsingClear -> 1f
            else -> LyricTiming.depthAlpha(distance)
        },
        animationSpec = tween(
            durationMillis = when {
                settings.lyricAnimationEnabled -> 320
                else -> 0
            },
            // 透明度阶梯级联延迟与锚点 ripple 同口径；
            // 浏览清晰拉满不延迟，找词不靠等
            delayMillis = lyricRippleDelayMs(
                distance = distance,
                staggerDelayMs = settings.lyricStaggerDelayMs,
                enabled = settings.lyricAnimationEnabled &&
                    settings.lyricStaggerScrollEnabled && !browsingClear,
            ).toInt(),
        ),
        label = "lyric-alpha",
    )
    // 交错感由锚点列 ripple 延迟承担（每行 Animatable 晚出发），
    // 行内不再叠加一层位移跟锚点打架

    // 合唱双色：第一声部左对齐用强调色，第二声部右对齐用派生色，合唱行（BOTH）保持原左对齐。非当前行也带声部色（弱化），
    // 一眼能看出接下来谁唱；当前行声部色全亮。
    val isSecondVoice = voice == DuetVoice.SECOND
    val voiceColor = when (voice) {
        DuetVoice.FIRST, DuetVoice.BOTH -> activeColor
        DuetVoice.SECOND -> display.secondVoiceColor
    }
    val currentColor = voiceColor
    // 对齐：滚动规则优先，FOLLOW 跟随文字对齐；合唱第二声部恒右
    val effectiveAlign = when (settings.lyricScrollAlignRule) {
        LyricScrollAlignRule.FOLLOW -> settings.lyricTextAlign
        LyricScrollAlignRule.CENTER -> LyricTextAlign.CENTER
        LyricScrollAlignRule.LEFT -> LyricTextAlign.LEFT
    }
    val textAlign = when {
        isSecondVoice -> TextAlign.End
        else -> when (effectiveAlign) {
            LyricTextAlign.LEFT -> TextAlign.Start
            LyricTextAlign.CENTER -> TextAlign.Center
            LyricTextAlign.RIGHT -> TextAlign.End
        }
    }
    val rowAlignment = when {
        isSecondVoice -> Alignment.End
        else -> when (effectiveAlign) {
            LyricTextAlign.LEFT -> Alignment.Start
            LyricTextAlign.CENTER -> Alignment.CenterHorizontally
            LyricTextAlign.RIGHT -> Alignment.End
        }
    }
    val furigana = rememberFurigana(displayText, line.roma, display.furiganaMode)
    val mainText = furigana?.mainText ?: displayText
    val backingSegments = rememberBackingSegments(
        mainText,
        display.backingMarkerEnabled,
    )
    val pinyin = rememberPinyinLine(mainText, display.showPinyin)

    Column(
        horizontalAlignment = rowAlignment,
        modifier = Modifier
            .fillMaxWidth()
            .lyricTap(onSeek = onSeek, onDoubleTapToggle = onDoubleTapToggle)
            // 焦点层（模糊+alpha+缩放一个 graphicsLayer）放在
            // padding 外层，模糊溢出有空间、不被行边界切掉
            .lyricFocusLayer(
                distance = distance,
                alpha = alpha,
                scale = scale,
                holdRadius = holdRadius,
                instantRadius = instantRadius,
            )
            // 当前行背景高亮（开关开才有，默认关不带框）
            .background(
                color = when {
                    isActive && settings.lyricCurrentLineHighlightEnabled ->
                        activeColor.copy(alpha = 0.14f)
                    else -> Color.Transparent
                },
                shape = YieYuShapes.medium,
            )
            .padding(
                start = when {
                    isSecondVoice -> 64.dp
                    else -> 24.dp
                },
                // 行间距 dp 上下各半（默认 8dp 与旧 4+4 等效）
                top = (settings.lyricLineSpacingDp / 2f).dp,
                end = when {
                    isSecondVoice -> 24.dp
                    else -> 28.dp
                },
                bottom = (settings.lyricLineSpacingDp / 2f).dp,
            ),
    ) {
        // 原词/翻译/罗马音按用户顺序渲染，关掉的种类不在表里；
        // 全关时策略表兜底原词，不留空白行
        display.lineKinds.forEach { kind ->
            when (kind) {
                LyricLineKind.ORIGINAL -> Column(
                    horizontalAlignment = rowAlignment,
                ) {
                    // 拼音注音在汉字行上方小字；表外字保留原字，无可注汉字时整行不出现
                    pinyin?.let { text ->
                        Text(
                            text = text,
                            fontSize = typeScale.romaSp.sp,
                            lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                            fontFamily = fontFamily,
                            color = baseColor.copy(
                                alpha = when {
                                    isActive -> 0.75f
                                    else -> 0.55f
                                },
                            ),
                            textAlign = textAlign,
                        )
                    }
                    // 振假名按模式贴在原词上方/下方；无注音数据整行不出现
                    when (display.furiganaMode) {
                        LyricFuriganaMode.ABOVE -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = typeScale.romaSp.sp,
                                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                                fontFamily = fontFamily,
                                color = baseColor.copy(alpha = 0.75f),
                                textAlign = textAlign,
                            )
                        }
                        LyricFuriganaMode.OFF, LyricFuriganaMode.BELOW -> Unit
                    }
                    LyricOriginalText(
                        displayText = displayText,
                        furigana = furigana,
                        backingSegments = backingSegments,
                        isActive = isActive,
                        words = line.words,
                        positionState = positionState,
                        activeColor = currentColor,
                        dimColor = unsungColor,
                        plainColor = when {
                            isActive -> currentColor
                            voice == DuetVoice.BOTH -> baseColor
                            else -> voiceColor.copy(alpha = 0.8f)
                        },
                        backingColor = display.secondVoiceColor,
                        fontSize = typeScale.immersiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                        fontFamily = fontFamily,
                        textAlign = textAlign,
                        // 字重恒定：切换字重会改字宽/换行、行高跟着跳
                        fontWeight = FontWeight.SemiBold,
                    )
                    when (display.furiganaMode) {
                        LyricFuriganaMode.BELOW -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = typeScale.romaSp.sp,
                                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                                fontFamily = fontFamily,
                                color = baseColor.copy(alpha = 0.75f),
                                textAlign = textAlign,
                            )
                        }
                        LyricFuriganaMode.OFF, LyricFuriganaMode.ABOVE -> Unit
                    }
                }
                // 译文槽位恒高：当前/非当前同字号同行高，只改透明度，
                // 不展开/收缩改行高把当前行推下去再被跟随拉回来
                LyricLineKind.TRANSLATION -> line.translation?.let { text ->
                    val translationAlpha by animateFloatAsState(
                        targetValue = when {
                            isActive -> 0.82f
                            else -> 0.55f
                        },
                        animationSpec = tween(300),
                        label = "lyric-translation-alpha",
                    )
                    Text(
                        text = text,
                        fontSize = typeScale.translationSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.translationSp).sp,
                        fontFamily = fontFamily,
                        color = currentColor.copy(alpha = translationAlpha),
                        textAlign = textAlign,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                // 音译槽位同理恒高：有音译的行恒占一行，只淡入淡出
                LyricLineKind.ROMA -> line.roma?.let { text ->
                    val romaAlpha by animateFloatAsState(
                        targetValue = when {
                            isActive -> 0.68f
                            else -> 0f
                        },
                        animationSpec = tween(300),
                        label = "lyric-roma-alpha",
                    )
                    Text(
                        text = text,
                        fontSize = typeScale.romaSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                        fontFamily = fontFamily,
                        color = baseColor.copy(alpha = romaAlpha),
                        textAlign = textAlign,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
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
        // 命中位公式化收半边：hit=1 取 mid 并右移 lo，hit=0 左移 hi（无分配，逐帧调用）
        val hit = (lines[mid].timeMs <= positionMs).compareTo(false)
        result += (mid - result) * hit
        lo += (mid + 1 - lo) * hit
        hi += (mid - 1 - hi) * (1 - hit)
    }
    return result
}
