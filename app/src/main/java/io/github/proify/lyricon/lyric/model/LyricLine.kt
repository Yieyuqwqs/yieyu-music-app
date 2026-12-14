/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.model

import io.github.proify.lyricon.lyric.model.extensions.deepCopy
import io.github.proify.lyricon.lyric.model.extensions.normalize
import io.github.proify.lyricon.lyric.model.extensions.rebuildTextOrKeep
import io.github.proify.lyricon.lyric.model.interfaces.DeepCopyable
import io.github.proify.lyricon.lyric.model.interfaces.ILyricLine
import io.github.proify.lyricon.lyric.model.interfaces.Normalize
import kotlinx.serialization.Serializable

/** 歌词行，带时间轴、渲染属性与逐词数据的一行歌词。时间单位为毫秒 (ms)；
 * 初始化时若 `duration == 0` 且 `end > begin`，会自动以 `end - begin` 兜底。 */
@Serializable
data class LyricLine(
    override var begin: Long = 0,
    override var end: Long = 0,
    override var duration: Long = 0,
    override var isAlignedRight: Boolean = false,
    override var metadata: LyricMetadata? = null,
    override var text: String? = null,
    override var words: List<LyricWord>? = null,
) : ILyricLine, DeepCopyable<LyricLine>, Normalize<LyricLine> {

    init {
        duration = fillZeroDuration(begin, end, duration)
    }

    /** 返回本行的深拷贝。除按值复制基础字段外，会深拷贝 [words] 列表（每个单词元素均重新创建副本），
     * 因此结果与原实例不共享任何可变引用。@return 本行的深拷贝； */
    override fun deepCopy(): LyricLine = copy(
        words = words?.deepCopy()
    )

    /** 返回规范化后的深拷贝，原对象不受影响。 */
    override fun normalize(): LyricLine {
        val normalizedWords = words?.normalize()
        return copy(
            words = normalizedWords,
            text = normalizedWords.rebuildTextOrKeep(text),
        )
    }
}
