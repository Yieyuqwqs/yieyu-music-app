package com.yieyu.music

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Range
import com.yieyu.core.domain.model.EarPresenceLogic
import com.yieyu.core.domain.model.GestureSettings
import com.yieyu.core.domain.model.GestureSettingsCodec
import com.yieyu.core.domain.model.SceneKind
import com.yieyu.core.domain.model.ShakeSkipDetector
import com.yieyu.core.domain.model.TempoRampPlan
import com.yieyu.core.domain.model.WaveDirection
import com.yieyu.core.domain.model.WaveGestureDetector
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A 线（手势与传感器）接线层：纯判定在 domain （ShakeSkipDetector /
 * EarPresenceLogic / WaveGestureDetector /TempoRampPlan）。 */

/** A 线设置存储：单一数据源，控制器订阅它启停，备份走 Codec 文本 */
@Singleton
class GesturePrefs @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        GestureSettingsCodec.decode(prefs.getString(KEY, null)),
    )
    val state: StateFlow<GestureSettings> = _state.asStateFlow()

    @Synchronized
    fun update(transform: (GestureSettings) -> GestureSettings) {
        val next = transform(_state.value).normalized()
        _state.value = next
        prefs.edit().putString(KEY, GestureSettingsCodec.encode(next)).apply()
    }

    fun exportText(): String = GestureSettingsCodec.encode(_state.value)

    @Synchronized
    fun importText(text: String) {
        val decoded = GestureSettingsCodec.decode(text)
        _state.value = decoded
        prefs.edit().putString(KEY, GestureSettingsCodec.encode(decoded)).apply()
    }

    private companion object {
        const val PREFS = "gesture_tempo"
        const val KEY = "settings_v1"
    }
}

private fun Context.vibrateOnce() {
    runCatching {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator?.vibrate(
            VibrationEffect.createOneShot(30L, VibrationEffect.DEFAULT_AMPLITUDE),
        )
    }
}

/** 加速度传感器注册（摇一摇 / 敲击切歌共用）：开关开才注册、关就注销，
 * 回调跑在专用线程上不占主线程。GAME 档约 20ms 一帧：摇的往复峰间隔百毫秒级、敲击冲量更短，UI 档会把峰糊成一团。 */
class AccelerometerRegistration(
    context: Context,
    private val listener: SensorEventListener,
    private val threadName: String,
    private val onReset: () -> Unit,
) {
    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var sensorThread: HandlerThread? = null

    val sensorAvailable: Boolean get() = accelerometer != null

    fun register() {
        val manager = sensorManager ?: return
        val sensor = accelerometer ?: return
        sensorThread?.let { _ -> return }
        onReset()
        val thread = HandlerThread(threadName).apply { start() }
        sensorThread = thread
        manager.registerListener(
            listener,
            sensor,
            SensorManager.SENSOR_DELAY_GAME,
            Handler(thread.looper),
        )
    }

    fun unregister() {
        sensorManager?.unregisterListener(listener)
        sensorThread?.quitSafely()
        sensorThread = null
        onReset()
    }
}

// ------------------------------------------------------------------ 摇一摇

data class ShakeState(
    val sensorAvailable: Boolean = true,
    val triggeredCount: Int = 0,
)

/** 摇一摇切歌：加速度往复振荡判定（防误触形态见[ShakeSkipDetector]：走路峰值不够、
 * 放桌子只有一个峰）。开关/灵敏度在 [GesturePrefs]，关时传感器不注册。 */
