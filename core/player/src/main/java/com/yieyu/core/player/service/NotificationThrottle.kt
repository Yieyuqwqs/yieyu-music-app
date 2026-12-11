package com.yieyu.core.player.service

/**
 * 通知重建节流器（纯逻辑，可在纯 JVM 单测里验证）。
 *
 * 为什么需要它：Media3 会在播放态、元数据、缓冲变化时都要求刷新通知。
 * 如果每次都重建一遍 Notification，等于在主线程上反复做布局与位图处理，
 * 切歌频繁时就是肉眼可见的卡顿，还白耗电。
 *
 * 指纹只含"用户能看出来的语义"：歌曲、播放意图、三行文案、封面身份。
 * 进度/缓冲/时长/上首下首可用性一律不在内——进度由系统按 PlaybackState
 * 的 position+speed 自己插值，三动作恒定齐全也不随队列位置增减。
 */
class NotificationThrottle {

    /** 一次通知的"语义指纹" */
    data class Key(
        val songId: String?,
        val isPlaying: Boolean,
        val playWhenReady: Boolean = false,
        // 元数据后到/被修正时也要重建，否则旧标题/无封面一直挂着
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val artworkHash: Int = 0,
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

    /** 异步封面到达这类"指纹外变化"：下一次 createNotification 强制重建一次 */
    fun invalidate() {
        lastKey = null
    }

    fun reset() {
        lastKey = null
        rendered = 0
    }
}
