package com.yieyu.feature.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.LyricScrollAlignRule
import com.yieyu.core.domain.model.LyricTextAlign
import com.yieyu.core.domain.model.MiniLyricHeightMode
import com.yieyu.core.domain.model.MiniLyricSwitchAnim
import com.yieyu.core.domain.model.MiniLyricVerticalAlign
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.util.DuetVoice
import com.yieyu.core.domain.util.LyricTiming
import com.yieyu.core.ui.InterludeDots
import com.yieyu.core.ui.LyricAnchorColumn
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.LyricDisplayState
import com.yieyu.core.ui.LyricFuriganaText
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricOriginalText
import com.yieyu.core.ui.LyricTypeScale
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.activeLineIndex
import com.yieyu.core.ui.lyricEntrance
import com.yieyu.core.ui.lyricFocusLayer
import com.yieyu.core.ui.lyricOffsetPositionMs
import com.yieyu.core.ui.lyricRippleDelayMs
import com.yieyu.core.ui.lyricTap
import com.yieyu.core.ui.lyricWordColors
import com.yieyu.core.ui.rememberBackingSegments
import com.yieyu.core.ui.rememberFurigana
import com.yieyu.core.ui.rememberLyricDisplay
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.rememberPinyinLine

/** 播放页迷你歌词窗：迷你参数组全接这里，与沉浸歌词互不影响。
 * 迷你动效折进 settings 副本经 CompositionLocal 下传，渲染层（含逐字/焦点层/
 * 显示策略子组件）统一读 settings.*，不另开参数通道。 */
@Composable
fun LyricWindow(
    lyric: Lyric,
    positionState: State<Long>,
    modifier: Modifier = Modifier,
    height: Dp = 150.dp,
    onLineClick: ((Long) -> Unit)? = null,
    /** 双击歌词切播放/暂停；迷你双击开关关掉时不挂双击手势 */
    onDoubleTapToggle: (() -> Unit)? = null,
    /** 歌手名（合唱双色判定用） */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = remember(tokens.settings) {
        tokens.settings.miniLyricWindowSettings()
    }
    CompositionLocalProvider(
        LocalYieYuTokens provides tokens.copy(settings = settings),
    ) {
        LyricWindowBody(
            lyric = lyric,
            positionState = positionState,
            modifier = modifier,
            height = height,
            onLineClick = onLineClick,
            onDoubleTapToggle = onDoubleTapToggle,
            artist = artist,
        )
    }
}

