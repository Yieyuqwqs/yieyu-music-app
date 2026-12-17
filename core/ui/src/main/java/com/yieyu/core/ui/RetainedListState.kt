package com.yieyu.core.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember

/** 列表滚动位置的统一保留机制：按语义键保留 [LazyListState] 实例，生命周期是整个进程（导航级），
 * 不绑组合位置。 */
@Composable
fun rememberRetainedLazyListState(key: String, itemCount: Int? = null): LazyListState {
    val state = remember(key) { RetainedListStates.stateFor(key) }
    LaunchedEffect(state, itemCount) {
        retainedClampTarget(state.firstVisibleItemIndex, itemCount)
            ?.let { state.scrollToItem(it) }
    }
    return state
}

/** 保留位置越界时钳到哪一项；null = 不钳制。[itemCount] 为 null 表示列表还没
 * 加载出来（结果在途/未搜），此时拿空列表的长度钳制只会把保留位置打回顶部，
 * 必须等真实条数回来再判；条数为 0 同理没有可钳的目标。位置在界内也不动。 */
internal fun retainedClampTarget(firstVisibleItemIndex: Int, itemCount: Int?): Int? =
    itemCount?.takeIf { it > 0 && firstVisibleItemIndex >= it }?.let { it - 1 }

private object RetainedListStates {

    /** 上限：详情页（专辑/歌手/歌单）会不断产生新键，不设上限就是缓慢泄漏 */
    private const val MAX_RETAINED = 96

    // accessOrder=true：淘汰最久没被打开的列表，而不是最早创建的
    private val states = LinkedHashMap<String, LazyListState>(16, 0.75f, true)

    @Synchronized
    fun stateFor(key: String): LazyListState {
        states[key]?.let { return it }
        val created = LazyListState()
        states[key] = created
        while (states.size > MAX_RETAINED) {
            val eldest = states.keys.firstOrNull() ?: break
            states.remove(eldest)
        }
        return created
    }
}
