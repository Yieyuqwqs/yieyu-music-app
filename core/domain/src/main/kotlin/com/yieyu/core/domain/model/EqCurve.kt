package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.TextScan

/** 用户自存的均衡曲线：名称 + 31 段增益（dB）。为什么在域层：曲线是纯粹的"参数数据"，跟播放器、界面、
 * Android 都无关。 */
data class EqCurve(
    val name: String,
    /** 长度固定 31，单位 dB，范围 ±12 */
    val gainsDb: List<Float>,
)

/** 曲线校验与清洗（纯函数，可单测）。 */
object EqCurves {

    const val BANDS = 31
    const val RANGE_DB = 12f
    const val NAME_MAX = 16

    /** 名称清洗：去首尾空白、压缩中间连续空白、截断到 [NAME_MAX] */
    fun sanitizeName(raw: String): String =
        TextScan.collapseSpaces(raw.trim()).take(NAME_MAX)

    /** 清洗增益表：段数不对返回 null（不能猜该补哪一段）；越界夹回 ±12 */
    fun sanitizeGains(raw: List<Float>): List<Float>? =
        raw.takeIf { it.size == BANDS && it.all { gain -> gain.isFinite() } }
            ?.map { it.coerceIn(-RANGE_DB, RANGE_DB) }

    /** 规整一条曲线；不合格返回 null（调用方据此拒绝保存，而不是存一条废数据） */
    fun normalize(curve: EqCurve): EqCurve? {
        val name = sanitizeName(curve.name).takeIf { it.isNotEmpty() } ?: return null
        val gains = sanitizeGains(curve.gainsDb) ?: return null
        return EqCurve(name = name, gainsDb = gains)
    }

    /** 规整一整个列表：丢掉不合格的；同名保留**最后一条**（后存的赢） */
    fun normalizeAll(curves: List<EqCurve>): List<EqCurve> {
        return curves.mapNotNull { normalize(it) }
            .fold(LinkedHashMap<String, EqCurve>()) { byName, clean ->
                byName.remove(clean.name)
                byName[clean.name] = clean
                byName
            }.values.toList()
    }
}
