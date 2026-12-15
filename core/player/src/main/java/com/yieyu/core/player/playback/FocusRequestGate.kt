package com.yieyu.core.player.playback

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

// 双耳/DJ 共用焦点骨架：API 26+ 用 AudioFocusRequest，低版本退旧接口
internal class FocusRequestGate(
    private val audioManager: AudioManager?,
    private val focusListener: AudioManager.OnAudioFocusChangeListener,
) {
    private var focusRequest: AudioFocusRequest? = null

    @Suppress("DEPRECATION")
    fun request() {
        val manager = audioManager ?: return
        Build.VERSION.SDK_INT.takeIf { it >= Build.VERSION_CODES.O }
            ?.let {
                val request = AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = request
                manager.requestAudioFocus(request)
            } ?: manager.requestAudioFocus(
            focusListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN,
        )
    }

    @Suppress("DEPRECATION")
    fun abandon() {
        val manager = audioManager ?: return
        Build.VERSION.SDK_INT.takeIf { it >= Build.VERSION_CODES.O }
            ?.let {
                focusRequest?.let { request ->
                    manager.abandonAudioFocusRequest(request)
                }
                focusRequest = null
            } ?: manager.abandonAudioFocus(focusListener)
    }
}
