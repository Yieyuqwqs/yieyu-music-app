package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.SensitiveStrings
import com.yieyu.core.domain.util.TextScan

/** 流量类别：播放流 / 下载文件 / 接口与封面（搜索、歌词、解析、图片） */
enum class DataCategory(val label: String) {
    PLAYBACK("播放"),
    DOWNLOAD("下载"),
    API("接口与封面"),
}

/** 一天 × 一个平台 × 一个类别的流量聚合。 */
data class DataUsageEntry(
    /** 本地时区当天 00:00，由计量方算好传入 */
    val dayStartMs: Long,
    /** 平台键：MusicPlatform.apiValue，或 [DataUsageLogic.OTHER_PLATFORM] */
    val platformKey: String,
    val category: DataCategory,
    val bytes: Long = 0L,
    /** 其中在计费网络（移动数据/计费热点）上走的字节 */
    val meteredBytes: Long = 0L,
    /** 省流量封顶估算省下的字节（估算口径见逻辑注释） */
    val savedBytesEstimate: Long = 0L,
)

/** 流量全量快照：只存聚合，不存逐请求记录 */
data class DataUsageSnapshot(
    val entries: List<DataUsageEntry> = emptyList(),
) {
    val totalBytes: Long get() = entries.sumOf { it.bytes }
    val totalMeteredBytes: Long get() = entries.sumOf { it.meteredBytes }
    val totalSavedBytesEstimate: Long get() = entries.sumOf { it.savedBytesEstimate }

    companion object {
        /** 保留天数（与听歌统计同口径，够看月/年） */
        const val MAX_DAYS = 400
    }
}

/** 流量报告的纯逻辑：合并计量、按时段/平台/类别汇总、省流量节省估算、域名→平台归类。 */
object DataUsageLogic {

    const val OTHER_PLATFORM = "other"

    /** 平台键 → 显示名（与 MusicPlatform.label 对齐，other 单独给） */
    fun platformLabel(platformKey: String): String = when (platformKey) {
        "netease" -> "网易云音乐"
        "qq" -> "QQ音乐"
        "kugou" -> "酷狗音乐"
        "kuwo" -> "酷我音乐"
        "bilibili" -> "哔哩哔哩"
        "qishui" -> "汽水音乐"
        "joox" -> "JOOX"
        "fanqie" -> "番茄听书"
        else -> "其他/解析服务"
    }

    /** 域名 → 平台键（接口流量归类）。后缀匹配，认不出回 [OTHER_PLATFORM]，不硬猜：解析网关域名是用户可改的，
     * 归「其他」才是实话。 */
    // 域名归类表：顺序即优先级；空 host 无一命中，自然落 OTHER
    private val hostRules: List<Pair<(String) -> Boolean, String>> = listOf(
        { h: String ->
            listOf(
                SensitiveStrings.neteaseCdnHostSuffix, SensitiveStrings.neteaseHost,
                SensitiveStrings.neteaseHostDotSuffix,
            ).any { h.endsWith(it) }
        } to "netease",
        { h: String ->
            listOf(
                SensitiveStrings.qqHostSuffix, SensitiveStrings.qqPicHostSuffix,
                SensitiveStrings.qqGtimgHostSuffix,
            ).any { h.endsWith(it) }
        } to "qq",
        { h: String -> h.endsWith("kugou.com") } to "kugou",
        { h: String -> h.endsWith(SensitiveStrings.kuwoHostSuffix) } to "kuwo",
        { h: String ->
            listOf(
                SensitiveStrings.bilibiliHostSuffix,
                SensitiveStrings.bilibiliVideoHostSuffix,
                SensitiveStrings.bilibiliHdslbHostSuffix,
            ).any { h.endsWith(it) }
        } to "bilibili",
        { h: String -> listOf("qishui", "douyinvod").any { it in h } || h.endsWith(SensitiveStrings.douyinHostSuffix) } to "qishui",
        { h: String -> h.endsWith(SensitiveStrings.jooxHostSuffix) } to "joox",
        { h: String ->
            listOf(
                SensitiveStrings.fanqieNovelHostSuffix,
                SensitiveStrings.fanqieChangduHostSuffix,
            ).any { h.endsWith(it) }
        } to "fanqie",
    )

