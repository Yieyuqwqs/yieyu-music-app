package com.yieyu.music

import kotlinx.coroutines.CancellationException

/**
 * runCatching 的协程版：[CancellationException] 必须重抛，不能当普通失败吞掉，
 * 否则取消后还会回写 state、破坏结构化并发（详情页连点重试旧请求覆盖新状态就是这么来的）。
 */
internal inline fun <T> catching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
