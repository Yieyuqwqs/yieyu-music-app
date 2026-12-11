package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.SongPlayStat

/**
 * 首页/发现页问候语：纯函数选文案，本地文案库，零联网、零轮询。
 *
 * 时段边界（本地时间）：深夜 0–5、清晨 5–8、早上 8–11、中午 11–13、
 * 下午 13–17、傍晚 17–19、晚上 19–24。
 *
 * 选文案的种子是「日期 + 时段 + 星期」：同一天同一时段内恒定（不跳变），
 * 跨时段/跨天自然换一句；星期特色文案（周一/周五/周末）与时段文案混排加权，
 * 不是每周同一天都念同一句。文案分温暖与搞怪两类混排，搞怪只占小部分。
 *
 * 个性化只用本地真实统计（[GreetingHabits.derive]）：有数据才提，
 * 没数据就用文案自带的副标题，绝不编造「你最近常听…」。
 *
 * ## 文案库规范（情绪边界，新增/改写文案必须遵守）
 * 语气总则：温柔、幽默、不冒犯。像个熟人，不像客服，也不像段子手。
 * - 不预设用户的感情状态、性别、年龄、职业；不拿用户的情绪开玩笑。
 * - 每条文案按 [LineTone] 分级，选文案时按最近听歌情绪结构性过滤，
 *   不是靠文案自觉：
 *   - 深夜 + 最近常听嗨歌（[GreetingMood.UPLIFTING]）：不出现 TENDER/TEASING
 *     （emo/伤感/想哭/睡不着/想起谁）文案——人家正嗨，别泼冷水，只走搞怪/温暖。
 *   - 最近常听悲伤歌（[GreetingMood.SAD]）：不出现 TEASING 调侃文案
 *     （「别掉小珍珠」「想起谁了」这类），只像默默递纸巾的知己：
 *     陪着、点到为止，不追问、不嘲笑、不强行打气。
 *   - 情绪判不准（UNKNOWN）时不猜：深夜 emo 文案可少量轮换，
 *     但常听文案绝不声称用户心情如何。
 * - 常听文案只陈述真实统计（歌名/次数/歌手），情绪判定保守
 *   （见 [GreetingHabits.derive]），宁可不提，不可编造。
 */
enum class GreetingPeriod {
    LATE_NIGHT, DAWN, MORNING, NOON, AFTERNOON, DUSK, EVENING,
}

/**
 * 饭点细分（与 [GreetingPeriod] 叠加，不冲突）：早饭 6:30–8:30、早饭后 8:30–10:30、
 * 午饭 11:30–13:00、午饭后 13:00–14:30（犯困）、晚饭 17:30–19:30、晚饭后 19:30–21:00（散步）。
 * 饭点文案与时段/星期文案混排加权轮换，不是到点必念饭。
 */
enum class MealMoment {
    NONE, BREAKFAST, AFTER_BREAKFAST, LUNCH, AFTER_LUNCH, DINNER, AFTER_DINNER,
}

/** 问候区要显示的两行；[subtitle] 为 null 时界面留同高空白，高度不抖。 */
data class HomeGreetingText(
    val title: String,
    val subtitle: String?,
    val period: GreetingPeriod,
    val mealMoment: MealMoment = MealMoment.NONE,
)

/** 首页问候设置：开关 + 昵称（空 = 不带昵称）+ 签名入场动画。备份里以可空字段存，见 BackupCodec。 */
data class GreetingPrefs(
    val enabled: Boolean = true,
    val nickname: String = "",
    /** 「夜雨」签名首次入场的手写笔迹动画；关掉直接显示落定签名 */
    val signatureAnimation: Boolean = true,
) {
    fun normalized(): GreetingPrefs = copy(nickname = HomeGreeting.sanitizeNickname(nickname))
}

/**
 * 最近常听的情绪倾向。只分三档：嗨 / 悲伤 / 判不准。
 * 判定保守（标题强关键词 + 播放次数加权 + 占绝对多数才成立），
 * 判不准就是 [UNKNOWN]，文案不猜用户心情。
 */
enum class GreetingMood {
    UNKNOWN, UPLIFTING, SAD,
}

/**
 * 从本地统计派生的轻量习惯。全部是「有才有」：
 * [streakDays] 连续听歌天数（<3 不提）、[recentTopArtist] 近 30 天常听歌手
 * （有效播放 ≥3 次才算）、[listenedRecently] 最近 2 小时内听过（深夜文案用）、
 * [recentTopSongTitle]/[recentTopSongPlays] 近 30 天听得最多的一首（≥3 遍才算）、
 * [recentMood] 近 30 天常听情绪倾向（判不准为 UNKNOWN）。
 */
