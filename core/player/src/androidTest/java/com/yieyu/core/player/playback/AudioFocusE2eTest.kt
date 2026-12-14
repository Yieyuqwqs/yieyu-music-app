package com.yieyu.core.player.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yieyu.core.domain.repository.AudioFocusBehavior
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 耳机 / 音频焦点抢占仪器测试（云端模拟器随 core:player 一起跑）。
 *
 * 策略状态机已有 AudioInterruptionPolicyTest 单测守；这里验的是
 * **系统集成层真接通**：真 AudioManager 焦点栈里，第二个焦点
 * 客户端（模拟来电/导航/别的播放器）抢占时，控制器真收到
 * LOSS_TRANSIENT / CAN_DUCK 并执行暂停/压低，对方放弃后真续播/
 * 恢复。拔耳机广播是 protected broadcast（framework 清单声明，
 * 只有系统能发）：shell 是 uid 2000、`am broadcast` 注入会被
 * ActivityManager 以 Permission Denial 拒绝，App 自己发同样被拒，
 * 所以那条路永远送不到接收器——旧版测试正是死在这里（等满超时）。
 * 这里改成两段确定性验证：dumpsys 核查接收器真已向系统注册该
 * action（系统投递到 NOT_EXPORTED 接收器是平台契约），再把广播
 * 直达接收器验翻译→策略→回调整条接线。
 * 模拟器 -noaudio 只能断言状态与增益系数，断言不了出声，如实标注。
 */
@RunWith(AndroidJUnit4::class)
class AudioFocusE2eTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: Context
    private lateinit var audioManager: AudioManager
    private val controllers = mutableListOf<AudioInterruptionController>()
    private val rivalRequests = mutableListOf<AudioFocusRequest>()

    /** 记录控制器执行的每一步（回调在主线程，断言在测试线程） */
    private class Recorder : AudioInterruptionController.Callbacks {
        val events = CopyOnWriteArrayList<String>()
        @Volatile var intendsPlay = true
        @Volatile var currentDuckFactor = 1f

        override fun intendsPlay(): Boolean = intendsPlay

        override fun pauseForInterruption(clearPlayIntent: Boolean) {
            events += "pause:clear=$clearPlayIntent"
        }

        override fun resumeAfterInterruption() {
            events += "resume"
        }

        override fun setDuckFactor(factor: Float) {
            currentDuckFactor = factor
            events += "duck:$factor"
        }
    }

    @Before
    fun setUp() {
        context = instrumentation.targetContext
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    @After
    fun tearDown() {
        rivalRequests.forEach { audioManager.abandonAudioFocusRequest(it) }
        rivalRequests.clear()
        instrumentation.runOnMainSync { controllers.forEach { it.release() } }
        controllers.clear()
    }

    private fun controller(
        behavior: AudioFocusBehavior,
        recorder: Recorder,
    ): AudioInterruptionController {
        lateinit var created: AudioInterruptionController
        instrumentation.runOnMainSync {
            created = AudioInterruptionController(
                context,
                com.yieyu.core.domain.repository.AudioFocusConfig(behavior = behavior),
                recorder,
            )
            created.onUserPlay()
        }
        controllers += created
        return created
    }

    /** 第二个焦点客户端抢占（gainType 决定对方收到哪种丢失） */
    private fun rivalGrabsFocus(gainType: Int): AudioFocusRequest {
        val request = AudioFocusRequest.Builder(gainType)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener { }
            .build()
        rivalRequests += request
        assertEquals(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
            audioManager.requestAudioFocus(request),
        )
        return request
    }

    private fun awaitEvent(recorder: Recorder, event: String) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline && event !in recorder.events) {
            SystemClock.sleep(POLL_MS)
        }
        assertTrue("等不到事件 $event，实际 ${recorder.events}", event in recorder.events)
    }

    private fun awaitDuck(recorder: Recorder, predicate: (Float) -> Boolean, label: String) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline && !predicate(recorder.currentDuckFactor)) {
            SystemClock.sleep(POLL_MS)
        }
        assertTrue("duck 未$label，实际 ${recorder.currentDuckFactor}", predicate(recorder.currentDuckFactor))
    }

    @Test
    fun transientFocusLoss_pausesThenResumesOnGain() {
        val recorder = Recorder()
        controller(AudioFocusBehavior.PAUSE, recorder)

        // 来电式临时抢占：暂停但保留播放意图，焦点回来自动续播
        val rival = rivalGrabsFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        awaitEvent(recorder, "pause:clear=false")

        audioManager.abandonAudioFocusRequest(rival)
        awaitEvent(recorder, "resume")
        assertEquals(
            listOf("pause:clear=false", "resume"),
            recorder.events.filter { it.startsWith("pause") || it == "resume" },
        )
    }

    @Test
    fun duckableFocusLoss_lowersVolumeThenRestores() {
        val recorder = Recorder()
        controller(AudioFocusBehavior.DUCK, recorder)

        // 导航式可压低抢占：只压增益不暂停，对方放弃后恢复满格
        val rival = rivalGrabsFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        awaitDuck(recorder, { it < 0.5f }, "压低")
        assertTrue(recorder.events.none { it.startsWith("pause") })

        audioManager.abandonAudioFocusRequest(rival)
        awaitDuck(recorder, { it > 0.99f }, "恢复")
    }

    /**
     * 核查接收器真已向系统注册：dumpsys 的 Registered Receivers 里
     * 找本进程的 ReceiverList 块，要求块内同时出现包名与拔耳机
     * action。注册在控制器 init 里同步完成，有界重试只防 dump
     * 瞬时不一致，不靠 sleep 猜时序。
     */
    private fun awaitNoisyReceiverRegistered() {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        var registered = false
        while (SystemClock.uptimeMillis() < deadline && !registered) {
            val dump = instrumentation.uiAutomation
                .executeShellCommand("dumpsys activity broadcasts")
                .let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it) }
                .use { it.readBytes().decodeToString() }
            registered = dump.substringBefore("Historical broadcasts")
                .split("ReceiverList{")
                .any { block ->
                    context.packageName in block &&
                        AudioManager.ACTION_AUDIO_BECOMING_NOISY in block
                }
            SystemClock.sleep(POLL_MS)
        }
        assertTrue("接收器未向系统注册拔耳机广播（包 ${context.packageName}）", registered)
    }

    @Test
    fun headsetUnplugBroadcast_pausesAndClearsIntent() {
        val recorder = Recorder()
        val controller = controller(AudioFocusBehavior.PAUSE, recorder)
        awaitNoisyReceiverRegistered()

        // protected broadcast 只有系统能发，测试进程/shell 都注入不了
        // （见类注释）；系统投递到 NOT_EXPORTED 接收器是平台契约，
        // 这里把同一 Intent 直达接收器，验翻译→策略→回调接线。
        // 暂停且清意图——重新插上不该突然出声，所以不自动续播。
        val receiver = AudioInterruptionController::class.java
            .getDeclaredField("noisyReceiver")
            .apply { isAccessible = true }
            .get(controller) as BroadcastReceiver
        instrumentation.runOnMainSync {
            receiver.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        }
        awaitEvent(recorder, "pause:clear=true")
        SystemClock.sleep(SETTLE_MS)
        assertTrue(recorder.events.none { it == "resume" })
    }

    private companion object {
        const val TIMEOUT_MS = 8_000L
        const val POLL_MS = 50L
        const val SETTLE_MS = 600L
    }
}
