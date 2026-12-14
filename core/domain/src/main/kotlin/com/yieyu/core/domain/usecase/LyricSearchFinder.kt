package com.yieyu.core.domain.usecase

import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.LyricFragment
import com.yieyu.core.domain.model.LyricSearchHit
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformSearchLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** 歌词搜歌：拿歌词片段去各可搜索平台真实查询，再逐首取歌词校验片段是否真在歌词里。 */
class LyricSearchFinder(
    private val searchByLyric: suspend (platform: MusicPlatform, fragment: String) -> List<Song>,
    private val lyricOf: suspend (song: Song) -> Lyric?,
) {

    data class Result(
        /** 已校验命中（附命中行），按平台优先序轮转合并 */
        val verified: List<LyricSearchHit>,
        /** 搜到了但没法校验（无歌词接口/取词失败）；界面单独标注展示 */
        val unverified: List<LyricSearchHit>,
        val searchedPlatforms: List<MusicPlatform>,
        val failedPlatforms: List<MusicPlatform>,
    )

    suspend fun find(fragment: String): Result {
        val query = fragment.trim()
        if (!LyricFragment.isSearchable(query)) {
            return Result(emptyList(), emptyList(), emptyList(), emptyList())
        }
        val platforms = platformOrder()
        val perPlatform = coroutineScope {
            platforms.map { platform ->
                async {
                    try {
                        platform to searchByLyric(platform, query)
                            .take(MAX_CANDIDATES_PER_PLATFORM)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        platform to null
                    }
                }
            }.map { it.await() }
        }
        val failed = perPlatform.filter { it.second == null }.map { it.first }
        // 逐首取词校验并行做；每平台只校验前 VERIFY_PER_PLATFORM 首，
        // 封顶请求数（歌词接口一首一次请求，不能无限打）
        val verifiedByPlatform = mutableListOf<List<LyricSearchHit>>()
        val unverified = mutableListOf<LyricSearchHit>()
        for ((platform, songs) in perPlatform) {
            if (songs.isNullOrEmpty()) continue
            val checked = coroutineScope {
                songs.take(VERIFY_PER_PLATFORM).map { song ->
                    async {
                        val lyric = try {
                            lyricOf(song)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        val line = lyric?.let {
                            LyricFragment.matchedLine(query, it)
                        }
                        Triple(song, lyric, line)
                    }
                }.map { it.await() }
            }
            val hits = mutableListOf<LyricSearchHit>()
            for ((song, lyric, line) in checked) {
                when {
                    line != null -> hits += LyricSearchHit(song, line)
                    // 有歌词但片段不在里面：不是这首，丢弃
                    lyric != null && lyric.lines.isNotEmpty() -> Unit
                    // 没取到歌词：没法校验，如实进未校验区（每平台封顶防刷屏）
                    else -> if (unverified.count { it.song.source == platform } <
                        MAX_UNVERIFIED_PER_PLATFORM
                    ) {
                        unverified += LyricSearchHit(song, null)
                    }
                }
            }
            if (hits.isNotEmpty()) verifiedByPlatform += hits
        }
        return Result(
            verified = interleave(verifiedByPlatform)
                .distinctBy { it.song.source.name to it.song.id },
            unverified = unverified
                .distinctBy { it.song.source.name to it.song.id },
            searchedPlatforms = platforms,
            failedPlatforms = failed,
        )
    }

    companion object {
        const val MAX_CANDIDATES_PER_PLATFORM = 20
        const val VERIFY_PER_PLATFORM = 8
        const val MAX_UNVERIFIED_PER_PLATFORM = 5

        /** 搜索平台顺序：网易云（真歌词搜索）最前，完整搜索平台其次，降级搜索靠后，哔哩（视频标题、
         * 无歌词）最后。未接入搜索的平台（番茄）不搜、不假装。 */
        fun platformOrder(): List<MusicPlatform> =
            MusicPlatform.entries
                .filter { it.searchable }
                .sortedWith(
                    compareBy<MusicPlatform> {
                        when {
                            it == MusicPlatform.NETEASE -> 0
                            it == MusicPlatform.BILIBILI -> 3
                            it.searchLevel == PlatformSearchLevel.FULL -> 1
                            else -> 2
                        }
                    }.thenBy { it.ordinal },
                )

        /** 各平台结果轮转合并：第 1 名们先、各平台内部顺序不变，不让一家刷满首屏 */
        internal fun interleave(
            groups: List<List<LyricSearchHit>>,
        ): List<LyricSearchHit> {
            val out = mutableListOf<LyricSearchHit>()
            var index = 0
            while (true) {
                var added = false
                for (group in groups) {
                    group.getOrNull(index)?.let {
                        out += it
                        added = true
                    }
                }
                if (!added) break
                index++
            }
            return out
        }
    }
}
