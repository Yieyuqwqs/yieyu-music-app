package com.yieyu.feature.player

import com.yieyu.core.ui.formatDuration
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.FluidBackground
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.ImmersiveLyrics
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.rememberCoverColor
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
fun PlayerRoute(
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    viewModel: PlayerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val fallback = MaterialTheme.colorScheme.primary
    val coverColor by rememberCoverColor(state.song?.coverUrl, fallback)

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is PlayerEffect.ShowMessage ->
                    Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 频谱单独订阅（20fps），只影响 SpectrumBars，不触发整页重组
    val spectrum by viewModel.spectrum.collectAsStateWithLifecycle()

    PlayerScreen(
        state = state,
        spectrum = spectrum,
        onIntent = viewModel::dispatch,
        onBack = onBack,
        onOpenQueue = onOpenQueue,
        coverColor = coverColor,
    )
}

@Composable
fun PlayerScreen(
    state: PlayerUiState,
    spectrum: FloatArray,
    onIntent: (PlayerIntent) -> Unit,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    coverColor: Color,
    modifier: Modifier = Modifier,
) {
    var showLyrics by remember { mutableStateOf(false) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var dragX by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()

    FluidBackground(coverColor = coverColor) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .offset { IntOffset(0, dragOffset.roundToInt()) }
                .graphicsLayer { alpha = (1f - dragOffset / 1200f).coerceIn(0.35f, 1f) }
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = {
                            if (dragOffset > 160f) {
                                onBack()
                            } else {
                                scope.launch {
                                    animateFloat(dragOffset, 0f) { v -> dragOffset = v }
                                }
                            }
                            dragOffset = 0f
                        },
                    ) { _, dragAmount ->
                        dragOffset = (dragOffset + dragAmount).coerceAtLeast(0f)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (dragX > 140f) onIntent(PlayerIntent.Previous)
                            if (dragX < -140f) onIntent(PlayerIntent.Next)
                            dragX = 0f
                        },
                    ) { _, dragAmount -> dragX += dragAmount }
                }
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TopBar(
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                onToggleFavorite = { onIntent(PlayerIntent.ToggleFavorite) },
                onBack = onBack,
            )

            if (showLyrics) {
                ImmersiveLyrics(
                    lines = state.lyric.lines.map { line ->
                        LyricLineUi(
                            timeMs = line.timeMs,
                            text = line.text,
                            translation = line.translation,
                            roma = line.roma,
                            words = line.words.map { LyricWordUi(it.text, it.startMs, it.durationMs) },
                        )
                    },
                    positionMs = state.displayPositionMs,
                    modifier = Modifier.weight(1f),
                    highlight = Color.White,
                )
            } else {
                Spacer(Modifier.weight(0.35f))
                CoverArt(song = state.song, isPlaying = state.isPlaying, glow = coverColor)
                Spacer(Modifier.height(26.dp))
                Text(
                    text = state.song?.title ?: "未在播放",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.song?.artist ?: "去搜索页挑一首歌",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.66f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(18.dp))
                LyricWindow(
                    lyric = state.lyric,
                    positionMs = state.displayPositionMs,
                    height = 132.dp,
                )
                Spacer(Modifier.height(12.dp))
                SpectrumBars(bins = spectrum, barHeight = 48.dp)
                Spacer(Modifier.weight(0.4f))
            }

            state.audioDebug?.let { line ->
                Text(
                    text = "音频自检：$line",
                    style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                    color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                )
            }
            state.error?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFF9A9A),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }

            GlassSurface(
                modifier = Modifier.fillMaxWidth(),
                tint = Color.White,
                alpha = 0.16f,
                shape = RoundedCornerShape(26.dp),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    ProgressSection(state = state, onIntent = onIntent)
                    ControlSection(state = state, onIntent = onIntent)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { onIntent(PlayerIntent.CyclePlayMode) }) {
                            Icon(
                                imageVector = state.playMode.icon(),
                                contentDescription = state.playMode.label,
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = { showLyrics = !showLyrics }) {
                            Icon(
                                imageVector = Icons.Filled.Subtitles,
                                contentDescription = "歌词",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = { onIntent(PlayerIntent.ToggleTuning) }) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = "音质与增益",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                        IconButton(onClick = onOpenQueue) {
                            Icon(
                                imageVector = Icons.Filled.QueueMusic,
                                contentDescription = "播放队列",
                                tint = Color.White.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }

            if (state.showTuning) {
                TuningDialog(state = state, onIntent = onIntent)
            }

            if (state.showEqEditor) {
                EqEditor(
                    gains = state.eqGains,
                    enabled = state.eqEnabled,
                    preset = state.eqPreset,
                    onGain = { index, db -> onIntent(PlayerIntent.EqGainChanged(index, db)) },
                    onEnabled = { onIntent(PlayerIntent.EqEnabledChanged(it)) },
                    onPreset = { onIntent(PlayerIntent.EqPresetChanged(it)) },
                    onResetGains = { onIntent(PlayerIntent.ResetEqGains) },
                    onClose = { onIntent(PlayerIntent.ToggleEqEditor) },
                )
            }

            Spacer(Modifier.height(18.dp))
        }
    }
}

