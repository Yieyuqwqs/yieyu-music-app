package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformSearchLevel
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.domain.util.SongMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 跨平台同曲查找：拿歌名+歌手去其他已接入平台搜，再用 [SongMatcher]
 * 严格判定同曲。自动换源（播放失败兜底）与手动换源（歌曲菜单）共用
 * 这一条链，判定标准只有一份，不会一边严一边松。
 *
 * 性能：各平台搜索并行发起、在数据层 IO 调度器上挂起等待（不占主线程、
 * 不阻塞手势）；匹配是纯 CPU，放 [Dispatchers.Default] 算，UI 只收结果。
 * 搜索函数由调用方注入（数据层的 MusicRepository.search），本类只管
 * 平台顺序、关键词与匹配排序，方便单测用假搜索覆盖。
 */
class CrossSourceFinder(
    private val search: suspend (platform: MusicPlatform, keyword: String) -> List<Song>,
) {

    /** 一次查找的结果：候选 + 实际搜过的平台 + 搜索失败的平台（文案要如实） */
    data class Result(
        val candidates: List<CrossSourceCandidate>,
        val searchedPlatforms: List<MusicPlatform>,
        val failedPlatforms: List<MusicPlatform>,
    )

    /**
     * 查找 [target] 在其他平台的同曲候选。
     *
     * 平台顺序：完整搜索的平台优先（字段全、时长可校验），降级搜索
     * （QQ smartbox 无时长）靠后，哔哩是视频标题最容易误判放最后。
     * 各平台并行搜，单个平台失败不拖垮整批（记进 failedPlatforms）。
     */
    suspend fun find(target: Song): Result {
        val platforms = platformOrder(target.source)
        if (platforms.isEmpty() || target.title.isBlank()) {
            return Result(emptyList(), emptyList(), emptyList())
        }
        val keyword = keywordOf(target)
        val outcomes = coroutineScope {
            platforms.map { platform ->
                async {
                    try {
                        platform to search(platform, keyword)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        platform to null
                    }
                }
            }.map { it.await() }
        }
        val failed = outcomes.filter { it.second == null }.map { it.first }
        val songs = outcomes.flatMap { it.second.orEmpty() }
        // 平台顺序即候选同档时的优先序：rank 只按置信排，
        // 这里先按平台序稳定排一遍，rank 的排序是稳定的
        val platformRank = platforms.withIndex().associate { it.value to it.index }
        val ordered = songs.sortedBy { platformRank[it.source] ?: Int.MAX_VALUE }
        // 匹配是纯 CPU（归一化+判定上百条），放 Default 不占主线程帧时间；
        // 候选截到 12 个：手动列表再长没人翻，组合成本也封顶
        val candidates = withContext(Dispatchers.Default) {
            SongMatcher.rank(target, ordered).take(MAX_CANDIDATES)
        }
        return Result(
            candidates = candidates,
            searchedPlatforms = platforms,
            failedPlatforms = failed,
        )
    }

    companion object {
        const val MAX_CANDIDATES = 12

        /** 换源可达的平台顺序（不含原平台）；未接入搜索的平台不搜、不假装 */
        fun platformOrder(origin: MusicPlatform): List<MusicPlatform> =
            MusicPlatform.entries
                .filter { it != origin && it.searchable }
                .sortedWith(
                    compareBy<MusicPlatform> {
                        when {
                            it == MusicPlatform.BILIBILI -> 2
                            it.searchLevel == PlatformSearchLevel.FULL -> 0
                            else -> 1
                        }
                    }.thenBy { it.ordinal },
                )

        /** 搜索词：歌名 + 第一位歌手（歌手未知时只搜歌名，匹配层会降级） */
        fun keywordOf(target: Song): String {
            val artist = target.artist
                .split('/', '、', '&', ',', '，')
                .firstOrNull()?.trim().orEmpty()
            return if (artist.isBlank() || artist == "未知歌手" || artist == "群星") {
                target.title.trim()
            } else {
                "${target.title.trim()} $artist"
            }
        }
    }
}
