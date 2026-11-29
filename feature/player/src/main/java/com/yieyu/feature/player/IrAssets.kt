package com.yieyu.feature.player

import android.content.Context

/**
 * 混响的脉冲响应资产（13 个 wav 在 `app/src/main/assets/ir/`）。
 *
 * 这些文件**不在仓库里**：由 `scripts/fetch-ir.sh` 在构建前下载并校验 SHA-256
 * （来源与授权见 `REFERENCES.md`）。所以这里必须容忍"一个都没有"的情况——
 * 返回 null，上层如实显示"走算法内核"，而不是假装有 IR。
 *
 * 映射只用 5 个房间，其余 8 个留着以后加预设时用（文件名见 fetch-ir.sh 清单）。
 */
internal object IrAssets {

    /** preset → assets 路径；0（关）没有 IR */
    private val NAMES = mapOf(
        1 to "ir/filter-telephone.wav",          // 电话：窄、干
        2 to "ir/living-bedroom-leveled.wav",    // 教室/室内：中等
        3 to "ir/bright-hall.wav",               // 大厅：长混响、明亮
        4 to "ir/cinema-diningroom.wav",         // 电影院：更长更暗
        5 to "ir/spreader50-65ms.wav",           // 卫生间：短而密
    )

    private val cache = HashMap<Int, ByteArray?>()

    /** 读 IR 字节；取不到返回 null（调用方回退算法混响） */
    fun read(context: Context, preset: Int): ByteArray? {
        if (preset <= 0) return null
        if (cache.containsKey(preset)) return cache[preset]
        val path = NAMES[preset] ?: return null
        val bytes = runCatching {
            context.assets.open(path).use { it.readBytes() }
        }.getOrNull()
        cache[preset] = bytes
        return bytes
    }
}
