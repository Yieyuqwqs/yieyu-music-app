package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.style.TextAlign
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.formatDuration
import kotlin.math.abs
import kotlinx.coroutines.flow.collect

/** 倍速/变调/定时/A-B 状态行：有任一生效才显示 */
@Composable
internal fun PlaybackFeatureStatus(speed: Float,
    pitchSemitones: Int,
    sleepAfterCurrent: Boolean,
    sleepRemainingMs: Long?,
    abLoopA: Long?,
    abLoopB: Long?) {
    val tokens = LocalYieYuTokens.current
    val parts = buildList {
        speed.takeIf { kotlin.math.abs(it - 1f) > 0.01f }?.let {
            add(String.format(java.util.Locale.US, "%.2fx", it))
        }
        pitchSemitones.takeIf { it != 0 }?.let { semi ->
            add(
                listOf("", "+")[(semi > 0).compareTo(false)] +
                    semi + " 半音",
            )
        }
        when {
            sleepAfterCurrent -> add("播完本曲停")
            sleepRemainingMs != null -> add(
                "定时 " + formatDuration(sleepRemainingMs),
            )
        }
        abLoopA?.let { loopA ->
            add(
                abLoopB?.let { loopB ->
                    "A-B " + formatDuration(loopA) +
                        "-" + formatDuration(loopB)
                } ?: ("A=" + formatDuration(loopA)),
            )
        }
    }
    parts.takeIf { it.isEmpty() }?.let { return }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = tokens.onBackgroundVariant,
        textAlign = TextAlign.Center,
    )
}

