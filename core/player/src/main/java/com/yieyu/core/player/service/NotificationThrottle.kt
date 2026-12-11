package com.yieyu.core.player.service

/**
 * 通知重建节流器（纯逻辑，可在纯 JVM 单测里验证）。
 *
 * 为什么需要它：Media3 会在播放态变化、元数据变化、缓冲变化时都要求刷新通知。
 * 如果每次都重建一遍 Notification，等于在主线程上反复做一次布局与位图处理，
 * 切歌频繁时就是肉眼可见的卡顿，还白耗电。
 *
 * 规则：只有"用户能看出来的语义"变了才重建 ——
 * 歌曲、播放/暂停、收藏、上/下一首是否可用、动作集合。
 * 进度、缓冲、音量变化一律不触发（进度由系统按 speed 自己插值）。
 */
class NotificationThrottle {

    /** 一次通知的"语义指纹" */
    data class Key(
        val songId: String?,
        val isPlaying: Boolean,
        val isFavorite: Boolean,
        val hasPrevious: Boolean,
        val hasNext: Boolean,
        // 元数据后到/被修正时也要重建，否则旧标题/占位封面一直挂着
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val artworkHash: Int = 0,
        val durationMs: Long = 0L,
        val playWhenReady: Boolean = false,
    )

    var lastKey: Key? = null
        private set

    /** 已渲染次数（测试与真机日志都靠它） */
    var rendered: Int = 0
        private set

    /** @return true 表示需要重建 */
    fun shouldRender(key: Key): Boolean {
        if (key == lastKey) return false
        lastKey = key
        rendered++
        return true
    }

    /** 只判断不提交：构建成功后才 commit，瞬时失败不会被缓存成永久降级 */
    fun needsRender(key: Key): Boolean = key != lastKey

    fun commit(key: Key) {
        if (key == lastKey) return
        lastKey = key
        rendered++
    }

    fun reset() {
        lastKey = null
        rendered = 0
    }
}
