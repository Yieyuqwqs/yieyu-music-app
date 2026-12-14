/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.lyric.model

import io.github.proify.lyricon.lyric.model.interfaces.DeepCopyable
import io.github.proify.lyricon.lyric.model.interfaces.ILyricWord
import kotlinx.serialization.Serializable

/** 歌词单词，带独立时间轴的最小文本单元。用于逐词卡拉OK（行内单词级时间戳）等场景，
 * 通常作为 [LyricLine.words] 的元素。 */
@Serializable
data class LyricWord(
    override var begin: Long = 0,
    override var end: Long = 0,
    override var duration: Long = 0,
    override var text: String? = null,
    override var metadata: LyricMetadata? = null,
) : ILyricWord, DeepCopyable<LyricWord> {

    init {
        duration = fillZeroDuration(begin, end, duration)
    }

    /** 返回本单词的深拷贝。本类的全部字段均为不可变类型（值类型，以及只读委托的 [LyricMetadata]），
     * 因此 `copy()` 即等价于深拷贝，结果不共享任何可变引用。@return 本单词的深拷贝； */
    override fun deepCopy(): LyricWord = copy()
}
