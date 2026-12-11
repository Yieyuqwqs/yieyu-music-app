package com.yieyu.core.player.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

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
    /** pose = right/up/ahead 9 数（Steam HRTF 用）；yawDegrees = 相对偏航（头追声场用） */
    private val onPose: (FloatArray, Float) -> Unit,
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

    /**
     * 代次：快速 stop->start 时旧线程已排队的事件不能串进新一轮。
     * listener 捕获启动时的代次，事件到达时比对，不一致直接丢。
     */
    @Volatile
    private var generation = 0L

    private val lock = Any()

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
        if (!available) return
        val sensorManager = manager ?: return
        val activeSensor = sensor ?: return
        val gen: Long
        synchronized(lock) {
            if (running) return
            gen = ++generation
            running = true
        }
        val worker = HandlerThread("yieyu-headtracker")
        try {
            worker.start()
            val workerHandler = Handler(worker.looper)
            synchronized(lock) {
                if (gen != generation) {
                    worker.quitSafely()
                    return
                }
                thread = worker
                handler = workerHandler
            }
            val registered = sensorManager.registerListener(
                listenerFor(gen),
                activeSensor,
                // 采样节流 50Hz：转头跟手足够，又不让传感器满速耗电
                SAMPLING_PERIOD_US,
                workerHandler,
            )
            if (!registered) {
                stop()
            }
        } catch (e: Exception) {
            // 注册抛异常不能泄漏已启动的 HandlerThread
            runCatching { worker.quitSafely() }
            synchronized(lock) {
                if (gen == generation) running = false
            }
        }
    }

    fun stop() {
        val toQuit: HandlerThread?
        synchronized(lock) {
            if (!running && thread == null) return
            generation++
            running = false
            toQuit = thread
            thread = null
            handler = null
        }
        manager?.unregisterListener(currentListener)
        currentListener = null
        toQuit?.quitSafely()
        // 姿态状态只在传感器线程改；这里不碰 reference 等字段，
        // 新一轮首帧靠代次变化在传感器线程里重置（见 listener）。
        pose = HeadPoseMath.IDENTITY_POSE.copyOf()
        yawDegrees = 0f
    }

    /**
     * 校准（回正）：下一帧原始姿态成为新参考，相对偏航归零。
     * 只置标志、传感器线程消费，不与姿态状态跨线程打架；
     * 没在运行时无事发生（下次 start 本就以首帧为参考）。
     */
    fun recalibrate() {
        recalibratePending = true
    }

    @Volatile
    private var recalibratePending = false

    @Volatile
    private var currentListener: SensorEventListener? = null

    private var listenerGeneration = -1L

    // 以下姿态状态只在传感器线程读写（stop() 不碰，靠代次变化在首帧重置）
    private val reference = FloatArray(4)
    private var hasReference = false
    private var previousRaw: FloatArray? = null
    private var previousNanos = 0L
    private var lastSentBasis: FloatArray? = null

    private fun listenerFor(gen: Long): SensorEventListener {
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!running || gen != generation) return
                val values = event.values
                if (values.size < 3) return
                // 个别设备只给 3 分量：w = sqrt(1-x²-y²-z²) 补齐
                val w = if (values.size >= 4) {
                    values[3]
                } else {
                    val rest = 1f - values[0] * values[0] - values[1] * values[1] - values[2] * values[2]
                    if (rest > 0f) kotlin.math.sqrt(rest) else 0f
                }
                if (!values[0].isFinite() || !values[1].isFinite() || !values[2].isFinite() || !w.isFinite()) return
                val now = SystemClock.elapsedRealtimeNanos()
                val raw = floatArrayOf(values[0], values[1], values[2], w)

                if (listenerGeneration != gen) {
                    // 新一轮首帧：在传感器线程重置参考姿态
                    listenerGeneration = gen
                    hasReference = false
                    previousRaw = null
                    previousNanos = 0L
                    lastSentBasis = null
                }

                if (recalibratePending) {
                    recalibratePending = false
                    hasReference = false
                }
                if (!hasReference) {
                    raw.copyInto(reference, 0, 0, 4)
                    hasReference = true
                    previousRaw = raw
                    previousNanos = now
                    pose = HeadPoseMath.IDENTITY_POSE.copyOf()
                    yawDegrees = 0f
                    lastSentBasis = pose.copyOf()
                    emit()
                    return
                }

                val relative = HeadPoseMath.relativeFromEnu(raw, reference)
                val seconds = if (previousNanos == 0L) 0f else (now - previousNanos) / 1e9f
                val omegaY = HeadPoseMath.angularVelocityYawEnu(previousRaw, raw, seconds)
                previousRaw = raw
                previousNanos = now

                val result = HeadPoseMath.poseFromRelative(relative, omegaY)
                pose = result.basis
                yawDegrees = result.yawDegrees
                // 看整体 basis 差异下发：纯俯仰/歪头也要更新，不能只看 yaw
                val last = lastSentBasis
                val changed = last == null || result.basis.indices.any {
                    kotlin.math.abs(result.basis[it] - last[it]) >= 0.01f
                }
                if (changed) {
                    lastSentBasis = result.basis.copyOf()
                    emit()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        currentListener = listener
        return listener
    }

    private fun emit() {
        // 下发异常不能杀传感器线程
        runCatching { onPose(pose.copyOf(9), yawDegrees) }
    }

    private companion object {
        /** 50Hz 采样周期（微秒） */
        const val SAMPLING_PERIOD_US = 20_000
    }
}
