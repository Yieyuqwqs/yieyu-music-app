package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform

/** 领域模型：纯 Kotlin，不依赖 Android / Retrofit / Media3 */
data class Song(
    /** 平台自己的 id 形态。哔哩是 bvid，多P视频选定分P后带 `#页码`后缀（P1 不带后缀，与老数据同形），
     * 解析层据此选 cid。 */
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    /** 专辑在来源平台的 id；平台不给/老数据没有时为 null，入口降级按专辑名搜 */
    val albumId: String? = null,
    /** 第一位歌手在来源平台的 id；同上，缺失时降级按歌手名搜 */
    val artistId: String? = null,
    val coverUrl: String? = null,
    val durationMs: Long = 0L,
    /** 这首歌来自哪个平台。必须随歌曲一起走：解析直链要用「歌自己的平台」，不能用全局设置里的当前平台。 */
    val source: MusicPlatform = MusicPlatform.NETEASE,
    /** 平台附属接口要的第二种 id 形态，与播放/解析用的 [id] 不是一回事：
     * QQ 评论要数字 songid（[id] 是 songmid）、哔哩评论要 aid（[id] 是 bvid）。 */
    val platformAltId: String? = null,
    /** 发行年份（专辑发行年，歌单时光机用）。来源只有真元数据：网易云专辑 publishTime、本地文件内嵌年份标签；
     * 平台不给/老数据没有时为 null——时光机如实归「年份未知」，绝不按歌名/歌手猜年份。 */
    val releaseYear: Int? = null,
    /** 平台搜索给的版权/付费标记（如网易云 fee=1 的「VIP」），随歌透传展示，不参与判重、
     * 不决定能不能播（能不能播由解析通道实测）。平台不给为空，不根据歌名猜标记。 */
    val tags: List<String> = emptyList(),
)

/** 音质档位：apiValue 会原样作为 quality 参数传给自建 API */
enum class AudioQuality(val apiValue: String, val label: String) {
    STANDARD("standard", "128k"),
    HIGH("exhigh", "320k"),
    FLAC("lossless", "FLAC"),
    FLAC_24BIT("hires", "FLAC 24bit"),
    MASTER("jymaster", "Master"),
}

/** 解析出的播放源：直链 + 该直链需要的请求头（防 403） */
data class PlayUrl(
    val url: String,
    val quality: AudioQuality,
    val sizeBytes: Long? = null,
    val expiresAt: Long? = null,
    val headers: Map<String, String> = emptyMap(),
    /** 解析服务回报了非空 ekey，说明这条直链可能是加密的。注意是「可能」：部分平台/档位会顺手回一个 ekey，
     * 文件其实是明文。 */
    val encrypted: Boolean = false,
    /** toHttps 升级前的原始 http 地址；https 拉不动且用户允许明文时可回退 */
    val fallbackUrl: String? = null,
    /** 同流备用 CDN 直链（哔哩 dash backupUrl 首条）：主链 403/断流时 DataSource 层自动切，同请求头口径；与明文回退 fallbackUrl 严格区分 */
    val backupUrl: String? = null,
    /** 解析服务/脚本原样回报的 ekey（不规范化、不解析结构、不按平台分支）。只在内存管道里透传：不落盘、不进日志；
     * [encrypted] 仍是排序口径，带 ekey 的链只作兜底、不提权。 */
    val ekey: String? = null,
)

/** 一个字块的时间信息（逐字歌词）。[durationMs] 可能是 0：
 * 部分歌词只给起始时间。UI 遇到 0 时就按"这行剩下的时长平均分给剩余字"来推，而不是让最后一个字瞬间跳完。 */
data class LyricWord(
    val text: String,
    val startMs: Long,
    val durationMs: Long = 0L,
) {
    val endMs: Long get() = startMs + durationMs
}

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
    /** 音译（罗马音）；日韩曲的 romalrc，和老港台音的"拼音版"共用这一栏 */
    val roma: String? = null,
    /** 逐字时间轴；为空表示只有行级时间（老数据、或该曲没有逐字歌词） */
    val words: List<LyricWord> = emptyList(),
)

data class Lyric(val lines: List<LyricLine> = emptyList()) {

    fun lineAt(positionMs: Long): LyricLine? = lines.lastOrNull { it.timeMs <= positionMs }

    /** 把「翻译歌词」按时间对齐合并进来（C 解析器分别解析正文与译文）。两边的行数是各自独立的，时间戳可能差几十毫秒，
     * 所以用容差匹配而不是相等匹配。匹配不上的行保留原文、译文为 null —— 缺译文比错位好。 */
    fun withTranslation(translation: Lyric, toleranceMs: Long = 60L): Lyric =
        mergedWith(translation, toleranceMs) { line, text ->
            line.copy(translation = text)
        }

    /** 把「音译歌词」按时间对齐合并进来，规则与 [withTranslation] 完全一致：容差匹配、
     * 对不上就留空（缺音译比错位好）。 */
    fun withRoma(roma: Lyric, toleranceMs: Long = 60L): Lyric =
        mergedWith(roma, toleranceMs) { line, text ->
            line.copy(roma = text)
        }

    /** 翻译/音译共用的容差对齐合并：命中且文本不同才套用，其余保留原文 */
    private fun mergedWith(
        other: Lyric,
        toleranceMs: Long,
        apply: (LyricLine, String) -> LyricLine,
    ): Lyric = copy(
        lines = lines.map { line ->
            other.lines
                .firstOrNull { kotlin.math.abs(it.timeMs - line.timeMs) <= toleranceMs }
                ?.takeIf { it.text != line.text }
                ?.let { apply(line, it.text) } ?: line
        },
    ).takeIf { lines.isNotEmpty() && other.lines.isNotEmpty() } ?: this

    companion object {
        val EMPTY = Lyric()
    }
}
