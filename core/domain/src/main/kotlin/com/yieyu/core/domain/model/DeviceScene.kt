package com.yieyu.core.domain.model

/**
 * 蓝牙设备场景配置：耳机一套、音箱一套（音量 + EQ），
 * 输出设备切换时自动套用。无车载（用户明确不要）。
 *
 * 设备分类的诚实边界：系统只报设备类型，蓝牙 A2DP 分不清是耳机
 * 还是音箱——所以蓝牙设备由用户亲手归类一次（按设备名记住），
 * 没归类的蓝牙设备**不自动切换**，界面提示去归类，不靠名字猜。
 * 有线耳机/USB 耳机 → 耳机场景；手机外放 → 音箱场景。
 *
 * 切换语义（根因式，不打架）：切走前把当前音量/EQ 捕获回旧场景
 * （用户在该场景下的手动调整自然沉淀），再套用新场景。
 * 用户不需要理解「保存」——调成什么样，下次回来还是什么样。
 */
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
        gain = if (gain.isFinite()) gain.coerceIn(MIN_GAIN, MAX_GAIN) else 1f,
        eqGainsDb = List(EQ_BAND_COUNT) { i ->
            val db = eqGainsDb.getOrNull(i) ?: 0f
            if (db.isFinite()) db.coerceIn(-EQ_MAX_DB, EQ_MAX_DB) else 0f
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

/** 场景配置全量：开关 + 两套档案 + 蓝牙设备归类表（设备名 → 场景） */
data class DeviceSceneConfig(
    val autoSwitch: Boolean = false,
    val headphone: SceneProfile = SceneProfile(),
    val speaker: SceneProfile = SceneProfile(),
    /** 蓝牙设备名 → 归类；没归类的设备不在表里 */
    val bluetoothAssignments: Map<String, SceneKind> = emptyMap(),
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

    fun normalized(): DeviceSceneConfig = copy(
        headphone = headphone.normalized(),
        speaker = speaker.normalized(),
        bluetoothAssignments = bluetoothAssignments
            .filterKeys { it.isNotBlank() }
            .mapKeys { it.key.trim().take(80) }
            .entries.take(MAX_ASSIGNMENTS)
            .associate { it.key to it.value },
    )

    companion object {
        const val MAX_ASSIGNMENTS = 32
    }
}

object DeviceSceneLogic {

    /**
     * 当前输出该套哪个场景。蓝牙未归类 / 其它设备返回 null =
     * 不切换（保持现状），绝不猜。
     */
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

    /**
     * 决策：自动切换关、或新旧场景相同、或新设备不参与场景
     * （未归类蓝牙/其它）时都不动——尤其「切到未归类设备」时
     * 不能把当前设置捕获进旧场景后又不套新的，那会让声音停在
     * 旧场景却以为已切换；保持原样最诚实。
     * 首次启动（previous=null）只套用不捕获：冷启动的当前设置
     * 是上次退出时的残留，不该覆盖任何场景档案。
     */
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
}

/**
 * 场景配置落盘编解码（纯文本，domain 零依赖可单测）。
 * 行格式：key=value；EQ 曲线逗号分隔 31 个数（3 位小数）。
 */
object DeviceSceneCodec {

    fun encode(config: DeviceSceneConfig): String {
        val c = config.normalized()
        val lines = mutableListOf<String>()
        lines += "auto=${if (c.autoSwitch) 1 else 0}"
        lines += profileLines("headphone", c.headphone)
        lines += profileLines("speaker", c.speaker)
        c.bluetoothAssignments.forEach { (name, kind) ->
            lines += "bt.${escape(name)}=${kind.name}"
        }
        return lines.joinToString("\n")
    }

    fun decode(raw: String?): DeviceSceneConfig {
        if (raw.isNullOrBlank()) return DeviceSceneConfig()
        var auto = false
        val profiles = mutableMapOf<String, MutableMap<String, String>>()
        val assignments = mutableMapOf<String, SceneKind>()
        for (line in raw.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1)
            when {
                key == "auto" -> auto = value == "1"
                key.startsWith("bt.") -> {
                    val kind = SceneKind.entries.firstOrNull { it.name == value }
                    val name = unescape(key.removePrefix("bt."))
                    if (kind != null && name.isNotBlank()) assignments[name] = kind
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
        ).normalized()
    }

    private fun profileLines(prefix: String, p: SceneProfile): List<String> = listOf(
        "$prefix.gain=${format(p.gain)}",
        "$prefix.eqEnabled=${if (p.eqEnabled) 1 else 0}",
        "$prefix.eqGains=${p.eqGainsDb.joinToString(",") { format(it) }}",
        "$prefix.eqPreset=${escape(p.eqPresetName.orEmpty())}",
        "$prefix.eqCustom=${escape(p.eqCustomName.orEmpty())}",
    )

    private fun profileOf(fields: Map<String, String>?): SceneProfile {
        if (fields == null) return SceneProfile()
        return SceneProfile(
            gain = fields["gain"]?.toFloatOrNull() ?: 1f,
            eqEnabled = fields["eqEnabled"] == "1",
            eqGainsDb = fields["eqGains"]
                ?.split(',')?.map { it.toFloatOrNull() ?: 0f }
                ?: List(SceneProfile.EQ_BAND_COUNT) { 0f },
            eqPresetName = unescape(fields["eqPreset"].orEmpty()).ifBlank { null },
            eqCustomName = unescape(fields["eqCustom"].orEmpty()).ifBlank { null },
        )
    }

    private fun format(value: Float): String =
        String.format(java.util.Locale.US, "%.3f", value)

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("=", "\\e")
        .replace("\n", "\\n")
        .replace(".", "\\d")

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> { out.append('\\'); i += 2 }
                    'e' -> { out.append('='); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'd' -> { out.append('.'); i += 2 }
                    else -> { out.append(c); i++ }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
