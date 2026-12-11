package com.yieyu.core.mvi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * MVI 基类契约：dispatch 先同步 reduce 再异步 process、shouldProcess 守卫
 * 能挡住副作用、onDispatch 拿到 reduce 前后快照、Effect 无收集者时丢弃
 * 不攒着过期 Toast、有收集者时广播。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MviViewModelTest {

    private data class State(val count: Int = 0, val rejected: Boolean = false) : UiState

    private sealed interface Intent : MviIntent {
        data object Increment : Intent
        data object Reject : Intent
        data object Emit : Intent
    }

    private sealed interface Effect : MviEffect {
        data object Done : Effect
    }

    private class TestViewModel : MviViewModel<State, Intent, Effect>(State()) {
        val processed = mutableListOf<Intent>()
        val dispatchSnapshots = mutableListOf<Pair<State, State>>()

        override val reducer = Reducer<State, Intent> { current, intent ->
            when (intent) {
                Intent.Increment -> current.copy(count = current.count + 1)
                Intent.Reject -> current.copy(rejected = true)
                Intent.Emit -> current
            }
        }

        override fun shouldProcess(intent: Intent, before: State, after: State): Boolean =
            intent != Intent.Reject

        override fun onDispatch(intent: Intent, before: State, after: State) {
            dispatchSnapshots += before to after
        }

        override suspend fun process(intent: Intent) {
            processed += intent
            if (intent == Intent.Emit) {
                sendEffect(Effect.Done)
                reduce { it.copy(count = it.count + 10) }
            }
        }

        fun emitDirectly(): Boolean = sendEffect(Effect.Done)
        fun stateNow(): State = currentState()
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun dispatch_reducesSynchronouslyThenProcesses() {
        val vm = TestViewModel()
        vm.dispatch(Intent.Increment)
        // reduce 同步收敛：dispatch 返回时状态已更新，UI 立刻响应
        assertEquals(1, vm.state.value.count)
        assertEquals(listOf(Intent.Increment), vm.processed)
        // onDispatch 拿到的是 reduce 前/后快照，不是之后的最新状态
        assertEquals(State(0) to State(1), vm.dispatchSnapshots.single())
    }

    @Test
    fun dispatch_rejectedIntentDoesNotProcess() {
        val vm = TestViewModel()
        vm.dispatch(Intent.Reject)
        assertTrue(vm.state.value.rejected)
        // 守卫拒绝的 Intent 不进 process：防重入不能只是改状态、请求照发
        assertTrue(vm.processed.isEmpty())
    }

    @Test
    fun process_canReduceAndSendEffect() = runTest {
        val vm = TestViewModel()
        val effects = mutableListOf<Effect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        // Effect 是 replay=0 的热流：收集者必须先真正订阅上，否则按设计
        // 直接丢弃（见 effect_withoutCollectorIsDroppedNotReplayed）。
        // backgroundScope.launch 在 Standard 调度器下只是排队，runCurrent
        // 并不保证订阅已建立，故收集协程用 Unconfined 让订阅同步发生。
        runCurrent()
        vm.dispatch(Intent.Emit)
        advanceUntilIdle()
        assertEquals(listOf(Effect.Done), effects)
        assertEquals(10, vm.stateNow().count)
    }

    @Test
    fun effect_withoutCollectorIsDroppedNotReplayed() = runTest {
        val vm = TestViewModel()
        // 没人收集时发出的 Effect 直接丢弃，切回页面不会集中弹过期 Toast
        vm.emitDirectly()
        val effects = mutableListOf<Effect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { effects += it } }
        runCurrent()
        advanceUntilIdle()
        assertTrue(effects.isEmpty())
        // 开始收集之后发的能收到
        vm.emitDirectly()
        advanceUntilIdle()
        assertEquals(listOf(Effect.Done), effects)
    }

    @Test
    fun effect_broadcastsToAllCollectors() = runTest {
        val vm = TestViewModel()
        val first = mutableListOf<Effect>()
        val second = mutableListOf<Effect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { first += it } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effect.collect { second += it } }
        runCurrent()
        vm.emitDirectly()
        advanceUntilIdle()
        assertEquals(listOf(Effect.Done), first)
        assertEquals(listOf(Effect.Done), second)
    }
}
