package com.yieyu.core.domain.util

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
}
