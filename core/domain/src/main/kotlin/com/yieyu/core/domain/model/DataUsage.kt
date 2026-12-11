package com.yieyu.core.domain.model

/** 流量类别：播放流 / 下载文件 / 接口与封面（搜索、歌词、解析、图片） */
enum class DataCategory(val label: String) {
    PLAYBACK("播放"),
    DOWNLOAD("下载"),
    API("接口与封面"),
}

/**
 * 一天 × 一个平台 × 一个类别的流量聚合。
 * [bytes] 是本地实测的真实字节（播放 DataSource 读到的、
 * OkHttp 响应体流过的），不是按码率估的；
 * 只有 [savedBytesEstimate] 是估算（见 [DataUsageLogic.savedEstimate]）。
 */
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

/**
 * 流量报告的纯逻辑：合并计量、按时段/平台/类别汇总、
 * 省流量节省估算、域名→平台归类。
 *
 * 计量口径（如实标注，界面同文案）：
 * - 播放：ExoPlayer DataSource 实际读到的字节（预缓冲、seek 重拉都算，
 *   因为流量确实花了）；本地文件播放不计（没走网络）；
 * - 下载/接口/封面：OkHttp 响应体实际流过的字节 + 请求体字节；
 *   响应头、TLS 握手等协议开销不计，所以会比运营商账单略小；
 * - 平台归类：播放/下载按歌曲实际来源平台（换源后按实际播的平台），
 *   接口按域名后缀匹配，认不出的（解析网关等）归「其他/解析服务」。
 */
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

    /**
     * 域名 → 平台键（接口流量归类）。后缀匹配，认不出回 [OTHER_PLATFORM]，
     * 不硬猜：解析网关域名是用户可改的，归「其他」才是实话。
     */
    fun platformKeyForHost(host: String?): String {
        val h = host?.lowercase()?.trim().orEmpty()
        if (h.isEmpty()) return OTHER_PLATFORM
        return when {
            h.endsWith("music.126.net") || h.endsWith("music.163.com") ||
                h == "interface.music.163.com" || h.endsWith(".163.com") -> "netease"
            h.endsWith("qq.com") || h.endsWith("qpic.cn") ||
                h.endsWith("gtimg.cn") || h.endsWith("qqmusic.qq.com") -> "qq"
            h.endsWith("kugou.com") -> "kugou"
            h.endsWith("kuwo.cn") -> "kuwo"
            h.endsWith("bilibili.com") || h.endsWith("bilivideo.com") ||
                h.endsWith("hdslb.com") -> "bilibili"
            h.contains("qishui") || h.contains("douyinvod") ||
                h.endsWith("douyin.com") -> "qishui"
            h.endsWith("joox.com") -> "joox"
            h.endsWith("novelfm.com") || h.endsWith("changdunovel.com") -> "fanqie"
            else -> OTHER_PLATFORM
        }
    }

    /** 各音质档的名义码率 kbps（节省估算用；FLAC 实际随曲目浮动） */
    fun nominalKbps(quality: AudioQuality): Int = when (quality) {
        AudioQuality.STANDARD -> 128
        AudioQuality.HIGH -> 320
        AudioQuality.FLAC -> 900
        AudioQuality.FLAC_24BIT -> 1_800
        AudioQuality.MASTER -> 3_000
    }

    /**
     * 省流量节省估算：封顶后实测走了 [cappedBytes]，
     * 若按用户原档位播同一段内容，按名义码率比推算要走
     * cappedBytes × 原档码率/封顶码率，差值即估算节省。
     * 原档不高于封顶（没真正封顶）时为 0。界面必须标注「估算」。
     */
    fun savedEstimate(
        cappedBytes: Long,
        userQuality: AudioQuality,
        cappedQuality: AudioQuality,
    ): Long {
        if (cappedBytes <= 0L) return 0L
        val userKbps = nominalKbps(userQuality)
        val cappedKbps = nominalKbps(cappedQuality)
        if (userKbps <= cappedKbps) return 0L
        return cappedBytes * (userKbps - cappedKbps) / cappedKbps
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
                if (metered) bytes else 0L,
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
        val merged = LinkedHashMap<Triple<Long, String, DataCategory>, DataUsageEntry>()
        for (entry in snapshot.entries) {
            if (entry.dayStartMs <= 0L || entry.bytes <= 0L) continue
            val key = Triple(
                entry.dayStartMs,
                entry.platformKey.ifBlank { OTHER_PLATFORM },
                entry.category,
            )
            val old = merged[key]
            merged[key] = DataUsageEntry(
                dayStartMs = entry.dayStartMs,
                platformKey = key.second,
                category = entry.category,
                bytes = (old?.bytes ?: 0L) + entry.bytes,
                meteredBytes = ((old?.meteredBytes ?: 0L) + entry.meteredBytes)
                    .coerceIn(0L, (old?.bytes ?: 0L) + entry.bytes),
                savedBytesEstimate = (old?.savedBytesEstimate ?: 0L) +
                    entry.savedBytesEstimate.coerceAtLeast(0L),
            )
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
        val days = entries.map { it.dayStartMs }.distinct().sortedDescending()
        if (days.size <= DataUsageSnapshot.MAX_DAYS) {
            return entries.sortedByDescending { it.dayStartMs }
        }
        val keep = days.take(DataUsageSnapshot.MAX_DAYS).toSet()
        return entries.filter { it.dayStartMs in keep }
            .sortedByDescending { it.dayStartMs }
    }
}

/**
 * 流量聚合的备份编解码：一行一条
 * `dayStartMs,platformKey,category,bytes,meteredBytes,savedBytesEstimate`。
 * 平台键只接受小写字母/数字/下划线/连字符（其余整行丢弃），
 * 解码后走 [DataUsageLogic.sanitize] 合并同键、钳制、淘汰旧天——
 * 备份文件不可信，脏行不进账。只含聚合字节，不含 URL/歌曲明细。
 */
object DataUsageCodec {

    private val PLATFORM_KEY = Regex("[a-z0-9_-]{1,32}")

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
        if (text.isNullOrBlank()) return DataUsageSnapshot()
        val entries = text.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(',')
            if (parts.size != 6) return@mapNotNull null
            val platformKey = parts[1].trim().lowercase()
            if (!PLATFORM_KEY.matches(platformKey)) return@mapNotNull null
            val category = DataCategory.entries
                .firstOrNull { it.name == parts[2].trim() }
                ?: return@mapNotNull null
            DataUsageEntry(
                dayStartMs = parts[0].trim().toLongOrNull()
                    ?: return@mapNotNull null,
                platformKey = platformKey,
                category = category,
                bytes = parts[3].trim().toLongOrNull()
                    ?: return@mapNotNull null,
                meteredBytes = parts[4].trim().toLongOrNull() ?: 0L,
                savedBytesEstimate = parts[5].trim().toLongOrNull() ?: 0L,
            )
        }.toList()
        return DataUsageLogic.sanitize(DataUsageSnapshot(entries = entries))
    }
}
