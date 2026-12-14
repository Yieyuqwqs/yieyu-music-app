package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.asBit
import com.yieyu.core.domain.util.finiteCoerceIn

/** 蓝牙设备场景配置：耳机一套、音箱一套（音量 + EQ），输出设备切换时自动套用。无车载（用户明确不要）。 */
enum class SceneKind(val label: String) {
    HEADPHONE("耳机"),
    SPEAKER("音箱"),
}

/** 输出设备的大类（app 层把 AudioDeviceInfo.type 翻译成这个） */
enum class OutputKind {
    /** 有线/USB 耳机：确定是耳机场景 */
    WIRED_HEADPHONE,

    /** 手机外放：确定是音箱场景 */
    BUILTIN_SPEAKER,

    /** 蓝牙（A2DP/BLE）：耳机还是音箱只有用户知道，靠归类表 */
    BLUETOOTH,

    /** 其它（HDMI/助听器/未知）：不参与场景切换 */
    OTHER,
}

/** 一套场景：主增益 + EQ（开关/曲线/预设名）。曲线恒 31 段 */
data class SceneProfile(
    val gain: Float = 1f,
    val eqEnabled: Boolean = false,
    val eqGainsDb: List<Float> = List(EQ_BAND_COUNT) { 0f },
    val eqPresetName: String? = null,
    val eqCustomName: String? = null,
) {
    fun normalized(): SceneProfile = copy(
        // 增益契约：0 / 负 / NaN 一律回退 1.0（静音不能用 gain=0 表达）
        gain = gain.takeIf { it.isFinite() && it > 0f }
            ?.coerceIn(MIN_GAIN, MAX_GAIN) ?: 1f,
        eqGainsDb = List(EQ_BAND_COUNT) { i ->
            val db = eqGainsDb.getOrNull(i) ?: 0f
            db.finiteCoerceIn(-EQ_MAX_DB, EQ_MAX_DB, 0f)
        },
        eqPresetName = eqPresetName?.takeIf { it.isNotBlank() }?.take(64),
        eqCustomName = eqCustomName?.takeIf { it.isNotBlank() }?.take(64),
    )

    companion object {
        const val EQ_BAND_COUNT = 31
        const val EQ_MAX_DB = 16f
        const val MIN_GAIN = 0.1f
        const val MAX_GAIN = 4f
    }
}

/** 单台蓝牙设备的专属档案（每耳机 EQ/音量）。[deviceKey] 是设备标识：
 * 系统能给出蓝牙地址时用地址（同名不同台也分得开），给不出时退回设备名（同名共用一份，界面如实标注）。 */
