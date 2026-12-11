package com.yieyu.core.domain.model

/**
 * 歌单时光机：按发行年份 / 年代给资料库里的歌分组。
 *
 * 年份只认真元数据（[Song.releaseYear]：网易云专辑 publishTime、
 * 本地文件内嵌标签）。没有年份的歌如实进「年份未知」组并标注数量，
 * 不按歌名、歌手活跃年代去猜——猜出来的时光机是假功能。
 * 老收藏/歌单里的歌多半没年份（存的时候还没这个字段），
 * 重新收藏或从专辑页加入后会带上；界面要把这件事说清楚。
 */
object TimeMachine {

    /** 合法年份范围：范围外视为脏数据，按未知处理 */
    val YEAR_RANGE = 1900..2100

    fun validYear(year: Int?): Int? = year?.takeIf { it in YEAR_RANGE }

    /** 年代起点：1994 → 1990（「90 年代」） */
    fun decadeOf(year: Int): Int = year / 10 * 10

    fun decadeLabel(decade: Int): String = when {
        decade < 2000 -> "${decade % 100} 年代"
        else -> "${decade} 年代"
    }

    /** 一组（某个年代或年份未知） */
    data class EraGroup(
        /** 年代起点；null = 年份未知组 */
        val decade: Int?,
        val label: String,
        val songs: List<Song>,
        /** 组内年份跨度（未知组为 null） */
        val yearSpan: IntRange?,
    )

    data class Result(
        /** 年代组（从新到旧），年份未知组恒在最后且可能为空缺席 */
        val groups: List<EraGroup>,
        val knownCount: Int,
        val unknownCount: Int,
        val poolCount: Int,
    )

    /**
     * 按年代分组。组内按年份从新到旧、同年保持资料库原序
     * （稳定排序，不打乱用户自己的顺序感）。
     */
    fun groupByDecade(pool: List<Song>): Result {
        val known = pool.filter { validYear(it.releaseYear) != null }
        val unknown = pool.filter { validYear(it.releaseYear) == null }
        val groups = known
            .groupBy { decadeOf(it.releaseYear!!) }
            .entries.sortedByDescending { it.key }
            .map { (decade, songs) ->
                val sorted = songs.sortedByDescending { it.releaseYear }
                EraGroup(
                    decade = decade,
                    label = decadeLabel(decade),
                    songs = sorted,
                    yearSpan = sorted.minOf { it.releaseYear!! }..sorted.maxOf { it.releaseYear!! },
                )
            }
            .toMutableList()
        if (unknown.isNotEmpty()) {
            groups += EraGroup(
                decade = null,
                label = "年份未知",
                songs = unknown,
                yearSpan = null,
            )
        }
        return Result(
            groups = groups,
            knownCount = known.size,
            unknownCount = unknown.size,
            poolCount = pool.size,
        )
    }

    /** 某一年的歌（时光机细到年时用）；年份不合法返回空 */
    fun songsOfYear(pool: List<Song>, year: Int): List<Song> =
        if (validYear(year) == null) {
            emptyList()
        } else {
            pool.filter { it.releaseYear == year }
        }

    /** 有歌的年份清单（从新到旧）+ 每年首数，界面出年份选择器用 */
    fun yearCounts(pool: List<Song>): List<Pair<Int, Int>> =
        pool.mapNotNull { validYear(it.releaseYear) }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.key }
            .map { it.key to it.value }

    /**
     * 解析本地文件年份标签：标签形态五花八门（"1994"、"1994-05-01"、
     * "1994/05"），只取开头的四位年且在合法范围内，其余如实未知。
     */
    fun parseYearTag(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.length < 4) return null
        val head = text.take(4)
        if (!head.all { it.isDigit() }) return null
        // 第 5 位是数字说明不是年份开头（如 19945），不硬截
        if (text.length > 4 && text[4].isDigit()) return null
        return validYear(head.toIntOrNull())
    }
}
