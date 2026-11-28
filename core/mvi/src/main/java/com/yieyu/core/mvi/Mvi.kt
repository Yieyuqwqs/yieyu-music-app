package com.yieyu.core.mvi

/** 单一 UI 状态：不可变 data class，页面所有信息都在这里 */
interface UiState

/** 用户 / 系统意图：页面唯一入口 */
interface MviIntent

/** 一次性副作用（Toast、导航、播放器动作），绝不进 State */
interface MviEffect

/**
 * 纯函数 Reducer：唯一允许修改 State 的地方。
 * 禁止在这里做网络 / IO / 播放器调用。
 */
fun interface Reducer<S : UiState, I : MviIntent> {
    fun reduce(current: S, intent: I): S
}
