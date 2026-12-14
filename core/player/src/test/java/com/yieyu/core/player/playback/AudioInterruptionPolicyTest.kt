package com.yieyu.core.player.playback

import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.player.playback.AudioInterruptionPolicy.FocusEvent
import com.yieyu.core.player.playback.AudioInterruptionPolicy.RequestResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioInterruptionPolicyTest {

    private fun policy(
        behavior: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
        pauseOnNoisy: Boolean = true,
        duckVolumePercent: Int = 20,
    ) = AudioInterruptionPolicy(behavior, pauseOnNoisy, duckVolumePercent)

    /** 模拟已持有焦点并在播放 */
    private fun playingPolicy(
        behavior: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
        pauseOnNoisy: Boolean = true,
        duckVolumePercent: Int = 20,
    ): AudioInterruptionPolicy {
        val policy = policy(behavior, pauseOnNoisy, duckVolumePercent)
        assertTrue(policy.onUserPlay().requestFocus)
        policy.onRequestResult(RequestResult.GRANTED)
        return policy
    }

    @Test
    fun userPlay_requestsFocusOnce() {
        val policy = playingPolicy()
        // 已持有焦点时切歌起播不重复请求
        assertFalse(policy.onUserPlay().requestFocus)
    }

    @Test
    fun userPlay_commonPlayback_neverRequestsFocus() {
        val policy = policy(AudioFocusBehavior.NONE)
        assertFalse(policy.onUserPlay().requestFocus)
    }

    @Test
    fun transientLoss_pausesAndResumesOnGain() {
        val policy = playingPolicy()
        val loss = policy.onFocusChange(FocusEvent.LOSS_TRANSIENT, intendsPlay = true)
        assertTrue(loss.pause)
        assertFalse(loss.clearPlayIntent)
        val gain = policy.onFocusChange(FocusEvent.GAIN, intendsPlay = true)
        assertTrue(gain.resume)
    }

    @Test
    fun transientLoss_whileUserPaused_doesNotManufactureResume() {
        val policy = playingPolicy()
        policy.onUserPause()
        val loss = policy.onFocusChange(FocusEvent.LOSS_TRANSIENT, intendsPlay = false)
        assertFalse(loss.pause)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
    }

    @Test
    fun userPauseDuringTransient_cancelsAutoResume() {
        val policy = playingPolicy()
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT, intendsPlay = true)
        val pause = policy.onUserPause()
        assertTrue(pause.abandonFocus)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
    }

    @Test
    fun permanentLoss_pausesClearsIntentAndNeverResumes() {
        val policy = playingPolicy()
        val loss = policy.onFocusChange(FocusEvent.LOSS, intendsPlay = true)
        assertTrue(loss.pause)
        assertTrue(loss.clearPlayIntent)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
        // 之后用户再点播放要重新请求焦点
        assertTrue(policy.onUserPlay().requestFocus)
    }

    @Test
    fun duckableLoss_duckBehavior_lowersVolumeAndRestoresOnGain() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        val duck = policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        assertFalse(duck.pause)
        assertEquals(0.2f, duck.duckFactor)
        val gain = policy.onFocusChange(FocusEvent.GAIN, intendsPlay = true)
        assertFalse(gain.resume)
        assertEquals(1f, gain.duckFactor)
    }

    @Test
    fun duckableLoss_pauseBehavior_pausesAndResumes() {
        val policy = playingPolicy(AudioFocusBehavior.PAUSE)
        val loss = policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        assertTrue(loss.pause)
        assertEquals(1f, loss.duckFactor)
        assertTrue(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = true).resume)
    }

    @Test
    fun duckableLoss_whilePaused_doesNotDuck() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        val duck = policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = false)
        assertEquals(1f, duck.duckFactor)
        assertFalse(policy.isDucked)
    }

    @Test
    fun requestDenied_doesNotPlay() {
        val policy = policy()
        assertTrue(policy.onUserPlay().requestFocus)
        val denied = policy.onRequestResult(RequestResult.FAILED)
        assertTrue(denied.pause)
        assertTrue(denied.clearPlayIntent)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
    }

    @Test
    fun requestDelayed_pausesThenResumesOnGain() {
        val policy = policy()
        policy.onUserPlay()
        val delayed = policy.onRequestResult(RequestResult.DELAYED)
        assertTrue(delayed.pause)
        assertFalse(delayed.clearPlayIntent)
        assertTrue(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = true).resume)
    }

    @Test
    fun noisy_pausesClearsIntentAndNeverAutoResumes() {
        val policy = playingPolicy()
        val noisy = policy.onNoisy(intendsPlay = true)
        assertTrue(noisy.pause)
        assertTrue(noisy.clearPlayIntent)
        assertTrue(noisy.abandonFocus)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
    }

    @Test
    fun noisy_switchOffOrNotPlaying_doesNothing() {
        assertFalse(playingPolicy(pauseOnNoisy = false).onNoisy(intendsPlay = true).pause)
        assertFalse(playingPolicy().onNoisy(intendsPlay = false).pause)
    }

    @Test
    fun noisy_whileDucked_restoresVolume() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        val noisy = policy.onNoisy(intendsPlay = true)
        assertTrue(noisy.pause)
        assertEquals(1f, noisy.duckFactor)
        assertFalse(policy.isDucked)
    }

    @Test
    fun settings_switchToCommonPlayback_abandonsFocusAndUnducks() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.NONE,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 20,
            intendsPlay = true,
        )
        assertTrue(changed.abandonFocus)
        assertEquals(1f, changed.duckFactor)
        assertFalse(policy.onUserPlay().requestFocus)
    }

    @Test
    fun settings_switchBackFromCommonPlaybackWhilePlaying_requestsFocus() {
        val policy = policy(AudioFocusBehavior.NONE)
        policy.onUserPlay()
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.PAUSE,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 20,
            intendsPlay = true,
        )
        assertTrue(changed.requestFocus)
    }

    @Test
    fun settings_duckedSwitchToPause_pausesAndResumesOnGain() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.PAUSE,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 20,
            intendsPlay = true,
        )
        assertTrue(changed.pause)
        assertEquals(1f, changed.duckFactor)
        assertTrue(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = true).resume)
    }

    @Test
    fun settings_onlyNoisyToggle_doesNotDisturbPlayback() {
        val policy = playingPolicy()
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.PAUSE,
            newPauseOnNoisy = false,
            newDuckVolumePercent = 20,
            intendsPlay = true,
        )
        assertFalse(changed.pause)
        assertFalse(changed.requestFocus)
        assertFalse(changed.abandonFocus)
        // 新开关立即生效
        assertFalse(policy.onNoisy(intendsPlay = true).pause)
    }

    @Test
    fun stop_abandonsFocusAndCancelsResume() {
        val policy = playingPolicy()
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT, intendsPlay = true)
        val stop = policy.onStop()
        assertTrue(stop.abandonFocus)
        assertFalse(policy.onFocusChange(FocusEvent.GAIN, intendsPlay = false).resume)
    }

    @Test
    fun duckPercent_tableAndClamp() {
        // percent 表：系数 = percent/100，越界钳 0..100，默认 20
        val table = mapOf(
            -5 to 0f, 0 to 0f, 20 to 0.2f, 35 to 0.35f,
            100 to 1f, 150 to 1f,
        )
        for ((percent, factor) in table) {
            val policy = playingPolicy(
                AudioFocusBehavior.DUCK, duckVolumePercent = percent,
            )
            val duck = policy.onFocusChange(
                FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true,
            )
            assertEquals("percent=$percent", factor, duck.duckFactor)
            assertEquals(percent.coerceIn(0, 100), policy.duckVolumePercent)
        }
        assertEquals(
            AudioInterruptionPolicy.DEFAULT_DUCK_VOLUME_PERCENT,
            policy(AudioFocusBehavior.DUCK).duckVolumePercent,
        )
        assertEquals(20, AudioInterruptionPolicy.DEFAULT_DUCK_VOLUME_PERCENT)
    }

    @Test
    fun duckPercent_changeWhileDucked_appliesImmediately() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        policy.onFocusChange(FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true)
        // 压低中改值：Decision 立刻带新系数，执行层 animate 到新值
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.DUCK,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 50,
            intendsPlay = true,
        )
        assertEquals(0.5f, changed.duckFactor)
        assertFalse(changed.pause)
        assertTrue(policy.isDucked)
        // 越界改值同样钳制
        val clamped = policy.onSettingsChanged(
            AudioFocusBehavior.DUCK,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 150,
            intendsPlay = true,
        )
        assertEquals(1f, clamped.duckFactor)
        assertEquals(100, policy.duckVolumePercent)
    }

    @Test
    fun duckPercent_changeWhileNotDucked_doesNotDuck() {
        val policy = playingPolicy(AudioFocusBehavior.DUCK)
        val changed = policy.onSettingsChanged(
            AudioFocusBehavior.DUCK,
            newPauseOnNoisy = true,
            newDuckVolumePercent = 50,
            intendsPlay = true,
        )
        assertEquals(1f, changed.duckFactor)
        assertFalse(policy.isDucked)
        // 下一次压低用新值
        val duck = policy.onFocusChange(
            FocusEvent.LOSS_TRANSIENT_CAN_DUCK, intendsPlay = true,
        )
        assertEquals(0.5f, duck.duckFactor)
    }
}
