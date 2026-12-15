package com.yieyu.core.player.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock

/** 头部朝向跟踪（头追空间音频的输入侧）。 */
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

    /** 代次：快速 stop->start 时旧线程已排队的事件不能串进新一轮。listener 捕获启动时的代次，事件到达时比对，
     * 不一致直接丢。 */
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
        val sensorManager = manager ?: return
        val activeSensor = sensor ?: return
        val gen: Long
        synchronized(lock) {
            running.takeUnless { it } ?: return
            gen = ++generation
            running = true
        }
        val worker = HandlerThread("yieyu-headtracker")
        try {
            worker.start()
            val workerHandler = Handler(worker.looper)
            synchronized(lock) {
                gen.takeUnless { it == generation }?.let {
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
            registered.takeUnless { it }?.let { stop() }
        } catch (e: Exception) {
            // 注册抛异常不能泄漏已启动的 HandlerThread
            runCatching { worker.quitSafely() }
            synchronized(lock) {
                gen.takeIf { it == generation }?.let { running = false }
            }
        }
    }

    fun stop() {
        val toQuit: HandlerThread?
        synchronized(lock) {
            Unit.takeIf { running || thread != null } ?: return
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

    /** 校准（回正）：下一帧原始姿态成为新参考，相对偏航归零。只置标志、传感器线程消费，不与姿态状态跨线程打架；
     * 没在运行时无事发生（下次 start 本就以首帧为参考）。 */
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
                gen.takeIf { running && it == generation } ?: return
                val values = event.values
                    .takeIf { it.size >= 3 } ?: return
                // 个别设备只给 3 分量：w = sqrt(1-x²-y²-z²) 补齐
                val w = values.getOrNull(3) ?: run {
                    val rest = 1f - values[0] * values[0] -
                        values[1] * values[1] - values[2] * values[2]
                    rest.takeIf { it > 0f }
                        ?.let { kotlin.math.sqrt(it) } ?: 0f
                }
                listOf(values[0], values[1], values[2], w)
                    .takeIf { components -> components.all { it.isFinite() } }
                    ?: return
                val now = SystemClock.elapsedRealtimeNanos()
                val raw = floatArrayOf(values[0], values[1], values[2], w)

                gen.takeUnless { it == listenerGeneration }?.let {
                    // 新一轮首帧：在传感器线程重置参考姿态
                    listenerGeneration = it
                    hasReference = false
                    previousRaw = null
                    previousNanos = 0L
                    lastSentBasis = null
                }

                recalibratePending.takeIf { it }?.let {
                    recalibratePending = false
                    hasReference = false
                }
                hasReference.takeUnless { it }?.let {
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
                val seconds = previousNanos.takeIf { it != 0L }?.let { (now - it) / 1e9f } ?: 0f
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
                result.basis.takeIf { changed }?.let {
                    lastSentBasis = it.copyOf()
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
