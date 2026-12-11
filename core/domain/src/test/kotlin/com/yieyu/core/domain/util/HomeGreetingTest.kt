package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.DayPlayStat
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPlayStat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeGreetingTest {

    private fun pick(
        hour: Int = 20,
        minute: Int = 0,
        weekday: Int = 3,
        epochDay: Long = 20_000L,
        english: Boolean = false,
        nickname: String = "",
        habits: GreetingHabits = GreetingHabits(),
        enabled: Boolean = true,
    ) = HomeGreeting.pick(
        enabled = enabled,
        hour = hour,
        minute = minute,
        weekday = weekday,
        epochDay = epochDay,
        english = english,
        nickname = nickname,
        habits = habits,
        fallbackTitle = if (english) "Yieyu Music" else "夜雨音乐",
    )

    // ---------- 时段边界 ----------

    @Test
    fun period_boundaries() {
        val cases = mapOf(
            0 to GreetingPeriod.LATE_NIGHT, 4 to GreetingPeriod.LATE_NIGHT,
            5 to GreetingPeriod.DAWN, 7 to GreetingPeriod.DAWN,
            8 to GreetingPeriod.MORNING, 10 to GreetingPeriod.MORNING,
            11 to GreetingPeriod.NOON, 12 to GreetingPeriod.NOON,
            13 to GreetingPeriod.AFTERNOON, 16 to GreetingPeriod.AFTERNOON,
            17 to GreetingPeriod.DUSK, 18 to GreetingPeriod.DUSK,
            19 to GreetingPeriod.EVENING, 23 to GreetingPeriod.EVENING,
        )
        for ((hour, period) in cases) {
            assertEquals("hour=$hour", period, HomeGreeting.periodForHour(hour))
            assertEquals(period, pick(hour = hour).period)
        }
    }

    @Test
    fun mealMoment_boundaries() {
        fun at(hour: Int, minute: Int) = HomeGreeting.mealMomentFor(hour, minute)
        assertEquals(MealMoment.NONE, at(6, 29))
        assertEquals(MealMoment.BREAKFAST, at(6, 30))
        assertEquals(MealMoment.BREAKFAST, at(8, 29))
        assertEquals(MealMoment.AFTER_BREAKFAST, at(8, 30))
        assertEquals(MealMoment.AFTER_BREAKFAST, at(10, 29))
        assertEquals(MealMoment.NONE, at(10, 30))
        assertEquals(MealMoment.NONE, at(11, 29))
        assertEquals(MealMoment.LUNCH, at(11, 30))
        assertEquals(MealMoment.LUNCH, at(12, 59))
        assertEquals(MealMoment.AFTER_LUNCH, at(13, 0))
        assertEquals(MealMoment.AFTER_LUNCH, at(14, 29))
        assertEquals(MealMoment.NONE, at(14, 30))
        assertEquals(MealMoment.NONE, at(17, 29))
        assertEquals(MealMoment.DINNER, at(17, 30))
        assertEquals(MealMoment.DINNER, at(19, 29))
        assertEquals(MealMoment.AFTER_DINNER, at(19, 30))
        assertEquals(MealMoment.AFTER_DINNER, at(20, 59))
        assertEquals(MealMoment.NONE, at(21, 0))
        assertEquals(MealMoment.NONE, at(2, 0))
    }

    @Test
    fun mealLines_appearAcrossDays() {
        // 饭点文案加权混排：扫 60 天，早饭后时段应出现饭点句、也应出现时段句
        val titles = (0L until 60L).map {
            pick(hour = 9, minute = 0, weekday = 3, epochDay = 20_000L + it).title
        }.toSet()
        assertTrue(titles.any { it.contains("早饭") })
        assertTrue(titles.any { !it.contains("早饭") })
        val afterDinner = (0L until 60L).map {
            pick(hour = 20, minute = 0, weekday = 3, epochDay = 20_000L + it).title
        }.toSet()
        assertTrue(afterDinner.any { it.contains("散步") || it.contains("饭后") || it.contains("走走") })
    }

    @Test
    fun lateNight_emoLinesRotateIn() {
        val titles = (0L until 60L).map {
            pick(hour = 2, minute = 0, weekday = 3, epochDay = 20_000L + it, nickname = "夜雨").title
        }.toSet()
        assertTrue(titles.any { it.contains("Emo") && it.contains("夜雨") })
        assertTrue(titles.any { it.contains("想起谁") })
        // emo 类只在深夜出现
        val dayTitles = (0L until 60L).map {
            pick(hour = 15, minute = 0, weekday = 3, epochDay = 20_000L + it).title
        }
        assertTrue(dayTitles.none { it.contains("Emo") || it.contains("想哭") })
    }

    // ---------- 种子稳定性 / 轮换 ----------

    @Test
    fun seed_sameDaySamePeriodIsStable() {
        val a = pick(hour = 9, minute = 5, weekday = 1, epochDay = 20_123L, nickname = "夜雨")
        repeat(20) {
            assertEquals(a, pick(hour = 9, minute = 55, weekday = 1, epochDay = 20_123L, nickname = "夜雨"))
        }
    }

    @Test
    fun seed_rotatesAcrossDays() {
        // 同星期（隔 7 天）扫 12 周，标题不止一句（不单调）
        val titles = (0L until 12L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it * 7).title
        }.toSet()
        assertTrue("titles=$titles", titles.size >= 3)
    }

    @Test
    fun weekday_specialLinesAppear() {
        fun titles(weekday: Int, hour: Int = 20, minute: Int = 30) =
            (0L until 80L).map {
                pick(hour = hour, minute = minute, weekday = weekday, epochDay = 20_000L + it * 7).title
            }.toSet()
        assertTrue(titles(1).any { it.contains("周一") || it.contains("新的一周") })
        assertTrue(titles(5).any { it.contains("周五") })
        assertTrue(titles(6).any { it.contains("周末") || it.contains("不赶时间") })
        assertTrue(titles(7).any { it.contains("周末") || it.contains("不赶时间") })
        // 周三没有星期特色句
        assertTrue(titles(3).none { it.contains("周一") || it.contains("周五") || it.contains("周末") })
    }

    // ---------- 开关 / 昵称 / 双语 ----------

    @Test
    fun disabled_showsFallbackWithoutSubtitle() {
        val off = pick(enabled = false, nickname = "夜雨")
        assertEquals("夜雨音乐", off.title)
        assertNull(off.subtitle)
        assertEquals("Yieyu Music", pick(enabled = false, english = true).title)
    }

    @Test
    fun nickname_joinedNaturallyAndBlankHidden() {
        // 带昵称时多数文案应带上名字，且不残留占位符；留空不带
        val named = (0L until 40L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it, nickname = "夜雨").title
        }
        assertTrue(named.count { it.contains("夜雨") } >= named.size / 2)
        assertTrue(named.none { it.contains("{name}") })
        val blank = (0L until 40L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it, nickname = "  ").title
        }
        assertTrue(blank.none { it.contains("{name}") || it.endsWith("，") })
        val namedEn = (0L until 40L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it,
                english = true, nickname = "Alex").title
        }
        assertTrue(namedEn.count { it.contains("Alex") } >= namedEn.size / 2)
        assertTrue(namedEn.none { it.contains("{name}") })
    }

    @Test
    fun sanitizeNickname_trimsCollapsesAndLimits() {
        assertEquals("", HomeGreeting.sanitizeNickname(null))
        assertEquals("", HomeGreeting.sanitizeNickname("  \n "))
        assertEquals("夜 雨", HomeGreeting.sanitizeNickname("  夜\n  雨  "))
        val long = HomeGreeting.sanitizeNickname("一二三四五六七八九十甲乙丙丁")
        assertEquals(HomeGreeting.MAX_NICKNAME_LENGTH, long.length)
        // emoji 按码点限长，不劈代理对
        val emoji = HomeGreeting.sanitizeNickname("🎵".repeat(20))
        assertEquals(HomeGreeting.MAX_NICKNAME_LENGTH, emoji.codePointCount(0, emoji.length))
    }

    @Test
    fun english_isEnglish() {
        val titles = (0L until 30L).map {
            pick(hour = 9, minute = 0, weekday = 3, epochDay = 20_000L + it, english = true).title
        }
        assertTrue(titles.all { title -> title.none { it in '一'..'鿿' } })
    }

    // ---------- 习惯个性化：有数据才提 ----------

    @Test
    fun habits_noDataNoFabrication() {
        val subtitles = (0L until 30L).map {
            pick(hour = 2, minute = 0, weekday = 3, epochDay = 20_000L + it).subtitle.orEmpty()
        }
        assertTrue(subtitles.none { it.contains("连续听歌") || it.contains("常听") || it.contains("还在听") })
    }

    @Test
    fun habits_mentionedWhenPresent() {
        val habits = GreetingHabits(streakDays = 6, recentTopArtist = "周杰伦", listenedRecently = true)
        val subs = (0L until 60L).map {
            pick(hour = 2, minute = 0, weekday = 3, epochDay = 20_000L + it, habits = habits)
                .subtitle.orEmpty()
        }
        assertTrue(subs.any { it.contains("连续听歌 6 天") })
        assertTrue(subs.any { it.contains("这么晚还在听") })
        // 常听歌手走标题路（五路轮换之一），不再占副标题
        val titles = (0L until 120L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it, habits = habits).title
        }
        assertTrue(titles.any { it.contains("周杰伦") })
        // 白天不念「这么晚还在听」
        val daySubs = (0L until 60L).map {
            pick(hour = 15, minute = 0, weekday = 3, epochDay = 20_000L + it, habits = habits)
                .subtitle.orEmpty()
        }
        assertTrue(daySubs.none { it.contains("这么晚") })
        // 连续 2 天不值得汇报
        val shortStreak = (0L until 60L).map {
            pick(hour = 15, minute = 0, weekday = 3, epochDay = 20_000L + it,
                habits = GreetingHabits(streakDays = 2)).subtitle.orEmpty()
        }
        assertTrue(shortStreak.none { it.contains("连续听歌") })
    }

    @Test
    fun derive_streakTopArtistAndRecent() {
        val dayMs = 86_400_000L
        val todayStart = 20_000L * dayMs
        val recentDayStarts = (0L until 10L).map { todayStart - it * dayMs }
        val now = todayStart + 20 * 3_600_000L
        fun song(id: String, artist: String) = Song(id = id, title = "歌$id", artist = artist)

        val stats = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("1", "周杰伦"), playCount = 5, listenedMs = 900_000, lastPlayedAt = now - dayMs),
                SongPlayStat(song("2", "林俊杰"), playCount = 2, listenedMs = 300_000, lastPlayedAt = now - dayMs),
                // 40 天前的老数据不算「最近常听」
                SongPlayStat(song("3", "陈奕迅"), playCount = 99, listenedMs = 9_000_000,
                    lastPlayedAt = now - 40 * dayMs),
            ),
            days = listOf(0L, 1L, 2L, 4L).map {
                DayPlayStat(dayStartMs = todayStart - it * dayMs, listenedMs = 60_000, playCount = 1)
            },
        )
        val habits = GreetingHabits.derive(stats, recentDayStarts, now - 3_600_000L, now)
        assertEquals(3, habits.streakDays) // 今天+昨天+前天，第 4 天断
        assertEquals("周杰伦", habits.recentTopArtist)
        assertTrue(habits.listenedRecently)

        // 今天还没听：连续天数从昨天起数，不算断
        val yesterdayStats = stats.copy(
            days = listOf(1L, 2L, 3L).map {
                DayPlayStat(dayStartMs = todayStart - it * dayMs, listenedMs = 60_000, playCount = 1)
            },
        )
        assertEquals(
            3,
            GreetingHabits.derive(yesterdayStats, recentDayStarts, 0L, now).streakDays,
        )

        // 空数据：什么都不提
        val empty = GreetingHabits.derive(ListeningStatsSnapshot(), recentDayStarts, 0L, now)
        assertTrue(empty.isEmpty)
        assertNull(empty.recentTopArtist)
        assertFalse(empty.listenedRecently)

        // 只听过 1 次的歌手不算常听；3 小时前听过不算「还在听」
        val thin = ListeningStatsSnapshot(
            songs = listOf(
                SongPlayStat(song("9", "某歌手"), playCount = 1, lastPlayedAt = now - 1_000),
            ),
        )
        val thinHabits = GreetingHabits.derive(thin, recentDayStarts, now - 3 * 3_600_000L, now)
        assertNull(thinHabits.recentTopArtist)
        assertFalse(thinHabits.listenedRecently)
    }

    // ---------- 情绪边界（文案库规范） ----------

    @Test
    fun emotionBoundary_lateNightUpliftingNoGloomyLines() {
        // 熬夜听嗨歌：扫 120 天，深夜不出现 emo/伤感/想哭/睡不着等丧文案
        val habits = GreetingHabits(recentMood = GreetingMood.UPLIFTING, listenedRecently = true)
        val texts = (0L until 120L).map {
            val g = pick(hour = 2, minute = 0, weekday = 3, epochDay = 20_000L + it,
                nickname = "夜雨", habits = habits)
            g.title + " " + g.subtitle.orEmpty()
        }
        val gloomy = listOf("Emo", "emo 的歌", "伤感", "想哭", "睡不着", "情绪总是放大", "小珍珠", "想起谁")
        assertTrue(texts.none { text -> gloomy.any { it in text } })
        // 嗨歌常听文案会出现（搞怪路），且带昵称
        assertTrue(texts.any { it.contains("歌单很带劲") && it.contains("夜雨") })
    }

    @Test
    fun emotionBoundary_sadListeningNoTeasingLines() {
        // 常听悲伤歌：任何时段都不调侃（小珍珠/想起谁），深夜只递纸巾
        val habits = GreetingHabits(
            recentMood = GreetingMood.SAD,
            recentTopSongTitle = "分手快乐",
            recentTopSongPlays = 12,
        )
        for (hour in listOf(2, 9, 15, 20)) {
            val texts = (0L until 120L).map {
                val g = pick(hour = hour, minute = 0, weekday = 3, epochDay = 20_000L + it,
                    nickname = "夜雨", habits = habits)
                g.title + " " + g.subtitle.orEmpty()
            }
            assertTrue("hour=$hour", texts.none { it.contains("小珍珠") || it.contains("想起谁") })
        }
        val late = (0L until 120L).map {
            val g = pick(hour = 2, minute = 0, weekday = 3, epochDay = 20_000L + it,
                nickname = "夜雨", habits = habits)
            g.title + " " + g.subtitle.orEmpty()
        }
        // 递纸巾路：emo 常听文案 + 温柔副标题会出现，不追问不嘲笑
        assertTrue(late.any { it.contains("又是 emo 的歌") && it.contains("陪你") })
        assertTrue(late.any { it.contains("不用解释") })
    }

    @Test
    fun habitLines_topSongWithRealCountAndNickname() {
        val habits = GreetingHabits(recentTopSongTitle = "晴天", recentTopSongPlays = 20)
        val texts = (0L until 120L).map {
            val g = pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it,
                nickname = "夜雨", habits = habits)
            g.title + " " + g.subtitle.orEmpty()
        }
        assertTrue(texts.any { it.contains("《晴天》") && it.contains("20 遍") && it.contains("夜雨") })
        assertTrue(texts.none { it.contains("{name}") })
        // 情绪判不准时只问故事，不声称心情不好
        assertTrue(texts.none { it.contains("心情不太好") })
        // 无数据：常听/情绪文案一条都不编造
        val empty = (0L until 120L).map {
            pick(hour = 20, minute = 30, weekday = 3, epochDay = 20_000L + it).title
        }
        assertTrue(empty.none {
            it.contains("听了好多遍") || it.contains("emo 的歌") || it.contains("歌单很带劲") ||
                it.contains("最近总听")
        })
    }

    @Test
    fun derive_moodAndTopSongConservative() {
        val dayMs = 86_400_000L
        val todayStart = 20_000L * dayMs
        val recentDayStarts = (0L until 10L).map { todayStart - it * dayMs }
        val now = todayStart + 2 * 3_600_000L
        fun stat(id: String, title: String, plays: Int) = SongPlayStat(
            Song(id = id, title = title, artist = "某歌手"),
            playCount = plays, listenedMs = plays * 180_000L, lastPlayedAt = now - 3_600_000L,
        )

        // 悲伤占绝对多数 -> SAD，常听歌取次数最高
        val sad = GreetingHabits.derive(
            ListeningStatsSnapshot(songs = listOf(
                stat("1", "伤感的眼泪", 8), stat("2", "分手之后", 5), stat("3", "晴天", 4),
            )),
            recentDayStarts, now - 60_000L, now,
        )
        assertEquals(GreetingMood.SAD, sad.recentMood)
        assertEquals("伤感的眼泪", sad.recentTopSongTitle)
        assertEquals(8, sad.recentTopSongPlays)

        // 嗨歌占绝对多数 -> UPLIFTING
        val up = GreetingHabits.derive(
            ListeningStatsSnapshot(songs = listOf(
                stat("1", "快乐派对", 9), stat("2", "阳光舞曲", 6), stat("3", "晴天", 3),
            )),
            recentDayStarts, now - 60_000L, now,
        )
        assertEquals(GreetingMood.UPLIFTING, up.recentMood)

        // 两边接近 / 关键词自相矛盾 / 数据太薄 -> UNKNOWN，不猜
        val mixed = GreetingHabits.derive(
            ListeningStatsSnapshot(songs = listOf(
                stat("1", "伤感的眼泪", 5), stat("2", "快乐派对", 5),
            )),
            recentDayStarts, 0L, now,
        )
        assertEquals(GreetingMood.UNKNOWN, mixed.recentMood)
        val contradictory = GreetingHabits.derive(
            ListeningStatsSnapshot(songs = listOf(stat("1", "快乐分手", 10))),
            recentDayStarts, 0L, now,
        )
        assertEquals(GreetingMood.UNKNOWN, contradictory.recentMood)
        val thin = GreetingHabits.derive(
            ListeningStatsSnapshot(songs = listOf(stat("1", "伤感的眼泪", 2))),
            recentDayStarts, 0L, now,
        )
        assertEquals(GreetingMood.UNKNOWN, thin.recentMood)
        assertNull(thin.recentTopSongTitle) // 只听 2 遍不算常听歌
    }
}
