package com.yieyu.music

import java.io.ByteArrayOutputStream
import java.io.InputStream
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

/** 限长读文件：超过上限直接报错，不把超大文件整份读进内存（备份导入共用） */
internal fun InputStream.readBytesCapped(maxBytes: Int, tooLargeMessage: String): ByteArray {
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    var total = 0
    while (true) {
        val read = read(chunk)
        if (read < 0) break
        total += read
        if (total > maxBytes) error(tooLargeMessage)
        buffer.write(chunk, 0, read)
    }
    return buffer.toByteArray()
}
