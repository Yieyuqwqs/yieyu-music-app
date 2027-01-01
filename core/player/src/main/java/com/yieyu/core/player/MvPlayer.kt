package com.yieyu.core.player

import android.content.Context
import android.view.TextureView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.yieyu.core.domain.model.MvStream

/** MV 独立播放器：不碰主播放串行链与音效链，进 MV 时上层暂停音频、退出恢复。 */
class MvPlayer(
    context: Context,
    stream: MvStream,
    optionIndex: Int,
    startPositionMs: Long,
    private val onError: (String) -> Unit,
) {
    private val dataSourceFactory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(20_000)
        .setReadTimeoutMs(25_000)
        .setDefaultRequestProperties(stream.headers)

    private fun sourceOf(url: String) = ProgressiveMediaSource.Factory(dataSourceFactory)
        .createMediaSource(MediaItem.fromUri(url))

    private val player = ExoPlayer.Builder(context)
        .experimentalSetDynamicSchedulingEnabled(false)
        .build().apply {
        val video = sourceOf(stream.options[optionIndex].url)
        setMediaSource(
            stream.audioUrl?.let { MergingMediaSource(video, sourceOf(it)) } ?: video,
        )
        seekTo(startPositionMs)
        prepare()
        playWhenReady = true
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

            override fun onPlayerError(error: PlaybackException) {
                onError(error.message ?: "MV 播放失败")
            }
        })
    }

    val isPlaying: Boolean get() = player.isPlaying
    val positionMs: Long get() = player.currentPosition.coerceAtLeast(0L)
    val durationMs: Long get() = player.duration.takeIf { it > 0 } ?: 0L

    fun toggle() {
        player.playWhenReady = player.playWhenReady.not()
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
    }

    fun release() {
        player.release()
    }

    private fun applyCenterCrop(
        view: TextureView,
        videoSize: VideoSize,
        viewWidth: Int,
        viewHeight: Int,
    ) {
        listOf(viewWidth, viewHeight, videoSize.width, videoSize.height)
            .takeIf { sizes -> sizes.all { it > 0 } } ?: return
        val scale = maxOf(
            viewWidth.toFloat() / videoSize.width,
            viewHeight.toFloat() / videoSize.height,
        )
        val matrix = android.graphics.Matrix()
        matrix.setScale(
            scale * videoSize.width / viewWidth,
            scale * videoSize.height / viewHeight,
            viewWidth / 2f,
            viewHeight / 2f,
        )
        view.setTransform(matrix)
    }
}
