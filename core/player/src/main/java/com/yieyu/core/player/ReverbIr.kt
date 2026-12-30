package com.yieyu.core.player

import android.content.Context

/** 混响的脉冲响应资产（`app/src/main/assets/ir/` 下，构建前由
 * `scripts/fetch-ir.sh` 取回）。内容是 wav 字节，后缀用 .ir：aapt 对 .wav
 * 不压缩存储，改后缀后 APK 里 deflate 存放，读出的字节逐字不变。 */
object ReverbIr {

    /** 一个混响房间。@param dry 原声音量（老项目 mainGain，
     * 0~2.0）@param wet 效果音量（老项目 sendGain，0~3.0；内核按 240% 为常用上限）； */
    data class Room(val label: String, val asset: String, val dry: Float, val wet: Float)

    /** 13 个房间，顺序与老项目一致（preset 1..13）。数值来源：
     * Yieyu-music 的 src/config/soundEffectPresets.json（mainGain / sendGain）。 */
    val ROOMS: List<Room> = listOf(
        Room("电话", "ir/filter-telephone.ir", 0.0f, 2.4f),
        Room("教堂", "ir/s2_r4_bd.ir", 1.8f, 0.9f),
        Room("大厅", "ir/bright-hall.ir", 0.8f, 2.4f),
        Room("电影院", "ir/cinema-diningroom.ir", 0.6f, 2.3f),
        Room("餐厅", "ir/dining-living-true-stereo.ir", 0.6f, 1.8f),
        Room("卫生间", "ir/living-bedroom-leveled.ir", 0.6f, 2.1f),
        Room("室内", "ir/spreader50-65ms.ir", 1.0f, 2.4f),
        Room("立体声", "ir/s3_r1_bd.ir", 1.8f, 0.8f),
        Room("矩阵混响①", "ir/matrix-reverb1.ir", 1.5f, 0.9f),
        Room("矩阵混响②", "ir/matrix-reverb2.ir", 1.3f, 1.0f),
        Room("心形扩散", "ir/cardiod-35-10-spread.ir", 1.8f, 0.6f),
        Room("磁性立体声", "ir/tim-omni-35-10-magnetic.ir", 1.0f, 0.2f),
        Room("反馈弹簧", "ir/feedback-spring.ir", 1.8f, 0.8f),
    )

    /** preset → 房间；0（关）或越界返回 null */
    fun room(preset: Int): Room? = ROOMS.getOrNull(preset - 1)

    // 只留最近 2 间：13 间全用过会常驻约 6.9MB 字节，换房重读资产即可
    private val cache = LinkedHashMap<Int, ByteArray>(4, 0.75f, true)

    /** 读 IR 字节；取不到返回 null（调用方回退算法混响，并如实显示） */
    fun read(context: Context, preset: Int): ByteArray? {
        preset.takeIf { it > 0 } ?: return null
        cache[preset]?.let { return it }
        val path = room(preset)?.asset ?: return null
        val bytes = runCatching { context.assets.open(path).use { it.readBytes() } }.getOrNull()
            ?: return null
        cache[preset] = bytes
        cache.keys.firstOrNull().takeIf { cache.size > 2 }
            ?.let { cache.remove(it) }
        return bytes
    }
}
