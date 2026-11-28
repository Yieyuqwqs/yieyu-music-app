package com.yieyu.core.domain.util

import kotlin.coroutines.cancellation.CancellationException

/** inline 后可在 suspend 上下文中直接调用 suspend 函数；CancellationException 必须原样抛出 */
inline fun <T> safeResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}
