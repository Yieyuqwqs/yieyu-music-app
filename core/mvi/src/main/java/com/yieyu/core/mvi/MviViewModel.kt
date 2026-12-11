package com.yieyu.core.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 单向数据流：
 * dispatch(Intent) -> Reducer 同步收敛 State（UI 立刻响应）
 *                  -> process(Intent) 异步副作用，需要再收敛时 dispatch 新 Intent
 *
 * 两个防竞态的钩子（默认不改变旧行为）：
 * - [shouldProcess]：Reducer 拒绝的 Intent（防重入守卫命中）可以不进 [process]，
 *   否则守卫只是改了状态，请求照样发出去。
 * - [onDispatch]：在 dispatch 线程上同步拿到 reduce 前后的状态，
 *   需要「按当时的状态快照启动/取消任务」的子类在这里捕获参数，
 *   而不是等 [process] 的协程跑起来再读 currentState()——那时状态可能已经是下一轮的了。
 *
 * Effect 语义：[MutableSharedFlow] replay=0。没有收集者时发出的 Effect 直接丢弃，
 * 不会像 BUFFERED Channel 那样攒着、切回页面时集中弹一串过期 Toast；
 * 多个收集者是广播（每个都收到），不是分流。缓冲满（收集者太慢）时 [sendEffect]
 * 返回 false，调用方能知道这条丢了，而不是静默消失。
 */
abstract class MviViewModel<S : UiState, I : MviIntent, E : MviEffect>(
    initialState: S,
) : ViewModel() {

    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<S> = _state.asStateFlow()

    private val _effect = MutableSharedFlow<E>(replay = 0, extraBufferCapacity = 64)
    val effect: Flow<E> = _effect.asSharedFlow()

    protected abstract val reducer: Reducer<S, I>

    /** 异步副作用：请求仓库 / 调用播放器，默认空实现 */
    protected open suspend fun process(intent: I) = Unit

    /** Reducer 是否接受了这个 Intent；返回 false 则不调用 [process]。默认全接受。 */
    protected open fun shouldProcess(intent: I, before: S, after: S): Boolean = true

    /** dispatch 同步回调（reduce 之后、[process] 之前），用来捕获当时的状态快照。 */
    protected open fun onDispatch(intent: I, before: S, after: S) = Unit

    fun dispatch(intent: I) {
        var before = _state.value
        var after = before
        _state.update { current ->
            before = current
            reducer.reduce(current, intent).also { after = it }
        }
        onDispatch(intent, before, after)
        if (shouldProcess(intent, before, after)) {
            viewModelScope.launch { process(intent) }
        }
    }

    protected fun currentState(): S = _state.value

    protected fun reduce(block: (S) -> S) {
        _state.update(block)
    }

    /** 返回 false 表示缓冲已满、这条 Effect 被丢弃（收集者太慢）。 */
    protected fun sendEffect(effect: E): Boolean = _effect.tryEmit(effect)

    override fun onCleared() {
        super.onCleared()
    }
}
