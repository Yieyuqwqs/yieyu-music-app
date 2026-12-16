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

/** 跨平台同曲查找：拿歌名+歌手去其他已接入平台搜，再用 [SongMatcher] 严格判定同曲。自动换源（播
 * 放失败兜底）与手动换源（歌曲菜单）共用这一条链，判定标准只有一份，不会一边严一边松。 */
class CrossSourceFinder(
    private val search: suspend (platform: MusicPlatform, keyword: String) -> List<Song>,
) {

    /** 一次查找的结果：候选 + 实际搜过的平台 + 搜索失败的平台（文案要如实） */
    data class Result(
        val candidates: List<CrossSourceCandidate>,
        val searchedPlatforms: List<MusicPlatform>,
        val failedPlatforms: List<MusicPlatform>,
    )

    /** 查找 [target] 在其他平台的同曲候选。平台权重见 [candidateWeight]：酷我最前，
     * QQ 仅候选有时长才提前（登录全量搜索给时长、匿名 smartbox 不给），哔哩垫底。 */
    suspend fun find(target: Song, auto: Boolean = false): Result {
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
        val perPlatformLimit = when (auto) {
            true -> AUTO_PER_PLATFORM_LIMIT
            false -> Int.MAX_VALUE
        }
        val songs = outcomes.flatMap { it.second.orEmpty().take(perPlatformLimit) }
        // 平台权重即候选同档时的优先序：rank 只按置信排，
        // 这里先按权重稳定排一遍，rank 的排序是稳定的
        val ordered = songs.sortedBy { candidateWeight(it) }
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

        /** 自动路径每平台只看搜索结果前几条（手动不截） */
        const val AUTO_PER_PLATFORM_LIMIT = 5

        /** 候选平台权重（越小越优先，同档同时长差时按它排）：酷我字段全且直连稳定最前；
         * QQ 仅候选带时长（登录全量搜索）才提前到完整搜索之前，匿名 smartbox 无时长靠后；其余完整搜索居中，降级搜索靠后。 */
        fun candidateWeight(song: Song): Int = when {
            song.source == MusicPlatform.KUWO -> 0
            song.source == MusicPlatform.QQ && song.durationMs > 0L -> 1
            song.source == MusicPlatform.BILIBILI -> 4
            song.source.searchLevel == PlatformSearchLevel.FULL -> 2
            else -> 3
        }

        /** 换源可达的平台顺序（不含原平台）；未接入搜索的平台不搜、不假装。搜索阶段还不知道 QQ 候选有没有时长，QQ 在此仍按降级排，
         * 候选级提前由 [candidateWeight] 在结果里完成。 */
        fun platformOrder(origin: MusicPlatform): List<MusicPlatform> =
            MusicPlatform.entries
                .filter { it != origin && it.searchable }
                .sortedWith(
                    compareBy<MusicPlatform> {
                        when {
                            it == MusicPlatform.KUWO -> 0
                            it == MusicPlatform.BILIBILI -> 3
                            it.searchLevel == PlatformSearchLevel.FULL -> 1
                            else -> 2
                        }
                    }.thenBy { it.ordinal },
                )

        /** 搜索词：歌名 + 第一位歌手（歌手未知时只搜歌名，匹配层会降级） */
        fun keywordOf(target: Song): String {
            val artist = target.artist
                .split('/', '、', '&', ',', '，')
                .firstOrNull()?.trim().orEmpty()
            // 未知歌手不进搜索词：过滤掉后只剩歌名
            val usableArtist = listOf(artist)
                .filter { it.isNotBlank() && it != "未知歌手" && it != "群星" }
                .firstOrNull().orEmpty()
            return "${target.title.trim()} $usableArtist".trimEnd()
        }
    }
}
