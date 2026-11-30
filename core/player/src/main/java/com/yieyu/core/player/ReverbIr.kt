package com.yieyu.core.player

import android.content.Context

/**
 * 混响的脉冲响应资产（`app/src/main/assets/ir/` 下的 wav，构建前由 `scripts/fetch-ir.sh` 取回）。
 *
 * 为什么放在 core/player：**IR 装载属于播放链路，不属于界面状态**。
 * 之前放在 feature 层、由 ViewModel 读出来再传下去，结果界面显示
 * "算法内核（没取到 IR）"而用户以为卷积没接上——实际上只要界面这一环没读到，
 * 整条链路就退回算法混响。现在由播放器自己在换房间时读，界面只负责显示结果。
 *
 * 每个房间自带一对**校准好的干湿量**（老项目的 mainGain / sendGain）。
 * 用户原话："老项目的混响我点完，推子它是自己变的，直接变到完全正确的量"——
 * 这不是巧合：老项目 src/config/soundEffectPresets.json 里每个 IR 都配了
 * mainGain / sendGain，切房间时界面推子直接跳到那组值。我们照搬同一张表，
 * 所以换房间听感才对得上（同一张 IR，干湿比例配错就等于白装）。
 *
 * 只缓存**成功**的结果：文件缺失（比如本地没跑 fetch-ir.sh）时下次换房间会重试，
 * 而不是把一次失败记成永久结论。
 */
object ReverbIr {

    /**
     * 一个混响房间。
     * @param dry 原声音量（老项目 mainGain，0~2.0）
     * @param wet 效果音量（老项目 sendGain，0~3.0；内核按 240% 为常用上限）
     */
    data class Room(val label: String, val asset: String, val dry: Float, val wet: Float)

    /**
     * 13 个房间，顺序与老项目一致（preset 1..13）。
     * 数值来源：Yieyu-music 的 src/config/soundEffectPresets.json（mainGain / sendGain）。
     * 电话原始 sendGain 是 3.0、室内是 2.5，这里按内核「效果音量」常用上限 2.4 夹住：
     * 超过 2.4 时混响早就压过原声了，听感差别小于一次误操作的风险。
     * IR 原始出处 OpenAIR（CC BY 3.0），署名见文档。
     */
    val ROOMS: List<Room> = listOf(
        Room("电话", "ir/filter-telephone.wav", 0.0f, 2.4f),
        Room("教堂", "ir/s2_r4_bd.wav", 1.8f, 0.9f),
        Room("大厅", "ir/bright-hall.wav", 0.8f, 2.4f),
        Room("电影院", "ir/cinema-diningroom.wav", 0.6f, 2.3f),
        Room("餐厅", "ir/dining-living-true-stereo.wav", 0.6f, 1.8f),
        Room("卫生间", "ir/living-bedroom-leveled.wav", 0.6f, 2.1f),
        Room("室内", "ir/spreader50-65ms.wav", 1.0f, 2.4f),
        Room("立体声", "ir/s3_r1_bd.wav", 1.8f, 0.8f),
        Room("矩阵混响①", "ir/matrix-reverb1.wav", 1.5f, 0.9f),
        Room("矩阵混响②", "ir/matrix-reverb2.wav", 1.3f, 1.0f),
        Room("心形扩散", "ir/cardiod-35-10-spread.wav", 1.8f, 0.6f),
        Room("磁性立体声", "ir/tim-omni-35-10-magnetic.wav", 1.0f, 0.2f),
        Room("反馈弹簧", "ir/feedback-spring.wav", 1.8f, 0.8f),
    )

    /** preset → 房间；0（关）或越界返回 null */
    fun room(preset: Int): Room? = if (preset <= 0 || preset > ROOMS.size) null else ROOMS[preset - 1]

    /** 这个预设有没有对应 IR 文件（不看缓存，纯静态信息） */
    fun hasAsset(preset: Int): Boolean = room(preset) != null

    private val cache = HashMap<Int, ByteArray>()

    /** 读 IR 字节；取不到返回 null（调用方回退算法混响，并如实显示） */
    fun read(context: Context, preset: Int): ByteArray? {
        if (preset <= 0) return null
        cache[preset]?.let { return it }
        val path = room(preset)?.asset ?: return null
        val bytes = runCatching { context.assets.open(path).use { it.readBytes() } }.getOrNull()
            ?: return null
        cache[preset] = bytes
        return bytes
    }
}
