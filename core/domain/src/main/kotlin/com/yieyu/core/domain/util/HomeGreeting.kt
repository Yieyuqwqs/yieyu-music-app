package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.ListeningStatsSnapshot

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

/** 首页问候设置：开关 + 昵称（空 = 不带昵称）。备份里以可空字段存，见 BackupCodec。 */
data class GreetingPrefs(
    val enabled: Boolean = true,
    val nickname: String = "",
) {
    fun normalized(): GreetingPrefs = copy(nickname = HomeGreeting.sanitizeNickname(nickname))
}

/**
 * 从本地统计派生的轻量习惯。全部是「有才有」：
 * [streakDays] 连续听歌天数（<3 不提）、[recentTopArtist] 近 30 天常听歌手
 * （有效播放 ≥3 次才算）、[listenedRecently] 最近 2 小时内听过（深夜文案用）。
 */
data class GreetingHabits(
    val streakDays: Int = 0,
    val recentTopArtist: String? = null,
    val listenedRecently: Boolean = false,
) {
    val isEmpty: Boolean get() = streakDays < MIN_STREAK && recentTopArtist == null && !listenedRecently

    companion object {
        const val MIN_STREAK = 3
        private const val TOP_ARTIST_MIN_PLAYS = 3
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

            return GreetingHabits(
                streakDays = streak,
                recentTopArtist = topArtist,
                listenedRecently = lastPlayedAtMs in (nowMs - RECENT_WINDOW_MS + 1)..nowMs,
            )
        }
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
        // 星期/饭点特色各加权一倍：常出现但不天天念，时段文案始终在池里
        val candidates = PERIOD_LINES.getValue(period) +
            weekdayLines + weekdayLines + mealLines + mealLines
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
            habits.recentTopArtist?.takeIf { it.isNotBlank() }?.let { artist ->
                add(
                    if (english) "You've had $artist on lately. One more?"
                    else "最近常听 $artist，今天也来一首？",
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
     * 一条文案：中英标题各有带昵称/不带昵称两种语序（昵称位置逐条排，
     * 不是无脑拼接），副标题中英各一。[playful] 搞怪类，混排里占小部分。
     */
    private data class Line(
        val zh: String,
        val zhNamed: String,
        val en: String,
        val enNamed: String,
        val zhSub: String,
        val enSub: String,
        val playful: Boolean = false,
    )

    private val PERIOD_LINES: Map<GreetingPeriod, List<Line>> = mapOf(
        GreetingPeriod.LATE_NIGHT to listOf(
            Line("还没睡呀", "{name}，还没睡呀", "Still up?", "Still up, {name}?",
                "夜深了，挑首安静的陪你", "It's late — something quiet, maybe."),
            Line("夜里好", "夜里好，{name}", "Hello, night", "Hello, {name}",
                "这个点儿的歌，总是更耐听", "Songs hit different at this hour."),
            Line("睡不着也没关系", "睡不着也没关系，{name}",
                "Can't sleep? That's okay", "Can't sleep, {name}? That's okay",
                "先听一会儿，困意会自己来", "Listen a while. Sleep will find you."),
            Line("就你和音乐醒着", "就你、音乐，还有我醒着，{name}",
                "Just you and the music awake", "Just you, the music, and me awake, {name}",
                "小点声，别吵醒明天", "Keep it soft — don't wake tomorrow."),
            Line("来点夜宵歌单？", "来点夜宵歌单，{name}？",
                "A midnight-snack playlist?", "Midnight-snack playlist, {name}?",
                "不长肉的那种", "Zero calories, promise.", playful = true),
            Line("月亮都下班了", "月亮都下班了，{name}",
                "Even the moon clocked out", "Even the moon clocked out, {name}",
                "你还在这儿听歌", "And here you are, still listening.", playful = true),
            // 深夜 emo 类：温柔带点调侃，不预设性别/感情状态，点到为止
            Line("Emo 了？", "Emo 了，{name}？", "Feeling emo?", "Feeling emo, {name}?",
                "没事，歌陪你 emo 一会儿", "It's okay — the music will sit with it a while."),
            Line("半夜想起谁了？", "半夜想起谁了，{name}？",
                "Who's on your mind at this hour?", "Who's on your mind at this hour, {name}?",
                "看来是很重要的人呢", "Must be someone important.", playful = true),
            Line("深夜的情绪总是放大一点", "{name}，深夜的情绪总是放大一点",
                "Feelings get louder at night", "Feelings get louder at night, {name}",
                "天亮了会好一点的", "Morning usually softens it."),
            Line("来一首伤感的？", "来一首伤感的，{name}？",
                "A sad one?", "A sad one, {name}?",
                "别掉小珍珠哦", "No little pearls, okay?", playful = true),
            Line("想哭就哭一会儿", "{name}，想哭就哭一会儿",
                "Cry a little if you need to", "Cry a little if you need to, {name}",
                "这首歌不笑话你", "This song won't judge.", playful = true),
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
                "不过话说回来，去吃个早饭呢？", "But first — breakfast?", playful = true),
            Line("鸟都还没开嗓", "鸟都还没开嗓，{name}",
                "The birds haven't warmed up yet", "The birds haven't warmed up yet, {name}",
                "你先开个场", "You take the opening set.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "配早餐正好", "Goes well with breakfast.", playful = true),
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
                "今天的歌单归它管", "It runs today's playlist.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "提神的那种", "The wake-you-up kind.", playful = true),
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
                "下饭歌单请查收", "Your lunch playlist awaits.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "配午饭，不配也行", "Pairs with lunch. Or not.", playful = true),
        ),
        GreetingPeriod.AFTERNOON to listOf(
            Line("下午好", "下午好，{name}", "Good afternoon", "Good afternoon, {name}",
                "下午的歌，适合慢慢听", "Afternoon songs like it slow."),
            Line("有点困的时段", "{name}，有点困的时段",
                "The sleepy stretch", "The sleepy stretch, {name}",
                "来首提神的，还是顺着困？", "Wake-up song, or lean into it?"),
            Line("慵懒的午后", "慵懒的午后，{name}",
                "A lazy afternoon", "A lazy afternoon, {name}",
                "真的不睡一会儿嘛？", "Sure you don't want a nap?", playful = true),
            Line("下午的阳光斜过来了", "{name}，下午的阳光斜过来了",
                "The light's slanting now", "The light's slanting now, {name}",
                "这个角度听歌刚好", "Good angle for listening."),
            Line("今天过半啦", "{name}，今天过半啦",
                "Halfway through today", "Halfway through today, {name}",
                "后半程有音乐陪着", "Music for the second half."),
            Line("咖啡还是音乐？", "咖啡还是音乐，{name}？",
                "Coffee or music?", "Coffee or music, {name}?",
                "我投音乐一票", "I vote music.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "下午茶的那种", "The afternoon-tea kind.", playful = true),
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
                "小孩子才做选择", "Why not both.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "陪你看天黑", "While the sky goes dark.", playful = true),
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
                "三件套齐了", "The trio is complete.", playful = true),
            Line("来点音乐？", "来点音乐？{name}", "Some music?", "Some music, {name}?",
                "夜晚专供", "Tonight's special.", playful = true),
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
            "人可以慢慢开机", "The rest of you can boot up slowly.", playful = true),
    )

    private val FRIDAY_LINES = listOf(
        Line("周五啦", "周五啦，{name}", "It's Friday", "It's Friday, {name}",
            "一周快到头了，放首喜欢的", "The week's nearly done — a favourite, please."),
        Line("周五的心情", "{name}，周五的心情",
            "That Friday feeling", "That Friday feeling, {name}",
            "歌单都跟着轻快起来了", "Even the playlist feels lighter."),
        Line("熬到周五了", "熬到周五了，{name}",
            "Made it to Friday", "Made it to Friday, {name}",
            "值得一首庆祝歌", "That earns a celebration song.", playful = true),
    )

    private val WEEKEND_LINES = listOf(
        Line("周末好", "周末好，{name}", "Happy weekend", "Happy weekend, {name}",
            "不用赶时间，慢慢听", "No rush. Take your time."),
        Line("今天不赶时间吧", "{name}，今天不赶时间吧",
            "No hurry today, right?", "No hurry today, {name}?",
            "那就从一首长歌开始", "Then start with a long one."),
        Line("周末就该多听几首", "周末就该多听几首，{name}",
            "Weekends deserve extra songs", "Weekends deserve extra songs, {name}",
            "这是规矩", "Those are the rules.", playful = true),
    )

    private val MEAL_LINES: Map<MealMoment, List<Line>> = mapOf(
        MealMoment.BREAKFAST to listOf(
            Line("早饭时间", "{name}，早饭时间", "Breakfast time", "Breakfast time, {name}",
                "边吃边听，别噎着", "Eat and listen — no choking.", playful = true),
            Line("早饭配首歌", "早饭配首歌，{name}",
                "A song with breakfast", "A song with breakfast, {name}",
                "桌上有什么，旋律都配", "Whatever's on the table, plus a melody."),
            Line("吃早饭了吗", "{name}，吃早饭了吗",
                "Had breakfast yet?", "Had breakfast yet, {name}?",
                "没吃也先听一首垫垫", "No? A song to tide you over.", playful = true),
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
                "这话没毛病", "Solid logic.", playful = true),
        ),
        MealMoment.LUNCH to listOf(
            Line("午饭时间", "{name}，午饭时间", "Lunchtime", "Lunchtime, {name}",
                "先吃饭，歌陪着", "Food first, music alongside."),
            Line("今天中午吃什么", "{name}，今天中午吃什么",
                "What's for lunch today?", "What's for lunch today, {name}?",
                "纠结的时候先听首歌", "Decide over a song."),
            Line("干饭人，干饭魂", "干饭人，{name}",
                "Lunch mode: on", "Lunch mode on, {name}",
                "歌单也开饭了", "The playlist's eating too.", playful = true),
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
                "躺着听也行", "Listening lying down counts.", playful = true),
        ),
        MealMoment.DINNER to listOf(
            Line("晚饭时间", "{name}，晚饭时间", "Dinnertime", "Dinnertime, {name}",
                "一天的最后一餐，慢慢吃", "Last meal of the day — take it slow."),
            Line("晚饭吃什么想好了吗", "{name}，晚饭吃什么想好了吗",
                "Decided on dinner yet?", "Decided on dinner yet, {name}?",
                "没想好就先听歌", "No? Music while you think."),
            Line("干饭的快乐回来了", "干饭的快乐回来了，{name}",
                "Dinner joy is back", "Dinner joy is back, {name}",
                "配首下饭的", "With a song to go with it.", playful = true),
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
                "活到九十九那句就不念了", "You know the rest of that saying.", playful = true),
        ),
    )
}
