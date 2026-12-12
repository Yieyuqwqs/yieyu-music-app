package com.yieyu.music

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.yieyu.core.domain.model.DeviceProfile
import com.yieyu.core.domain.model.DeviceSceneCodec
import com.yieyu.core.domain.model.DeviceSceneConfig
import com.yieyu.core.domain.model.DeviceSceneLogic
import com.yieyu.core.domain.model.OutputKind
import com.yieyu.core.domain.model.SceneKind
import com.yieyu.core.domain.model.SceneProfile
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.player.MusicPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 当前输出设备（界面展示 + 归类用） */
data class CurrentOutput(
    val name: String,
    val kind: OutputKind,
    /** 当前套用的场景；null = 不参与切换（未归类蓝牙/其它设备） */
    val scene: SceneKind?,
    /** 蓝牙设备标识（地址优先、无地址退名字）；认不出为 null */
    val deviceKey: String? = null,
    /** deviceKey 是否来自蓝牙地址（false = 只有名字，同名共用档案） */
    val keyIsAddress: Boolean = false,
    /** 当前设备是否有专属档案（套用优先级高于场景） */
    val hasDeviceProfile: Boolean = false,
)

/**
 * 蓝牙设备场景控制器：监听输出设备变化，耳机/音箱各一套
 * 音量+EQ 自动切换（决策纯逻辑在 domain [DeviceSceneLogic]）。
 *
 * 设备判定：系统没有「当前媒体输出」直读 API（通信设备那套是
 * 通话用的），这里按 Android 实际路由优先级在输出设备里挑：
 * 蓝牙 > 有线/USB 耳机 > 外放。蓝牙耳机还是音箱系统分不清，
 * 靠用户归类表（[assignBluetooth]），未归类不切换、不猜。
 *
 * 捕获语义：切走前把当前音量/EQ 存回旧场景，用户在某场景下
 * 的手动调整下次回来还在；冷启动只套用不捕获。
 */
