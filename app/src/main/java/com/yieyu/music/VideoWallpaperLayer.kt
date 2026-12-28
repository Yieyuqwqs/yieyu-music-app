package com.yieyu.music

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.yieyu.core.player.VideoWallpaperPlayer

/** 动态壁纸层组装：播放器实例住 core:player，app 只持有生命周期注入容器。 */
@Composable
fun VideoWallpaperLayer(
    videoPath: String,
    playing: Boolean,
    jankDegradeEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var failed by remember(videoPath) { mutableStateOf(false) }
    val wallpaper = remember(videoPath) {
        VideoWallpaperPlayer(context, videoPath, jankDegradeEnabled) {
            failed = true
        }
    }
    DisposableEffect(wallpaper) {
        onDispose { wallpaper.release() }
    }
    LaunchedEffect(wallpaper, playing, failed, jankDegradeEnabled) {
        wallpaper.jankDegradeEnabled = jankDegradeEnabled
        wallpaper.setPlaying(playing && !failed)
    }
    when (failed) {
        true -> Unit
        false -> AndroidView(factory = { wallpaper.view }, modifier = modifier)
    }
}
