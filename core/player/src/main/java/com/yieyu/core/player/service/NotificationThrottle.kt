package com.yieyu.core.player.service

/** 通知重建节流器（纯逻辑，可在纯 JVM 单测里验证）。为什么需要它：Media3 会在播放态、元数据、
 * 缓冲变化时都要求刷新通知。 */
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

    /** 只判断不提交：构建成功后才 [commit]，瞬时失败不会被缓存成永久降级。这里刻意不提供「判断+提交」合一
     * 的快捷方法——通知构建可能失败，合一写法会在构建前就把指纹记下，失败后同语义永远不再重试。 */
    fun needsRender(key: Key): Boolean = key != lastKey

    fun commit(key: Key) {
        key.takeUnless { it == lastKey }?.let {
            lastKey = it
            rendered++
        }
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