@Singleton
class ShakeSkipController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val gesturePrefs: GesturePrefs,
) : SensorEventListener {

    private val detector = ShakeSkipDetector()
    private val registration = AccelerometerRegistration(
        context, this, "shake-skip",
    ) { detector.reset() }
    private var started = false

    private val _state = MutableStateFlow(
        ShakeState(sensorAvailable = registration.sensorAvailable),
    )
    val state: StateFlow<ShakeState> = _state.asStateFlow()

    fun start() {
        started.takeIf { it }?.let { _ -> return }
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            gesturePrefs.state.collect { settings ->
                detector.sensitivity = settings.shakeSensitivity
                settings.shakeEnabled.takeIf { it }
                    ?.let { registration.register() }
                    ?: registration.unregister()
            }
        }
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
        context.vibrateOnce()
        _state.update { it.copy(triggeredCount = it.triggeredCount + 1) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}

// ------------------------------------------------------- 耳机断开暂停/续播

data class EarPresenceState(
    /** 当前耳机路由在位；null = 还没确认（开关刚开/无音频服务） */
    val headsetPresent: Boolean? = null,
    /** 因耳机消失自动暂停中，等耳机回来续播 */
    val autoPaused: Boolean = false,
    val lastEvent: String? = null,
)

/** 耳机断开暂停、重连自动续播。如实边界：Android 公开 API 拿不到通用蓝牙耳机的真入耳信号（摘下一只
 * 但保持连接时系统不通知）。 */
@Singleton
class EarPresenceController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val gesturePrefs: GesturePrefs,
    private val deviceScene: DeviceSceneController,
) {
    private val logic = EarPresenceLogic()
    private var started = false
    private var tickJob: Job? = null
    private var lastPlayingAtMs = 0L
    private var wasPlaying = false

    /** 最近一次观测到的耳机路由在位；null = 还没观测过（功能关着） */
    private var lastRoutePresent: Boolean? = null

    /** 本控制器刚下发了暂停：随之而来的停播下降沿不算用户手动暂停 */
    private var expectSelfPause = false

    private val _state = MutableStateFlow(EarPresenceState())
    val state: StateFlow<EarPresenceState> = _state.asStateFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            observeRoute()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            observeRoute()
        }
    }

    fun start() {
        started.takeIf { it }?.let { _ -> return }
        started = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch {
            gesturePrefs.state.collect { settings ->
                settings.earPresenceEnabled.takeIf { it }
                    ?.let { enable() } ?: disable()
            }
        }
        scope.launch {
            player.state.collect { playback ->
                val playing = playback.isPlaying || playback.playWhenReady
                playing.takeIf { it }?.let {
                    lastPlayingAtMs = SystemClock.elapsedRealtime()
                }
                // 播放意图翻转才算用户干预信号（缓冲/焦点临时打断 playWhenReady 不翻转，不会误报）：停→播：
                // 续播资格作废（他已经自己决定了）播→停：见 onPlayingStopped 的来源判定
                when {
                    playing && !wasPlaying -> logic.onManualPlay()
                    !playing && wasPlaying -> onPlayingStopped()
                }
                wasPlaying = playing
                publish()
            }
        }
    }

    private fun enable() {
        tickJob?.let { _ -> return }
        logic.reset()
        runCatching {
            audioManager()?.registerAudioDeviceCallback(callback, null)
        }
        observeRoute()
        tickJob = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            .launch {
                while (true) {
                    delay(TICK_MS)
                    applyAction(
                        logic.tick(
                            nowMs = SystemClock.elapsedRealtime(),
                            isPlaying = isPlayingNow(),
                            msSincePlaying = msSincePlaying(),
                        ),
                    )
                    publish()
                }
            }
    }

    private fun disable() {
        tickJob?.cancel()
        tickJob = null
        runCatching { audioManager()?.unregisterAudioDeviceCallback(callback) }
        logic.reset()
        lastRoutePresent = null
        expectSelfPause = false
        _state.value = EarPresenceState()
    }

    /** 播→停下降沿的来源判定（状态本身分不清谁停的，只能靠路由相关性）：本控制器刚因耳机消失下发的暂停：不算手动，续播资格保留；
     * 耳机路由已消失时的停播：多半是系统 noisy 抢先暂停，分不清就不猜。 */
    private fun onPlayingStopped() {
        when {
            expectSelfPause -> expectSelfPause = false
            lastRoutePresent == false -> Unit
            else -> logic.onManualPause()
        }
    }

    private fun observeRoute() {
        tickJob ?: return
        val present = headsetPresentNow()
        lastRoutePresent = present
        applyAction(
            logic.onRouteObserved(
                nowMs = SystemClock.elapsedRealtime(),
                present = present,
                isPlaying = isPlayingNow(),
                msSincePlaying = msSincePlaying(),
            ),
        )
        publish()
    }

    private fun applyAction(action: EarPresenceLogic.Action) {
        when (action) {
            EarPresenceLogic.Action.NONE -> Unit
            EarPresenceLogic.Action.PAUSE -> {
                // 真下发了暂停才标记：已被 noisy 停掉时没有下降沿可等，
                // 标记留着会误吃下一次用户手动暂停
                isPlayingNow().takeIf { it }?.let {
                    expectSelfPause = true
                    player.pause()
                }
                _state.update { it.copy(lastEvent = "耳机已断开，已暂停") }
            }
            EarPresenceLogic.Action.RESUME -> {
                player.state.value.currentSong?.let { player.resume() }
                _state.update { it.copy(lastEvent = "耳机已连接，已续播") }
            }
        }
    }

    private fun publish() {
        _state.update {
            it.copy(
                headsetPresent = logic.headsetPresent,
                autoPaused = logic.autoPaused,
            )
        }
    }

    private fun isPlayingNow(): Boolean =
        player.state.value.let { it.isPlaying || it.playWhenReady }

    private fun msSincePlaying(): Long =
        lastPlayingAtMs.takeIf { it != 0L }
            ?.let { SystemClock.elapsedRealtime() - it }
            ?: Long.MAX_VALUE / 2

    /** 输出设备表里有没有耳机类设备（蓝牙音箱按归类表排除） */
    private fun headsetPresentNow(): Boolean {
        val manager = audioManager() ?: return false
        val devices = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }.getOrDefault(emptyList())
        val assignments = deviceScene.config.value.bluetoothAssignments
        return devices.any { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                -> true
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                -> assignments[device.productName?.toString()?.trim()] !=
                    SceneKind.SPEAKER
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    private fun audioManager(): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private companion object {
        const val TICK_MS = 400L
    }
}

