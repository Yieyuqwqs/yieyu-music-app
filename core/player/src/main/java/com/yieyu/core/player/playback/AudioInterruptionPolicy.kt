package com.yieyu.core.player.playback

import com.yieyu.core.domain.repository.AudioFocusBehavior

/**
 * 音频打断策略的纯状态机（不依赖 Android API，便于单测）。
 *
 * 为什么不用 ExoPlayer 自带的 handleAudioFocus：它只有「抢/不抢」两档，
 * 做不了「导航提示时压低音量继续播」；耳机拔出暂停也和焦点绑死、没有
 * 独立开关。策略抽成纯逻辑后，Android 侧（[AudioInterruptionController]）
 * 只负责把系统事件翻译进来、把 [Decision] 执行出去。
 *
 * 恢复策略（合理且可预期）：
 * - 临时打断（来电等 LOSS_TRANSIENT）暂停，焦点回来**自动续播**——
 *   前提是打断前确实有播放意图；用户在打断期间明确暂停过则取消续播；
 * - 可压低的临时打断（导航提示 LOSS_TRANSIENT_CAN_DUCK）：
 *   DUCK 档只压音量不暂停，提示结束恢复；PAUSE 档按临时打断暂停+续播；
 * - 永久丢失（别的播放器开播 LOSS）暂停且**不**自动续播，
 *   不和对方抢来抢去；
 * - 耳机拔出/蓝牙断开暂停且不自动续播（重新插上不该突然出声）；
 * - 焦点请求被拒（通话中点播放）不硬播；延迟授予（delayed）先暂停、
 *   焦点真正回来再续播。
 *
 * 所有入口都返回 [Decision]，调用方无条件执行即可，不需要再判断。
 * [Decision.duckFactor] 是目标压低系数（1 = 不压），执行方负责平滑过渡，
 * 且必须与淡入淡出包络相乘而不是互相覆盖（两条独立增益线）。
 */
