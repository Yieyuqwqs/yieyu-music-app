package com.yieyu.music

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 指纹缓存（重复歌曲检测 / 本地识曲共用同一份二进制格式，各用各的文件）：
 * 条数 + 每条 key(UTF) + 帧数 + Int 帧。读时按上限钳制，文件损坏就当空缓存
 * 重新算，不让一份坏缓存把整个功能拖死；写时超上限丢最旧的（插入序）。
 * 内存里留一份，同一进程内只读一次盘。
 */
internal class FingerprintCache(
    private val cacheFile: File,
    private val maxEntries: Int,
    private val maxFrames: Int,
) {
    private var cache: LinkedHashMap<String, IntArray>? = null

    fun load(): LinkedHashMap<String, IntArray> {
        cache?.let { return it }
        val loaded = LinkedHashMap<String, IntArray>()
        runCatching {
            if (cacheFile.isFile) {
                DataInputStream(cacheFile.inputStream().buffered()).use { input ->
                    val count = input.readInt().coerceIn(0, maxEntries)
                    repeat(count) {
                        val key = input.readUTF()
                        val size = input.readInt().coerceIn(0, maxFrames)
                        loaded[key] = IntArray(size) { input.readInt() }
                    }
                }
            }
        }
        cache = loaded
        return loaded
    }

    fun save(fingerprints: LinkedHashMap<String, IntArray>) {
        while (fingerprints.size > maxEntries) {
            fingerprints.remove(fingerprints.keys.first())
        }
        runCatching {
            DataOutputStream(cacheFile.outputStream().buffered()).use { output ->
                output.writeInt(fingerprints.size)
                fingerprints.forEach { (key, fingerprint) ->
                    output.writeUTF(key)
                    output.writeInt(fingerprint.size)
                    fingerprint.forEach { output.writeInt(it) }
                }
            }
        }
    }
}