private suspend fun animateFloat(from: Float, to: Float, onUpdate: (Float) -> Unit) {
    val steps = 12
    for (i in 1..steps) {
        onUpdate(from + (to - from) * i / steps)
        kotlinx.coroutines.delay(12)
    }
}

@Composable
private fun TopBar(
    isBuffering: Boolean,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回",
                tint = Color.White.copy(alpha = 0.9f),
            )
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = if (isBuffering) "缓冲中…" else "正在播放",
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = 0.66f),
        )
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onToggleFavorite) {
            Icon(
                imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                contentDescription = if (isFavorite) "取消收藏" else "收藏",
                tint = if (isFavorite) Color(0xFFFF6B8A) else Color.White.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun CoverArt(song: Song?, isPlaying: Boolean, glow: Color) {
    val scale by animateFloatAsState(
        targetValue = if (isPlaying) 1.02f else 1f,
        animationSpec = tween(900),
        label = "cover-scale",
    )

    Box(
        modifier = Modifier
            .size(252.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .shadow(elevation = 26.dp, shape = RoundedCornerShape(28.dp), ambientColor = glow, spotColor = glow)
            .clip(RoundedCornerShape(28.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (song?.coverUrl.isNullOrBlank()) {
            Icon(
                imageVector = Icons.Filled.MusicNote,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(72.dp),
            )
        }
        AsyncImage(
            model = song?.coverUrl,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
    }
}

@Composable
private fun ProgressSection(state: PlayerUiState, onIntent: (PlayerIntent) -> Unit) {
    val duration = state.durationMs.coerceAtLeast(1L)

    Slider(
        value = state.displayPositionMs.coerceIn(0L, duration).toFloat(),
        onValueChange = { onIntent(PlayerIntent.SeekPreview(it.toLong())) },
        onValueChangeFinished = { onIntent(PlayerIntent.SeekCommit(state.seekProgressMs)) },
        valueRange = 0f..duration.toFloat(),
        enabled = state.hasMedia && state.durationMs > 0L,
        colors = SliderDefaults.colors(
            thumbColor = Color.White,
            activeTrackColor = Color.White,
            inactiveTrackColor = Color.White.copy(alpha = 0.28f),
        ),
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatDuration(state.displayPositionMs),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.6f),
        )
        Text(
            text = formatDuration(state.durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun ControlSection(state: PlayerUiState, onIntent: (PlayerIntent) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = { onIntent(PlayerIntent.Previous) },
            enabled = state.hasMedia,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = "上一首",
                tint = Color.White,
                modifier = Modifier.size(34.dp),
            )
        }
        Spacer(Modifier.width(18.dp))
        FilledIconButton(
            onClick = { onIntent(PlayerIntent.TogglePlay) },
            enabled = state.hasMedia,
            modifier = Modifier.size(68.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = Color.White.copy(alpha = 0.92f),
                contentColor = Color(0xFF0B0E14),
            ),
        ) {
            Icon(
                imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (state.isPlaying) "暂停" else "播放",
                modifier = Modifier.size(36.dp),
            )
        }
        Spacer(Modifier.width(18.dp))
        IconButton(
            onClick = { onIntent(PlayerIntent.Next) },
            enabled = state.hasNext,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = "下一首",
                tint = Color.White,
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

