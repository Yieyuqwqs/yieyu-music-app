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
import com.yieyu.core.domain.repository.AudioFocusConfig

/**
 * [AudioInterruptionPolicy] 的 Android 执行层：把系统焦点事件与
 * 耳机拔出广播翻译进策略，把策略的 Decision 执行到播放器上。
 *
 * 线程约定：所有入口都在主线程（ExoPlayer 监听、设置页、焦点回调
 * 指定主线程 Handler、广播默认主线程），策略状态机不需要加锁。
 *
 * 关键细节：
 * - `setWillPauseWhenDucked(true)`：告诉系统「压低时我自己处理」，
 *   这样导航类打断会以 LOSS_TRANSIENT_CAN_DUCK 回调到我们手里，
 *   而不是系统自动压低后可能不恢复（真机上出现过压低后永不恢复）；
 * - `setAcceptsDelayedFocusGain(true)`：通话中点播放先停住，
 *   通话结束系统回调 GAIN 再自动续播，而不是直接失败装死；
 * - 压低/恢复音量走平滑过渡（约 250ms），且只动 duck 这一条增益线，
 *   与淡入淡出包络相乘，互不覆盖；压低目标由 AudioFocusConfig 的
 *   用户百分比映射（Policy 只给压低/不压两态，状态机不感知数值），
 *   压低中改百分比从当前值平滑滑到新目标；
 * - 执行暂停/恢复时置 [isApplyingDecision]，播放器的
 *   onPlayWhenReadyChanged 靠它区分「打断导致的暂停」和「用户暂停」，
 *   否则自动续播约定会被自己的暂停取消掉。
 */
class AudioInterruptionController(
    context: Context,
    initialConfig: AudioFocusConfig,
    private val callbacks: Callbacks,
) {

    interface Callbacks {
        /** 当前是否有播放意图（playWhenReady / 缓冲中想播） */
        fun intendsPlay(): Boolean

        /**
         * 打断导致的暂停（不是用户暂停，不要取消自动续播约定）。
         * [clearPlayIntent] 为 true 时界面应显示已暂停（永久丢失/耳机拔出/
         * 请求被拒）；为 false 时保留播放意图（临时打断，等焦点回来续播）。
         */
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
    private val policy =
        AudioInterruptionPolicy(initialConfig.behavior, initialConfig.pauseOnNoisy)

    /** 当前打断配置（duck 映射读它；设置变更时整体替换） */
    private var config: AudioFocusConfig = initialConfig.normalized()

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
    // API 24/25 没有这些能力，退回旧接口：系统自动 duck、请求要么成要么败，
    // 策略状态机照常工作，只是 duck 档在老系统上由系统代压。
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

    /**
     * 设置变更即时生效（不打扰无关的当前播放状态）。只改 duck
     * 百分比且正在压低时，Policy 决策仍是压低态，映射后目标
     * 变了，animateDuckTo 从当前值平滑滑过去，不阶跃。
     */
    fun onSettingsChanged(config: AudioFocusConfig) {
        if (released) return
        this.config = config.normalized()
        apply(
            policy.onSettingsChanged(
                this.config.behavior,
                this.config.pauseOnNoisy,
                callbacks.intendsPlay(),
            ),
        )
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
        animateDuckTo(config.mapDuckTarget(decision.duckFactor))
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
