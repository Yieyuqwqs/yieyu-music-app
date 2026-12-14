/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.proify.lyricon.lyric.model.extensions

import io.github.proify.lyricon.lyric.model.LyricWord
import io.github.proify.lyricon.lyric.model.hasValidTiming
import io.github.proify.lyricon.lyric.model.resolveDuration

/** 规范化歌词单词列表。处理无效的时间戳、修正持续时间、合并碎片单词以及填充空隙，返回新列表，
 * 不修改原列表及原单词（内部先对输入逐词深拷贝，所有修正只作用于副本）。 */
fun List<LyricWord>.normalize(): List<LyricWord> {
    // 0. 只处理副本：本函数承诺不修改调用方传入的单词对象
    val words = mapNotNull { word ->
        if (word.text.isNullOrEmpty()) null else word.deepCopy()
    }.sortedByBeginKeepingSeparators()

    if (words.isEmpty()) {
        return emptyList()
    }

    val result = ArrayList<LyricWord>(words.size)
    val pendingText = StringBuilder()
    var lastEndTime = 0L

    for (word in words) {
        if (!word.hasValidTiming()) {
            // 时间无效的单词先缓存文本，等下一个有效词决定承载位置
            pendingText.append(word.text.orEmpty())
            continue
        }

        if (pendingText.isNotEmpty()) {
            val text = pendingText.toString()
            pendingText.setLength(0)

            if (result.isEmpty()) {
                // 行首无时间词：纯空白直接丢弃，其余并入首词前缀
                if (text.isNotBlank()) {
                    word.text = text + word.text.orEmpty()
                }
            } else {
                val gap = word.begin - lastEndTime
                if (gap > 0) {
                    // 情况 A: 存在时间空隙, 用空隙承载文本(不额外占用相邻词的时间)
                    result.add(
                        LyricWord(
                            begin = lastEndTime,
                            end = word.begin,
                            text = text
                        )
                    )
                } else {
                    // 情况 B: 空间不足, 合并到前一个单词后面 (Suffix)
                    val previous = result.last()
                    previous.text = previous.text.orEmpty() + text
                }
            }
        }

        // duration 无效(<=0)时以 begin/end 为唯一事实来源兜底
        word.duration = resolveDuration(word.begin, word.end, word.duration)
        result.add(word)

        // 更新最后结束时间
        lastEndTime = word.end
    }

    // 整组词都没有有效时间：直接丢弃，不构造占位词
    if (result.isEmpty()) {
        return emptyList()
    }

    // --- 处理列表末尾残留的无效单词 ---
    if (pendingText.isNotEmpty()) {
        // 如果前面有单词,合并到最后一个单词的后缀
        val lastWord = result.last()
        lastWord.text = lastWord.text.orEmpty() + pendingText.toString()
    }

    return result.mergeAsciiFragments()
}

/** 按 `begin` 稳定排序，同时保持无时间词与相邻有效词的相对位置。无时间词（分隔符）以其后第一个有效词的
 * `begin` 作为排序锚点，末尾无时间词排在最后。 */
private fun List<LyricWord>.sortedByBeginKeepingSeparators(): List<LyricWord> {
    if (size < 2) return this

    val keys = LongArray(size)
    var nextValidBegin = Long.MAX_VALUE

    for (index in indices.reversed()) {
        val word = this[index]
        if (word.hasValidTiming()) {
            nextValidBegin = word.begin
            keys[index] = word.begin
        } else {
            keys[index] = nextValidBegin
        }
    }

    var isOrdered = true
    for (index in 1 until size) {
        if (keys[index] < keys[index - 1]) {
            isOrdered = false
            break
        }
    }
    if (isOrdered) return this

    return indices.sortedBy { keys[it] }.map { this[it] }
}

/** 合并没有空白分隔的 ASCII 字母/数字片段。部分歌词源会把英文复合词拆成多个有时间戳的片段，
 * 例如 under + ground。这些片段之间没有独立空格词，因此规范化后应作为同一个词显示。 */
private fun List<LyricWord>.mergeAsciiFragments(): List<LyricWord> {
    if (size < 2) return this

    val result = ArrayList<LyricWord>(size)
    var hasMerged = false

    for (word in this) {
        val previous = result.lastOrNull()

        if (previous != null && previous.canMergeAsciiFragment(word)) {
            previous.text = previous.text.orEmpty() + word.text.orEmpty()
            previous.end = maxOf(previous.end, word.end)
            // 合并后跨度已变，按 begin/end 重新派生 duration，避免累加放大历史误差
            previous.duration = resolveDuration(previous.begin, previous.end, 0L)
            hasMerged = true
        } else {
            result.add(word)
        }
    }

    return if (hasMerged) result else this
}

private fun LyricWord.canMergeAsciiFragment(next: LyricWord): Boolean =
    text.isAsciiWordFragment() && next.text.isAsciiWordFragment() && end == next.begin

private fun String?.isAsciiWordFragment(): Boolean =
    !isNullOrEmpty() && all { it.isLetterOrDigit() && it.code < 128 }