// ---------------------------------------------------------------- 隔空手势

data class AirGestureState(
    val running: Boolean = false,
    /** 前摄是否可用；null = 还没探测 */
    val cameraAvailable: Boolean? = null,
    val error: String? = null,
    val triggeredCount: Int = 0,
    val lastDirection: WaveDirection? = null,
    /** 最近一帧运动占比（界面如实反馈「镜头里有没有动静」） */
    val motionFraction: Float = 0f,
)

/** 隔空挥手切歌：前摄低分辨率帧差（判定见 [WaveGestureDetector]）。 */
@Singleton
class AirGestureController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
) {
    private val detector = WaveGestureDetector()
    private var cameraThread: HandlerThread? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var sensorOrientation = 270
    /** 启动代次：退页 stop 后迟到的 onOpened 靠它识别并自闭，不泄漏相机 */
    @Volatile private var generation = 0
    private var lastFrameAtMs = 0L
    private var lastMotionPublishMs = 0L

    private val _state = MutableStateFlow(AirGestureState())
    val state: StateFlow<AirGestureState> = _state.asStateFlow()

    /** 探测前摄是否存在（不打开相机） */
    fun probeCamera(): Boolean {
        val available = frontCameraId() != null
        _state.update { it.copy(cameraAvailable = available) }
        return available
    }

    private fun frontCameraId(): String? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as? CameraManager ?: return null
        return runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
        }.getOrNull()
    }

    /** 开相机（调用方已确认 CAMERA 权限）；重复调用无副作用 */
    @SuppressLint("MissingPermission")
    fun start() {
        _state.value.running.takeIf { it }?.let { _ -> return }
        val unavailable = {
            _state.update {
                it.copy(cameraAvailable = false, error = "这台设备没有可用的前置摄像头")
            }
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as? CameraManager ?: run {
            unavailable()
            return
        }
        val cameraId = frontCameraId() ?: run {
            unavailable()
            return
        }
        val characteristics = runCatching {
            manager.getCameraCharacteristics(cameraId)
        }.getOrNull()
        sensorOrientation = characteristics
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val fpsRange = characteristics
            ?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.upper <= MAX_FPS }
            ?.maxByOrNull { it.upper }

        detector.reset()
        val gen = ++generation
        val thread = HandlerThread("air-gesture").apply { start() }
        cameraThread = thread
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(
            FRAME_WIDTH,
            FRAME_HEIGHT,
            ImageFormat.YUV_420_888,
            2,
        )
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                onImage(image)
            } finally {
                image.close()
            }
        }, handler)

        _state.update { it.copy(running = true, error = null, cameraAvailable = true) }
        runCatching {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        (gen != generation).takeIf { it }?.let { _ ->
                            runCatching { device.close() }
                            return
                        }
                        cameraDevice = device
                        createSession(device, reader, fpsRange, handler, gen)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        runCatching { device.close() }
                        (gen == generation).takeIf { it }?.let { _ ->
                            fail("摄像头已断开（可能被其他应用占用）")
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        runCatching { device.close() }
                        (gen == generation).takeIf { it }?.let { _ ->
                            fail("摄像头打开失败（错误码 $error）")
                        }
                    }
                },
                handler,
            )
        }.onFailure { fail("摄像头打开失败：${it.message ?: "未知错误"}") }
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        device: CameraDevice,
        reader: ImageReader,
        fpsRange: Range<Int>?,
        handler: Handler,
        gen: Int,
    ) {
        runCatching {
            device.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        // stop 后迟到的配置回调：自闭会话，不复活已停的相机（旧代码直接赋值 session 并起
                        // repeating request，退页后相机可能继续工作、running 却显示 false）
                        val current = s.takeIf { gen == generation } ?: run {
                            runCatching { s.close() }
                            return
                        }
                        session = current
                        val request = device
                            .createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            .apply {
                                addTarget(reader.surface)
                                // 关自动对焦省电；帧率压到低档，挥手判定够用
                                set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_OFF,
                                )
                                fpsRange?.let {
                                    set(
                                        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                        it,
                                    )
                                }
                            }
                            .build()
                        runCatching {
                            current.setRepeatingRequest(request, null, handler)
                        }.onFailure {
                            (gen == generation).takeIf { it }?.let { _ -> fail("摄像头预览启动失败") }
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        runCatching { s.close() }
                        (gen == generation).takeIf { it }?.let { _ -> fail("摄像头会话配置失败") }
                    }
                },
                handler,
            )
        }.onFailure {
            (gen == generation).takeIf { it }?.let { _ -> fail("摄像头会话创建失败") }
        }
    }

    /** 释放相机全部资源（退页/关开关必调） */
    fun stop() {
        generation++
        runCatching { session?.close() }
        session = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        detector.reset()
        _state.update { it.copy(running = false, motionFraction = 0f) }
    }

    private fun fail(message: String) {
        stop()
        _state.update { it.copy(error = message) }
    }

    private fun onImage(image: android.media.Image) {
        val nowMs = SystemClock.elapsedRealtime()
        // 约 10fps 处理：多余帧直接丢（acquireLatest 已丢旧帧）
        (nowMs - lastFrameAtMs < FRAME_INTERVAL_MS).takeIf { it }?.let { _ -> return }
        lastFrameAtMs = nowMs
        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val srcWidth = image.width
        val srcHeight = image.height
        // 降采样到 64×48 并按传感器方向转正 + 前摄镜像校正（用户视角）
        val gray = IntArray(GRID_WIDTH * GRID_HEIGHT)
        for (gy in 0 until GRID_HEIGHT) {
            val v = (gy + 0.5f) / GRID_HEIGHT
            for (gx in 0 until GRID_WIDTH) {
                val u = (gx + 0.5f) / GRID_WIDTH
                var (su, sv) = when (sensorOrientation) {
                    90 -> v to (1f - u)
                    180 -> (1f - u) to (1f - v)
                    270 -> (1f - v) to u
                    else -> u to v
                }
                su = 1f - su // 前摄镜像：换成用户视角的左右
                val sx = (su * (srcWidth - 1)).toInt().coerceIn(0, srcWidth - 1)
                val sy = (sv * (srcHeight - 1)).toInt().coerceIn(0, srcHeight - 1)
                val index = sy * rowStride + sx * pixelStride
                gray[gy * GRID_WIDTH + gx] = index
                    .takeIf { it in 0 until buffer.capacity() }
                    ?.let { buffer.get(it).toInt() and 0xFF } ?: 0
            }
        }
        val direction = detector.onFrame(nowMs, gray, GRID_WIDTH, GRID_HEIGHT)
        (nowMs - lastMotionPublishMs >= MOTION_PUBLISH_MS).takeIf { it }?.let { _ ->
            lastMotionPublishMs = nowMs
            _state.update { it.copy(motionFraction = detector.lastMotionFraction) }
        }
        direction ?: return
        val playback = player.state.value
        val acted = when (direction) {
            WaveDirection.LEFT_TO_RIGHT ->
                playback.hasNext.takeIf { it }?.let { player.next(); true } ?: false
            WaveDirection.RIGHT_TO_LEFT ->
                playback.hasPrevious.takeIf { it }?.let { player.previous(); true }
                    ?: false
        }
        acted.takeUnless { it }?.let { _ -> return }
        context.vibrateOnce()
        _state.update {
            it.copy(
                triggeredCount = it.triggeredCount + 1,
                lastDirection = direction,
            )
        }
    }

    private companion object {
        const val FRAME_WIDTH = 320
        const val FRAME_HEIGHT = 240
        const val GRID_WIDTH = 64
        const val GRID_HEIGHT = 48
        const val FRAME_INTERVAL_MS = 90L
        const val MOTION_PUBLISH_MS = 500L
        const val MAX_FPS = 15
    }
}