data class DeviceProfile(
    val deviceKey: String,
    val displayName: String,
    /** deviceKey 是否来自蓝牙地址（false = 只有名字，同名设备共用） */
    val keyIsAddress: Boolean = false,
    val profile: SceneProfile = SceneProfile(),
) {
    fun normalized(): DeviceProfile = copy(
        deviceKey = deviceKey.trim().take(MAX_KEY_LENGTH),
        displayName = displayName.trim().ifBlank { deviceKey.trim() }
            .take(MAX_NAME_LENGTH),
        profile = profile.normalized(),
    )

    companion object {
        const val MAX_KEY_LENGTH = 80
        const val MAX_NAME_LENGTH = 80

        /** 由系统报的设备名/地址拼标识。地址优先；两者都空返回 null（认不出，不建档）。 */
        fun keyOf(name: String?, address: String?): String? =
            address?.trim()?.takeIf { it.isNotEmpty() }
                ?: name?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/** 场景配置全量：开关 + 两套场景档案 + 蓝牙归类表 + 每设备专属档案 */
data class DeviceSceneConfig(
    val autoSwitch: Boolean = false,
    val headphone: SceneProfile = SceneProfile(),
    val speaker: SceneProfile = SceneProfile(),
    /** 蓝牙设备名 → 归类；没归类的设备不在表里 */
    val bluetoothAssignments: Map<String, SceneKind> = emptyMap(),
    /** 设备标识 → 专属档案；优先级高于场景归类 */
    val deviceProfiles: Map<String, DeviceProfile> = emptyMap(),
) {
    fun profileOf(kind: SceneKind): SceneProfile = when (kind) {
        SceneKind.HEADPHONE -> headphone
        SceneKind.SPEAKER -> speaker
    }

    fun withProfile(kind: SceneKind, profile: SceneProfile): DeviceSceneConfig =
        when (kind) {
            SceneKind.HEADPHONE -> copy(headphone = profile.normalized())
            SceneKind.SPEAKER -> copy(speaker = profile.normalized())
        }

    fun withDeviceProfile(device: DeviceProfile): DeviceSceneConfig {
        val clean = device.normalized()
        if (clean.deviceKey.isEmpty()) return this
        return copy(deviceProfiles = deviceProfiles + (clean.deviceKey to clean))
            .normalized()
    }

    fun withoutDeviceProfile(deviceKey: String): DeviceSceneConfig =
        copy(deviceProfiles = deviceProfiles - deviceKey.trim())

    fun normalized(): DeviceSceneConfig = copy(
        headphone = headphone.normalized(),
        speaker = speaker.normalized(),
        bluetoothAssignments = bluetoothAssignments
            .filterKeys { it.isNotBlank() }
            .mapKeys { it.key.trim().take(80) }
            .entries.take(MAX_ASSIGNMENTS)
            .associate { it.key to it.value },
        deviceProfiles = deviceProfiles.values
            .map { it.normalized() }
            .filter { it.deviceKey.isNotEmpty() }
            .take(MAX_DEVICE_PROFILES)
            .associateBy { it.deviceKey },
    )

    companion object {
        const val MAX_ASSIGNMENTS = 32
        const val MAX_DEVICE_PROFILES = 32
    }
}

object DeviceSceneLogic {

    /** 当前输出该套哪个场景。蓝牙未归类 / 其它设备返回 null =不切换（保持现状），绝不猜。 */
    fun sceneFor(
        output: OutputKind,
        deviceName: String?,
        config: DeviceSceneConfig,
    ): SceneKind? = when (output) {
        OutputKind.WIRED_HEADPHONE -> SceneKind.HEADPHONE
        OutputKind.BUILTIN_SPEAKER -> SceneKind.SPEAKER
        OutputKind.BLUETOOTH ->
            deviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { config.bluetoothAssignments[it] }
        OutputKind.OTHER -> null
    }

    /** 一次设备变化的决策 */
    data class Transition(
        /** 切走前要把当前设置捕获回这个场景（null = 不捕获） */
        val captureInto: SceneKind?,
        /** 要套用的新场景（null = 不套用） */
        val apply: SceneKind?,
    )

    /** 决策：自动切换关、或新旧场景相同、或新设备不参与场景（未归类蓝牙/其它）时都不动——尤其「切到未归类设备」时
     * 不能把当前设置捕获进旧场景后又不套新的，那会让声音停在旧场景却以为已切换；保持原样最诚实。 */
    fun transition(
        previous: SceneKind?,
        next: SceneKind?,
        autoSwitch: Boolean,
    ): Transition {
        if (!autoSwitch || next == null || next == previous) {
            return Transition(captureInto = null, apply = null)
        }
        return Transition(captureInto = previous, apply = next)
    }

    /** 一次套用的目标：专属设备档案或场景档案，二选一。[id] 是目标身份（捕获/套用都按它走）：
     * 两台同为耳机场景的设备只要档案不同，id 就不同，切换时照样捕获+套用，不会因为「场景相同」而漏套另一台耳机的 EQ。 */
    sealed interface ProfileTarget {
        val id: String
        val profile: SceneProfile

        data class Device(val device: DeviceProfile) : ProfileTarget {
            override val id: String get() = "dev:${device.deviceKey}"
            override val profile: SceneProfile get() = device.profile
        }

        data class Scene(
            val kind: SceneKind,
            override val profile: SceneProfile,
        ) : ProfileTarget {
            override val id: String get() = "scene:${kind.name}"
        }
    }

    /** 当前输出该套哪个目标。优先级：专属设备档案 > 场景归类。蓝牙未归类且无专属档案 / 其它设备 → null（不切换，
     * 不猜）。有线/外放没有设备标识概念，永远走场景。 */
    fun targetFor(
        output: OutputKind,
        deviceName: String?,
        deviceKey: String?,
        config: DeviceSceneConfig,
    ): ProfileTarget? {
        if (output == OutputKind.BLUETOOTH && !deviceKey.isNullOrBlank()) {
            config.deviceProfiles[deviceKey.trim()]?.let {
                return ProfileTarget.Device(it)
            }
        }
        val kind = sceneFor(output, deviceName, config) ?: return null
        return ProfileTarget.Scene(kind, config.profileOf(kind))
    }

    /** 目标级决策：语义同 [transition]，只是身份从场景升到目标 */
    data class TargetTransition(
        val captureIntoId: String?,
        val apply: ProfileTarget?,
    )

    fun targetTransition(
        previousId: String?,
        next: ProfileTarget?,
        autoSwitch: Boolean,
    ): TargetTransition {
        if (!autoSwitch || next == null || next.id == previousId) {
            return TargetTransition(captureIntoId = null, apply = null)
        }
        return TargetTransition(captureIntoId = previousId, apply = next)
    }

    /** 把捕获到的当前设置写回目标。[captureIntoId] 指向的专属档案已被删除时不复活它（用户删了就是删了），
     * 原样返回配置。 */
    fun captureInto(
        config: DeviceSceneConfig,
        captureIntoId: String?,
        captured: SceneProfile,
    ): DeviceSceneConfig = when {
        captureIntoId == null -> config
        captureIntoId.startsWith("dev:") -> {
            val key = captureIntoId.removePrefix("dev:")
            val existing = config.deviceProfiles[key] ?: return config
            config.withDeviceProfile(existing.copy(profile = captured))
        }
        captureIntoId.startsWith("scene:") -> {
            val kind = SceneKind.entries.firstOrNull {
                it.name == captureIntoId.removePrefix("scene:")
            } ?: return config
            config.withProfile(kind, captured)
        }
        else -> config
    }
}

/** 场景配置落盘编解码（纯文本，domain 零依赖可单测）。行格式：key=value；
 * EQ 曲线逗号分隔 31 个数（3 位小数）。 */
object DeviceSceneCodec {

    fun encode(config: DeviceSceneConfig): String {
        val c = config.normalized()
        val lines = mutableListOf<String>()
        lines += "auto=${c.autoSwitch.asBit()}"
        lines += profileLines("headphone", c.headphone)
        lines += profileLines("speaker", c.speaker)
        c.bluetoothAssignments.forEach { (name, kind) ->
            lines += "bt.${escape(name)}=${kind.name}"
        }
        // 每设备专属档案：dev.<转义标识>.name/addr + 与场景同形的档案行。
        // 旧版本解码时这些行落进它不认识的前缀被忽略，不会读坏。
        c.deviceProfiles.values.forEach { device ->
            val prefix = "dev.${escape(device.deviceKey)}"
            lines += "$prefix.name=${escape(device.displayName)}"
            lines += "$prefix.addr=${device.keyIsAddress.asBit()}"
            lines += profileLines(prefix, device.profile)
        }
        return lines.joinToString("\n")
    }

    fun decode(raw: String?): DeviceSceneConfig {
        val text = raw?.takeIf { it.isNotBlank() } ?: return DeviceSceneConfig()
        var auto = false
        val profiles = mutableMapOf<String, MutableMap<String, String>>()
        val assignments = mutableMapOf<String, SceneKind>()
        val deviceFields = mutableMapOf<String, MutableMap<String, String>>()
        val entries = text.lineSequence().mapNotNull { line ->
            line.indexOf('=').takeIf { it > 0 }
                ?.let { line.substring(0, it) to line.substring(it + 1) }
        }
        for ((key, value) in entries) {
            when {
                key == "auto" -> auto = value == "1"
                key.startsWith("bt.") -> {
                    val name = unescape(key.removePrefix("bt."))
                    SceneKind.entries.firstOrNull { it.name == value }
                        ?.let { kind ->
                            name.takeIf { it.isNotBlank() }
                                ?.let { assignments[it] = kind }
                        }
                }
                key.startsWith("dev.") -> {
                    // dev.<转义标识>.<字段>；标识里的点已被转义，分段安全
                    val rest = key.removePrefix("dev.")
                    rest.lastIndexOf('.').takeIf { it > 0 }?.let { dot ->
                        val field = rest.substring(dot + 1)
                        unescape(rest.substring(0, dot))
                            .takeIf { it.isNotBlank() }
                            ?.let { deviceKey ->
                                deviceFields.getOrPut(deviceKey) {
                                    mutableMapOf()
                                }[field] = value
                            }
                    }
                }
                '.' in key -> {
                    val (prefix, field) = key.split('.', limit = 2)
                    profiles.getOrPut(prefix) { mutableMapOf() }[field] = value
                }
            }
        }
        return DeviceSceneConfig(
            autoSwitch = auto,
            headphone = profileOf(profiles["headphone"]),
            speaker = profileOf(profiles["speaker"]),
            bluetoothAssignments = assignments,
            deviceProfiles = deviceFields.mapValues { (deviceKey, fields) ->
                DeviceProfile(
                    deviceKey = deviceKey,
                    displayName = unescape(fields["name"].orEmpty())
                        .ifBlank { deviceKey },
                    keyIsAddress = fields["addr"] == "1",
                    profile = profileOf(fields),
                )
            },
        ).normalized()
    }

    private fun profileLines(prefix: String, p: SceneProfile): List<String> = listOf(
        "$prefix.gain=${format(p.gain)}",
        "$prefix.eqEnabled=${p.eqEnabled.asBit()}",
        "$prefix.eqGains=${p.eqGainsDb.joinToString(",") { format(it) }}",
        "$prefix.eqPreset=${escape(p.eqPresetName.orEmpty())}",
        "$prefix.eqCustom=${escape(p.eqCustomName.orEmpty())}",
    )

    private fun profileOf(fields: Map<String, String>?): SceneProfile =
        fields?.let { present ->
            SceneProfile(
                gain = present["gain"]?.toFloatOrNull() ?: 1f,
                eqEnabled = present["eqEnabled"] == "1",
                eqGainsDb = present["eqGains"]
                    ?.split(',')?.map { it.toFloatOrNull() ?: 0f }
                    ?: List(SceneProfile.EQ_BAND_COUNT) { 0f },
                eqPresetName = unescape(present["eqPreset"].orEmpty()).ifBlank { null },
                eqCustomName = unescape(present["eqCustom"].orEmpty()).ifBlank { null },
            )
        } ?: SceneProfile()

    private fun format(value: Float): String =
        String.format(java.util.Locale.US, "%.3f", value)

    /** key=value 行式格式的转义表：等号与点是分隔符，也要转义 */
    private val codec = BackslashCodec(
        mapOf('\\' to '\\', '=' to 'e', '\n' to 'n', '.' to 'd'),
    )

    private fun escape(value: String): String = codec.escape(value)

    private fun unescape(value: String): String = codec.unescape(value)
}
