package com.yieyu.music

import java.io.ByteArrayOutputStream
import java.io.InputStream
import com.yieyu.core.domain.util.safeResult

/** runCatching 的协程版（实现见 domain 的 [safeResult]）：
 * CancellationException 必须重抛，不能当普通失败吞掉，否则取消后还会回写 state。 */
internal inline fun <T> catching(block: () -> T): Result<T> = safeResult(block)

/** 限长读文件：超过上限直接报错，不把超大文件整份读进内存（备份导入共用） */
internal fun InputStream.readBytesCapped(maxBytes: Int, tooLargeMessage: String): ByteArray {
    val buffer = ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    var total = 0
    generateSequence { read(chunk) }
        .takeWhile { it >= 0 }
        .forEach { read ->
        total += read
        (total > maxBytes).takeIf { it }?.let { _ -> error(tooLargeMessage) }
        buffer.write(chunk, 0, read)
    }
    return buffer.toByteArray()
}
