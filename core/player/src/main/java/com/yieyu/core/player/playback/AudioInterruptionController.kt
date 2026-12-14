package com.yieyu.core.player.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.yieyu.core.domain.repository.AudioFocusBehavior

/** [AudioInterruptionPolicy] 的 Android 执行层：把系统焦点事件与耳机拔出广播翻译进策略，
 * 把策略的 Decision 执行到播放器上。 */
class AudioInterruptionController(
    context: Context,
    initialBehavior: AudioFocusBehavior,
    initialPauseOnNoisy: Boolean,
    initialDuckVolumePercent: Int,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        /** 当前是否有播放意图（playWhenReady / 缓冲中想播） */
        fun intendsPlay(): Boolean

        /** 打断导致的暂停（不是用户暂停，不要取消自动续播约定）。[clearPlayIntent] 为 true 时界
         * 面应显示已暂停（永久丢失/耳机拔出/请求被拒）；为 false 时保留播放意图（临时打断，等焦点回来续播）。 */
        fun pauseForInterruption(clearPlayIntent: Boolean)

        /** 临时打断结束后的自动续播 */
        fun resumeAfterInterruption()

        /** duck 增益线目标值（平滑过渡的每一步都会回调） */
        fun setDuckFactor(factor: Float)
    }

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val policy = AudioInterruptionPolicy(
        initialBehavior, initialPauseOnNoisy, initialDuckVolumePercent,
    )

    /** 正在执行策略的暂停/恢复：播放器监听靠它避免把打断暂停当用户暂停 */
    var isApplyingDecision: Boolean = false
        private set

    private var duckFactorCurrent = 1f
    private var duckAnimation: Runnable? = null
    private var released = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val event = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> AudioInterruptionPolicy.FocusEvent.GAIN
            AudioManager.AUDIOFOCUS_LOSS -> AudioInterruptionPolicy.FocusEvent.LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                AudioInterruptionPolicy.FocusEvent.LOSS_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                AudioInterruptionPolicy.FocusEvent.LOSS_TRANSIENT_CAN_DUCK
            else -> return@OnAudioFocusChangeListener
        }
        apply(policy.onFocusChange(event, callbacks.intendsPlay()))
    }

    // API 26+ 用 AudioFocusRequest（能声明 willPauseWhenDucked/延迟授予）；
    // API 24/25 没有这些能力，退回旧接口：系统自动 duck、请求要么成要么败。
    private val focusRequest: AudioFocusRequest? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusListener, handler)
                .build()
        } else {
            null
        }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                apply(policy.onNoisy(callbacks.intendsPlay()))
            }
        }
    }

    init {
        // 系统保护广播；NOT_EXPORTED 在 Android 14+ 仍可收到系统广播
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    /** 用户表达播放意图（任何入口的 playWhenReady 变 true） */
    fun onUserPlay() {
        if (!released) apply(policy.onUserPlay())
    }

    /** 用户明确暂停（任何入口的 playWhenReady 变 false，且不是打断导致的） */
    fun onUserPause() {
        if (!released) apply(policy.onUserPause())
    }

    /** 停止播放：放弃焦点、恢复音量、取消自动续播 */
    fun onStop() {
        if (!released) apply(policy.onStop())
    }

    /** 设置变更即时生效（不打扰无关的当前播放状态）；压低中改百分比时 Decision 带新系数，
     * [apply] 的 animateDuckTo 即时过渡。 */
    fun onSettingsChanged(
        behavior: AudioFocusBehavior,
        pauseOnNoisy: Boolean,
        duckVolumePercent: Int,
    ) {
        if (!released) {
            apply(
                policy.onSettingsChanged(
                    behavior, pauseOnNoisy, duckVolumePercent,
                    callbacks.intendsPlay(),
                ),
            )
        }
    }

    fun release() {
        if (released) return
        released = true
        duckAnimation?.let { handler.removeCallbacks(it) }
        duckAnimation = null
        runCatching { appContext.unregisterReceiver(noisyReceiver) }
        abandonFocus()
    }

    private fun apply(decision: AudioInterruptionPolicy.Decision) {
        if (released) return
        if (decision.abandonFocus) abandonFocus()
        if (decision.requestFocus) requestFocus()
        animateDuckTo(decision.duckFactor)
        if (decision.pause || decision.resume) {
            isApplyingDecision = true
            try {
                if (decision.pause) callbacks.pauseForInterruption(decision.clearPlayIntent)
                if (decision.resume) callbacks.resumeAfterInterruption()
            } finally {
                isApplyingDecision = false
            }
        }
    }

    private fun requestFocus() {
        val manager = audioManager ?: return
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                manager.requestAudioFocus(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN,
                )
            }
        }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val mapped = when (result) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED ->
                AudioInterruptionPolicy.RequestResult.GRANTED
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED ->
                AudioInterruptionPolicy.RequestResult.DELAYED
            else -> AudioInterruptionPolicy.RequestResult.FAILED
        }
        // 请求结果可能立刻要求暂停（被拒/延迟）：走同一条执行路径
        apply(policy.onRequestResult(mapped))
    }

    private fun abandonFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                manager.abandonAudioFocusRequest(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(focusListener)
            }
        }
    }

    /** duck 增益平滑过渡：25ms 一步、约 250ms 到位，避免音量阶跃咔哒声 */
    private fun animateDuckTo(target: Float) {
        if (duckFactorCurrent == target) return
        duckAnimation?.let { handler.removeCallbacks(it) }
        val start = duckFactorCurrent
        val startedAt = System.currentTimeMillis()
        val step = object : Runnable {
            override fun run() {
                val elapsed = System.currentTimeMillis() - startedAt
                val fraction = (elapsed.toFloat() / DUCK_TRANSITION_MS).coerceIn(0f, 1f)
                duckFactorCurrent = start + (target - start) * fraction
                callbacks.setDuckFactor(duckFactorCurrent)
                if (fraction < 1f) {
                    handler.postDelayed(this, DUCK_STEP_MS)
                } else {
                    duckAnimation = null
                }
            }
        }
        duckAnimation = step
        handler.post(step)
    }

    private companion object {
        const val DUCK_TRANSITION_MS = 250L
        const val DUCK_STEP_MS = 25L
    }
}