    fun platformKeyForHost(host: String?): String {
        val h = host?.lowercase()?.trim().orEmpty()
        return hostRules.firstOrNull { (match, _) -> match(h) }?.second ?: OTHER_PLATFORM
    }

    /** 各音质档的名义码率 kbps（节省估算用；FLAC 实际随曲目浮动） */
    fun nominalKbps(quality: AudioQuality): Int = when (quality) {
        AudioQuality.STANDARD -> 128
        AudioQuality.HIGH -> 320
        AudioQuality.FLAC -> 900
        AudioQuality.FLAC_24BIT -> 1_800
        AudioQuality.MASTER -> 3_000
    }

    /** 省流量节省估算：封顶后实测走了 [cappedBytes]，若按用户原档位播同一段内容，
     * 按名义码率比推算要走 cappedBytes × 原档码率/封顶码率，差值即估算节省。 */
    fun savedEstimate(
        cappedBytes: Long,
        userQuality: AudioQuality,
        cappedQuality: AudioQuality,
    ): Long {
        val cappedKbps = nominalKbps(cappedQuality)
        // 两因子各自钳到非负：任一不成立乘积即 0（cappedKbps 恒 >= 128）
        return cappedBytes.coerceAtLeast(0L) *
            (nominalKbps(userQuality) - cappedKbps).coerceAtLeast(0) / cappedKbps
    }

    /** 合并一笔计量进快照；超保留天数淘汰最旧的天 */
    fun record(
        snapshot: DataUsageSnapshot,
        dayStartMs: Long,
        platformKey: String,
        category: DataCategory,
        bytes: Long,
        metered: Boolean,
        savedBytesEstimate: Long = 0L,
    ): DataUsageSnapshot {
        if (bytes <= 0L || dayStartMs <= 0L) return snapshot
        val key = platformKey.ifBlank { OTHER_PLATFORM }
        val existing = snapshot.entries.firstOrNull {
            it.dayStartMs == dayStartMs && it.platformKey == key &&
                it.category == category
        }
        val updated = DataUsageEntry(
            dayStartMs = dayStartMs,
            platformKey = key,
            category = category,
            bytes = (existing?.bytes ?: 0L) + bytes,
            meteredBytes = (existing?.meteredBytes ?: 0L) +
                (bytes.takeIf { metered } ?: 0L),
            savedBytesEstimate = (existing?.savedBytesEstimate ?: 0L) +
                savedBytesEstimate.coerceAtLeast(0L),
        )
        val merged = listOf(updated) + snapshot.entries.filterNot {
            it.dayStartMs == dayStartMs && it.platformKey == key &&
                it.category == category
        }
        return DataUsageSnapshot(entries = prune(merged))
    }

    /** 清洗磁盘数据：去非法、合并同键、钳制、淘汰旧天 */
    fun sanitize(snapshot: DataUsageSnapshot): DataUsageSnapshot {
        // fold 逐步合并（meteredBytes 每步钳制口径不变，不可换成 groupBy 求和）
        val merged = snapshot.entries
            .filter { it.dayStartMs > 0L && it.bytes > 0L }
            .fold(
                LinkedHashMap<Triple<Long, String, DataCategory>, DataUsageEntry>(),
            ) { acc, entry ->
                val key = Triple(
                    entry.dayStartMs,
                    entry.platformKey.ifBlank { OTHER_PLATFORM },
                    entry.category,
                )
                val old = acc[key]
                acc[key] = DataUsageEntry(
                    dayStartMs = entry.dayStartMs,
                    platformKey = key.second,
                    category = entry.category,
                    bytes = (old?.bytes ?: 0L) + entry.bytes,
                    meteredBytes = ((old?.meteredBytes ?: 0L) + entry.meteredBytes)
                        .coerceIn(0L, (old?.bytes ?: 0L) + entry.bytes),
                    savedBytesEstimate = (old?.savedBytesEstimate ?: 0L) +
                        entry.savedBytesEstimate.coerceAtLeast(0L),
                )
                acc
            }
        return DataUsageSnapshot(entries = prune(merged.values.toList()))
    }

