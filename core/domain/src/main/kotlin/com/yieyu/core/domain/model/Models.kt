package com.yieyu.core.domain.model

import com.yieyu.core.domain.repository.MusicPlatform

/** 领域模型：纯 Kotlin，不依赖 Android / Retrofit / Media3 */
data class Song(
    /**
     * 平台自己的 id 形态。哔哩是 bvid，多P视频选定分P后带 `#页码`
     * 后缀（P1 不带后缀，与老数据同形），解析层据此选 cid。
     */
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
    /**
     * 这首歌**来自哪个平台**。
     *
     * 必须随歌曲一起走：解析直链要用「歌自己的平台」，不能用全局设置里的当前平台。
     * 否则用户在播放中切一次平台，整个队列会用错平台的 id 去取链（比如拿网易云的数字 id
     * 当成 QQ 的 mid），轻则取不到链，重则播到另一首歌上。
     */
    val source: MusicPlatform = MusicPlatform.NETEASE,
    /**
     * 平台附属接口要的**第二种 id 形态**，与播放/解析用的 [id] 不是一回事：
     * QQ 评论要数字 songid（[id] 是 songmid）、哔哩评论要 aid（[id] 是 bvid）、
     * 酷狗是 album_audio_id（[id] 是 hash）。搜索时平台给了就随歌带走并落盘；
     * 老数据/平台不给时为 null，评论层能换算的换算（QQ），换不了的如实标暂无。
     * 歌曲身份仍是 source+id，这个字段不参与判重。
     */
    val platformAltId: String? = null,
    /**
     * 发行年份（专辑发行年，歌单时光机用）。来源只有真元数据：
     * 网易云专辑 publishTime、本地文件内嵌年份标签；
     * 平台不给/老数据没有时为 null——时光机如实归「年份未知」，
     * 绝不按歌名/歌手猜年份。合法范围见 TimeMachine.YEAR_RANGE。
     */
    val releaseYear: Int? = null,
    /**
     * 平台搜索给的版权/付费标记（如网易云 fee=1 的「VIP」），随歌透传展示，
     * 不参与判重、不决定能不能播（能不能播由解析通道实测）。平台不给为空，
     * 不根据歌名猜标记。
     */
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
    /**
     * 解析服务回报了非空 ekey，说明这条直链**可能**是加密的。
     *
     * 注意是「可能」：部分平台/档位会顺手回一个 ekey，文件其实是明文。
     * 所以这里只作为**提示**交给播放器（先按普通直链试播，真失败时文案里说明原因），
     * 不再像以前那样在解析层直接拒绝播放。
     */
    val encrypted: Boolean = false,
    /** toHttps 升级前的原始 http 地址；https 拉不动且用户允许明文时可回退 */
    val fallbackUrl: String? = null,
    /** 同流备用 CDN 直链（哔哩 dash backupUrl 首条）：主链 403/断流时 DataSource 层自动切，同请求头口径；与明文回退 fallbackUrl 严格区分 */
    val backupUrl: String? = null,
    /**
     * 加密信息（scheme + ekey 值）：网关/脚本回报了形态合法的 ekey
     * 时保留透传，为将来解密器留协议面；本版不做解密，播放口径
     * 不变（[encrypted] 决定兜底排序，先试播）。只内存：不落盘、
     * 不进日志（[EncryptionInfo.toString] 自带脱敏，LogRedactor
     * 另覆盖 ekey 键名）。有 encryption 必有 encrypted=true。
     */
    val encryption: EncryptionInfo? = null,
) {
    init {
        require(encryption == null || encrypted) {
            "有 EncryptionInfo 时 encrypted 必须为 true"
        }
    }
}

/** 直链加密方案：QMC2 是 QQ 加密格式的 ekey 体系；其余平台回报的 ekey 方案未明 */
enum class EncryptionScheme { QMC2, UNSPECIFIED }

/**
 * 一条直链的加密信息。ekey 是密钥材料：只内存透传，绝不落盘、
 * 绝不进日志——[toString] 脱敏，含它的 data class 打印也不会漏。
 *
 * 构造走 [create] 统一校验（长度封顶 + Base64 字符集，无正则）；
 * 直接构造只给已校验过的透传点。
 */
data class EncryptionInfo(
    val scheme: EncryptionScheme,
    val ekey: String,
) {
    override fun toString(): String =
        "EncryptionInfo(scheme=$scheme, ekey=[已脱敏])"

    companion object {
        /** ekey 长度上限：真实形态远小于此，超限必是垃圾/攻击载荷 */
        const val MAX_EKEY_CHARS = 4 * 1024

        /**
         * 统一校验：空串/字符串 "null"（网关没加密时的回报形态）、
         * 超长、非 Base64 字符集一律返回 null。字符集含标准
         * Base64 与 urlsafe 变体（-/_），填充 = 只许出现在尾部
         * 由字符集判定自然覆盖（中段 = 不合形态但无害，解密器
         * 真正消费时再严格判）。
         */
        fun create(scheme: EncryptionScheme, raw: String?): EncryptionInfo? {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty() || value.length > MAX_EKEY_CHARS) return null
            if (value.equals("null", ignoreCase = true)) return null
            val base64 = value.all { ch ->
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '+' || ch == '/' || ch == '-' || ch == '_' || ch == '='
            }
            return if (base64) EncryptionInfo(scheme, value) else null
        }
    }
}

/**
 * 一个字块的时间信息（逐字歌词）。
 *
 * [durationMs] 可能是 0：部分歌词只给起始时间。UI 遇到 0 时就按"这行剩下的时长
 * 平均分给剩余字"来推，而不是让最后一个字瞬间跳完。
 */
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

    /**
     * 把「翻译歌词」按时间对齐合并进来（C 解析器分别解析正文与译文）。
     *
     * 两边的行数是各自独立的，时间戳可能差几十毫秒，所以用容差匹配而不是相等匹配。
     * 匹配不上的行保留原文、译文为 null —— 缺译文比错位好。
     */
    fun withTranslation(translation: Lyric, toleranceMs: Long = 60L): Lyric {
        if (lines.isEmpty() || translation.lines.isEmpty()) return this
        val byTime = translation.lines
        return copy(
            lines = lines.map { line ->
                val hit = byTime.firstOrNull { kotlin.math.abs(it.timeMs - line.timeMs) <= toleranceMs }
                if (hit == null || hit.text == line.text) line else line.copy(translation = hit.text)
            },
        )
    }

    /**
     * 把「音译歌词」按时间对齐合并进来，规则与 [withTranslation] 完全一致：
     * 容差匹配、对不上就留空（缺音译比错位好）。
     */
    fun withRoma(roma: Lyric, toleranceMs: Long = 60L): Lyric {
        if (lines.isEmpty() || roma.lines.isEmpty()) return this
        val byTime = roma.lines
        return copy(
            lines = lines.map { line ->
                val hit = byTime.firstOrNull { kotlin.math.abs(it.timeMs - line.timeMs) <= toleranceMs }
                if (hit == null || hit.text == line.text) line else line.copy(roma = hit.text)
            },
        )
    }

    companion object {
        val EMPTY = Lyric()
    }
}
