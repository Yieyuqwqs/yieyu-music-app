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
import io.github.proify.lyricon.lyric.model.interfaces.IRichLyricLine
import io.github.proify.lyricon.lyric.model.interfaces.Normalize
import kotlinx.serialization.Serializable

/** 富歌词行，一行歌词的完整表示，也是 [Song.lyrics] 的元素类型。 */
@Serializable
data class RichLyricLine(
    override var begin: Long = 0,
    override var end: Long = 0,
    override var duration: Long = 0,
    override var isAlignedRight: Boolean = false,
    override var metadata: LyricMetadata? = null,
    override var text: String? = null,
    override var words: List<LyricWord>? = null,
    override var secondary: String? = null,
    override var secondaryWords: List<LyricWord>? = null,
    override var translation: String? = null,
    override var translationWords: List<LyricWord>? = null,
    override var roma: String? = null
) : IRichLyricLine, DeepCopyable<RichLyricLine>, Normalize<RichLyricLine> {

    init {
        duration = fillZeroDuration(begin, end, duration)
    }

    /** 返回本行的深拷贝。 */
    override fun deepCopy(): RichLyricLine = copy(
        words = words?.deepCopy(),
        secondaryWords = secondaryWords?.deepCopy(),
        translationWords = translationWords?.deepCopy(),
    )

    /** 返回规范化后的深拷贝，原对象不受影响。 */
    override fun normalize(): RichLyricLine {
        val normalizedWords = words?.normalize()
        val normalizedSecondary = secondaryWords?.normalize()
        val normalizedTranslation = translationWords?.normalize()
        return copy(
            words = normalizedWords,
            text = normalizedWords.rebuildTextOrKeep(text),
            secondaryWords = normalizedSecondary,
            secondary = normalizedSecondary.rebuildTextOrKeep(secondary),
            translationWords = normalizedTranslation,
            translation = normalizedTranslation.rebuildTextOrKeep(translation),
        )
    }
}
