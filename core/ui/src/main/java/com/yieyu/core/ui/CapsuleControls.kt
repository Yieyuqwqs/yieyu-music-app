package com.yieyu.core.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** 胶囊块调节控件：全 App 调节类控件的唯一长相。粗胶囊轨道（全圆角）+ 强调色胶囊填充 + 胶囊滑块头，轨道是半透明玻璃底，
 * 颜色全部走 [LocalYieYuTokens]，换自定义背景图后自动协调，不逐页写色值。 */

private val CapsuleTrackHeight = 30.dp
private val CapsuleThumbWidth = 38.dp
private val CapsuleThumbHeight = 22.dp

/** 胶囊滑杆。签名与 Material3 Slider 对齐，逐页替换时只换名字。 */
@Composable
fun CapsuleSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color? = null,
    trackColor: Color? = null,
    thumbColor: Color? = null,
    contentDescription: String? = null,
) {
    val tokens = LocalYieYuTokens.current
    val start = valueRange.start
    val end = valueRange.endInclusive
    val span = (end - start).takeIf { it > 0f } ?: 1f
    val fraction = ((value.coerceIn(start, end) - start) / span).coerceIn(0f, 1f)

    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)

    fun snap(raw: Float): Float {
        val clamped = raw.coerceIn(start, end)
        return steps.takeIf { it > 0 }?.let { count ->
            val stepSize = span / (count + 1)
            (start + ((clamped - start) / stepSize).roundToInt() * stepSize)
                .coerceIn(start, end)
        } ?: clamped
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .alpha(enabled.controlAlpha())
            .semantics {
                contentDescription?.let { this.contentDescription = it }
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = value.coerceIn(start, end),
                    range = valueRange,
                    steps = steps,
                )
                enabled.takeIf { it }?.let {
                    setProgress { target ->
                        currentOnValueChange(snap(target))
                        currentOnFinished?.invoke()
                        true
                    }
                }
            }
            .pointerInput(enabled, start, end, steps) {
                enabled.takeUnless { it }?.let { _ -> return@pointerInput }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun update(x: Float) {
                        val f = (x / size.width.toFloat()).coerceIn(0f, 1f)
                        currentOnValueChange(snap(start + f * span))
                    }
                    update(down.position.x)
                    down.consume()
                    var pointer = down
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointer.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        pressed = change.pressed
                        pressed.takeIf { it }?.let { _ ->
                            (change.positionChange() !=
                                androidx.compose.ui.geometry.Offset.Zero)
                                .takeIf { it }?.let { update(change.position.x) }
                            pointer = change
                        }
                        change.consume()
                    }
                    currentOnFinished?.invoke()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val trackWidth = maxWidth
        // 轨道：半透明玻璃胶囊
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(CapsuleTrackHeight)
                .clip(YieYuShapes.pill)
                .background(
                    trackColor ?: tokens.glassTint.copy(
                        alpha = maxOf(tokens.glassAlpha, 0.38f),
                    ),
                )
                .border(1.dp, tokens.glassBorder, YieYuShapes.pill),
        )
        // 填充段：强调色胶囊，右端到滑块头中心
        val fillWidth = (trackWidth * fraction).coerceAtLeast(CapsuleTrackHeight)
        Box(
            modifier = Modifier
                .width(fillWidth)
                .height(CapsuleTrackHeight)
                .clip(YieYuShapes.pill)
                .background(activeColor ?: tokens.accent),
        )
        // 滑块头：胶囊形，嵌在轨道内跟手走
        val thumbTravel = (trackWidth - CapsuleThumbWidth - 8.dp).coerceAtLeast(0.dp)
        Box(
            modifier = Modifier
                .offset(x = 4.dp + thumbTravel * fraction)
                .size(width = CapsuleThumbWidth, height = CapsuleThumbHeight)
                .clip(YieYuShapes.pill)
                .background(thumbColor ?: tokens.onAccent)
                .border(1.dp, tokens.glassBorder, YieYuShapes.pill),
        )
    }
}

/** 胶囊开关：胶囊轨道 + 圆钮，开=强调色填充，关=玻璃底。 */
@Composable
fun CapsuleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val tokens = LocalYieYuTokens.current
    // 不用 by 委托在组合阶段读：动画帧只走 offset 的布局阶段，
    // 不重组整个开关（设置页一屏开关，逐帧重组是白付的）
    val knobOffset = animateDpAsState(
        targetValue = listOf(4.dp, 30.dp)[checked.compareTo(false)],
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 500f),
        label = "capsuleSwitchKnob",
    )
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(width = 68.dp, height = 48.dp)
            .alpha(enabled.controlAlpha())
            .pressHighlight(interactionSource, YieYuShapes.pill)
            .semantics {
                contentDescription?.let { this.contentDescription = it }
            }
            .toggleable(
                value = checked,
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 60.dp, height = 34.dp)
                .clip(YieYuShapes.pill)
                .background(
                    tokens.capsuleBackground(checked),
                )
                .border(1.dp, tokens.glassBorder, YieYuShapes.pill),
        ) {
            Box(
                modifier = Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(knobOffset.value.roundToPx(), 0) }
                    .align(Alignment.CenterStart)
                    .size(26.dp)
                    .clip(YieYuShapes.pill)
                    .background(
                        listOf(
                            tokens.onBackground.copy(alpha = 0.85f),
                            tokens.onAccent,
                        )[checked.compareTo(false)],
                    ),
            )
        }
    }
}

