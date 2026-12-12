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

/**
 * A 线（手势与传感器）接线层：纯判定在 domain
 * （ShakeSkipDetector / EarPresenceLogic / WaveGestureDetector /
 * TempoRampPlan），这里只管传感器/路由/相机/调度的生命周期。
 *
 * 共同原则：全部默认关，关时不注册传感器、不挂路由回调、
 * 不开相机，零常驻开销；能力边界（真入耳信号拿不到等）
 * 由界面如实标注，控制器不假装。
 */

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

/**
 * 加速度传感器注册（摇一摇 / 敲击切歌共用）：开关开才注册、关就注销，
 * 回调跑在专用线程上不占主线程。GAME 档约 20ms 一帧：摇的往复峰间隔
 * 百毫秒级、敲击冲量更短，UI 档会把峰糊成一团。
 * [onReset] 在注册前与注销后各调一次，清掉检测器的半截状态。
 */
internal class AccelerometerRegistration(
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
        if (sensorThread != null) return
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

/**
 * 摇一摇切歌：加速度往复振荡判定（防误触形态见
 * [ShakeSkipDetector]：走路峰值不够、放桌子只有一个峰）。
 * 开关/灵敏度在 [GesturePrefs]，关时传感器不注册。
 */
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
        if (started) return
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            gesturePrefs.state.collect { settings ->
                detector.sensitivity = settings.shakeSensitivity
                if (settings.shakeEnabled) registration.register() else registration.unregister()
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val values = event.values
        if (values.size < 3) return
        val fired = detector.onSample(
            nowMs = SystemClock.elapsedRealtime(),
            x = values[0],
            y = values[1],
            z = values[2],
        )
        if (!fired) return
        // 队列没有下一首就不切、不震动：反馈必须对应真实动作
        if (!player.state.value.hasNext) return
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

/**
 * 耳机断开暂停、重连自动续播。
 *
 * 如实边界：Android 公开 API 拿不到通用蓝牙耳机的真入耳信号
 * （摘下一只但保持连接时系统不通知）。这里用真实可得的音频
 * 路由在位（[AudioDeviceCallback] + 输出设备表）：耳机断开/
 * 入盒/拔线 → 暂停；重新连接 → 续播。部分耳机摘下时自己会
 * 通过 AVRCP 发暂停，那条链本来就通。蓝牙音箱系统分不清，
 * 复用蓝牙场景归类表：归类为音箱的设备不算耳机。
 *
 * 默认关：关时不挂路由回调、不跑定时器。
 */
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
        if (started) return
        started = true
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch {
            gesturePrefs.state.collect { settings ->
                if (settings.earPresenceEnabled) enable() else disable()
            }
        }
        scope.launch {
            player.state.collect { playback ->
                val playing = playback.isPlaying || playback.playWhenReady
                playing.takeIf { it }?.let {
                    lastPlayingAtMs = SystemClock.elapsedRealtime()
                }
                // 播放意图翻转才算用户干预信号（缓冲/焦点临时打断
                // playWhenReady 不翻转，不会误报）：
                // - 停→播：续播资格作废（他已经自己决定了）
                // - 播→停：见 onPlayingStopped 的来源判定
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
        if (tickJob != null) return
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

    /**
     * 播→停下降沿的来源判定（状态本身分不清谁停的，只能靠路由相关性）：
     * - 本控制器刚因耳机消失下发的暂停：不算手动，续播资格保留；
     * - 耳机路由已消失时的停播：多半是系统 noisy 抢先暂停，
     *   分不清就不猜，保留 noisy 宽限（功能本职）；
     * - 路由还在就停了：用户手动暂停（或定时停播/焦点被永久抢走，
     *   同样是「别擅自续播」的意图）→ [EarPresenceLogic.onManualPause]，
     *   清资格并压掉紧随其后拔耳机时的 noisy 宽限误判。
     */
    private fun onPlayingStopped() {
        when {
            expectSelfPause -> expectSelfPause = false
            lastRoutePresent == false -> Unit
            else -> logic.onManualPause()
        }
    }

    private fun observeRoute() {
        if (tickJob == null) return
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
                if (player.state.value.currentSong != null) player.resume()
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
        if (lastPlayingAtMs == 0L) {
            Long.MAX_VALUE / 2
        } else {
            SystemClock.elapsedRealtime() - lastPlayingAtMs
        }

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

/**
 * 隔空挥手切歌：前摄低分辨率帧差（判定见 [WaveGestureDetector]）。
 *
 * 省电/隐私设计：只在用户停留在手势设置页且开关打开时运行
 * （界面 DisposableEffect 进页 start、退页 stop），不做后台
 * 常开前摄——既耗电发热，系统对后台相机也有限制。帧只在
 * 内存里算质心，不保存、不上传、不显示预览。320×240 YUV
 * 降采样到 64×48、约 10fps 处理，单帧几千次整数运算。
 *
 * 方向以用户视角为准（前摄镜像校正）：向右挥 = 下一首，
 * 向左挥 = 上一首；不同机型传感器方向可能有差异，真机为准。
 */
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
        if (_state.value.running) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE)
            as? CameraManager
        val cameraId = frontCameraId()
        if (manager == null || cameraId == null) {
            _state.update {
                it.copy(cameraAvailable = false, error = "这台设备没有可用的前置摄像头")
            }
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
                        if (gen != generation) {
                            runCatching { device.close() }
                            return
                        }
                        cameraDevice = device
                        createSession(device, reader, fpsRange, handler, gen)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        runCatching { device.close() }
                        if (gen == generation) {
                            fail("摄像头已断开（可能被其他应用占用）")
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        runCatching { device.close() }
                        if (gen == generation) {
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
                        // stop 后迟到的配置回调：自闭会话，不复活已停的相机
                        // （旧代码直接赋值 session 并起 repeating request，
                        // 退页后相机可能继续工作、running 却显示 false）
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
                            if (gen == generation) fail("摄像头预览启动失败")
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        runCatching { s.close() }
                        if (gen == generation) fail("摄像头会话配置失败")
                    }
                },
                handler,
            )
        }.onFailure {
            if (gen == generation) fail("摄像头会话创建失败")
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
        if (nowMs - lastFrameAtMs < FRAME_INTERVAL_MS) return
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
                gray[gy * GRID_WIDTH + gx] = if (index in 0 until buffer.capacity()) {
                    buffer.get(index).toInt() and 0xFF
                } else {
                    0
                }
            }
        }
        val direction = detector.onFrame(nowMs, gray, GRID_WIDTH, GRID_HEIGHT)
        if (nowMs - lastMotionPublishMs >= MOTION_PUBLISH_MS) {
            lastMotionPublishMs = nowMs
            _state.update { it.copy(motionFraction = detector.lastMotionFraction) }
        }
        if (direction == null) return
        val playback = player.state.value
        val acted = when (direction) {
            WaveDirection.LEFT_TO_RIGHT ->
                if (playback.hasNext) {
                    player.next()
                    true
                } else {
                    false
                }
            WaveDirection.RIGHT_TO_LEFT ->
                if (playback.hasPrevious) {
                    player.previous()
                    true
                } else {
                    false
                }
        }
        if (!acted) return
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

/**
 * 变速训练调度：按 [TempoRampPlan] 曲线逐 tick 下发瞬时倍速
 * （不落盘，见 MusicPlayer.setSpeedTransient），到点用
 * setSpeed 提交目标速度保持；取消恢复训练前倍速。
 * 训练中用户手动改倍速 = 接管，训练自动取消且不覆盖用户值
 * （切歌时引擎按持久倍速恢复的那一帧不算手动接管）。
 */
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
                while (true) {
                    delay(TICK_MS)
                    val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                    if (userTookOver()) {
                        finish(
                            "检测到手动改倍速，变速训练已取消（保留你的倍速）",
                        )
                        break
                    }
                    val speed = normalized.speedAt(elapsed)
                    if (abs(speed - lastAppliedSpeed) >= MIN_SPEED_STEP ||
                        normalized.isDone(elapsed)
                    ) {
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
                    if (normalized.isDone(elapsed)) {
                        // 到点提交目标速度（落盘保持），训练结束
                        player.setSpeed(normalized.toSpeed)
                        finish(
                            "变速训练完成，保持 ${formatSpeed(normalized.toSpeed)}",
                        )
                        break
                    }
                }
            }
    }

    /** 取消训练并恢复训练前倍速 */
    fun cancel() {
        if (job == null) return
        cancelJob()
        player.setSpeed(originalSpeed)
        _state.value = TempoRampState(
            currentSpeed = originalSpeed,
            message = "变速训练已取消，已恢复 ${formatSpeed(originalSpeed)}",
        )
    }

    private fun finish(message: String) {
        cancelJob()
        _state.update {
            it.copy(
                running = false,
                progress = if (it.plan != null) it.progress else 0f,
                remainingMs = 0L,
                message = message,
            )
        }
    }

    private fun cancelJob() {
        job?.cancel()
        job = null
    }

    /**
     * 用户手动改倍速判定：当前倍速与上次下发差得多，且不是
     * 切歌帧（切歌时引擎按持久倍速恢复，下一 tick 重新下发）。
     */
    private fun userTookOver(): Boolean {
        val key = songKey()
        if (key != lastSongKey) {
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

internal fun formatSpeed(speed: Float): String =
    String.format(java.util.Locale.US, "%.2f×", speed)
