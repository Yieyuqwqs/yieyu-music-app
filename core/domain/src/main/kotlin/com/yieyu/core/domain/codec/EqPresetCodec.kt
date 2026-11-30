package com.yieyu.core.domain.codec

import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves

/**
 * 用户均衡曲线的纯文本编解码（不依赖 Android API，便于单测）。
 *
 * 格式与 [PlaybackCodec] 同一套思路：字段用 0x1F 分隔、记录用 0x1E 分隔。
 * 为什么不直接用 JSON：域层是纯 Kotlin JVM 模块，不引序列化库；
 * 而这个格式是自描述的（第一条记录就是版本号），以后加字段只要往尾部追加。
 *
 * **解码绝不抛异常**：存档坏了最多是自定义曲线没了（用户重存一次），
 * 但绝不能让播放页崩掉。坏记录跳过，好记录继续用。
 */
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

    /**
     * 解码。
     *
     * - 空串 / 全是空白 → 空列表（首次使用或从未保存）
     * - 版本不认识 → 整段当空（宁可丢，不猜格式）
     * - 单条记录字段数不对 / 数字非法 → **只跳过这一条**，其余保留
     * - 同名 → 后出现的赢（与 [EqCurves.normalizeAll] 一致）
     */
    fun decode(text: String?): List<EqCurve> {
        if (text.isNullOrBlank()) return emptyList()
        val curves = ArrayList<EqCurve>()
        for (record in text.split(RECORD)) {
            if (record.isEmpty()) continue
            val fields = record.split(FIELD)
            if (fields.size != FIELDS) continue
            if (fields[0] != VERSION) continue
            val gains = ArrayList<Float>(EqCurves.BANDS)
            var ok = true
            for (index in 2 until FIELDS) {
                val value = fields[index].toFloatOrNull()
                if (value == null) {
                    ok = false
                    break
                }
                gains.add(value)
            }
            if (!ok) continue
            curves.add(EqCurve(name = fields[1], gainsDb = gains))
        }
        return EqCurves.normalizeAll(curves)
    }
}
