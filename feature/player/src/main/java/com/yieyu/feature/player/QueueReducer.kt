package com.yieyu.feature.player

import com.yieyu.core.mvi.Reducer

internal object QueueReducer : Reducer<QueueUiState, QueueIntent> {

    override fun reduce(current: QueueUiState, intent: QueueIntent): QueueUiState = when (intent) {
        is QueueIntent.PlaybackUpdated -> current.copy(
            queue = intent.playback.queue,
            currentIndex = intent.playback.index,
            isPlaying = intent.playback.isPlaying,
            playWhenReady = intent.playback.playWhenReady,
            isBuffering = intent.playback.isBuffering,
            playMode = intent.playback.playMode,
        )

        is QueueIntent.SongClicked -> current
        // 乐观推进：连点两次要前进两档，不能等播放器回派才更新
        QueueIntent.CyclePlayMode -> current.copy(playMode = current.playMode.next())

        // 以下三项乐观更新本地队列（播放器状态回派会以权威值覆盖，内容一致）：
        // 删除/拖拽不等异步回派，手指跟随才不卡一帧
        is QueueIntent.Remove -> {
            current.gated(intent.index in current.queue.indices) {
                val newQueue = current.queue.toMutableList().apply { removeAt(intent.index) }
                val newIndex = when {
                    newQueue.isEmpty() -> -1
                    intent.index < current.currentIndex -> current.currentIndex - 1
                    intent.index == current.currentIndex ->
                        current.currentIndex.coerceAtMost(newQueue.lastIndex)
                    else -> current.currentIndex
                }
                current.copy(queue = newQueue, currentIndex = newIndex)
            }
        }

        is QueueIntent.Move -> {
            current.gated(
                intent.from in current.queue.indices &&
                    intent.to in current.queue.indices &&
                    intent.from != intent.to,
            ) {
                val newQueue = current.queue.toMutableList()
                    .apply { add(intent.to, removeAt(intent.from)) }
                val newIndex = when {
                    intent.from == current.currentIndex -> intent.to
                    intent.from < current.currentIndex && intent.to >= current.currentIndex ->
                        current.currentIndex - 1
                    intent.from > current.currentIndex && intent.to <= current.currentIndex ->
                        current.currentIndex + 1
                    else -> current.currentIndex
                }
                current.copy(queue = newQueue, currentIndex = newIndex)
            }
        }

        QueueIntent.ClearQueue -> {
            current.queue.getOrNull(current.currentIndex)
                ?.takeIf { current.queue.size > 1 }
                ?.let { current.copy(queue = listOf(it), currentIndex = 0) }
                ?: current
        }
    }

    /** 状态机门控：条件不成立原样返回，成立才走 [block] 的状态迁移 */
    private inline fun QueueUiState.gated(
        valid: Boolean,
        block: (QueueUiState) -> QueueUiState,
    ): QueueUiState = takeIf { valid }?.let(block) ?: this
}
