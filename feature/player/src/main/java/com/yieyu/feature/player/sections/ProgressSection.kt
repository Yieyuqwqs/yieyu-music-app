package com.yieyu.feature.player.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.formatDuration
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import com.yieyu.feature.player.PlayerIntent

/** 细进度条区：强调色细轨 + 两端时间（对齐参考截图）。拖动本地状态不被时钟回弹，松手才 seek；
 * [onInteraction] 供歌词模式续命控制区。 */
@Composable
internal fun ProgressSection(
    durationMs: Long,
    songKey: String?,
    hasMedia: Boolean,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onInteraction: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    val duration = durationMs.coerceAtLeast(1L)
    // 单一时钟帧级位置，与歌词高亮同一源，不再各插值各的
    val smoothPositionMs = positionState.value
    // 拖进度本地状态：拖动中不派发 intent、不被 tick 回弹，松手才 seek
    var dragMs by remember(songKey) { mutableStateOf<Long?>(null) }
    val displayMs = (dragMs ?: smoothPositionMs).coerceIn(0L, duration)

    // 拖动时间气泡：跟手显示目标时间，松手消失。overlay 浮在进度条上方不占布局高（旧版常驻预留 28dp
    // 空槽挤压封面锚点）：按真实高度测量、汇报高度 0、向上贴齐放置
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(
                        minHeight = 0,
                        maxHeight = androidx.compose.ui.unit.Constraints.Infinity,
                    ),
                )
                layout(placeable.width, 0) {
                    placeable.place(0, -placeable.height)
                }
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        dragMs?.let {
            val bubbleFraction = (displayMs.toFloat() / duration.toFloat())
                .coerceIn(0f, 1f)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .offset(
                            x = (maxWidth * bubbleFraction - 28.dp)
                                .coerceIn(0.dp, (maxWidth - 56.dp).coerceAtLeast(0.dp)),
                        )
                        .width(56.dp)
                        .clip(YieYuShapes.small)
                        .background(tokens.accent)
                        .padding(vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatDuration(displayMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onAccent,
                    )
                }
            }
        }
    }
    ThinProgressSlider(
        fraction = displayMs.toFloat() / duration.toFloat(),
        waveformFlow = waveformFlow,
        enabled = hasMedia && durationMs > 0L,
        onScrub = { fraction ->
            dragMs = (fraction * duration).toLong()
            onInteraction()
        },
        onScrubFinished = {
            dragMs?.let { onIntent(PlayerIntent.SeekCommit(it)) }
            dragMs = null
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatDuration(displayMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
        Text(
            text = formatDuration(durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
    }
}