data class GreetingHabits(
    val streakDays: Int = 0,
    val recentTopArtist: String? = null,
    val listenedRecently: Boolean = false,
    val recentTopSongTitle: String? = null,
    val recentTopSongPlays: Int = 0,
    val recentMood: GreetingMood = GreetingMood.UNKNOWN,
) {
    val isEmpty: Boolean
        get() = streakDays < MIN_STREAK && recentTopArtist == null && !listenedRecently &&
            recentTopSongTitle == null && recentMood == GreetingMood.UNKNOWN

    companion object {
        const val MIN_STREAK = 3
        private const val TOP_ARTIST_MIN_PLAYS = 3
        private const val TOP_SONG_MIN_PLAYS = 3
        private const val MOOD_MIN_CLASSIFIED_PLAYS = 3
        private const val TOP_ARTIST_WINDOW_MS = 30L * 24 * 60 * 60 * 1000
        private const val RECENT_WINDOW_MS = 2L * 60 * 60 * 1000

        /**
         * @param recentDayStarts 本地时区最近若干天的 00:00（今天在前、逐日往前），
         *   由调用方用 Calendar 算（夏令时日不是 24 小时，不能拿固定毫秒推）。
         * @param lastPlayedAtMs 最近一次播放时间（最近播放列表首条），无记录传 0。
         */
        fun derive(
            stats: ListeningStatsSnapshot,
            recentDayStarts: List<Long>,
            lastPlayedAtMs: Long,
            nowMs: Long,
        ): GreetingHabits {
            val listenedDays = stats.days
                .filter { it.playCount > 0 || it.listenedMs > 0L }
                .mapTo(HashSet()) { it.dayStartMs }
            // 今天还没听不算断：从昨天起数；今天听了就从今天起数
            var index = if (recentDayStarts.firstOrNull() in listenedDays) 0 else 1
            var streak = 0
            while (index < recentDayStarts.size && recentDayStarts[index] in listenedDays) {
                streak++
                index++
            }

            val since = nowMs - TOP_ARTIST_WINDOW_MS
            val byArtist = HashMap<String, Pair<Int, Long>>()
            for (stat in stats.songs) {
                if (stat.playCount <= 0 || stat.lastPlayedAt < since) continue
                val names = stat.song.artist.split('/')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != "未知歌手" }
                    .distinct()
                for (name in names) {
                    val old = byArtist[name] ?: (0 to 0L)
                    byArtist[name] = (old.first + stat.playCount) to (old.second + stat.listenedMs)
                }
            }
            val topArtist = byArtist.entries
                .filter { it.value.first >= TOP_ARTIST_MIN_PLAYS }
                .sortedWith(
                    compareByDescending<Map.Entry<String, Pair<Int, Long>>> { it.value.first }
                        .thenByDescending { it.value.second }
                        .thenBy { it.key },
                )
                .firstOrNull()?.key

            val recentSongs = stats.songs.filter { it.playCount > 0 && it.lastPlayedAt >= since }
            val topSong = recentSongs
                .filter { it.playCount >= TOP_SONG_MIN_PLAYS && it.song.title.isNotBlank() }
                .sortedWith(
                    compareByDescending<SongPlayStat> { it.playCount }
                        .thenByDescending { it.listenedMs }
                        .thenBy { it.song.title },
                )
                .firstOrNull()

            return GreetingHabits(
                streakDays = streak,
                recentTopArtist = topArtist,
                listenedRecently = lastPlayedAtMs in (nowMs - RECENT_WINDOW_MS + 1)..nowMs,
                recentTopSongTitle = topSong?.song?.title?.trim(),
                recentTopSongPlays = topSong?.playCount ?: 0,
                recentMood = deriveMood(recentSongs),
            )
        }

        /**
         * 情绪倾向：本地没有音频情绪分析，用歌名/专辑名的强关键词保守判定，
         * 按播放次数加权。成立条件：能判定的播放 ≥3 次且占绝对多数（≥2 倍于另一边），
         * 否则 UNKNOWN。关键词只收指向明确的（「雨」「夜」这种中性词不收），
         * 一首歌两边都命中（如「快乐分手」）视为判不准，不计入。
         */
        private fun deriveMood(
            recentSongs: List<SongPlayStat>,
        ): GreetingMood {
            var sadPlays = 0
            var upliftingPlays = 0
            for (stat in recentSongs) {
                when (classifyMood(stat.song.title, stat.song.album)) {
                    GreetingMood.SAD -> sadPlays += stat.playCount
                    GreetingMood.UPLIFTING -> upliftingPlays += stat.playCount
                    GreetingMood.UNKNOWN -> Unit
                }
            }
            return when {
                sadPlays >= MOOD_MIN_CLASSIFIED_PLAYS && sadPlays >= upliftingPlays * 2 ->
                    GreetingMood.SAD
                upliftingPlays >= MOOD_MIN_CLASSIFIED_PLAYS && upliftingPlays >= sadPlays * 2 ->
                    GreetingMood.UPLIFTING
                else -> GreetingMood.UNKNOWN
            }
        }

        /**
         * 单首歌的情绪分类（与 [deriveMood] 同一套保守关键词）：
         * 两边都命中或都不命中一律 UNKNOWN。推荐选歌的情绪边界也用它，
         * 保证「常听情绪」和「推荐歌曲情绪」是同一把尺子。
         */
        internal fun classifyMood(title: String, album: String?): GreetingMood {
            val text = (title + " " + album.orEmpty()).lowercase()
            val sad = SAD_KEYWORDS.any { it in text }
            val uplifting = UPLIFTING_KEYWORDS.any { it in text }
            return when {
                sad && !uplifting -> GreetingMood.SAD
                uplifting && !sad -> GreetingMood.UPLIFTING
                else -> GreetingMood.UNKNOWN
            }
        }

        private val SAD_KEYWORDS = listOf(
            "伤感", "眼泪", "流泪", "哭", "分手", "失恋", "遗憾", "孤独", "寂寞",
            "心碎", "难过", "悲伤", "emo", "heartbreak", "lonely", "tears", "goodbye my",
        )
        private val UPLIFTING_KEYWORDS = listOf(
            "快乐", "开心", "阳光", "派对", "舞曲", "热血", "燃", "嗨", "奔跑",
            "party", "dance", "happy", "sunshine", "dj", "remix",
        )
    }
}

