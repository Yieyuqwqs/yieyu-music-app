package com.yieyu.core.player.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.abs

/**
 * 头部朝向跟踪（头追空间音频的输入侧）。
 *
 * 设计取舍（沿用老项目的结论，理由仍然成立）：
 * 1. **只用 game rotation vector**（陀螺+加速度融合，不用磁力计）——
 *    室内、地铁、铁桌旁都不会被磁场带偏；没有它才退回普通 rotation vector。
 * 2. 输出的是**相对开启时刻**的姿态：手机横拿竖拿都不影响，只看转动增量。
 * 3. 传感器跑在独立线程，音频线程只读一个 `@Volatile` 数组，不加锁、不分配。
 * 4. 拿到姿态就交给 [onPose]，频率约 50Hz；上层用一次 JNI 下发给 C 侧。
 * 5. 没转动时不重复下发（省掉无意义的 JNI 调用）：变化超过阈值才发。
 */
internal class HeadTracker(
    context: Context,
    private val onPose: (FloatArray) -> Unit,
) {
    private val manager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = manager?.let {
        it.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: it.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var running = false

    // 以下字段只在传感器线程读写
    private val reference = FloatArray(4)
    private var hasReference = false
    private var previousRaw: FloatArray? = null
    private var previousNanos = 0L
    private var lastSentYaw = Float.NaN

    /** 最近一次姿态（供自检/调试读取，不需要锁） */
    @Volatile
    var pose: FloatArray = HeadPoseMath.IDENTITY_POSE.copyOf()
        private set

    @Volatile
    var yawDegrees: Float = 0f
        private set

    val available: Boolean
        get() = sensor != null && manager != null

    fun start() {
        if (!available || running) return
        val sensorManager = manager ?: return
        val activeSensor = sensor ?: return
        val worker = HandlerThread("yieyu-headtracker").also { it.start() }
        thread = worker
        handler = Handler(worker.looper)
        hasReference = false
        previousRaw = null
        lastSentYaw = Float.NaN
        running = sensorManager.registerListener(
            listener,
            activeSensor,
            SensorManager.SENSOR_DELAY_GAME,
            handler,
        )
        if (!running) {
            worker.quitSafely()
            thread = null
            handler = null
        }
    }

    fun stop() {
        if (!running) return
        running = false
        manager?.unregisterListener(listener)
        thread?.quitSafely()
        thread = null
        handler = null
        hasReference = false
        previousRaw = null
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running) return
            val values = event.values
            if (values.size < 4) return
            val now = SystemClock.elapsedRealtimeNanos()
            val raw = floatArrayOf(values[0], values[1], values[2], values[3])

            if (!hasReference) {
                raw.copyInto(reference, 0, 0, 4)
                hasReference = true
                previousRaw = raw
                previousNanos = now
                pose = HeadPoseMath.IDENTITY_POSE.copyOf()
                emit()
                return
            }

            val relative = HeadPoseMath.normalize(
                HeadPoseMath.multiply(raw, HeadPoseMath.conjugate(reference)),
            )
            val seconds = if (previousNanos == 0L) 0f else (now - previousNanos) / 1e9f
            val omegaY = HeadPoseMath.angularVelocityY(previousRaw, raw, seconds)
            previousRaw = raw
            previousNanos = now

            val result = HeadPoseMath.poseFromRelative(relative, omegaY)
            pose = result.basis
            yawDegrees = result.yawDegrees
            // 只在转动有明显变化时下发，避免静止时每秒 50 次无意义 JNI
            if (lastSentYaw.isNaN() || abs(result.yawDegrees - lastSentYaw) >= 0.5f) {
                lastSentYaw = result.yawDegrees
                emit()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun emit() {
        onPose(pose.copyOf(9))
    }
}