    /** 时段过滤：[fromDayStartMs, toDayStartMsExclusive) 内的条目 */
    fun inRange(
        snapshot: DataUsageSnapshot,
        fromDayStartMs: Long,
        toDayStartMsExclusive: Long,
    ): List<DataUsageEntry> = snapshot.entries.filter {
        it.dayStartMs >= fromDayStartMs && it.dayStartMs < toDayStartMsExclusive
    }

    /** 按平台汇总（字节降序）：平台键 → (总字节, 计费字节, 节省估算) */
    fun byPlatform(entries: List<DataUsageEntry>): List<DataUsageEntry> =
        entries.groupBy { it.platformKey }.map { (platform, group) ->
            DataUsageEntry(
                dayStartMs = 0L,
                platformKey = platform,
                category = DataCategory.API,
                bytes = group.sumOf { it.bytes },
                meteredBytes = group.sumOf { it.meteredBytes },
                savedBytesEstimate = group.sumOf { it.savedBytesEstimate },
            )
        }.sortedByDescending { it.bytes }

    /** 按类别汇总：类别 → 总字节 */
    fun byCategory(entries: List<DataUsageEntry>): Map<DataCategory, Long> =
        entries.groupBy { it.category }
            .mapValues { (_, group) -> group.sumOf { it.bytes } }

    /** 按天汇总（旧→新）：dayStart → 总字节；没记录的天不在表里，界面补 0 */
    fun byDay(entries: List<DataUsageEntry>): Map<Long, Long> =
        entries.groupBy { it.dayStartMs }
            .mapValues { (_, group) -> group.sumOf { it.bytes } }

    private fun prune(entries: List<DataUsageEntry>): List<DataUsageEntry> {
        // 天数未超限时 keep = 全部天，过滤自然无-op，不必分叉
        val keep = entries.map { it.dayStartMs }.distinct()
            .sortedDescending().take(DataUsageSnapshot.MAX_DAYS).toSet()
        return entries.filter { it.dayStartMs in keep }
            .sortedByDescending { it.dayStartMs }
    }
}

/** 流量聚合的备份编解码：一行一条`dayStartMs,platformKey,category,bytes,
 * meteredBytes,savedBytesEstimate`。 */
object DataUsageCodec {


    fun encode(snapshot: DataUsageSnapshot): String =
        DataUsageLogic.sanitize(snapshot).entries.joinToString("\n") { entry ->
            listOf(
                entry.dayStartMs.toString(),
                entry.platformKey,
                entry.category.name,
                entry.bytes.toString(),
                entry.meteredBytes.toString(),
                entry.savedBytesEstimate.toString(),
            ).joinToString(",")
        }

    fun decode(text: String?): DataUsageSnapshot {
        val entries = text.orEmpty().lineSequence().mapNotNull { line ->
            line.trim().split(',').takeIf { it.size == 6 }?.let { parts ->
                val platformKey = parts[1].trim().lowercase()
                    .takeIf(::isPlatformKey) ?: return@let null
                val category = DataCategory.entries
                    .firstOrNull { it.name == parts[2].trim() }
                    ?: return@let null
                DataUsageEntry(
                    dayStartMs = parts[0].trim().toLongOrNull()
                        ?: return@let null,
                    platformKey = platformKey,
                    category = category,
                    bytes = parts[3].trim().toLongOrNull()
                        ?: return@let null,
                    meteredBytes = parts[4].trim().toLongOrNull() ?: 0L,
                    savedBytesEstimate = parts[5].trim().toLongOrNull() ?: 0L,
                )
            }
        }.toList()
        return DataUsageLogic.sanitize(DataUsageSnapshot(entries = entries))
    }

    /** 平台键形态：1..32 位小写字母/数字/下划线/连字符 */
    private fun isPlatformKey(key: String): Boolean =
        TextScan.allMatch(key, 1, 32) { it in 'a'..'z' || TextScan.isDigit(it) || it == '_' || it == '-' }
}
