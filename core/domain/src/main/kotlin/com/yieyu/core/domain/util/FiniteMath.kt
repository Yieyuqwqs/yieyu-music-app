package com.yieyu.core.domain.util

/**
 * 有限值收口（批B结构化 if）：全仓散落的「有限才钳制、
 * 非有限回退」三元与布尔转 1/0 三元在这里各收成一个
 * 命名转换，调用点只剩
 * 结构表达式。口径与原三元逐字一致：非有限（NaN/±Inf）走
 * fallback 且不再钳制，有限值钳进区间。
 */

/** 有限取自身，非有限取 [fallback]（绝不把 NaN 乘进样本/落盘） */
fun Float.finiteOr(fallback: Float): Float =
    takeIf { it.isFinite() } ?: fallback

/** 有限钳进 [[minimum], [maximum]]，非有限取 [fallback]（不钳 fallback） */
fun Float.finiteCoerceIn(minimum: Float, maximum: Float, fallback: Float): Float =
    takeIf { it.isFinite() }?.coerceIn(minimum, maximum) ?: fallback

/** 有限取自身，非有限取 [fallback] */
fun Double.finiteOr(fallback: Double): Double =
    takeIf { it.isFinite() } ?: fallback

/** 有限取自身，非有限取 null（可空字段落盘前洗脏） */
fun Float.finiteOrNull(): Float? =
    takeIf { it.isFinite() }

/** 布尔落盘/计数位：true = 1，false = 0（Boolean 序 false < true） */
fun Boolean.asBit(): Int = compareTo(false)