class AudioInterruptionPolicy(
    behavior: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
    pauseOnNoisy: Boolean = true,
) {

    /** 系统焦点变化（与 AudioManager 的四个常量一一对应） */
    enum class FocusEvent { GAIN, LOSS, LOSS_TRANSIENT, LOSS_TRANSIENT_CAN_DUCK }

    /** 焦点请求结果（与 AudioManager 的三个返回值一一对应） */
    enum class RequestResult { GRANTED, DELAYED, FAILED }

    data class Decision(
        /** 需要暂停播放（执行方暂停时不要再当作「用户暂停」喂回来） */
        val pause: Boolean = false,
        /** 需要恢复播放（仅临时打断/延迟授予后自动续播时为 true） */
        val resume: Boolean = false,
        /** 目标压低系数：1 = 正常音量，[DUCK_FACTOR] = 压低中 */
        val duckFactor: Float = 1f,
        /** 需要向系统请求焦点（用户表达播放意图且策略不是共同播放时） */
        val requestFocus: Boolean = false,
        /** 需要放弃焦点（用户暂停/停止/切到共同播放时，别占着不放） */
        val abandonFocus: Boolean = false,
        /**
         * 暂停的同时清掉播放意图（界面显示为已暂停、toggle 按恢复处理）：
         * 永久丢失/耳机拔出/焦点请求被拒时为 true；
         * 临时打断/延迟授予时为 false——意图保留，界面仍显示播放中，
         * 用户此时点暂停即可取消自动续播。
         */
        val clearPlayIntent: Boolean = false,
    )

    var behavior: AudioFocusBehavior = behavior
        private set

    var pauseOnNoisy: Boolean = pauseOnNoisy
        private set

    /** 当前是否处于压低中（DUCK 档被导航类打断时） */
    var isDucked: Boolean = false
        private set

    /** 临时打断暂停中、等焦点回来自动续播 */
    private var resumeOnGain = false

    /** 我们自认为持有焦点（请求成功或收到 GAIN 后） */
    private var focusHeld = false

    private fun decision(
        pause: Boolean = false,
        resume: Boolean = false,
        requestFocus: Boolean = false,
        abandonFocus: Boolean = false,
        clearPlayIntent: Boolean = false,
    ) = Decision(
        pause = pause,
        resume = resume,
        duckFactor = if (isDucked) DUCK_FACTOR else 1f,
        requestFocus = requestFocus,
        abandonFocus = abandonFocus,
        clearPlayIntent = clearPlayIntent,
    )

    /**
     * 用户表达播放意图（点播放/切歌起播/通知栏恢复，任何入口）。
     * 共同播放不请求焦点；其余档位请求，请求结果走 [onRequestResult]。
     * 已经持有焦点时不重复请求。
     */
    fun onUserPlay(): Decision {
        // 用户主动播放 = 放弃「等焦点自动续播」的旧约定，
        // 接下来播不播由这次请求的结果决定
        resumeOnGain = false
        if (behavior == AudioFocusBehavior.NONE) {
            isDucked = false
            return decision(abandonFocus = focusHeld).also { focusHeld = false }
        }
        return decision(requestFocus = !focusHeld)
    }

    /** 焦点请求结果回来：被拒不硬播，延迟授予先停住等 GAIN 再续 */
    fun onRequestResult(result: RequestResult): Decision = when (result) {
        RequestResult.GRANTED -> {
            focusHeld = true
            decision()
        }
        RequestResult.DELAYED -> {
            // 系统承诺焦点空出来会回调 GAIN；先暂停，回来自动续播
            resumeOnGain = true
            decision(pause = true)
        }
        RequestResult.FAILED -> {
            focusHeld = false
            resumeOnGain = false
            decision(pause = true, clearPlayIntent = true)
        }
    }

    /**
     * 用户明确暂停。取消一切自动续播约定并放弃焦点——
     * 占着焦点会让别的 App 以为我们还在播。
     */
    fun onUserPause(): Decision {
        resumeOnGain = false
        isDucked = false
        val abandon = focusHeld
        focusHeld = false
        return decision(abandonFocus = abandon)
    }

    /** 停止/释放：与用户暂停同理，且清掉压低状态 */
    fun onStop(): Decision = onUserPause()

    /**
     * 系统焦点变化。[intendsPlay] = 当前是否有播放意图
     * （playWhenReady 或缓冲中想播）；没有播放意图时打断事件不该
     * 制造「自动续播」——用户本来就停着，焦点回来不能自己响。
     */
    fun onFocusChange(event: FocusEvent, intendsPlay: Boolean): Decision = when (event) {
        FocusEvent.GAIN -> {
            // 只有「预期中的 GAIN」才算持有焦点：临时打断/延迟授予在等它回来
            // （resumeOnGain）、压低中在等恢复（isDucked）、或本来就持有。
            // 永久丢失/用户暂停/耳机拔出/请求被拒之后再收到 GAIN 是迟到或
            // 无关的回调——若把它当成持有，下次用户点播放就不会重新请求焦点，
            // 会和已经接管的播放器一起出声。
            if (!focusHeld && !resumeOnGain && !isDucked) {
                decision()
            } else {
                focusHeld = true
                val wasDucked = isDucked
                isDucked = false
                val resume = resumeOnGain && !wasDucked
                resumeOnGain = false
                decision(resume = resume)
            }
        }
        FocusEvent.LOSS -> {
            // 永久丢失：别的播放器接管。暂停、不续播、不再占焦点
            focusHeld = false
            resumeOnGain = false
            isDucked = false
            decision(pause = intendsPlay, clearPlayIntent = intendsPlay)
        }
        FocusEvent.LOSS_TRANSIENT -> {
            // 来电等：暂停，焦点回来自动续播（打断前在播才续）
            isDucked = false
            resumeOnGain = intendsPlay
            decision(pause = intendsPlay)
        }
        FocusEvent.LOSS_TRANSIENT_CAN_DUCK -> when (behavior) {
            AudioFocusBehavior.DUCK -> {
                // 导航提示：压低继续播，GAIN 时恢复音量
                if (intendsPlay) isDucked = true
                decision()
            }
            AudioFocusBehavior.PAUSE -> {
                isDucked = false
                resumeOnGain = intendsPlay
                decision(pause = intendsPlay)
            }
            AudioFocusBehavior.NONE -> decision()
        }
    }

    /**
     * 耳机拔出 / 蓝牙断开。暂停且不自动续播（重新插上不突然出声），
     * 同时放弃焦点。开关关掉时完全不干预（声音切到外放继续播，
     * 这是用户明确选择的结果）。
     */
    fun onNoisy(intendsPlay: Boolean): Decision {
        if (!pauseOnNoisy || !intendsPlay) return decision()
        resumeOnGain = false
        isDucked = false
        val abandon = focusHeld
        focusHeld = false
        return decision(pause = true, abandonFocus = abandon, clearPlayIntent = true)
    }

    /**
     * 设置变更即时生效：
     * - 切到共同播放：恢复音量、放弃焦点、取消自动续播约定；
     * - 从共同播放切回抢焦点且正在播：立刻请求焦点；
     * - 压低中切到暂停档：按临时打断处理（暂停，焦点回来续播）；
     * - 只改耳机开关：不打扰当前播放。
     */
    fun onSettingsChanged(
        newBehavior: AudioFocusBehavior,
        newPauseOnNoisy: Boolean,
        intendsPlay: Boolean,
    ): Decision {
        val old = behavior
        behavior = newBehavior
        pauseOnNoisy = newPauseOnNoisy
        if (newBehavior == AudioFocusBehavior.NONE) {
            isDucked = false
            resumeOnGain = false
            val abandon = focusHeld
            focusHeld = false
            return decision(abandonFocus = abandon)
        }
        if (old == AudioFocusBehavior.NONE && intendsPlay && !focusHeld) {
            return decision(requestFocus = true)
        }
        if (isDucked && newBehavior == AudioFocusBehavior.PAUSE) {
            isDucked = false
            resumeOnGain = intendsPlay
            return decision(pause = intendsPlay)
        }
        return decision()
    }

    companion object {
        /** 压低系数：约 -14dB，导航语音听得清、音乐还在（与系统自动 duck 量级一致） */
        const val DUCK_FACTOR = 0.2f
    }
}
