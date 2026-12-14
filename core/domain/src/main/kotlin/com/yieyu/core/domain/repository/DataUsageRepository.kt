package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageSnapshot
import kotlinx.coroutines.flow.StateFlow

/** 本地流量计量（只存按天×平台×类别聚合，不联网、不上传）。 */
interface DataUsageRepository {

    val snapshot: StateFlow<DataUsageSnapshot>

    /** 记一笔真实字节。 */
    fun record(
        platformKey: String,
        category: DataCategory,
        bytes: Long,
        metered: Boolean? = null,
        savedBytesEstimate: Long = 0L,
    )

    /** 清空全部流量统计（报告页的「清空」） */
    fun clear()

    /** 整体替换流量聚合（备份覆盖恢复用）：实现须清洗后落盘，并丢弃未落盘的 pending，
     * 避免旧账又被 flush 回来。 */
    fun replaceSnapshot(snapshot: DataUsageSnapshot)
}
