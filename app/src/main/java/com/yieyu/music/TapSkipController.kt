package com.yieyu.music

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.yieyu.core.domain.model.TapSensitivity
import com.yieyu.core.domain.model.TapSkipDetector
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 敲击切歌设置状态（默认关：传感器不注册，零耗电） */
data class TapSkipState(
    val enabled: Boolean = false,
    val sensitivity: TapSensitivity = TapSensitivity.MEDIUM,
    /** 设备有没有加速度传感器（没有则界面如实说不可用） */
    val sensorAvailable: Boolean = true,
    /** 本次进程内双敲成功切歌次数（界面反馈用，不落盘） */
    val triggeredCount: Int = 0,
)

/** 敲击手机切歌：加速度传感器双敲检测（算法与防误触见[TapSkipDetector]：敲前安静、短峰、双敲方向/力度一致，
 * 走路与放桌子不误切）。 */
@Singleton
class TapSkipController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
) : SensorEventListener {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val detector = TapSkipDetector()
    private val registration = AccelerometerRegistration(
        context, this, "tap-skip",
    ) { detector.reset() }
    private var started = false

    private val _state = MutableStateFlow(
        TapSkipState(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            sensitivity = runCatching {
                TapSensitivity.valueOf(
                    prefs.getString(KEY_SENSITIVITY, null) ?: TapSensitivity.MEDIUM.name,
                )
            }.getOrDefault(TapSensitivity.MEDIUM),
            sensorAvailable = registration.sensorAvailable,
        ),
    )
    val state: StateFlow<TapSkipState> = _state.asStateFlow()

    /** App 启动时调：开关开着才注册传感器 */
    fun start() {
        started.takeIf { it }?.let { _ -> return }
        started = true
        detector.sensitivity = _state.value.sensitivity
        _state.value.enabled.takeIf { it }?.let { registration.register() }
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.value = _state.value.copy(enabled = enabled)
        started.takeUnless { it }?.let { _ -> return }
        enabled.takeIf { it }?.let { registration.register() }
            ?: registration.unregister()
    }

    fun setSensitivity(sensitivity: TapSensitivity) {
        prefs.edit().putString(KEY_SENSITIVITY, sensitivity.name).apply()
        _state.value = _state.value.copy(sensitivity = sensitivity)
        detector.sensitivity = sensitivity
    }

    /** 备份覆盖恢复：走既有 setter，传感器注册/注销与开关同步；null 保留本机 */
    fun applyBackup(enabled: Boolean?, sensitivity: TapSensitivity?) {
        sensitivity?.let { setSensitivity(it) }
        enabled?.let { setEnabled(it) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        (event.sensor.type != Sensor.TYPE_ACCELEROMETER).takeIf { it }?.let { _ -> return }
        val values = event.values
        (values.size < 3).takeIf { it }?.let { _ -> return }
        val fired = detector.onSample(
            nowMs = SystemClock.elapsedRealtime(),
            x = values[0],
            y = values[1],
            z = values[2],
        )
        fired.takeUnless { it }?.let { _ -> return }
        // 队列没有下一首就不切、不震动：反馈必须对应真实动作
        player.state.value.hasNext.takeUnless { it }?.let { _ -> return }
        player.next()
        vibrateOnce()
        _state.value = _state.value.copy(
            triggeredCount = _state.value.triggeredCount + 1,
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun vibrateOnce() {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? VibratorManager
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(30L, VibrationEffect.DEFAULT_AMPLITUDE),
            )
        }
    }

    private companion object {
        const val PREFS = "tap_skip"
        const val KEY_ENABLED = "enabled"
        const val KEY_SENSITIVITY = "sensitivity"
    }
}
