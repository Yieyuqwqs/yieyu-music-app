package com.yieyu.core.player

import android.content.Context

/**
 * 混响的脉冲响应资产（`app/src/main/assets/ir/` 下的 wav，构建前由 `scripts/fetch-ir.sh` 取回）。
 *
 * 注意：这里不能写 `ir/` 加星号再写 `.wav` —— Kotlin 的块注释会嵌套，
 * 一个星号加斜杠会让整个文档注释吞掉后面的代码，编译器只会说 "Unclosed comment"。
 *
 * 为什么放在 core/player：**IR 装载属于播放链路，不属于界面状态**。
 * 之前放在 feature 层、由 ViewModel 读出来再传下去，结果界面显示
 * "算法内核（没取到 IR）"而用户以为卷积没接上——实际上只要界面这一环没读到，
 * 整条链路就退回算法混响。现在由播放器自己在换房间时读，界面只负责显示结果。
 *
 * 只缓存**成功**的结果：文件缺失（比如本地没跑 fetch-ir.sh）时下次换房间会重试，
 * 而不是把一次失败记成永久结论。
 */
object ReverbIr {

    /** preset → assets 路径；0（关）没有 IR */
    private val NAMES = mapOf(
        1 to "ir/filter-telephone.wav",          // 电话：窄、干
        2 to "ir/living-bedroom-leveled.wav",    // 教室/室内：中等
        3 to "ir/bright-hall.wav",               // 大厅：长混响、明亮
        4 to "ir/cinema-diningroom.wav",         // 电影院：更长更暗
        5 to "ir/spreader50-65ms.wav",           // 卫生间：短而密
    )

    private val cache = HashMap<Int, ByteArray>()

    /** 这个预设有没有对应 IR 文件（不看缓存，纯静态信息） */
    fun hasAsset(preset: Int): Boolean = NAMES.containsKey(preset)

    /** 读 IR 字节；取不到返回 null（调用方回退算法混响，并如实显示） */
    fun read(context: Context, preset: Int): ByteArray? {
        if (preset <= 0) return null
        cache[preset]?.let { return it }
        val path = NAMES[preset] ?: return null
        val bytes = runCatching { context.assets.open(path).use { it.readBytes() } }.getOrNull()
            ?: return null
        cache[preset] = bytes
        return bytes
    }
}
