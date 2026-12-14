package com.yieyu.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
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
import com.yieyu.core.domain.lyric.lyricRippleDelayMs
import com.yieyu.core.domain.model.LyricEffects
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.lyricEffects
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

/**
 * 全屏沉浸歌词。
 *
 * 动效（强度/开关在设置里，见 ThemeSettings.lyric*）：
 * 逐字平滑上色（羽化/波浪/助唱异色，不带背景框）、当前行弹簧缩放、
 * 非当前行景深模糊（行距越远越糊，封顶行距可调，换行对焦过渡，
 * 手动浏览时按浏览清晰开关清零或保持梯度）、按距离衰减透明度、
 * 原词/翻译/罗马音按用户顺序与开关渲染、振假名上/下注音、
 * 间奏呼吸点、切歌入场、点行 seek、双击切播放/暂停（可关）、
 * 交错滚动、手动滚动暂停跟随并顺滑恢复。
 * 当前行落点由居中策略决定（参照中心 × 偏移基准 × 偏移%，
 * 见 [lyricDesiredCenterPx]），手动滚离停稳几秒后自动跟随回来。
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
    /** 双击歌词切播放/暂停；设置关掉时不挂双击手势 */
    onDoubleTapToggle: (() -> Unit)? = null,
    /** 歌手名（合唱双色判定用）；不传则只认歌词自带标记 */
    artist: String = "",
) {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings
    // 动效只读 LyricEffects 唯一派生；settings 仍管字号/居中/显示开关
    val effects = settings.lyricEffects()
    // 换行重组时不重算词色：只随动效/令牌/高亮覆盖变化
    val wordColors = remember(effects, tokens.accent, tokens.onBackground, highlight) {
        effects.lyricWordColors(tokens.accent, tokens.onBackground, highlight)
    }
    val activeColor = wordColors.sung
    val baseColor = tokens.onBackground
    val lyricFontFamily = rememberLyricFontFamily(settings)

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
    // 前奏槽位恒占锚点列槽位 0（恒高）：间奏点出现/消失只改透明度，
    // 不插入/移除槽位把整列上下推
    val doubleTapToggle = onDoubleTapToggle
        ?.takeIf { display.doubleTapToggleEnabled }

    // 当前行落点：先量视口，再量列表在根布局（窗口）中的位置，
    // 参照中心与偏移基准的策略换算见 lyricDesiredCenterPx。
    // 旧实现写死屏幕正中心，顶栏把视口往下推时靠换算补正；
    // 现在参照/基准/偏移都归用户，默认仍是屏幕正中心。
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        var measuredViewportPx by remember { mutableIntStateOf(0) }
        var measuredRootPx by remember { mutableIntStateOf(0) }
        var listTopInRootPx by remember { mutableFloatStateOf(0f) }
        val viewportDp = when {
            maxHeight.value.isFinite() -> maxHeight
            else -> 360.dp
        }
        // 视口高以实测列表高为准（与 listTop/root 同一次测量、
        // 同一坐标系），约束高只作首帧未测量时的兜底：两套口径
        // 不一致时目标中心钳制/内边距会按错的视口算，当前行
        // 落点整体偏掉一截还查不出公式问题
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
        val browsingClear = manualScrolling && effects.browseClearEnabled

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
                    // 测量必须自愈、不能首测锁死：旧守卫只在尺寸变化时
                    // 更新 listTop，首测若落在分页缩放/入场位移期间，
                    // 之后尺寸不变就永远用着错位的 listTop，屏幕中心
                    // 换算长期偏一截、当前行不在正中心。改为任一量
                    // 变化超过 1px 就更新（同值不写状态、不触发重组）；
                    // 下拉/横滑的瞬时位移只会让目标中心短暂跟随，
                    // 居中控制器逐帧读最新几何，落位后以真实位置重新居中。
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
                effects = effects,
                modifier = Modifier.fillMaxSize()
                    .lyricEntrance(linesKey, effects, surface = "immersive"),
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
                            InterludeDots(color = activeColor, effects = effects)
                        }
                    }
                },
            ) { index, manual, programmatic, originalCenterModifier ->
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
                        positionState = positionState,
                        activeColor = activeColor,
                        unsungColor = wordColors.unsung,
                        baseColor = baseColor,
                        typeScale = settings.lyricTypeScale(),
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
                    // 间奏呼吸点不占布局高：恒高槽位并入行高会让
                    // 锚点对齐的行中心偏上半个槽位。零高溢出绘制
                    // 在行间距里，只淡入淡出不推行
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
                            InterludeDots(color = activeColor, effects = effects)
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
    effects: LyricEffects,
    originalCenterModifier: Modifier,
    onSeek: (() -> Unit)?,
    onDoubleTapToggle: (() -> Unit)?,
) {
    // Apple Music 焦点梯度：当前行缩放约 1.08、alpha=1；邻行 0.5、d2=0.35、远行 0.25。
    // alpha/scale 以 State 传给焦点层，只在 graphicsLayer 阶段读，不重组行内容。
    // 浏览清晰中 alpha 全行拉满，找词时不靠猜。
    val scale = animateFloatAsState(
        targetValue = when {
            isActive && effects.animationEnabled ->
                1f + 0.08f * effects.intensity
            else -> 1f
        },
        // 无过冲 tween：弹簧回弹会让当前行放大后又缩回去，看着像回跳；
        // 级联延迟与锚点 ripple 同口径，远行晚出发不叠第二层位移
        animationSpec = tween(
            durationMillis = 320,
            delayMillis = lyricRippleDelayMs(
                distance = distance,
                staggerDelayMs = effects.staggerDelayMs,
                enabled = effects.rippleEnabled && !browsingClear,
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
        label = "lyric-alpha",
    )
    // 交错感由锚点列 ripple 延迟承担（每行 Animatable 晚出发），
    // 行内不再叠加一层位移跟锚点打架

    // 合唱双色：第一声部左对齐用强调色，第二声部右对齐用派生色，
    // 合唱行（BOTH）保持原左对齐。非当前行也带声部色（弱化），
    // 一眼能看出接下来谁唱；当前行声部色全亮。
    val isSecondVoice = voice == DuetVoice.SECOND
    val voiceColor = when (voice) {
        DuetVoice.FIRST, DuetVoice.BOTH -> activeColor
        DuetVoice.SECOND -> display.secondVoiceColor
    }
    val currentColor = voiceColor
    val textAlign = when {
        isSecondVoice -> TextAlign.End
        else -> TextAlign.Start
    }
    val furigana = rememberFurigana(displayText, line.roma, display.furiganaMode)
    val mainText = furigana?.mainText ?: displayText
    val backingSegments = rememberBackingSegments(
        mainText,
        display.backingMarkerEnabled,
    )
    val pinyin = rememberPinyinLine(mainText, display.showPinyin)

    Column(
        horizontalAlignment = when {
            isSecondVoice -> Alignment.End
            else -> Alignment.Start
        },
        modifier = Modifier
            .fillMaxWidth()
            .lyricTap(onSeek = onSeek, onDoubleTapToggle = onDoubleTapToggle)
            // 焦点层（模糊+alpha+缩放一个 graphicsLayer）放在
            // padding 外层，模糊溢出有空间、不被行边界切掉
            .lyricFocusLayer(
                distance = distance,
                alpha = alpha,
                scale = scale,
                effects = effects,
                holdRadius = holdRadius,
                instantRadius = instantRadius,
            )
            .padding(
                start = when {
                    isSecondVoice -> 64.dp
                    else -> 24.dp
                },
                top = 4.dp,
                end = when {
                    isSecondVoice -> 24.dp
                    else -> 28.dp
                },
                bottom = 4.dp,
            ),
    ) {
        // 锚点对齐原文子块中心：原文优先，原词关时对齐首个
        // 实际渲染的行种（用户正在读的那行），不上报整块中心
        val anchorKind = display.lineKinds
            .firstOrNull { it == LyricLineKind.ORIGINAL }
            ?: display.lineKinds.first()
        // 原词/翻译/罗马音按用户顺序渲染，关掉的种类不在表里；
        // 全关时策略表兜底原词，不留空白行
        display.lineKinds.forEach { kind ->
            when (kind) {
                LyricLineKind.ORIGINAL -> Column(
                    horizontalAlignment = when {
                        isSecondVoice -> Alignment.End
                        else -> Alignment.Start
                    },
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
                        effects = effects,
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
                        modifier = when {
                            kind == anchorKind -> originalCenterModifier
                            else -> Modifier
                        },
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
                        modifier = Modifier.padding(top = 2.dp).then(
                            when {
                                kind == anchorKind -> originalCenterModifier
                                else -> Modifier
                            },
                        ),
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
                        modifier = Modifier.padding(top = 1.dp).then(
                            when {
                                kind == anchorKind -> originalCenterModifier
                                else -> Modifier
                            },
                        ),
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
        // 卫语句式分支：中点时间决定收哪半边
        if (lines[mid].timeMs <= positionMs) {
            result = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return result
}
