package com.yieyu.core.domain.util

/**
 * 现场模式（演唱会氛围）预设的纯逻辑：把「场馆大小 + 氛围强度」
 * 映射成现有音效链的参数配方（卷积混响房间 + 干/湿 + 环绕），
 * 不新造 DSP——复用已验证的 IR 卷积与声场环绕。
 *
 * 配方数值以各房间的校准干/湿（ReverbIr.ROOMS 的 dry/wet）为
 * 基准按强度缩放：强度 0.5 约等于房间校准量，强度拉满时湿声
 * 更高、干声略退，模拟离舞台更远/场馆更大。关闭现场模式时由
 * 调用方恢复进入前的音效快照（见 app 层），不把用户原来的
 * 混响/环绕设置冲掉。
 */
object LiveMode {

    /**
     * 一份可直接下发播放器的参数配方。
     * @param reverbPreset 混响房间（ReverbIr.ROOMS 下标+1）
     * @param reverbWet 效果量推子 0..1（= wetGain/2.4）
     * @param reverbDry 原声音量 0..2
     * @param reverbWetGain 效果音量 0..2.4
     * @param surroundMode 环绕模式 0=关 1=声场 2=沉浸
     * @param surroundAmount 环绕量 0..1
     */
    data class Recipe(
        val reverbPreset: Int,
        val reverbWet: Float,
        val reverbDry: Float,
        val reverbWetGain: Float,
        val surroundMode: Int,
        val surroundAmount: Float,
        val surroundSpeedHz: Float,
    )

    /**
     * 场馆预设。[roomDry]/[roomWet] 是该房间的校准干/湿，
     * 必须与 core/player ReverbIr.ROOMS 对应行一致（单测守卫
     * 数值范围，改房间表时两边一起改）。
     */
    enum class Venue(
        val label: String,
        val hint: String,
        val reverbPreset: Int,
        val roomDry: Float,
        val roomWet: Float,
        val surroundMode: Int,
        val surroundBase: Float,
    ) {
        // 大厅（preset 3）：中小型现场，混响明亮
        HALL("音乐厅", "大厅 IR + 声场环绕，近距离现场感", 3, 0.8f, 2.4f, 1, 0.35f),
        // 电影院（preset 4）：大场馆，湿声重、包围感强
        ARENA("体育馆", "电影院 IR + 沉浸环绕，大场馆包围感", 4, 0.6f, 2.3f, 2, 0.5f),
        // 教堂（preset 2）：长混响尾巴，抒情/古典现场
        CATHEDRAL("教堂", "教堂 IR + 声场环绕，长尾混响", 2, 1.8f, 0.9f, 1, 0.3f),
        // 餐厅/小酒馆（preset 5）：近场小空间，氛围轻
        CLUB("小酒馆", "餐厅 IR + 轻环绕，近场小空间", 5, 0.6f, 1.8f, 1, 0.25f),
    }

    /**
     * 强度 0..1 → 配方。强度 0 时湿声与环绕趋近于无（但仍挂着
     * 房间，方便推子实时调）；干声随强度略退（1.0→0.75 倍校准值）
     * 模拟距离感。全部数值钳在播放器契约范围内。
     */
    fun recipe(venue: Venue, intensity: Float): Recipe {
        val t = if (intensity.isFinite()) intensity.coerceIn(0f, 1f) else 0.5f
        // 湿声：校准值的 0.35..1.0 倍（强度 0.5 时约 0.68 倍，
        // 不一开就糊；拉满才到校准量）
        val wetGain = (venue.roomWet * (0.35f + 0.65f * t)).coerceIn(0f, 2.4f)
        val dry = (venue.roomDry * (1f - 0.25f * t)).coerceIn(0f, 2f)
        return Recipe(
            reverbPreset = venue.reverbPreset,
            reverbWet = (wetGain / 2.4f).coerceIn(0f, 1f),
            reverbDry = dry,
            reverbWetGain = wetGain,
            surroundMode = venue.surroundMode,
            surroundAmount = (venue.surroundBase * (0.4f + 0.6f * t))
                .coerceIn(0f, 1f),
            surroundSpeedHz = 0.12f,
        )
    }
}
