package com.yieyu.feature.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.lyric.lyricRippleDelayMs
import com.yieyu.core.domain.model.LyricEffects
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.lyricEffects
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
import com.yieyu.core.ui.activeLineIndex
import com.yieyu.core.ui.lyricEntrance
import com.yieyu.core.ui.lyricFocusLayer
import com.yieyu.core.ui.lyricTap
import com.yieyu.core.ui.lyricTypeScale
import com.yieyu.core.ui.lyricWordColors
import com.yieyu.core.ui.lyricWindowCenterPx
import com.yieyu.core.ui.rememberBackingSegments
import com.yieyu.core.ui.rememberFurigana
import com.yieyu.core.ui.rememberLyricDisplay
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.rememberPinyinLine

/**
 * 播放页滚动歌词窗：当前行居中高亮，逐字平滑上色。
 *
 * 颜色走主题令牌（不再用浅色主题色压深色底，对比度 ~2:1 的老问题）；
 * 动效与沉浸歌词共用一套设置与策略（LyricDisplayState）：行缩放弹簧、
 * 逐字上色不带背景框、非当前行景深模糊（封顶行距可调，手动浏览时按
 * 浏览清晰开关清零或保持梯度）、原词/翻译/罗马音顺序与开关、
 * 振假名上/下注音、助唱异色+标记、逐字羽化/波浪、交错滚动、
 * 间奏呼吸点、点行 seek、双击切播放/暂停（可关）、
 * 手动滚动暂停跟随几秒后顺滑恢复、切歌入场。当前行锚定窗口中心
 * 加偏移百分比（与沉浸歌词共用锚点列，每行 Animatable），
 * 手动滚离停稳几秒后自动跟随回来。
 */