@Singleton
class DeviceSceneController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
    private val audioEffectSettings: AudioEffectSettings,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _config = MutableStateFlow(
        DeviceSceneCodec.decode(prefs.getString(KEY, null)),
    )
    val config: StateFlow<DeviceSceneConfig> = _config.asStateFlow()

    private val _currentOutput = MutableStateFlow<CurrentOutput?>(null)
    val currentOutput: StateFlow<CurrentOutput?> = _currentOutput.asStateFlow()

    /** 上一次已套用的场景（界面展示）；null = 还没套用过 */
    private var appliedScene: SceneKind? = null

    /** 上一次已套用的目标 id（专属档案/场景，捕获按它走） */
    private var appliedTargetId: String? = null
    private var started = false

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            evaluate()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            evaluate()
        }
    }

    /** App 启动时调一次：挂监听 + 按当前设备套用（不捕获） */
    fun start() {
        if (started) return
        started = true
        runCatching {
            audioManager()?.registerAudioDeviceCallback(callback, null)
        }
        evaluate()
    }

    fun setAutoSwitch(enabled: Boolean) {
        updateConfig { it.copy(autoSwitch = enabled) }
        if (enabled) {
            // 打开瞬间按当前设备套用（previous 视为无，不捕获残留设置）
            appliedScene = null
            appliedTargetId = null
            evaluate()
        }
    }

    /** 给当前/指定蓝牙设备归类；归类后立即按新归类评估 */
    fun assignBluetooth(deviceName: String, kind: SceneKind) {
        val name = deviceName.trim()
        if (name.isEmpty()) return
        updateConfig {
            it.copy(bluetoothAssignments = it.bluetoothAssignments + (name to kind))
        }
        evaluate()
    }

    fun unassignBluetooth(deviceName: String) {
        updateConfig {
            it.copy(bluetoothAssignments = it.bluetoothAssignments - deviceName.trim())
        }
        evaluate()
    }

    /** 把当前音量+EQ 存为某场景（手动保存入口） */
    fun saveCurrentAs(kind: SceneKind) {
        updateConfig { it.withProfile(kind, captureCurrent()) }
    }

    /** 立即套用某场景（手动应用入口；捕获目标随之切到该场景） */
    fun applyNow(kind: SceneKind) {
        applyProfile(_config.value.profileOf(kind))
        appliedScene = kind
        appliedTargetId = "scene:${kind.name}"
        _currentOutput.update { it?.copy(scene = kind) }
    }

    /**
     * 给当前蓝牙设备建/更新专属档案（把当前音量+EQ 存进去）。
     * 认不出设备（无名无地址/非蓝牙）返回 false，界面如实提示，不猜。
     */
    fun saveCurrentAsDeviceProfile(): Boolean {
        val output = _currentOutput.value ?: detectOutput() ?: return false
        val key = output.deviceKey ?: return false
        if (output.kind != OutputKind.BLUETOOTH) return false
        updateConfig {
            it.withDeviceProfile(
                DeviceProfile(
                    deviceKey = key,
                    displayName = output.name,
                    keyIsAddress = output.keyIsAddress,
                    profile = captureCurrent(),
                ),
            )
        }
        // 当前声音就是这份档案：捕获目标切过去，之后调整沉淀进专属档案
        appliedTargetId = "dev:$key"
        evaluate()
        return true
    }

    /** 删除某台设备的专属档案（之后回落到场景归类） */
    fun deleteDeviceProfile(deviceKey: String) {
        updateConfig { it.withoutDeviceProfile(deviceKey) }
        if (appliedTargetId == "dev:${deviceKey.trim()}") {
            // 档案没了：下一次评估按场景重新套用，不捕获进已删档案
            appliedTargetId = null
            appliedScene = null
        }
        evaluate()
    }

    /** 改某专属档案的音量（界面滑杆）；正是当前设备时立即生效 */
    fun setDeviceGain(deviceKey: String, gain: Float) {
        val key = deviceKey.trim()
        val existing = _config.value.deviceProfiles[key] ?: return
        updateConfig {
            it.withDeviceProfile(
                existing.copy(profile = existing.profile.copy(gain = gain)),
            )
        }
        if (appliedTargetId == "dev:$key" && _config.value.autoSwitch) {
            _config.value.deviceProfiles[key]?.let {
                player.setGain(it.profile.gain)
            }
        }
    }

    /** 立即套用某专属档案（手动应用入口） */
    fun applyDeviceProfileNow(deviceKey: String) {
        val device = _config.value.deviceProfiles[deviceKey.trim()] ?: return
        applyProfile(device.profile)
        appliedTargetId = "dev:${device.deviceKey}"
    }

    /** 备份导出文本 */
    fun exportText(): String = DeviceSceneCodec.encode(_config.value)

    /** 备份恢复：解码清洗后替换并按当前设备重新评估 */
    fun importText(text: String) {
        val decoded = DeviceSceneCodec.decode(text)
        _config.value = decoded
        prefs.edit().putString(KEY, DeviceSceneCodec.encode(decoded)).apply()
        appliedScene = null
        appliedTargetId = null
        evaluate()
    }

    /** 改某场景的音量（界面滑杆）；若正是当前场景，立即生效 */
    fun setSceneGain(kind: SceneKind, gain: Float) {
        updateConfig {
            it.withProfile(kind, it.profileOf(kind).copy(gain = gain))
        }
        if (appliedScene == kind && _config.value.autoSwitch) {
            player.setGain(_config.value.profileOf(kind).gain)
        }
    }

    private fun evaluate() {
        val output = detectOutput()
        val config = _config.value
        val nextScene = output?.let {
            DeviceSceneLogic.sceneFor(it.kind, it.name, config)
        }
        // 目标级决策：专属档案优先于场景；两台同场景耳机档案不同也切换
        val nextTarget = output?.let {
            DeviceSceneLogic.targetFor(it.kind, it.name, it.deviceKey, config)
        }
        val transition = DeviceSceneLogic.targetTransition(
            previousId = appliedTargetId,
            next = nextTarget,
            autoSwitch = config.autoSwitch,
        )
        transition.captureIntoId?.let { captureIntoId ->
            val captured = captureCurrent()
            updateConfig {
                DeviceSceneLogic.captureInto(it, captureIntoId, captured)
            }
        }
        val applyTarget = transition.apply
        if (applyTarget != null) {
            // 捕获可能刚更新了配置，套用以最新配置里的目标为准
            val fresh = output?.let {
                DeviceSceneLogic.targetFor(
                    it.kind,
                    it.name,
                    it.deviceKey,
                    _config.value,
                )
            } ?: applyTarget
            applyProfile(fresh.profile)
            appliedTargetId = fresh.id
            appliedScene = when (fresh) {
                is DeviceSceneLogic.ProfileTarget.Scene -> fresh.kind
                is DeviceSceneLogic.ProfileTarget.Device -> nextScene
            }
        }
        // 切到不参与的目标（未归类且无专属档案/其它）：保持当前声音，
        // appliedTargetId 不动，回到原设备判定为同目标不重复套用
        _currentOutput.value = output?.copy(
            scene = nextScene
                ?: appliedScene?.takeIf { output.kind == OutputKind.OTHER },
            hasDeviceProfile = output.deviceKey?.let {
                it in _config.value.deviceProfiles
            } ?: false,
        )
    }

    private fun captureCurrent(): SceneProfile {
        val options = audioEffectSettings.options()
        return SceneProfile(
            gain = player.state.value.gain,
            eqEnabled = options.eqEnabled,
            eqGainsDb = options.eqGainsDb,
            eqPresetName = options.eqPresetName,
            eqCustomName = options.eqCustomName,
        ).normalized()
    }

    private fun applyProfile(profile: SceneProfile) {
        val p = profile.normalized()
        player.setGain(p.gain)
        player.setEq(
            enabled = p.eqEnabled,
            gainsDb = p.eqGainsDb.toFloatArray(),
            presetName = p.eqPresetName,
            customName = p.eqCustomName,
        )
    }

    private fun detectOutput(): CurrentOutput? {
        val manager = audioManager() ?: return null
        val devices = runCatching {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }.getOrDefault(emptyList())
        // 按 Android 媒体路由的实际优先级挑当前输出
        val picked = devices.minByOrNull { priorityOf(it.type) } ?: return null
        val kind = kindOf(picked.type)
        val productName = picked.productName?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
        // 蓝牙地址 API 28+ 才有；系统可能给空/匿名地址，
        // 那时退回设备名做标识（同名共用档案，界面标注），不编造
        val address = if (kind == OutputKind.BLUETOOTH &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            runCatching { picked.address?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" }
        } else {
            null
        }
        return CurrentOutput(
            name = productName ?: defaultNameOf(picked.type),
            kind = kind,
            scene = null,
            deviceKey = if (kind == OutputKind.BLUETOOTH) {
                DeviceProfile.keyOf(productName, address)
            } else {
                null
            },
            keyIsAddress = address != null,
        )
    }

    private fun priorityOf(type: Int): Int = when (kindOf(type)) {
        OutputKind.BLUETOOTH -> 0
        OutputKind.WIRED_HEADPHONE -> 1
        OutputKind.BUILTIN_SPEAKER -> 2
        OutputKind.OTHER -> 3
    }

    private fun kindOf(type: Int): OutputKind = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        -> OutputKind.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        -> OutputKind.WIRED_HEADPHONE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        -> OutputKind.BUILTIN_SPEAKER
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            // BLE 设备系统已分耳机/音箱，但仍走归类表：
            // 同名设备归类一次后行为一致，不搞两套判定
            OutputKind.BLUETOOTH
        } else {
            OutputKind.OTHER
        }
    }

    private fun defaultNameOf(type: Int): String = when (kindOf(type)) {
        OutputKind.BLUETOOTH -> "蓝牙设备"
        OutputKind.WIRED_HEADPHONE -> "有线耳机"
        OutputKind.BUILTIN_SPEAKER -> "手机外放"
        OutputKind.OTHER -> "其它输出设备"
    }

    private fun audioManager(): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Synchronized
    private fun updateConfig(transform: (DeviceSceneConfig) -> DeviceSceneConfig) {
        val next = transform(_config.value).normalized()
        _config.value = next
        prefs.edit().putString(KEY, DeviceSceneCodec.encode(next)).apply()
    }

    private companion object {
        const val PREFS = "device_scenes"
        const val KEY = "config_v1"
    }
}
