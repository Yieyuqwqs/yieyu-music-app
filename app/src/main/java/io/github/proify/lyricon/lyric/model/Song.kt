/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.proify.lyricon.lyric.model

import io.github.proify.lyricon.lyric.model.extensions.deepCopy
import io.github.proify.lyricon.lyric.model.interfaces.DeepCopyable
import io.github.proify.lyricon.lyric.model.interfaces.Normalize
import kotlinx.serialization.Serializable

/** 歌曲信息，歌词数据的顶层容器。数据层次：`Song → [lyrics] → [RichLyricLine]
 * → [LyricWord]`。 */
@Serializable
data class Song(
    var id: String? = null,
    var name: String? = null,
    var artist: String? = null,
    var duration: Long = 0,
    var metadata: LyricMetadata? = null,
    var lyrics: List<RichLyricLine>? = null,
) : DeepCopyable<Song>, Normalize<Song> {

    /** 返回本歌曲的深拷贝。除按值复制基础字段外，会深拷贝 [lyrics] 列表（每行及其逐词数据均重新创建副本），
     * 因此结果与原实例不共享任何可变引用。@return 本歌曲的深拷贝； */
    override fun deepCopy(): Song = copy(lyrics = lyrics?.deepCopy())

    /** 返回规范化后的深拷贝，原对象不受影响。实现为单遍处理：每行只深拷贝一次（[RichLyricLine.
     * normalize] 自身即返回深拷贝），随后就地修正持续时间、剔除非法行并排序，不额外复制整棵对象图。 */
    override fun normalize(): Song = copy(lyrics = normalizedLyrics())

    /** 逐行规范化 → 剔除不可渲染行 → 按开始时间稳定排序。单遍收集可渲染行后原地稳定排序，
     * 不产生额外的中间列表。@return 规范化后的歌词行列表；[lyrics] 为 `null` 时返回 `null`； */
    private fun normalizedLyrics(): List<RichLyricLine>? {
        val source = lyrics ?: return null
        if (source.isEmpty()) return emptyList()

        val result = ArrayList<RichLyricLine>(source.size)
        for (line in source) {
            val normalized = line.normalize()
            if (normalized.isRenderable()) {
                result.add(normalized)
            }
        }
        result.sortBy { it.begin }
        return result
    }

    /** 修正持续时间并判断该行是否可渲染。接收者来自 [RichLyricLine.normalize]，是原始对象的深拷贝，
     * 因此此处的就地修正不会污染调用方数据。@return 是否可渲染； */
    private fun RichLyricLine.isRenderable(): Boolean {
        val resolvedDuration = resolveDuration(begin, end, duration)

        if (!hasValidTiming() || resolvedDuration <= 0 || text.isNullOrBlank()) {
            return false
        }

        duration = resolvedDuration
        return true
    }
}