@Composable
fun LyricWindow(
    lyric: Lyric,
    positionState: State<Long>,
    modifier: Modifier = Modifier,
    height: Dp = 150.dp,
    onLineClick: ((Long) -> Unit)? = null,
    /** 双击歌词切播放/暂停；设置关掉时不挂双击手势 */
    onDoubleTapToggle: (() -> Unit)? = null,
    /** 歌手名（合唱双色判定用） */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    // 动效只读 LyricEffects 唯一派生，与沉浸歌词同一口径
    val effects = settings.lyricEffects()
    val typeScale = settings.lyricTypeScale()
    val lyricFontFamily = rememberLyricFontFamily(settings)
    val lines = lyric.lines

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
    // 显隐/顺序/注音/助唱/高亮/双击与沉浸歌词同一策略
    val display = rememberLyricDisplay(uiLines, artist)
    val activeIndex by remember(uiLines) {
        derivedStateOf { activeLineIndex(uiLines, positionState.value) }
    }
    // 全表哈希作键（与沉浸歌词同口径）：只用首行时，不同歌首行
    // 相同会串用上一首的跟随状态与滚动位置
    val lyricKey = remember(lines) { lines.hashCode() }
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
    // 前奏/间奏槽位恒高，见沉浸歌词同口径：只改透明度不推行
    val doubleTapToggle = onDoubleTapToggle
        ?.takeIf { display.doubleTapToggleEnabled }
    // 锚点量纲统一显式模型：锚点与视口同源于实测窗高（px）。
    // 此前锚点按参数 height 换算、锚点列按实际布局高组合，
    // 调用方约束与参数不一致时两套量纲漂移、落点偏一截；
    // 现在实测高是唯一量纲，参数 height 只作首帧未测量兜底。
    // 当前行锚定窗口中心 + 偏移%（按实测窗高），首/末行同样
    // 可锚定，不靠内边距够中心。
    val density = LocalDensity.current
    var measuredHeightPx by remember { mutableIntStateOf(0) }
    val viewportPx = measuredHeightPx.takeIf { it > 0 }?.toFloat()
        ?: with(density) { height.toPx() }
    val desiredCenterPx = lyricWindowCenterPx(
        viewportPx = viewportPx,
        offsetPercent = settings.lyricCenterOffsetPercent,
    )
    var manualScrolling by remember(lyricKey) { mutableStateOf(false) }
    val browsingClear = manualScrolling && effects.browseClearEnabled

    Box(
        modifier = modifier.fillMaxWidth().height(height)
            .onSizeChanged { measuredHeightPx = it.height },
    ) {
        LyricAnchorColumn(
            linesKey = lyricKey,
            lineCount = lines.size,
            activeIndex = activeIndex,
            anchorPx = desiredCenterPx,
            viewportPx = viewportPx,
            estimatedLinePx = with(density) { 36.dp.toPx() },
            preludeHeightPx = with(density) { 18.dp.toPx() },
            itemSpacingPx = 0f,
            effects = effects,
            modifier = Modifier.fillMaxWidth().height(height)
                .lyricEntrance(lyricKey, effects, surface = "window"),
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
                        InterludeDots(color = tokens.accent, effects = effects)
                    }
                }
            },
        ) { index, manual, programmatic, originalCenterModifier ->
            val line = lines[index]
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val currentOnLineClick by rememberUpdatedState(onLineClick)
                val currentDoubleTap by rememberUpdatedState(doubleTapToggle)
                LyricWindowLineItem(
                    line = line,
                    displayText = display.displayText(index, line.text),
                    display = display,
                    voice = display.voiceAt(index),
                    isActive = index == activeIndex,
                    distance = kotlin.math.abs(index - activeIndex),
                    positionState = positionState,
                    typeScale = typeScale,
                    fontFamily = lyricFontFamily,
                    holdRadius = manual,
                    instantRadius = programmatic,
                    browsingClear = browsingClear,
                    effects = effects,
                    originalCenterModifier = originalCenterModifier,
                    onSeek = onLineClick?.let {
                        remember(line.timeMs) {
                            { currentOnLineClick?.invoke(line.timeMs) }
                        }
                    },
                    onDoubleTapToggle = doubleTapToggle?.let {
                        remember { { currentDoubleTap?.invoke() } }
                    },
                )
                // 间奏呼吸点不占布局高（同沉浸歌词）：恒高槽位
                // 并入行高会让锚点对齐的行中心偏上半个槽位；
                // 零高溢出绘制，只淡入淡出不推行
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
                        InterludeDots(color = tokens.accent, effects = effects)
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
    effects: LyricEffects,
    originalCenterModifier: Modifier,
    onSeek: (() -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
) {
    val tokens = LocalYieYuTokens.current
    val scale = animateFloatAsState(
        targetValue = when {
            isActive && effects.animationEnabled ->
                1f + 0.08f * effects.intensity
            else -> 1f
        },
        // 级联延迟与锚点 ripple 同口径，远行晚出发不叠第二层位移
        animationSpec = tween(
            durationMillis = 320,
            delayMillis = lyricRippleDelayMs(
                distance = distance,
                staggerDelayMs = effects.staggerDelayMs,
                enabled = effects.rippleEnabled && !browsingClear,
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
                effects.animationEnabled -> 320
                else -> 0
            },
            // 透明度阶梯级联延迟与锚点 ripple 同口径；
            // 浏览清晰拉满不延迟，找词不靠等
            delayMillis = lyricRippleDelayMs(
                distance = distance,
                staggerDelayMs = effects.staggerDelayMs,
                enabled = effects.rippleEnabled && !browsingClear,
            ).toInt(),
        ),
        label = "lyric-window-alpha",
    )
    // 交错感由锚点列 ripple 延迟承担，行内不再叠加位移
    val wordColors = effects.lyricWordColors(
        tokens.accent, tokens.onBackground, unsungDimAlpha = 0.5f,
    )
    val voiceColor = when (voice) {
        DuetVoice.FIRST, DuetVoice.BOTH -> wordColors.sung
        DuetVoice.SECOND -> display.secondVoiceColor
    }
    val currentColor = voiceColor
    val lineAlign = when (voice) {
        DuetVoice.FIRST -> TextAlign.Start
        DuetVoice.SECOND -> TextAlign.End
        DuetVoice.BOTH -> TextAlign.Center
    }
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
        horizontalAlignment = when (voice) {
            DuetVoice.FIRST -> Alignment.Start
            DuetVoice.SECOND -> Alignment.End
            DuetVoice.BOTH -> Alignment.CenterHorizontally
        },
        modifier = Modifier
            .fillMaxWidth()
            .lyricTap(onSeek = onSeek, onDoubleTapToggle = onDoubleTapToggle)
            // 焦点层（模糊+alpha+缩放一个 graphicsLayer）放 padding 外层
            .lyricFocusLayer(
                distance = distance,
                alpha = alpha,
                scale = scale,
                effects = effects,
                holdRadius = holdRadius,
                instantRadius = instantRadius,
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
                top = (3.5f * typeScale.lineSpacing).dp,
                bottom = (3.5f * typeScale.lineSpacing).dp,
            ),
    ) {
        // 锚点对齐原文子块中心（原词关时首个实际渲染行种），同沉浸歌词
        val anchorKind = display.lineKinds
            .firstOrNull { it == LyricLineKind.ORIGINAL }
            ?: display.lineKinds.first()
        // 原词/翻译/罗马音按用户顺序渲染，关掉的种类不在表里；
        // 全关时策略表兜底原词，不留空白行
        display.lineKinds.forEach { kind ->
            when (kind) {
                LyricLineKind.ORIGINAL -> Column(
                    horizontalAlignment = when (voice) {
                        DuetVoice.FIRST -> Alignment.Start
                        DuetVoice.SECOND -> Alignment.End
                        DuetVoice.BOTH -> Alignment.CenterHorizontally
                    },
                ) {
                    pinyin?.let { text ->
                        Text(
                            text = text,
                            fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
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
                    // 振假名按模式贴在原词上方/下方；无注音数据整行不出现
                    when (display.furiganaMode) {
                        LyricFuriganaMode.ABOVE -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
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
                        effects = effects,
                        activeColor = currentColor,
                        dimColor = wordColors.unsung,
                        plainColor = when {
                            isActive -> currentColor
                            voice == DuetVoice.BOTH -> tokens.onBackground
                            else -> voiceColor.copy(alpha = 0.8f)
                        },
                        backingColor = display.secondVoiceColor,
                        // 字号恒定：当前行放大只走 graphicsLayer 缩放，
                        // 改字号会改行高、跟随再反向校正 = 回跳
                        fontSize = typeScale.windowActiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.windowActiveSp).sp,
                        fontFamily = fontFamily,
                        textAlign = lineAlign,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        modifier = when {
                            kind == anchorKind -> originalCenterModifier
                            else -> Modifier
                        },
                    )
                    when (display.furiganaMode) {
                        LyricFuriganaMode.BELOW -> furigana?.let { annotation ->
                            LyricFuriganaText(
                                annotation = annotation.annotation,
                                fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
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
                        fontSize = (typeScale.translationSp - 3f).coerceAtLeast(10f).sp,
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
                        modifier = when {
                            kind == anchorKind -> originalCenterModifier
                            else -> Modifier
                        },
                    )
                }
                LyricLineKind.ROMA -> line.roma?.let { text ->
                    Text(
                        text = text,
                        fontSize = (typeScale.romaSp - 2f).coerceAtLeast(9f).sp,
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
                        modifier = when {
                            kind == anchorKind -> originalCenterModifier
                            else -> Modifier
                        },
                    )
                }
            }
        }
    }
}