@Composable
private fun LyricWindowBody(
    lyric: Lyric,
    positionState: State<Long>,
    modifier: Modifier,
    height: Dp,
    onLineClick: ((Long) -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
    artist: String,
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val mini = settings.miniLyric
    val typeScale = miniLyricTypeScale(settings)
    val lyricFontFamily = rememberLyricFontFamily(settings)
    // 排序与沉浸/底栏对齐：源数据乱序时当前行二分/跟随不串行（稳定排序）
    val lines = remember(lyric.lines) { lyricWindowSortedLines(lyric.lines) }
    // 全局偏移与沉浸/底栏同一口径：当前行/间奏/逐字共用偏移时钟
    val offsetPositionState = remember(positionState, settings.lyricGlobalOffsetMs) {
        derivedStateOf {
            lyricOffsetPositionMs(positionState.value, settings.lyricGlobalOffsetMs)
        }
    }

    when {
        lines.isEmpty() -> {
            Box(
                modifier = modifier.fillMaxWidth().height(height),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "暂无歌词",
                    fontSize = 13.sp,
                    color = tokens.onBackgroundVariant,
                )
            }
            return
        }
        else -> Unit
    }

    // 与沉浸歌词同一套：单一时钟 + derivedStateOf 换行才重组 + 首帧落在当前行
    val uiLines = remember(lines) {
        lines.map { LyricLineUi(it.timeMs, it.text, it.translation, it.roma) }
    }
    // 显隐/顺序/注音/助唱/高亮/双击走折叠后的迷你设置
    val display = rememberLyricDisplay(uiLines, artist)
    val activeIndex by remember(uiLines, offsetPositionState) {
        derivedStateOf { activeLineIndex(uiLines, offsetPositionState.value) }
    }
    // 全表哈希作键（与沉浸歌词同口径）：只用首行时，不同歌首行
    // 相同会串用上一首的跟随状态与滚动位置
    val lyricKey = remember(lines) { lines.hashCode() }
    val showInterlude by remember(lines, activeIndex, offsetPositionState) {
        derivedStateOf {
            val nextLine = lines.getOrNull(activeIndex + 1)
            val currentLine = lines.getOrNull(activeIndex)
            val currentEndMs = currentLine?.let { line ->
                line.words.lastOrNull()?.let { last ->
                    LyricTiming.wordEndMs(last.startMs, last.durationMs, null)
                } ?: nextLine?.timeMs
            }
            LyricTiming.isInterlude(
                offsetPositionState.value, currentEndMs, nextLine?.timeMs,
            )
        }
    }
    val doubleTapToggle = onDoubleTapToggle
        ?.takeIf { display.doubleTapToggleEnabled }
    val activeLine = lines.getOrNull(activeIndex)
    // 自适应高度随当前句副行（翻译/音译/假名）增减
    val auxLineCount = listOf(
        activeLine?.translation
            ?.takeIf { LyricLineKind.TRANSLATION in display.lineKinds },
        activeLine?.roma?.takeIf { LyricLineKind.ROMA in display.lineKinds },
    ).count { it != null } + listOf(0, 1)[
        (settings.lyricFuriganaMode != LyricFuriganaMode.OFF &&
            activeLine?.roma != null).compareTo(false)
    ]
    val windowHeight = lyricWindowHeightDp(
        settings = settings,
        manualHeightDp = height.value,
        auxLineCount = auxLineCount,
    ).dp
    val density = LocalDensity.current
    val viewportPx = with(density) { windowHeight.toPx() }
    // 垂直对齐决定当前行锚点落窗内上/中/下
    val desiredCenterPx = viewportPx *
        lyricWindowAnchorFraction(mini.verticalAlign)
    var manualScrolling by remember(lyricKey) { mutableStateOf(false) }
    val browsingClear = manualScrolling && settings.lyricBrowseClearEnabled

    when {
        mini.onlyCurrentLine -> {
            val currentOnLineClick by rememberUpdatedState(onLineClick)
            val currentDoubleTap by rememberUpdatedState(doubleTapToggle)
            Box(
                modifier = modifier.fillMaxWidth().height(windowHeight),
                contentAlignment = when (mini.verticalAlign) {
                    MiniLyricVerticalAlign.TOP -> Alignment.TopCenter
                    MiniLyricVerticalAlign.CENTER -> Alignment.Center
                    MiniLyricVerticalAlign.BOTTOM -> Alignment.BottomCenter
                },
            ) {
                // 只显当前句：切换动画按迷你单句档（关/淡入淡出/上下滑动）
                AnimatedContent(
                    targetState = activeIndex,
                    transitionSpec = {
                        val motion = miniLyricSwitchMotion(mini.switchAnim)
                        val spec = tween<Float>(motion.durationMs)
                        val slideSpec = tween<androidx.compose.ui.unit.IntOffset>(
                            motion.durationMs,
                        )
                        (fadeIn(
                            animationSpec = spec,
                            initialAlpha = when {
                                motion.fade -> 0f
                                else -> 1f
                            },
                        ) + slideInVertically(slideSpec) {
                            (it * motion.slideFraction).toInt()
                        }) togetherWith (fadeOut(
                            animationSpec = spec,
                            targetAlpha = when {
                                motion.fade -> 0f
                                else -> 1f
                            },
                        ) + slideOutVertically(slideSpec) {
                            -(it * motion.slideFraction).toInt()
                        })
                    },
                    label = "mini-lyric-switch",
                ) { index ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        lines.getOrNull(index)?.let { line ->
                            LyricWindowLineItem(
                                line = line,
                                displayText = display.displayText(index, line.text),
                                display = display,
                                voice = display.voiceAt(index),
                                isActive = true,
                                distance = 0,
                                positionState = offsetPositionState,
                                typeScale = typeScale,
                                fontFamily = lyricFontFamily,
                                holdRadius = false,
                                instantRadius = false,
                                browsingClear = false,
                                onSeek = onLineClick?.let {
                                    { currentOnLineClick?.invoke(line.timeMs) }
                                },
                                onDoubleTapToggle = doubleTapToggle?.let {
                                    { currentDoubleTap?.invoke() }
                                },
                            )
                        }
                        // 间奏呼吸点恒占槽位：只改透明度不推行、自适应高度不跳
                        Box(
                            Modifier.fillMaxWidth().height(18.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val dotsAlpha by animateFloatAsState(
                                targetValue = when {
                                    showInterlude && index == activeIndex -> 1f
                                    else -> 0f
                                },
                                animationSpec = tween(300),
                                label = "window-only-current-dots",
                            )
                            Box(Modifier.graphicsLayer { alpha = dotsAlpha }) {
                                InterludeDots(color = tokens.accent, visible = dotsAlpha > 0f)
                            }
                        }
                    }
                }
            }
        }
        else -> Box(modifier = modifier.fillMaxWidth().height(windowHeight)) {
            LyricAnchorColumn(
                linesKey = lyricKey,
                lineCount = lines.size,
                activeIndex = activeIndex,
                anchorPx = desiredCenterPx,
                viewportPx = viewportPx,
                estimatedLinePx = with(density) {
                    typeScale.windowActiveSp.sp.toPx() * typeScale.lineSpacing +
                        settings.lyricLineSpacingDp.dp.toPx()
                },
                preludeHeightPx = with(density) { 18.dp.toPx() },
                itemSpacingPx = 0f,
                animationEnabled = settings.lyricAnimationEnabled,
                scrollDurationMs = settings.lyricScrollDurationMs,
                staggerEnabled = settings.lyricStaggerScrollEnabled,
                staggerDelayMs = settings.lyricStaggerDelayMs,
                modifier = Modifier.fillMaxWidth().height(windowHeight)
                    .lyricEntrance(lyricKey, surface = "window"),
                onManualScrollingChanged = { manualScrolling = it },
                preludeContent = {
                    Box(
                        Modifier.fillMaxWidth().height(18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val preludeAlpha by animateFloatAsState(
                            targetValue = when {
                                showInterlude && activeIndex < 0 -> 1f
                                else -> 0f
                            },
                            animationSpec = tween(300),
                            label = "window-prelude-dots",
                        )
                        Box(Modifier.graphicsLayer { alpha = preludeAlpha }) {
                            InterludeDots(color = tokens.accent, visible = preludeAlpha > 0f)
                        }
                    }
                },
            ) { index, manual, programmatic ->
                val line = lines[index]
                Column(
                    horizontalAlignment = lyricWindowRowAlignment(
                        settings = settings,
                        voice = display.voiceAt(index),
                    ),
                ) {
                    val currentOnLineClick by rememberUpdatedState(onLineClick)
                    val currentDoubleTap by rememberUpdatedState(doubleTapToggle)
                    LyricWindowLineItem(
                        line = line,
                        displayText = display.displayText(index, line.text),
                        display = display,
                        voice = display.voiceAt(index),
                        isActive = index == activeIndex,
                        distance = kotlin.math.abs(index - activeIndex),
                        positionState = offsetPositionState,
                        typeScale = typeScale,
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
                    // 间奏呼吸点不占布局高（同沉浸歌词）：零高溢出绘制，只淡入淡出不推行
                    Box(
                        Modifier.fillMaxWidth().height(0.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val dotsAlpha by animateFloatAsState(
                            targetValue = when {
                                showInterlude && index == activeIndex -> 1f
                                else -> 0f
                            },
                            animationSpec = tween(300),
                            label = "window-interlude-dots",
                        )
                        Box(Modifier.graphicsLayer { alpha = dotsAlpha }) {
                            InterludeDots(color = tokens.accent, visible = dotsAlpha > 0f)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricWindowLineItem(
    line: LyricLine,
    displayText: String,
    display: LyricDisplayState,
    voice: DuetVoice,
    isActive: Boolean,
    distance: Int,
    positionState: State<Long>,
    typeScale: LyricTypeScale,
    fontFamily: FontFamily,
    holdRadius: Boolean,
    instantRadius: Boolean,
    browsingClear: Boolean,
    onSeek: (() -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    val scale = animateFloatAsState(
        targetValue = when {
            isActive && settings.lyricAnimationEnabled ->
                1f + 0.08f * settings.lyricAnimationIntensity
            else -> 1f
        },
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
        label = "lyric-window-scale",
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
        label = "lyric-window-alpha",
    )
    // 交错感由锚点列 ripple 延迟承担，行内不再叠加位移
    val wordColors = settings.lyricWordColors(
        tokens.accent, tokens.onBackground, unsungDimAlpha = 0.5f,
    )
    val voiceColor = when (voice) {
        DuetVoice.FIRST, DuetVoice.BOTH -> wordColors.sung
        DuetVoice.SECOND -> display.secondVoiceColor
    }
    val currentColor = voiceColor
    val lineAlign = lyricWindowTextAlign(settings, voice)
    val rowAlignment = lyricWindowRowAlignment(settings, voice)
    val furigana = rememberFurigana(displayText, line.roma, display.furiganaMode)
    val mainText = furigana?.mainText ?: displayText
    val backingSegments = rememberBackingSegments(
        mainText,
        display.backingMarkerEnabled,
    )
    val pinyin = rememberPinyinLine(mainText, display.showPinyin)
    val words = remember(line.words) {
        line.words.map { LyricWordUi(it.text, it.startMs, it.durationMs) }
    }

    Column(
        horizontalAlignment = rowAlignment,
        modifier = Modifier
            .fillMaxWidth()
            .lyricTap(onSeek = onSeek, onDoubleTapToggle = onDoubleTapToggle)
            // 焦点层（迷你距离模糊+alpha+缩放一个 graphicsLayer）放 padding 外层
            .lyricFocusLayer(
                distance = distance,
                alpha = alpha,
                scale = scale,
                holdRadius = holdRadius,
                instantRadius = instantRadius,
            )
            // 迷你当前行背景高亮（折叠进 settings 后与沉浸同口径）
            .background(
                color = when {
                    isActive && settings.lyricCurrentLineHighlightEnabled ->
                        tokens.accent.copy(alpha = 0.14f)
                    else -> Color.Transparent
                },
                shape = YieYuShapes.medium,
            )
            .padding(
                start = when (voice) {
                    DuetVoice.SECOND -> 56.dp
                    else -> 8.dp
                },
                end = when (voice) {
                    DuetVoice.FIRST -> 56.dp
                    else -> 8.dp
                },
                // 迷你行间距上下各半
                top = (settings.lyricLineSpacingDp / 2f).dp,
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
                    pinyin?.let { text ->
                        Text(
                            text = text,
                            fontSize = typeScale.romaSp.sp,
                            fontFamily = fontFamily,
                            color = tokens.onBackground.copy(
                                alpha = when {
                                    isActive -> 0.75f
                                    else -> 0.55f
                                },
                            ),
                            textAlign = lineAlign,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // 振假名按迷你模式贴在原词上方/下方；无注音数据整行不出现
                    when (display.furiganaMode) {
                        LyricFuriganaMode.ABOVE -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = typeScale.romaSp.sp,
                                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                                fontFamily = fontFamily,
                                color = tokens.onBackground.copy(alpha = 0.75f),
                                textAlign = lineAlign,
                            )
                        }
                        LyricFuriganaMode.OFF, LyricFuriganaMode.BELOW -> Unit
                    }
                    LyricOriginalText(
                        displayText = displayText,
                        furigana = furigana,
                        backingSegments = backingSegments,
                        isActive = isActive,
                        words = words,
                        positionState = positionState,
                        activeColor = currentColor,
                        dimColor = wordColors.unsung,
                        plainColor = when {
                            isActive -> currentColor
                            voice == DuetVoice.BOTH -> tokens.onBackground
                            else -> voiceColor.copy(alpha = 0.8f)
                        },
                        backingColor = display.secondVoiceColor,
                        // 迷你主词字号原样生效；当前行放大只走 graphicsLayer 缩放，
                        // 改字号会改行高、跟随再反向校正 = 回跳
                        fontSize = typeScale.windowActiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = fontFamily,
                        textAlign = lineAlign,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                    )
                    when (display.furiganaMode) {
                        LyricFuriganaMode.BELOW -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = typeScale.romaSp.sp,
                                lineHeight = typeScale.lineHeightSp(typeScale.romaSp).sp,
                                fontFamily = fontFamily,
                                color = tokens.onBackground.copy(alpha = 0.75f),
                                textAlign = lineAlign,
                            )
                        }
                        LyricFuriganaMode.OFF, LyricFuriganaMode.ABOVE -> Unit
                    }
                }
                LyricLineKind.TRANSLATION -> line.translation?.let { text ->
                    Text(
                        text = text,
                        fontSize = typeScale.translationSp.sp,
                        fontFamily = fontFamily,
                        color = tokens.onBackground.copy(
                            alpha = when {
                                isActive -> 0.85f
                                else -> 0.62f
                            },
                        ),
                        textAlign = lineAlign,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LyricLineKind.ROMA -> line.roma?.let { text ->
                    Text(
                        text = text,
                        fontSize = typeScale.romaSp.sp,
                        fontFamily = fontFamily,
                        color = tokens.onBackground.copy(
                            alpha = when {
                                isActive -> 0.7f
                                else -> 0.55f
                            },
                        ),
                        textAlign = lineAlign,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 迷你参数折进 settings 副本：渲染层只读 settings.* 就全吃到，
 * 与全屏歌词互不影响（全局偏移/字体/逐字两色仍共用）。 */
internal fun ThemeSettings.miniLyricWindowSettings(): ThemeSettings {
    val mini = miniLyric.normalized()
    return copy(
        miniLyric = mini,
        // 迷你动效自带开关组，不受全屏动效总开关牵连
        lyricAnimationEnabled = true,
        lyricDoubleTapToggleEnabled = mini.doubleTapToggleEnabled,
        lyricFuriganaMode = mini.furiganaMode,
        lyricBackingMarkerEnabled = mini.backingMarkerEnabled,
        lyricTextAlign = mini.textAlign,
        lyricScrollAlignRule = LyricScrollAlignRule.FOLLOW,
        lyricFontSizeSp = mini.mainFontSizeSp,
        lyricLineSpacingDp = mini.lineSpacingDp,
        lyricCurrentLineHighlightEnabled = mini.currentLineHighlightEnabled,
        lyricWordFeatherEnabled = mini.wordFeatherEnabled,
        lyricWordFeatherWidthPercent = mini.wordFeatherWidthPercent,
        lyricWordWaveEnabled = mini.wordWaveEnabled,
        lyricStaggerScrollEnabled = mini.staggerScrollEnabled,
        lyricScrollDurationMs = mini.scrollDurationMs,
        lyricStaggerDelayMs = mini.staggerDelayMs,
        lyricDepthBlurEnabled = mini.depthBlurEnabled,
        lyricDepthBlurMaxDp = mini.depthBlurMaxDp,
        lyricBlurDistanceLines = mini.blurDistanceLines,
        lyricBrowseClearEnabled = mini.multiSelectClearEnabled,
    )
}

/** 歌词窗排序与沉浸/底栏对齐（稳定排序，同刻行保源顺序） */
internal fun lyricWindowSortedLines(lines: List<LyricLine>): List<LyricLine> =
    lines.sortedBy { it.timeMs }

/** 迷你字号原样：主词/辅助不经全屏派生比例打折 */
internal fun miniLyricTypeScale(settings: ThemeSettings): LyricTypeScale {
    val mini = settings.miniLyric.normalized()
    return LyricTypeScale(
        immersiveSp = mini.mainFontSizeSp,
        windowActiveSp = mini.mainFontSizeSp,
        windowInactiveSp = mini.mainFontSizeSp,
        translationSp = mini.auxFontSizeSp,
        romaSp = mini.auxFontSizeSp,
        lineSpacing = settings.lyricLineSpacing,
    )
}

/** 单句切换动效参数（纯逻辑，AnimatedContent 只管执行） */
internal data class MiniLyricSwitchMotion(
    val durationMs: Int,
    val slideFraction: Float,
    val fade: Boolean,
)

internal fun miniLyricSwitchMotion(
    anim: MiniLyricSwitchAnim,
): MiniLyricSwitchMotion = when (anim) {
    MiniLyricSwitchAnim.OFF -> MiniLyricSwitchMotion(0, 0f, fade = false)
    MiniLyricSwitchAnim.FADE -> MiniLyricSwitchMotion(280, 0f, fade = true)
    MiniLyricSwitchAnim.SLIDE -> MiniLyricSwitchMotion(320, 1f, fade = true)
}

/** 垂直对齐 → 当前行锚点在窗高中的位置比例 */
internal fun lyricWindowAnchorFraction(
    verticalAlign: MiniLyricVerticalAlign,
): Float = when (verticalAlign) {
    MiniLyricVerticalAlign.TOP -> 0.25f
    MiniLyricVerticalAlign.CENTER -> 0.5f
    MiniLyricVerticalAlign.BOTTOM -> 0.75f
}

/** 高度模式：手动恒用调用方高度；自适应只显当前句时随主/副行增减，
 * 多行滚动自适应仍占满调用方高度（滚动窗需要视口）。 */
internal fun lyricWindowHeightDp(
    settings: ThemeSettings,
    manualHeightDp: Float,
    auxLineCount: Int,
): Float {
    val mini = settings.miniLyric.normalized()
    val typeScale = miniLyricTypeScale(settings)
    val autoHeightDp = typeScale.windowActiveSp * typeScale.lineSpacing +
        auxLineCount.coerceAtLeast(0) * typeScale.translationSp *
        typeScale.lineSpacing + mini.lineSpacingDp + 18f
    return when {
        mini.heightMode == MiniLyricHeightMode.MANUAL || !mini.onlyCurrentLine ->
            manualHeightDp
        else -> autoHeightDp
    }
}

/** 对齐：合唱声部恒左/右，其余跟迷你文字对齐 */
internal fun lyricWindowTextAlign(
    settings: ThemeSettings,
    voice: DuetVoice,
): TextAlign = when (voice) {
    DuetVoice.FIRST -> TextAlign.Start
    DuetVoice.SECOND -> TextAlign.End
    DuetVoice.BOTH -> when (settings.lyricTextAlign) {
        LyricTextAlign.LEFT -> TextAlign.Start
        LyricTextAlign.CENTER -> TextAlign.Center
        LyricTextAlign.RIGHT -> TextAlign.End
    }
}

internal fun lyricWindowRowAlignment(
    settings: ThemeSettings,
    voice: DuetVoice,
): Alignment.Horizontal = when (voice) {
    DuetVoice.FIRST -> Alignment.Start
    DuetVoice.SECOND -> Alignment.End
    DuetVoice.BOTH -> when (settings.lyricTextAlign) {
        LyricTextAlign.LEFT -> Alignment.Start
        LyricTextAlign.CENTER -> Alignment.CenterHorizontally
        LyricTextAlign.RIGHT -> Alignment.End
    }
}
