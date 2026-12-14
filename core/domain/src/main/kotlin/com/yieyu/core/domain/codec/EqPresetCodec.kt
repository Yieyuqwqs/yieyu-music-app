package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves

/** 用户均衡曲线的纯文本编解码（不依赖 Android API，便于单测）。格式与 [PlaybackCodec] 同一套思路：
 * 字段用 0x1F 分隔、记录用 0x1E 分隔。 */
object EqPresetCodec {

    private const val FIELD = '\u001F'
    private const val RECORD = '\u001E'

    /** 版本号：放在第一条字段，跟记录格式捆在一起 */
    const val VERSION = "1"

    /** 一条记录：版本 + 名称 + 31 个增益 */
    private const val FIELDS = 2 + EqCurves.BANDS

    fun encode(curves: List<EqCurve>): String =
        EqCurves.normalizeAll(curves).joinToString(RECORD.toString()) { curve ->
            buildList {
                add(VERSION)
                add(curve.name)
                curve.gainsDb.forEach { add(it.toString()) }
            }.joinToString(FIELD.toString())
        }

    /** 解码。 */
    fun decode(text: String?): List<EqCurve> =
        EqCurves.normalizeAll(
            text.orEmpty().split(RECORD).mapNotNull { record ->
                record.split(FIELD)
                    .takeIf { it.size == FIELDS && it[0] == VERSION }
                    ?.let { fields ->
                        val gains = fields.drop(2).map { it.toFloatOrNull() }
                        gains.takeIf { list -> list.all { it != null } }
                            ?.let { EqCurve(fields[1], it.filterNotNull()) }
                    }
            },
        )
}
