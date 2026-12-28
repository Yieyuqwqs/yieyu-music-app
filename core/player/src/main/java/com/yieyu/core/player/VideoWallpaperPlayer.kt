package com.yieyu.core.player

// ALLOW_VIDEO_WALLPAPER：动态视频壁纸独立静音渲染器（preflight 红线放行标记）

import android.content.Context
import android.util.Log
import android.view.Choreographer
import android.view.TextureView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.io.File

/** 动态视频壁纸播放器：ExoPlayer + TextureView 静音循环，清晰不模糊。
 * 掉帧持续时按阶梯降档（540p/24 → 停动态显首帧），恢复带迟滞；
 * 解码错误回调上层停层露首帧海报并记日志，不静默黑屏。
 * media3 只关 core:player 一间（R7），app 只持有本控制器组装。 */
class VideoWallpaperPlayer(
    context: Context,
    videoPath: String,
    jankDegradeEnabled: Boolean,
    private val onError: () -> Unit,
) {
    var jankDegradeEnabled: Boolean = jankDegradeEnabled
        set(value) {
            field = value
            tier = WallpaperTier.FULL
            degrade = WallpaperDegradeHolder()
            applyTier()
            updatePlayWhenReady()
            updateMonitor()
        }
    private var failed = false
    private var playing = false
    private var tier = WallpaperTier.FULL
    private var degrade = WallpaperDegradeHolder()
    private val trackSelector = DefaultTrackSelector(context)
    private val player = ExoPlayer.Builder(context)
        .setTrackSelector(trackSelector)
        .build()
        .apply {
            volume = 0f
            repeatMode = Player.REPEAT_MODE_ALL
            setMediaItem(MediaItem.fromUri(File(videoPath).toURI().toString()))
            prepare()
        }
    val view: TextureView = TextureView(context).also { textureView ->
        player.setVideoTextureView(textureView)
        textureView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            applyCenterCrop(textureView, player.videoSize, r - l, b - t)
        }
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                applyCenterCrop(
                    textureView, videoSize, textureView.width, textureView.height,
                )
            }
        })
    }
    private val errorListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Log.w("Wallpaper", "video wallpaper failed: ${error.message}")
            failed = true
            updatePlayWhenReady()
            onError()
        }
    }
    private var lastFrameNs = 0L
    private var monitoring = false
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNs: Long) {
            val last = lastFrameNs
            lastFrameNs = frameTimeNs
            when {
                last > 0L -> degrade.onFrame(
                    (frameTimeNs - last) / 1_000_000L,
                ).takeIf { it != tier }?.let { setTier(it) }
                else -> Unit
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        player.addListener(errorListener)
        applyTier()
    }

    fun setPlaying(value: Boolean) {
        playing = value
        updatePlayWhenReady()
        updateMonitor()
    }

    fun release() {
        stopMonitor()
        player.removeListener(errorListener)
        player.release()
    }

    private fun setTier(value: WallpaperTier) {
        tier = value
        applyTier()
        updatePlayWhenReady()
    }

    // 档位 → 轨道封顶（STATIC 停播露首帧）
    private fun applyTier() {
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setMaxVideoSize(
                tier.maxWidth.coerceAtLeast(1), tier.maxHeight.coerceAtLeast(1),
            )
            .setMaxVideoFrameRate(tier.maxFps.coerceAtLeast(1))
            .build()
    }

    private fun updatePlayWhenReady() {
        player.playWhenReady = playing && !failed &&
            tier != WallpaperTier.STATIC
    }

    // 帧间隔监测：只在真播放且降级开关开时挂 Choreographer
    private fun updateMonitor() {
        val active = playing && jankDegradeEnabled && !failed
        when {
            active && !monitoring -> {
                monitoring = true
                lastFrameNs = 0L
                Choreographer.getInstance().postFrameCallback(frameCallback)
            }
            !active && monitoring -> stopMonitor()
            else -> Unit
        }
    }

    private fun stopMonitor() {
        monitoring = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }
}

private fun applyCenterCrop(
    view: TextureView,
    videoSize: VideoSize,
    viewWidth: Int,
    viewHeight: Int,
) {
    (viewWidth > 0 && viewHeight > 0 &&
        videoSize.width > 0 && videoSize.height > 0).takeIf { it }?.let {
        val videoAspect = videoSize.width.toFloat() / videoSize.height
        val viewAspect = viewWidth.toFloat() / viewHeight
        val matrix = android.graphics.Matrix()
        matrix.setScale(
            maxOf(1f, videoAspect / viewAspect),
            maxOf(1f, viewAspect / videoAspect),
            viewWidth / 2f,
            viewHeight / 2f,
        )
        view.setTransform(matrix)
    }
}
