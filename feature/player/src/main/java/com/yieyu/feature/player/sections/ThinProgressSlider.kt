package com.yieyu.feature.player.sections

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect

/** 细轨滑杆：触控区 48dp 高、轨 4dp；点按即跳、拖动跟手（胶囊滑杆 30dp 轨太粗） */
@Composable
internal fun ThinProgressSlider(
    fraction: Float,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    val clamped = fraction.coerceIn(0f, 1f)
    val currentOnScrub by rememberUpdatedState(onScrub)
    val currentOnFinished by rememberUpdatedState(onScrubFinished)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = clamped,
                    range = 0f..1f,
                )
                enabled.takeIf { it }?.let {
                    setProgress { target ->
                        currentOnScrub(target.coerceIn(0f, 1f))
                        currentOnFinished()
                        true
                    }
                }
            }
            .pointerInput(enabled) {
                enabled.takeIf { it } ?: return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun update(x: Float) {
                        currentOnScrub(
                            (x / size.width.toFloat()).coerceIn(0f, 1f),
                        )
                    }
                    update(down.position.x)
                    down.consume()
                    var pointer = down
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent()
                        val change = event.changes
                            .firstOrNull { it.id == pointer.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        pressed = change.pressed
                        pressed.takeUnless { it }?.let { change.consume() }
                        pressed.takeIf { it }?.let {
                            change.positionChange().takeIf { it != Offset.Zero }
                                ?.let { update(change.position.x) }
                            change.consume()
                            pointer = change
                        }
                    }
                    currentOnFinished()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val alpha = listOf(0.4f, 1f)[enabled.compareTo(false)]
        // 波形渲染（叶子收集独立流，1Hz 更新不重组整页）：已播强调色、未播淡色、未知桶细线占位（不假波形）、真静音小高度；
        // 无波形/全未知回退细轨。
        val waveform by waveformFlow.collectAsStateWithLifecycle()
        val peaks = waveform.peaks
        peaks.takeIf { it.isNotEmpty() && it.any { peak -> peak >= 0f } }
            ?.let {
            Canvas(Modifier.fillMaxWidth().height(36.dp)) {
                val barCount = peaks.size
                val step = size.width / barCount
                val barWidth = (step * 0.55f).coerceAtLeast(1f)
                for (i in peaks.indices) {
                    val peak = peaks[i]
                    val played = (i + 0.5f) / barCount <= clamped
                    val color = listOf(
                        tokens.onBackground.copy(alpha = 0.35f * alpha),
                        tokens.accent.copy(alpha = alpha),
                    )[played.compareTo(false)]
                    // 未知桶细线占位，真值按高度比例
                    val h = peak.takeIf { it < 0f }?.let { 2f }
                        ?: (peak.coerceIn(0f, 1f) * size.height)
                            .coerceAtLeast(3f)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(i * step, (size.height - h) / 2f),
                        size = androidx.compose.ui.geometry.Size(barWidth, h),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                            barWidth / 2f, barWidth / 2f,
                        ),
                    )
                }
            }
        } ?: Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(tokens.onBackground.copy(alpha = 0.25f * alpha)),
        )
        peaks.takeIf { it.isEmpty() || it.none { peak -> peak >= 0f } }
            ?.let {
            Box(
                modifier = Modifier
                    .width((maxWidth * clamped).coerceAtLeast(4.dp))
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(tokens.accent.copy(alpha = alpha)),
            )
        }
        Box(
            modifier = Modifier
                .offset(
                    x = (maxWidth * clamped - 6.dp)
                        .coerceIn(0.dp, (maxWidth - 12.dp).coerceAtLeast(0.dp)),
                )
                .size(12.dp)
                .clip(CircleShape)
                .background(tokens.accent.copy(alpha = alpha))
                .border(1.dp, tokens.onBackground.copy(alpha = 0.35f), CircleShape),
        )
    }
}

