package com.yieyu.core.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember

/**
 * 列表滚动位置的统一保留机制：按**语义键**保留 [LazyListState] 实例，
 * 生命周期是整个进程（导航级），不绑组合位置。
 *
 * 为什么不用默认的 rememberLazyListState / rememberSaveable：
 * 它们的保存键是组合树里的位置（composite key）。列表只要被条件分支包住
 * （loading / 空 / 内容三态、子页 if-else、嵌在 LazyColumn 的 item 里），
 * 进详情再返回、切 Tab、子页进出时组合位置就可能对不上，
 * 保存下来的位置找不回来，表现就是「返回回顶部」。
 * 逐页打补丁只会让每个列表各坏各的，所以收敛成这一份：
 * 调用方只给一个稳定的语义键（如 "library"、"playlist:<id>"），
 * 同一个键永远拿回同一个 state 实例，位置自然还在。
 *
 * 约定：
 * - 键必须能区分「不同的列表」：详情页把 id 拼进键，两个歌单互不串位；
 * - 同一时刻不要让两个 Lazy 列表共用一个键（转场淡入淡出的短暂重叠除外，
 *   那时本来就是同一份列表）；
 * - 进程被杀后位置不保留（只保导航级，不落盘）——冷启动回顶部是预期行为。
 *
 * 数据变少时的钳制：传 [itemCount] 后，若保留的下标已经越界
 * （删到只剩几条、搜索结果换了一份更短的），把位置钳到最后一项，
 * 而不是停在空白区。itemCount 为 0（加载中/空）时不钳，
 * 免得数据还没回来就把位置抹掉。
 */
@Composable
fun rememberRetainedLazyListState(key: String, itemCount: Int? = null): LazyListState {
    val state = remember(key) { RetainedListStates.stateFor(key) }
    if (itemCount != null) {
        LaunchedEffect(state, itemCount) {
            if (itemCount > 0 && state.firstVisibleItemIndex >= itemCount) {
                state.scrollToItem(itemCount - 1)
            }
        }
    }
    return state
}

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