object HomeGreeting {

    /** 昵称上限（按码点计，emoji 不会被劈成半个）：防问候区溢出，界面单行省略兜底 */
    const val MAX_NICKNAME_LENGTH = 12

    /** 时段/饭点切换时刻（本地时间 时 to 分），界面据此只在边界醒一次，不轮询 */
    val BOUNDARY_TIMES = listOf(
        0 to 0, 5 to 0, 6 to 30, 8 to 0, 8 to 30, 10 to 30, 11 to 0, 11 to 30,
        13 to 0, 14 to 30, 17 to 0, 17 to 30, 19 to 0, 19 to 30, 21 to 0,
    )

    fun periodForHour(hour: Int): GreetingPeriod = when (hour.coerceIn(0, 23)) {
        in 0..4 -> GreetingPeriod.LATE_NIGHT
        in 5..7 -> GreetingPeriod.DAWN
        in 8..10 -> GreetingPeriod.MORNING
        in 11..12 -> GreetingPeriod.NOON
        in 13..16 -> GreetingPeriod.AFTERNOON
        in 17..18 -> GreetingPeriod.DUSK
        else -> GreetingPeriod.EVENING
    }

    fun mealMomentFor(hour: Int, minute: Int): MealMoment {
        val t = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59)
        return when (t) {
            in 6 * 60 + 30 until 8 * 60 + 30 -> MealMoment.BREAKFAST
            in 8 * 60 + 30 until 10 * 60 + 30 -> MealMoment.AFTER_BREAKFAST
            in 11 * 60 + 30 until 13 * 60 -> MealMoment.LUNCH
            in 13 * 60 until 14 * 60 + 30 -> MealMoment.AFTER_LUNCH
            in 17 * 60 + 30 until 19 * 60 + 30 -> MealMoment.DINNER
            in 19 * 60 + 30 until 21 * 60 -> MealMoment.AFTER_DINNER
            else -> MealMoment.NONE
        }
    }

    /** 昵称清洗：去首尾空白、内部空白（含换行）压成一个空格、限长。空串 = 不显示 */
    fun sanitizeNickname(raw: String?): String {
        val collapsed = raw.orEmpty().replace(Regex("\\s+"), " ").trim()
        if (collapsed.isEmpty()) return ""
        val sb = StringBuilder()
        var count = 0
        var i = 0
        while (i < collapsed.length && count < MAX_NICKNAME_LENGTH) {
            val cp = Character.codePointAt(collapsed, i)
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
            count++
        }
        return sb.toString().trim()
    }

    /**
     * 选一句问候。
     *
     * @param weekday 1=周一 … 7=周日
     * @param epochDay 本地日期的纪元天数（种子；同一天恒定，跨天换）
     * @param fallbackTitle 关掉问候时显示的简洁标题（调用方按页面给）
     */
    fun pick(
        enabled: Boolean,
        hour: Int,
        minute: Int = 0,
        weekday: Int,
        epochDay: Long,
        english: Boolean,
        nickname: String = "",
        habits: GreetingHabits = GreetingHabits(),
        fallbackTitle: String,
    ): HomeGreetingText {
        val period = periodForHour(hour)
        val mealMoment = mealMomentFor(hour, minute)
        if (!enabled) return HomeGreetingText(fallbackTitle, null, period, mealMoment)

        val weekdayLines = when (weekday) {
            1 -> MONDAY_LINES
            5 -> FRIDAY_LINES
            6, 7 -> WEEKEND_LINES
            else -> emptyList()
        }
        val mealLines = MEAL_LINES[mealMoment].orEmpty()
        // 五路轮换：时段为底，星期/饭点特色各加权一倍（常出现但不天天念），
        // 常听/情绪文案只占一份（有真实数据才有，不刷屏汇报）。
        val pool = PERIOD_LINES.getValue(period) +
            weekdayLines + weekdayLines + mealLines + mealLines +
            habitLines(habits)
        // 情绪边界（结构性过滤，规则见文件头）：深夜听嗨歌不泼冷水，
        // 常听悲伤歌不调侃。过滤后池子恒非空（时段温暖文案永远在）。
        val candidates = pool.filter { line ->
            when {
                habits.recentMood == GreetingMood.SAD -> line.tone != LineTone.TEASING
                habits.recentMood == GreetingMood.UPLIFTING &&
                    period == GreetingPeriod.LATE_NIGHT ->
                    line.tone != LineTone.TENDER && line.tone != LineTone.TEASING
                else -> true
            }
        }.ifEmpty { pool }
        val salt = period.ordinal * 16 + mealMoment.ordinal
        val line = candidates[seededIndex(epochDay, salt, weekday, candidates.size)]

        val name = sanitizeNickname(nickname)
        val title = when {
            name.isEmpty() -> if (english) line.en else line.zh
            english -> line.enNamed.replace(NAME, name)
            else -> line.zhNamed.replace(NAME, name)
        }

        val habitSubs = buildList {
            if (period == GreetingPeriod.LATE_NIGHT && habits.listenedRecently) {
                add(
                    if (english) "Still listening this late — rest your eyes a bit too."
                    else "这么晚还在听，记得也歇歇眼睛",
                )
            }
            if (habits.streakDays >= GreetingHabits.MIN_STREAK) {
                add(
                    if (english) {
                        "That's ${habits.streakDays} days of music in a row. Nice habit."
                    } else {
                        "已经连续听歌 ${habits.streakDays} 天了，这个习惯不错"
                    },
                )
            }
        }
        val genericSub = if (english) line.enSub else line.zhSub
        // 习惯副标题与自带副标题轮换（自带占两份）：有数据也不是天天汇报
        val subCandidates = habitSubs + genericSub + genericSub
        val subtitle = subCandidates[
            seededIndex(epochDay, salt + 31, weekday, subCandidates.size)
        ]
        return HomeGreetingText(title, subtitle, period, mealMoment)
    }

    /** 确定性种子：同一 (日期, 时段, 星期) 永远同一下标，跨天散开 */
    private fun seededIndex(epochDay: Long, salt: Int, weekday: Int, size: Int): Int {
        var x = epochDay * -7046029254386353131L + salt * -4658895280553007687L + weekday
        // splitmix64 收尾，让相邻日期的下标不挨着
        x = (x xor (x ushr 30)) * -4658895280553007687L
        x = (x xor (x ushr 27)) * -7723592293110705685L
        x = x xor (x ushr 31)
        return Math.floorMod(x, size.toLong()).toInt()
    }

    private const val NAME = "{name}"

    /**
     * 文案语气分级，情绪边界过滤的依据（规则见文件头）：
     * [WARM] 温暖日常；[PLAYFUL] 搞怪但无害（不拿用户开玩笑）；
     * [TEASING] 带点调侃（常听悲伤歌时禁用）；
     * [TENDER] emo/递纸巾类（深夜听嗨歌时禁用）。
     */
    private enum class LineTone { WARM, PLAYFUL, TEASING, TENDER }

    /**
     * 一条文案：中英标题各有带昵称/不带昵称两种语序（昵称位置逐条排，
     * 不是无脑拼接），副标题中英各一。[tone] 语气分级，搞怪类占小部分。
     */
    private data class Line(
        val zh: String,
        val zhNamed: String,
        val en: String,
        val enNamed: String,
        val zhSub: String,
        val enSub: String,
        val tone: LineTone = LineTone.WARM,
    )

    /**
     * 常听/情绪文案路：只用真实统计生成，最多两条进池（情绪一条 +
     * 常听歌/歌手一条），权重一份，不刷屏。语气按情绪走：
     * 悲伤→递纸巾的知己（TENDER，不调侃、不追问）；
     * 嗨→搞怪（PLAYFUL）；判不准→只陈述次数，不猜心情。
     */
    private fun habitLines(habits: GreetingHabits): List<Line> = buildList {
        when (habits.recentMood) {
            GreetingMood.SAD -> add(
                Line("哦，又是 emo 的歌", "哦，又是 emo 的歌，{name}",
                    "More emo songs, huh", "More emo songs, {name}",
                    "看样子最近心情不太好？没事，我陪你慢慢听",
                    "Rough patch? No rush — I'll keep you company.",
                    tone = LineTone.TENDER),
            )
            GreetingMood.UPLIFTING -> add(
                Line("最近歌单很带劲嘛", "最近歌单很带劲嘛，{name}",
                    "Your playlist's been lively", "Your playlist's been lively, {name}",
                    "状态不错，继续保持", "Good energy. Keep it going.",
                    tone = LineTone.PLAYFUL),
            )
            GreetingMood.UNKNOWN -> Unit
        }
        val topTitle = habits.recentTopSongTitle?.takeIf { it.isNotBlank() }
        if (topTitle != null && habits.recentTopSongPlays >= 3) {
            val shown = if (topTitle.length > 16) topTitle.take(16) + "…" else topTitle
            val plays = habits.recentTopSongPlays
            val (zhSub, enSub) = when (habits.recentMood) {
                GreetingMood.SAD ->
                    "已经听了 $plays 遍了，不用解释，我陪你再听一遍" to
                        "$plays plays. No explanation needed — once more, together."
                GreetingMood.UPLIFTING ->
                    "已经听了 $plays 遍了，越听越嗨是吧" to
                        "$plays plays and still going strong."
                GreetingMood.UNKNOWN ->
                    "已经听了 $plays 遍了，是有什么故事吗" to
                        "$plays plays — there's a story there, isn't there?"
            }
            add(
                Line("《$shown》听了好多遍", "《$shown》听了好多遍，{name}",
                    "“$shown”, on repeat", "“$shown” on repeat, {name}",
                    zhSub, enSub,
                    tone = if (habits.recentMood == GreetingMood.SAD) {
                        LineTone.TENDER
                    } else {
                        LineTone.PLAYFUL
                    }),
            )
        } else {
            habits.recentTopArtist?.takeIf { it.isNotBlank() }?.let { artist ->
                add(
                    Line("最近总听 $artist", "最近总听 $artist，{name}",
                        "Lots of $artist lately", "Lots of $artist lately, {name}",
                        "今天也来一首？", "One more today?",
                        tone = LineTone.PLAYFUL),
                )
            }
        }
    }

    private val PERIOD_LINES: Map<GreetingPeriod, List<Line>> = mapOf(
        GreetingPeriod.LATE_NIGHT to listOf(
            Line("还没睡呀", "{name}，还没睡呀", "Still up?", "Still up, {name}?",
                "夜深了，挑首安静的陪你", "It's late — something quiet, maybe."),
            Line("夜里好", "夜里好，{name}", "Hello, night", "Hello, {name}",
                "这个点儿的歌，总是更耐听", "Songs hit different at this hour."),
            Line("睡不着也没关系", "睡不着也没关系，{name}",
                "Can't sleep? That's okay", "Can't sleep, {name}? That's okay",
                "先听一会儿，困意会自己来", "Listen a while. Sleep will find you.",
                tone = LineTone.TENDER),
            Line("就你和音乐醒着", "就你、音乐，还有我醒着，{name}",
                "Just you and the music awake", "Just you, the music, and me awake, {name}",
                "小点声，别吵醒明天", "Keep it soft — don't wake tomorrow."),
            Line("来点夜宵歌单？", "来点夜宵歌单，{name}？",
                "A midnight-snack playlist?", "Midnight-snack playlist, {name}?",
                "不长肉的那种", "Zero calories, promise.", tone = LineTone.PLAYFUL),
            Line("月亮都下班了", "月亮都下班了，{name}",
                "Even the moon clocked out", "Even the moon clocked out, {name}",
                "你还在这儿听歌", "And here you are, still listening.", tone = LineTone.PLAYFUL),
            // 深夜 emo 类（TENDER 递纸巾 / TEASING 调侃）：不预设性别/感情状态，点到为止；
            // 常听悲伤歌时 TEASING 整类被过滤，只剩递纸巾的；深夜听嗨歌时 TENDER 整类被过滤。
            Line("Emo 了？", "Emo 了，{name}？", "Feeling emo?", "Feeling emo, {name}?",
                "没事，歌陪你 emo 一会儿", "It's okay — the music will sit with it a while.",
                tone = LineTone.TENDER),
            Line("半夜想起谁了？", "半夜想起谁了，{name}？",
                "Who's on your mind at this hour?", "Who's on your mind at this hour, {name}?",
                "看来是很重要的人呢", "Must be someone important.", tone = LineTone.TEASING),
            Line("深夜的情绪总是放大一点", "{name}，深夜的情绪总是放大一点",
                "Feelings get louder at night", "Feelings get louder at night, {name}",
                "天亮了会好一点的", "Morning usually softens it.", tone = LineTone.TENDER),
            Line("来一首伤感的？", "来一首伤感的，{name}？",
                "A sad one?", "A sad one, {name}?",
                "别掉小珍珠哦", "No little pearls, okay?", tone = LineTone.TEASING),
            Line("想哭就哭一会儿", "{name}，想哭就哭一会儿",
                "Cry a little if you need to", "Cry a little if you need to, {name}",
                "这首歌不笑话你", "This song won't judge.", tone = LineTone.TENDER),
        ),
        GreetingPeriod.DAWN to listOf(
            Line("起得真早", "{name}，起得真早", "You're up early", "You're up early, {name}",
                "天刚亮，先来首轻的", "Day's just starting — something light first."),
            Line("清晨好", "清晨好，{name}", "Morning, early bird", "Morning, {name}",
                "空气都是新的，歌也挑首新的", "Fresh air, fresh song."),
            Line("新的一天开始啦", "新的一天开始啦，{name}", "A new day, then", "A new day, {name}",
                "不用急，慢慢进入状态", "No rush easing into it."),
            Line("早，今天想听什么", "早，{name}，今天想听什么",
                "Morning — what are we playing?", "Morning, {name} — what are we playing?",
                "第一首歌定调子", "The first song sets the tone."),
            Line("早起的鸟儿有歌听", "早起的鸟儿有歌听，{name}",
                "The early bird gets the song", "The early bird gets the song, {name}",
                "不过话说回来，去吃个早饭呢？", "But first — breakfast?", tone = LineTone.PLAYFUL),
            Line("鸟都还没开嗓", "鸟都还没开嗓，{name}",
                "The birds haven't warmed up yet", "The birds haven't warmed up yet, {name}",
                "你先开个场", "You take the opening set.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "配早餐正好", "Goes well with breakfast.", tone = LineTone.PLAYFUL),
        ),
        GreetingPeriod.MORNING to listOf(
            Line("上午好", "上午好，{name}", "Good morning", "Good morning, {name}",
                "今天想从哪首开始", "Where shall we start today?"),
            Line("来啦", "来啦，{name}", "Hey, you're here", "Hey, {name}, you're here",
                "坐下歇会儿，听首歌", "Sit a bit. One song."),
            Line("上午的时光正好", "{name}，上午的时光正好",
                "Mid-morning suits you", "Mid-morning suits you, {name}",
                "阳光和旋律都刚好", "Sunlight and melody, both just right."),
            Line("今天状态怎么样", "{name}，今天状态怎么样",
                "How's today treating you?", "How's today treating you, {name}?",
                "不管怎样，先放首喜欢的", "Either way, a favourite first."),
            Line("耳朵上班了", "耳朵上班了，{name}", "Ears clocked in", "Ears clocked in, {name}",
                "今天的歌单归它管", "It runs today's playlist.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "提神的那种", "The wake-you-up kind.", tone = LineTone.PLAYFUL),
        ),
        GreetingPeriod.NOON to listOf(
            Line("中午好", "中午好，{name}", "Hey, midday", "Hey, {name}",
                "吃饭了吗，先听首歌", "Eaten yet? A song first."),
            Line("歇一会儿吧", "{name}，歇一会儿吧", "Take a breather", "Take a breather, {name}",
                "上午辛苦了", "Busy morning, huh."),
            Line("午间时光", "午间时光，{name}", "Lunchtime tunes", "Lunchtime tunes, {name}",
                "慢慢吃，慢慢听", "Eat slow, listen slow."),
            Line("中午的太阳有点晃眼", "{name}，中午的太阳有点晃眼",
                "That noon sun is bright", "That noon sun is bright, {name}",
                "躲进一首歌里凉快凉快", "Duck into a song for shade."),
            Line("饭点到了，歌也到了", "饭点到了，{name}，歌也到了",
                "Lunch o'clock, song o'clock", "Lunch o'clock, {name} — song o'clock too",
                "下饭歌单请查收", "Your lunch playlist awaits.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "配午饭，不配也行", "Pairs with lunch. Or not.", tone = LineTone.PLAYFUL),
        ),
        GreetingPeriod.AFTERNOON to listOf(
            Line("下午好", "下午好，{name}", "Good afternoon", "Good afternoon, {name}",
                "下午的歌，适合慢慢听", "Afternoon songs like it slow."),
            Line("有点困的时段", "{name}，有点困的时段",
                "The sleepy stretch", "The sleepy stretch, {name}",
                "来首提神的，还是顺着困？", "Wake-up song, or lean into it?"),
            Line("慵懒的午后", "慵懒的午后，{name}",
                "A lazy afternoon", "A lazy afternoon, {name}",
                "真的不睡一会儿嘛？", "Sure you don't want a nap?", tone = LineTone.PLAYFUL),
            Line("下午的阳光斜过来了", "{name}，下午的阳光斜过来了",
                "The light's slanting now", "The light's slanting now, {name}",
                "这个角度听歌刚好", "Good angle for listening."),
            Line("今天过半啦", "{name}，今天过半啦",
                "Halfway through today", "Halfway through today, {name}",
                "后半程有音乐陪着", "Music for the second half."),
            Line("咖啡还是音乐？", "咖啡还是音乐，{name}？",
                "Coffee or music?", "Coffee or music, {name}?",
                "我投音乐一票", "I vote music.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "下午茶的那种", "The afternoon-tea kind.", tone = LineTone.PLAYFUL),
        ),
        GreetingPeriod.DUSK to listOf(
            Line("傍晚好", "傍晚好，{name}", "Evening", "Evening, {name}",
                "天色慢慢暗下来了", "The sky's dimming down."),
            Line("天快黑了", "{name}，天快黑了", "Nearly dark out", "Nearly dark out, {name}",
                "一天的尾巴，配首歌收尾", "End the day with a song."),
            Line("傍晚的风有点凉", "{name}，傍晚的风有点凉",
                "There's a cool breeze", "There's a cool breeze, {name}",
                "把外套和歌单都备好", "Jacket on, playlist ready."),
            Line("忙完了吗", "{name}，忙完了吗", "Done for the day?", "Done for the day, {name}?",
                "没忙完也先听一首", "Even if not — one song first."),
            Line("晚霞和歌，选哪个？", "晚霞和歌，{name}，选哪个？",
                "Sunset or a song?", "Sunset or a song, {name}?",
                "小孩子才做选择", "Why not both.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "陪你看天黑", "While the sky goes dark.", tone = LineTone.PLAYFUL),
        ),
        GreetingPeriod.EVENING to listOf(
            Line("晚上好", "晚上好，{name}", "Good evening", "Good evening, {name}",
                "今天过得怎么样", "How was your day?"),
            Line("夜幕降下来了", "{name}，夜幕降下来了",
                "Night's settled in", "Night's settled in, {name}",
                "晚上的时间归自己", "The evening is yours."),
            Line("忙了一天啦", "{name}，忙了一天啦", "Long day?", "Long day, {name}?",
                "坐下，听首歌歇歇", "Sit down. One song, no agenda."),
            Line("晚上的歌单时间", "{name}，晚上的歌单时间",
                "Evening playlist time", "Evening playlist time, {name}",
                "想听点什么", "What are you in the mood for?"),
            Line("沙发、零食、音乐", "沙发、零食、音乐，{name}",
                "Sofa, snacks, music", "Sofa, snacks, music, {name}",
                "三件套齐了", "The trio is complete.", tone = LineTone.PLAYFUL),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "夜晚专供", "Tonight's special.", tone = LineTone.PLAYFUL),
        ),
    )

    private val MONDAY_LINES = listOf(
        Line("周一啦，慢慢来", "周一啦，{name}，慢慢来",
            "It's Monday — easy does it", "It's Monday, {name} — easy does it",
            "新一周的第一首歌，挑首喜欢的", "First song of the week: pick a favourite."),
        Line("新的一周", "新的一周，{name}", "A fresh week", "A fresh week, {name}",
            "不用立 flag，先听首歌", "No resolutions. Just a song."),
        Line("周一了，耳朵先醒醒", "周一了，{name}，耳朵先醒醒",
            "Monday. Ears first", "Monday, {name}. Ears first",
            "人可以慢慢开机", "The rest of you can boot up slowly.", tone = LineTone.PLAYFUL),
    )

    private val FRIDAY_LINES = listOf(
        Line("周五啦", "周五啦，{name}", "It's Friday", "It's Friday, {name}",
            "一周快到头了，放首喜欢的", "The week's nearly done — a favourite, please."),
        Line("周五的心情", "{name}，周五的心情",
            "That Friday feeling", "That Friday feeling, {name}",
            "歌单都跟着轻快起来了", "Even the playlist feels lighter."),
        Line("熬到周五了", "熬到周五了，{name}",
            "Made it to Friday", "Made it to Friday, {name}",
            "值得一首庆祝歌", "That earns a celebration song.", tone = LineTone.PLAYFUL),
    )

    private val WEEKEND_LINES = listOf(
        Line("周末好", "周末好，{name}", "Happy weekend", "Happy weekend, {name}",
            "不用赶时间，慢慢听", "No rush. Take your time."),
        Line("今天不赶时间吧", "{name}，今天不赶时间吧",
            "No hurry today, right?", "No hurry today, {name}?",
            "那就从一首长歌开始", "Then start with a long one."),
        Line("周末就该多听几首", "周末就该多听几首，{name}",
            "Weekends deserve extra songs", "Weekends deserve extra songs, {name}",
            "这是规矩", "Those are the rules.", tone = LineTone.PLAYFUL),
    )

    private val MEAL_LINES: Map<MealMoment, List<Line>> = mapOf(
        MealMoment.BREAKFAST to listOf(
            Line("早饭时间", "{name}，早饭时间", "Breakfast time", "Breakfast time, {name}",
                "边吃边听，别噎着", "Eat and listen — no choking.", tone = LineTone.PLAYFUL),
            Line("早饭配首歌", "早饭配首歌，{name}",
                "A song with breakfast", "A song with breakfast, {name}",
                "桌上有什么，旋律都配", "Whatever's on the table, plus a melody."),
            Line("吃早饭了吗", "{name}，吃早饭了吗",
                "Had breakfast yet?", "Had breakfast yet, {name}?",
                "没吃也先听一首垫垫", "No? A song to tide you over.", tone = LineTone.PLAYFUL),
        ),
        MealMoment.AFTER_BREAKFAST to listOf(
            Line("早饭过后，听会儿音乐？", "早饭过后，听会儿音乐？{name}",
                "Breakfast done — some music?", "Breakfast done, {name} — some music?",
                "消化一下，也醒醒神", "Digest, and wake up a little."),
            Line("上午的能量补给", "{name}，上午的能量补给",
                "Morning fuel, topped up", "Morning fuel topped up, {name}",
                "剩下的靠音乐", "Music handles the rest."),
            Line("吃饱了才有力气听歌", "吃饱了才有力气听歌，{name}",
                "Fed and ready for music", "Fed and ready for music, {name}",
                "这话没毛病", "Solid logic.", tone = LineTone.PLAYFUL),
        ),
        MealMoment.LUNCH to listOf(
            Line("午饭时间", "{name}，午饭时间", "Lunchtime", "Lunchtime, {name}",
                "先吃饭，歌陪着", "Food first, music alongside."),
            Line("今天中午吃什么", "{name}，今天中午吃什么",
                "What's for lunch today?", "What's for lunch today, {name}?",
                "纠结的时候先听首歌", "Decide over a song."),
            Line("干饭人，干饭魂", "干饭人，{name}",
                "Lunch mode: on", "Lunch mode on, {name}",
                "歌单也开饭了", "The playlist's eating too.", tone = LineTone.PLAYFUL),
        ),
        MealMoment.AFTER_LUNCH to listOf(
            Line("午饭后有点犯困吧", "{name}，午饭后有点犯困吧",
                "Post-lunch sleepy?", "Post-lunch sleepy, {name}?",
                "来首提神的，或者眯一会儿", "A wake-up song, or a quick nap."),
            Line("午后先缓一缓", "{name}，午后先缓一缓",
                "Ease into the afternoon", "Ease into the afternoon, {name}",
                "不急着冲刺", "No sprinting yet."),
            Line("吃饱了就想躺", "吃饱了就想躺，{name}",
                "Full belly, heavy eyelids", "Full belly, heavy eyelids, {name}",
                "躺着听也行", "Listening lying down counts.", tone = LineTone.PLAYFUL),
        ),
        MealMoment.DINNER to listOf(
            Line("晚饭时间", "{name}，晚饭时间", "Dinnertime", "Dinnertime, {name}",
                "一天的最后一餐，慢慢吃", "Last meal of the day — take it slow."),
            Line("晚饭吃什么想好了吗", "{name}，晚饭吃什么想好了吗",
                "Decided on dinner yet?", "Decided on dinner yet, {name}?",
                "没想好就先听歌", "No? Music while you think."),
            Line("干饭的快乐回来了", "干饭的快乐回来了，{name}",
                "Dinner joy is back", "Dinner joy is back, {name}",
                "配首下饭的", "With a song to go with it.", tone = LineTone.PLAYFUL),
        ),
        MealMoment.AFTER_DINNER to listOf(
            Line("晚饭后散散步", "{name}，晚饭后散散步",
                "An after-dinner stroll", "An after-dinner stroll, {name}",
                "戴上耳机，慢慢走", "Headphones on, easy pace."),
            Line("吃饱了，出去走走", "吃饱了，{name}，出去走走",
                "Full? Out for a walk", "Full, {name}? Out for a walk",
                "晚风和歌都备好了", "Evening breeze and a song, ready."),
            Line("饭后百步走", "饭后百步走，{name}",
                "A hundred steps after dinner", "A hundred steps after dinner, {name}",
                "活到九十九那句就不念了", "You know the rest of that saying.", tone = LineTone.PLAYFUL),
        ),
    )
}