// ---------------------------------------------------------------- 变速训练

data class TempoRampState(
    val running: Boolean = false,
    val plan: TempoRampPlan? = null,
    val currentSpeed: Float = 1f,
    val progress: Float = 0f,
    val remainingMs: Long = 0L,
    val message: String? = null,
)

/** 变速训练调度：按 [TempoRampPlan] 曲线逐 tick 下发瞬时倍速（不落盘，
 * 见 MusicPlayer.setSpeedTransient），到点用 setSpeed 提交目标速度保持；取消恢复训练前倍速。 */
@Singleton
class TempoRampController @Inject constructor(
    private val player: MusicPlayer,
) {
    private var job: Job? = null
    private var originalSpeed = 1f
    private var lastAppliedSpeed = 1f
    private var lastSongKey: String? = null

    private val _state = MutableStateFlow(TempoRampState())
    val state: StateFlow<TempoRampState> = _state.asStateFlow()

    fun start(plan: TempoRampPlan) {
        val normalized = plan.normalized()
        cancelJob()
        originalSpeed = player.state.value.speed
        lastSongKey = songKey()
        val startedAtMs = SystemClock.elapsedRealtime()
        lastAppliedSpeed = normalized.fromSpeed
        player.setSpeedTransient(normalized.fromSpeed)
        _state.value = TempoRampState(
            running = true,
            plan = normalized,
            currentSpeed = normalized.fromSpeed,
            progress = 0f,
            remainingMs = normalized.durationMs,
        )
        job = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            .launch {
                var finishMessage: String? = null
                while (finishMessage == null) {
                    delay(TICK_MS)
                    val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                    finishMessage = "检测到手动改倍速，变速训练已取消（保留你的倍速）"
                        .takeIf { userTookOver() }
                    finishMessage ?: run {
                        val speed = normalized.speedAt(elapsed)
                        (abs(speed - lastAppliedSpeed) >= MIN_SPEED_STEP ||
                            normalized.isDone(elapsed)).takeIf { it }?.let { _ ->
                            player.setSpeedTransient(speed)
                            lastAppliedSpeed = speed
                        }
                        _state.update {
                            it.copy(
                                currentSpeed = speed,
                                progress = normalized.progressAt(elapsed),
                                remainingMs = (normalized.durationMs - elapsed)
                                    .coerceAtLeast(0L),
                            )
                        }
                        normalized.isDone(elapsed).takeIf { it }?.let { _ ->
                            // 到点提交目标速度（落盘保持），训练结束
                            player.setSpeed(normalized.toSpeed)
                            finishMessage =
                                "变速训练完成，保持 ${formatSpeed(normalized.toSpeed)}"
                        }
                    }
                }
                finishMessage?.let(::finish)
            }
    }

    /** 取消训练并恢复训练前倍速 */
    fun cancel() {
        job ?: return
        cancelJob()
        player.setSpeed(originalSpeed)
        _state.value = TempoRampState(
            currentSpeed = originalSpeed,
            message = "变速训练已取消，已恢复 ${formatSpeed(originalSpeed)}",
        )
    }

    private fun finish(message: String) {
        cancelJob()
        _state.update { state ->
            state.copy(
                running = false,
                progress = state.plan?.let { state.progress } ?: 0f,
                remainingMs = 0L,
                message = message,
            )
        }
    }

    private fun cancelJob() {
        job?.cancel()
        job = null
    }

    /** 用户手动改倍速判定：当前倍速与上次下发差得多，且不是切歌帧（切歌时引擎按持久倍速恢复，
     * 下一 tick 重新下发）。 */
    private fun userTookOver(): Boolean {
        val key = songKey()
        (key != lastSongKey).takeIf { it }?.let { _ ->
            lastSongKey = key
            return false
        }
        return abs(player.state.value.speed - lastAppliedSpeed) >
            MANUAL_TAKEOVER_EPSILON
    }

    private fun songKey(): String? =
        player.state.value.currentSong?.let { "${it.source.name}|${it.id}" }

    private companion object {
        const val TICK_MS = 250L
        const val MIN_SPEED_STEP = 0.004f
        const val MANUAL_TAKEOVER_EPSILON = 0.03f
    }
}

fun formatSpeed(speed: Float): String =
    String.format(java.util.Locale.US, "%.2f×", speed)
