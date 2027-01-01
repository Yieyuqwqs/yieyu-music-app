package com.yieyu.feature.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.yieyu.core.domain.model.MvStream
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MvRepository
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.player.MvPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay

@HiltViewModel
class MvViewModel @Inject constructor(
    private val repository: MvRepository,
) : ViewModel() {

    suspend fun load(song: Song): MvStream? = repository.mvFor(song)
}

/** 软件内 MV：独立播放器全屏放，不跳浏览器；进时暂停音频、退出恢复。 */
@Composable
internal fun MvDialog(
    song: Song,
    wasPlaying: Boolean,
    onPauseAudio: () -> Unit,
    onResumeAudio: () -> Unit,
    onDismiss: () -> Unit,
    viewModel: MvViewModel = hiltViewModel(),
) {
    var stream by remember(song.id) { mutableStateOf<MvStream?>(null) }
    var loadState by remember(song.id) { mutableStateOf("loading") }
    var errorText by remember(song.id) { mutableStateOf<String?>(null) }
    var optionIndex by remember(song.id) { mutableStateOf(0) }
    var startPositionMs by remember(song.id) { mutableLongStateOf(0L) }
    var positionMs by remember(song.id) { mutableLongStateOf(0L) }
    var durationMs by remember(song.id) { mutableLongStateOf(0L) }
    var playing by remember(song.id) { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(song.id) {
        wasPlaying.takeIf { it }?.let { onPauseAudio() }
        runCatching { viewModel.load(song) }
            .onSuccess { loaded ->
                stream = loaded
                loadState = loaded?.let { "ready" } ?: "none"
            }
            .onFailure { error ->
                errorText = error.message ?: "MV 取链失败"
                loadState = "error"
            }
    }
    DisposableEffect(song.id) {
        onDispose { wasPlaying.takeIf { it }?.let { onResumeAudio() } }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when (loadState) {
                "loading" -> CircularProgressIndicator(color = Color.White)
                "none" -> Text("这首歌没有官方 MV", color = Color.White)
                "error" -> Text(errorText ?: "MV 取链失败", color = Color.White)
                else -> stream?.let { mv ->
                    val player = remember(mv, optionIndex) {
                        MvPlayer(
                            context = context,
                            stream = mv,
                            optionIndex = optionIndex,
                            startPositionMs = startPositionMs,
                            onError = { errorText = it },
                        )
                    }
                    DisposableEffect(player) {
                        onDispose {
                            startPositionMs = player.positionMs
                            player.release()
                        }
                    }
                    LaunchedEffect(player) {
                        while (true) {
                            positionMs = player.positionMs
                            durationMs = player.durationMs
                            playing = player.isPlaying
                            delay(500)
                        }
                    }
                    Column(Modifier.fillMaxSize()) {
                        AndroidView(
                            factory = { player.view },
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                        errorText?.let { Text(it, color = Color.White) }
                        Slider(
                            value = positionMs.toFloat(),
                            onValueChange = { player.seekTo(it.toLong()) },
                            valueRange = 0f..durationMs.coerceAtLeast(1L).toFloat(),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { player.toggle() }) {
                                Text(
                                    listOf("播放", "暂停")[playing.asBit()],
                                    color = Color.White,
                                )
                            }
                            mv.options.forEachIndexed { index, option ->
                                TextButton(
                                    onClick = {
                                        startPositionMs = player.positionMs
                                        optionIndex = index
                                    },
                                ) {
                                    Text(
                                        option.label,
                                        color = listOf(
                                            Color.Gray,
                                            MaterialTheme.colorScheme.primary,
                                        )[(index == optionIndex).asBit()],
                                    )
                                }
                            }
                            Box(Modifier.weight(1f))
                            TextButton(onClick = onDismiss) {
                                Text("关闭", color = Color.White)
                            }
                        }
                    }
                }
            }
            loadState.takeUnless { it == "ready" }?.let {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                ) { Text("关闭", color = Color.White) }
            }
        }
    }
}
