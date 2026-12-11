package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * 本地流量计量（只存按天×平台×类别聚合，不联网、不上传）。
 *
 * 写入口只有一个 [record]，调用方是播放 DataSource / OkHttp 拦截器，
 * 可能被高频调用（播放读块）——实现必须在内存聚合、节流落盘，
 * 绝不每块写盘。计量口径见 DataUsageLogic 注释。
 */
interface DataUsageRepository {

    val snapshot: StateFlow<DataUsageSnapshot>

    /**
     * 记一笔真实字节。
     * @param platformKey 平台键（MusicPlatform.apiValue 或 "other"）
     * @param metered 是否计费网络；null = 实现按系统当前网络判定
     * @param savedBytesEstimate 省流量节省估算（只有播放封顶时非 0）
     */
    fun record(
        platformKey: String,
        category: DataCategory,
        bytes: Long,
        metered: Boolean? = null,
        savedBytesEstimate: Long = 0L,
    )

    /** 清空全部流量统计（报告页的「清空」） */
    fun clear()

    /**
     * 整体替换流量聚合（备份覆盖恢复用）：实现须清洗后落盘，
     * 并丢弃未落盘的 pending，避免旧账又被 flush 回来。
     */
    fun replaceSnapshot(snapshot: DataUsageSnapshot)
}
