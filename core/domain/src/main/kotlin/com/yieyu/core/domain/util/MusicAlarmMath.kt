package com.yieyu.core.domain.util

import com.yieyu.core.domain.model.Song

/**
 * 音乐闹钟的纯逻辑（可单测）：下一次触发是几天后、音量渐强曲线。
 *
 * 时间的「日历」部分（时区/夏令时）交给 app 层用 Calendar 落地，
 * 这里只算相对天数，避免在纯逻辑里重造时区规则。
 * 星期约定：1=周一 … 7=周日；repeatMask 的 bit0=周一 … bit6=周日，
 * mask=0 表示一次性（今天还没到就今天，过了就明天）。
 */
object MusicAlarmMath {

    const val MAX_FADE_SECONDS = 600

    /**
     * 下一次触发距今天数（0=今天）。
     * @param nowMinuteOfDay 当前时刻的分钟数 0..1439（秒级精度由调用方
     *   处理：恰好在闹钟分钟内设闹钟时，调用方应把 nowMinuteOfDay
     *   按「已过」传，即分钟相同也算过了，见 [nextTriggerDaysAheadExact]）
     */
    fun nextTriggerDaysAhead(
        nowMinuteOfDay: Int,
        nowDayOfWeek: Int,
        hour: Int,
        minute: Int,
        repeatMask: Int,
    ): Int {
        val targetMinute = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59)
        val todayDow = nowDayOfWeek.coerceIn(1, 7)
        for (ahead in 0..7) {
            if (ahead == 0 && targetMinute <= nowMinuteOfDay) continue
            if (repeatMask == 0) return ahead
            val dow = (todayDow - 1 + ahead) % 7 + 1
            if (repeatMask and (1 shl (dow - 1)) != 0) return ahead
        }
        // repeatMask 非 0 时 7 天内必命中；走到这里只可能是入参异常
        return 1
    }

    /**
     * 秒级精确版：闹钟时刻（HH:MM:00）<= 现在（含秒）就算今天已过。
     * 设置页在 07:00:30 设 07:00 闹钟，应排到明天/下一个重复日，
     * 而不是立刻响。
     */
    fun nextTriggerDaysAheadExact(
        nowMinuteOfDay: Int,
        nowSecondOfMinute: Int,
        nowDayOfWeek: Int,
        hour: Int,
        minute: Int,
        repeatMask: Int,
    ): Int {
        val targetMinute = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59)
        val effectiveNow = if (nowSecondOfMinute > 0 && nowMinuteOfDay == targetMinute) {
            // 同一分钟内但秒已过 0：对今天这个目标而言已经过了
            targetMinute
        } else {
            nowMinuteOfDay
        }
        return nextTriggerDaysAhead(effectiveNow, nowDayOfWeek, hour, minute, repeatMask)
    }

    /**
     * 渐强音量因子 0..1：smoothstep 曲线（起步慢、中间快、收尾慢），
     * 比线性更接近人耳对响度的感受，刚响时不会「啪」地窜出来。
     * duration<=0 = 不渐强，直接 1。
     */
    fun fadeFactor(elapsedMs: Long, durationMs: Long): Float {
        if (durationMs <= 0L) return 1f
        if (elapsedMs <= 0L) return 0f
        if (elapsedMs >= durationMs) return 1f
        val t = elapsedMs.toFloat() / durationMs.toFloat()
        return t * t * (3f - 2f * t)
    }

    /** 重复掩码的人话摘要：每天 / 工作日 / 周末 / 周一三五… */
    fun repeatLabel(repeatMask: Int): String {
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        val days = (0..6).filter { repeatMask and (1 shl it) != 0 }
        return when {
            days.isEmpty() -> "仅一次"
            days.size == 7 -> "每天"
            days == listOf(0, 1, 2, 3, 4) -> "工作日"
            days == listOf(5, 6) -> "周末"
            else -> days.joinToString("、") { "周${names[it]}" }
        }
    }

    // ------------------------------------------------------------ 选歌 / 贪睡

    /** 闹钟到点播什么：当前队列（旧行为）/ 指定单曲 / 指定歌单 */
    enum class AlarmSourceKind { QUEUE, SONG, PLAYLIST }

    /**
     * 到点实际要播的队列计划。[startIndex] 是首曲下标；
     * [fallbackNote] 非空 = 指定来源失效、已回退，调用方必须如实
     * 通知用户（不静默换歌、更不静默无声）；[queue] 为空 = 没得播，
     * [fallbackNote] 即报错原因。
     */
    data class AlarmQueuePlan(
        val queue: List<Song>,
        val startIndex: Int,
        val fallbackNote: String?,
    )

    /** 指定单曲快照是否还可用（id/歌名缺失的快照播不了，如实判失效） */
    fun isUsableDesignated(song: Song?): Boolean =
        song != null && song.id.isNotBlank() && song.title.isNotBlank()

    /**
     * 组装闹钟队列（纯逻辑）：
     * - SONG：指定曲排首，后面接当前队列（去重）作失效回退尾巴——
     *   指定曲解析失败时播放器自动跳过/闹钟看守切到下一首，不会无声；
     * - PLAYLIST：整张歌单从第一首播，歌单内失效曲靠同样的跳过机制；
     * - 指定来源失效（快照坏/歌单被删或已空）→ 回退当前队列当前位置，
     *   并给出 [AlarmQueuePlan.fallbackNote]；
     * - QUEUE / 回退：保持当前队列与当前下标（调用方 seek 到开头续播）。
     */
    fun resolveAlarmQueue(
        kind: AlarmSourceKind,
        designatedSong: Song?,
        playlistSongs: List<Song>,
        playlistName: String?,
        currentQueue: List<Song>,
        currentIndex: Int,
    ): AlarmQueuePlan {
        val currentStart = currentIndex.coerceIn(
            0,
            (currentQueue.size - 1).coerceAtLeast(0),
        )
        fun fallback(note: String): AlarmQueuePlan =
            if (currentQueue.isEmpty()) {
                AlarmQueuePlan(emptyList(), 0, note + "；当前队列也为空，没有可播放的歌曲")
            } else {
                AlarmQueuePlan(currentQueue, currentStart, note)
            }
        return when (kind) {
            AlarmSourceKind.QUEUE ->
                if (currentQueue.isEmpty()) {
                    AlarmQueuePlan(
                        emptyList(),
                        0,
                        "队列为空，没有可播放的歌曲（先在 App 里选好队列再设闹钟）",
                    )
                } else {
                    AlarmQueuePlan(currentQueue, currentStart, null)
                }
            AlarmSourceKind.SONG -> {
                if (!isUsableDesignated(designatedSong)) {
                    fallback("闹钟指定单曲已失效（快照不完整）")
                } else {
                    val song = designatedSong!!
                    val tail = currentQueue.filterNot {
                        it.source == song.source && it.id == song.id
                    }
                    AlarmQueuePlan(listOf(song) + tail, 0, null)
                }
            }
            AlarmSourceKind.PLAYLIST -> {
                val usable = playlistSongs.filter { isUsableDesignated(it) }
                if (usable.isEmpty()) {
                    val name = playlistName?.takeIf { it.isNotBlank() }
                        ?.let { "「$it」" } ?: "指定歌单"
                    fallback("闹钟歌单$name 已被删除或为空")
                } else {
                    AlarmQueuePlan(usable, 0, null)
                }
            }
        }
    }

    /** 贪睡时长可选档（分钟）；设置里只给这两档，逻辑层钳制兜底 */
    val SNOOZE_MINUTE_OPTIONS: List<Int> = listOf(5, 10)
    const val DEFAULT_SNOOZE_MINUTES = 5

    /** 贪睡次数上限的合理范围：0 = 不许贪睡 */
    const val MAX_SNOOZE_COUNT_LIMIT = 10
    const val DEFAULT_SNOOZE_MAX_COUNT = 3

    fun clampSnoozeMinutes(minutes: Int): Int =
        if (minutes in SNOOZE_MINUTE_OPTIONS) minutes else DEFAULT_SNOOZE_MINUTES

    fun clampSnoozeMaxCount(maxCount: Int): Int =
        maxCount.coerceIn(0, MAX_SNOOZE_COUNT_LIMIT)

    /**
     * 一次贪睡的裁决。[allowed]=false 时 [reason] 是给用户看的人话；
     * 允许时 [triggerAtMs] 是重排时刻、[nextCount] 是贪睡后的累计次数。
     */
    data class SnoozePlan(
        val allowed: Boolean,
        val triggerAtMs: Long,
        val nextCount: Int,
        val reason: String?,
    )

    fun snoozePlan(
        nowMs: Long,
        snoozeCount: Int,
        snoozeMaxCount: Int,
        snoozeMinutes: Int,
    ): SnoozePlan {
        val max = clampSnoozeMaxCount(snoozeMaxCount)
        val count = snoozeCount.coerceAtLeast(0)
        if (max == 0) {
            return SnoozePlan(false, 0L, count, "贪睡已关闭（上限为 0 次）")
        }
        if (count >= max) {
            return SnoozePlan(
                false,
                0L,
                count,
                "已贪睡 $count 次，达到上限 $max 次，该起床啦",
            )
        }
        val minutes = clampSnoozeMinutes(snoozeMinutes)
        return SnoozePlan(
            allowed = true,
            triggerAtMs = nowMs + minutes * 60_000L,
            nextCount = count + 1,
            reason = null,
        )
    }

    /** 还能贪睡几次（界面按钮文案用）；0 = 不能再贪睡 */
    fun snoozeRemaining(snoozeCount: Int, snoozeMaxCount: Int): Int =
        (clampSnoozeMaxCount(snoozeMaxCount) - snoozeCount.coerceAtLeast(0))
            .coerceAtLeast(0)
}
