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

/** 单向数据流：dispatch(Intent) -> Reducer 同步收敛 State（UI 立刻响应）-
 * > process(Intent) 异步副作用，需要再收敛时 dispatch 新 Intent。 */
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
        shouldProcess(intent, before, after).takeIf { it }?.let { _ ->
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
