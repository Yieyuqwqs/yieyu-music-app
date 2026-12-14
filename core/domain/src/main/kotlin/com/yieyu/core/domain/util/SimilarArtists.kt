package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform

/** 相似/相关歌手派生：按热门歌曲里的真实合作关系排名。 */
object SimilarArtists {

    /** 一位合作歌手在某首歌里的引用：有平台 id 时带 id（点进更准），没有只靠名字 */
    data class Ref(val id: String?, val name: String)

    /** 从歌曲列表派生相关歌手。[refsOf] 给出每首歌的歌手引用列表（网易云目录数据带 id，搜索降级数据只有展示串，
     * 调用方按「/、&」拆名传入）。 */
    fun derive(
        selfId: String?,
        selfName: String,
        songs: List<Song>,
        source: MusicPlatform,
        limit: Int = 12,
        refsOf: (Song) -> List<Ref>,
    ): List<ArtistSummary> {
        val self = selfName.trim()
        // 键优先 id、没有 id 用小写名字：同一个人两种引用形态尽量合并；
        // 同一首歌里同一个人只记一次（ar 列表偶有重复）
        val counts = songs.flatMap { song ->
            refsOf(song)
                .map { ref -> ref.name.trim() to ref }
                .filter { (name, ref) ->
                    name.isNotEmpty() && !name.equals(self, ignoreCase = true) &&
                        (selfId.isNullOrBlank() || ref.id != selfId)
                }
                .map { (name, ref) ->
                    val key = ref.id?.takeIf { it.isNotBlank() }
                        ?.let { "id:$it" } ?: "name:${name.lowercase()}"
                    key to Ref(ref.id?.takeIf { it.isNotBlank() }, name)
                }
                .distinctBy { it.first }
        }.groupBy { it.first }.values.map { entries ->
            // 后来拿到 id 时补上（先只有名字、后有 id 的合并），名字取首次
            val first = entries.first().second
            val mergedId = entries.firstNotNullOfOrNull { it.second.id }
            first.copy(id = mergedId ?: first.id) to entries.size
        }
        return counts
            .sortedWith(
                compareByDescending<Pair<Ref, Int>> { it.second }
                    .thenBy { it.first.name },
            )
            .take(limit.coerceAtLeast(0))
            .map { (ref, count) ->
                ArtistSummary(
                    id = ref.id,
                    name = ref.name,
                    relation = "合作 $count 首",
                    source = source,
                )
            }
    }

    /** 搜索降级数据的歌手引用：展示串按「/、&」拆（与歌手页过滤同口径） */
    fun refsFromArtistString(song: Song): List<Ref> =
        song.artist.split("/", "、", "&")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { Ref(id = null, name = it) }
}
