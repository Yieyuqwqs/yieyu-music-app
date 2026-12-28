package com.yieyu.feature.player.sections

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.CapsuleSlider
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect

/** 系统音量弹窗：AudioManager STREAM_MUSIC，真功能 */
@Composable
internal fun VolumeDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val maxVolume = remember(audioManager) {
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            .coerceAtLeast(1)
    }
    var volume by remember(audioManager) {
        mutableStateOf(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat(),
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("音量") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = listOf(
                            Icons.Filled.VolumeUp, Icons.Filled.VolumeOff,
                        )[(volume <= 0f).compareTo(false)],
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "${(volume / maxVolume * 100).roundToInt()}%",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                CapsuleSlider(
                    value = volume,
                    onValueChange = { value ->
                        volume = value
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            value.roundToInt().coerceIn(0, maxVolume),
                            0,
                        )
                    },
                    valueRange = 0f..maxVolume.toFloat(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