/** 胶囊芯片：分段/档位/预设等单选与动作项统一长相。选中=强调色实心胶囊，未选=玻璃胶囊。触控高 48dp，
 * 视觉高 40dp。 */
@Composable
fun CapsuleChip(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .height(48.dp)
            .alpha(enabled.controlAlpha())
            .pressHighlight(interactionSource, YieYuShapes.pill)
            .selectable(
                selected = selected,
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clip(YieYuShapes.pill)
                .background(
                    tokens.capsuleBackground(selected),
                )
                .border(
                    width = listOf(1.dp, 0.dp)[selected.compareTo(false)],
                    color = tokens.glassBorder,
                    shape = YieYuShapes.pill,
                )
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(
                LocalContentColor provides listOf(
                    tokens.onBackground,
                    tokens.onAccent,
                )[selected.compareTo(false)],
            ) {
                label()
            }
        }
    }
}

/** 胶囊分段选择：玻璃胶囊容器 + 滑动的强调色胶囊指示。选项数固定且一行放得下时用（音质档位、平台二选一等）；
 * 会换行的多选项组用 [CapsuleChip]。 */
@Composable
fun CapsuleSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    options.takeIf { it.isNotEmpty() } ?: return
    val tokens = LocalYieYuTokens.current
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .alpha(enabled.controlAlpha())
            .clip(YieYuShapes.pill)
            .background(tokens.glassTint.copy(alpha = maxOf(tokens.glassAlpha, 0.38f)))
            .border(1.dp, tokens.glassBorder, YieYuShapes.pill)
            .padding(4.dp),
    ) {
        val segmentWidth = maxWidth / options.size
        if (selectedIndex in options.indices) {
            // 同开关钮：指示器位移只走布局阶段，动画帧不重组整条分段
            val indicatorOffset = animateDpAsState(
                targetValue = segmentWidth * selectedIndex,
                animationSpec = spring(dampingRatio = 0.8f, stiffness = 450f),
                label = "capsuleSegmentedIndicator",
            )
            Box(
                modifier = Modifier
                    .offset {
                        androidx.compose.ui.unit.IntOffset(indicatorOffset.value.roundToPx(), 0)
                    }
                    .width(segmentWidth)
                    .fillMaxHeight()
                    .clip(YieYuShapes.pill)
                    .background(tokens.accent),
            )
        }
        Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
            options.forEachIndexed { index, option ->
                val interactionSource = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .width(segmentWidth)
                        .fillMaxHeight()
                        .pressHighlight(interactionSource, YieYuShapes.pill)
                        .selectable(
                            selected = index == selectedIndex,
                            enabled = enabled,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.RadioButton,
                            onClick = { onSelect(index) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = option,
                        style = MaterialTheme.typography.labelLarge,
                        color = listOf(
                            tokens.onBackground,
                            tokens.onAccent,
                        )[(index == selectedIndex).compareTo(false)],
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
            }
        }
    }
}

/** 胶囊单选钮：小胶囊轨道 + 圆点，替代 RadioButton（整行点击由调用方负责）。 */
@Composable
fun CapsuleRadio(
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = modifier.size(width = 52.dp, height = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 26.dp)
                .clip(YieYuShapes.pill)
                .background(
                    tokens.capsuleBackground(selected),
                )
                .border(1.dp, tokens.glassBorder, YieYuShapes.pill),
            contentAlignment = Alignment.Center,
        ) {
            selected.takeIf { it }?.let {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(YieYuShapes.pill)
                        .background(tokens.onAccent),
                )
            }
        }
    }
}

/** 胶囊控件禁用态统一透明度：启用全不透明，禁用压到 0.4。 */
private fun Boolean.controlAlpha(): Float =
    listOf(0.4f, 1f)[compareTo(false)]

/** 胶囊选中态底色表：选中强调色实心，未选玻璃底（开关/芯片/单选钮共用） */
private fun YieYuTokens.capsuleBackground(active: Boolean): Color = listOf(
    glassTint.copy(alpha = maxOf(glassAlpha, 0.38f)),
    accent,
)[active.compareTo(false)]
