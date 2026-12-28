package com.yieyu.feature.player

import android.widget.Toast
import androidx.compose.ui.layout.layout
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.Song
import com.yieyu.core.ui.rememberCoverColor
import kotlinx.coroutines.flow.collect

@Composable
fun PlayerRoute(
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    /** 「更多 > 显示 > 歌词显示设置」直达设置页 APP 内歌词子页 */
    onOpenLyricSettings: () -> Unit = {},
    viewModel: PlayerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val themeSettings by viewModel.themeSettings.collectAsStateWithLifecycle()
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

    PlayerScreen(
        state = state,
        spectrumFlow = viewModel.spectrum,
        beatPulseFlow = viewModel.beatPulse,
        beatPulseEnabled = themeSettings.beatPulseEnabled,
        positionFlow = viewModel.positionMs,
        waveformFlow = viewModel.waveform,
        onIntent = viewModel::dispatch,
        onBack = onBack,
        onOpenQueue = onOpenQueue,
        coverColor = coverColor,
        coverStyle = themeSettings.coverStyle,
        spectrumStyle = themeSettings.spectrumStyle,
        onCoverStyleChange = viewModel::setCoverStyle,
        onSpectrumStyleChange = viewModel::setSpectrumStyle,
        lyricAnimationEnabled = themeSettings.lyricAnimationEnabled,
        onLyricAnimationChange = viewModel::setLyricAnimationEnabled,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onOpenLyricSettings = onOpenLyricSettings,
        onLoadCrossSource = viewModel::loadCrossSource,
        onImportEqCurves = viewModel::importEqCurves,
    )
}

