package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ArtistSummary
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.MusicPlatform

/**
 * 相似/相关歌手派生：按热门歌曲里的**真实合作关系**排名。
 *
 * 为什么不直接调平台的「相似歌手」接口：2026-12-12 实测，网易云
 * similarArtist 只有 weapi 加密通道（公开 GET 形态全部 404/400），
 * QQ/酷狗/酷我/哔哩也没有公开的匿名相似歌手接口。为一个列表引入
 * weapi 加密协议（硬编码密钥 + RSA）风险与收益不成比例。
 *
 * 所以这里用能拿到的真实数据：这位歌手的热门歌曲里，哪些歌手和他
 * 出现在同一首歌里、出现几次。UI 必须把依据写明（relation 字段），
 * 不把合作关系冒充成平台算法推荐的「相似」。
 */
object SimilarArtists {

    /** 一位合作歌手在某首歌里的引用：有平台 id 时带 id（点进更准），没有只靠名字 */
    data class Ref(val id: String?, val name: String)

    /**
     * 从歌曲列表派生相关歌手。
     *
     * [refsOf] 给出每首歌的歌手引用列表（网易云目录数据带 id，
     * 搜索降级数据只有展示串，调用方按「/、&」拆名传入）。
     * 排除本人（id 相同或名字相同都算本人）、去重、按合作次数降序，
     * 次数相同按名字排序保证结果稳定（列表不因接口顺序抖动）。
     */
    fun derive(
        selfId: String?,
        selfName: String,
        songs: List<Song>,
        source: MusicPlatform,
        limit: Int = 12,
        refsOf: (Song) -> List<Ref>,
    ): List<ArtistSummary> {
        val self = selfName.trim()
        // 键优先 id、没有 id 用小写名字：同一个人两种引用形态尽量合并
        val counts = LinkedHashMap<String, Pair<Ref, Int>>()
        for (song in songs) {
            // 同一首歌里同一个人只记一次（ar 列表偶有重复）
            val seenInSong = HashSet<String>()
            for (ref in refsOf(song)) {
                val name = ref.name.trim()
                if (name.isEmpty()) continue
                if (name.equals(self, ignoreCase = true)) continue
                if (!selfId.isNullOrBlank() && ref.id == selfId) continue
                val key = ref.id?.takeIf { it.isNotBlank() }?.let { "id:$it" }
                    ?: "name:${name.lowercase()}"
                if (!seenInSong.add(key)) continue
                val old = counts[key]
                counts[key] = if (old == null) {
                    Ref(ref.id?.takeIf { it.isNotBlank() }, name) to 1
                } else {
                    // 后来拿到 id 时补上（先只有名字、后有 id 的合并）
                    val merged = if (old.first.id.isNullOrBlank() && !ref.id.isNullOrBlank()) {
                        old.first.copy(id = ref.id)
                    } else {
                        old.first
                    }
                    merged to old.second + 1
                }
            }
        }
        return counts.values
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
