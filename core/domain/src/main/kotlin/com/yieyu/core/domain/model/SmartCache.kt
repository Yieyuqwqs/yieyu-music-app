package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.asBit

import com.yieyu.core.domain.repository.isLocalFile

/** 智能离线缓存：常听的歌自动下到 App 缓存目录，联网解析失败时用本地文件兜底（断网也能播），
 * 空间上限与流量策略由用户控制。 */

/** 智能缓存的网络策略 */
enum class SmartCacheNetworkPolicy(
    val label: String,
    val note: String,
    /** 计费网络上是否也允许自动缓存（策略自带判定，不在调用处分叉） */
    val allowsMetered: Boolean,
) {
    /** 只在非计费网络（WiFi 等）自动缓存，移动数据不偷跑流量 */
    WIFI_ONLY("仅 WiFi", "移动数据下不自动缓存，连上 WiFi 后继续", allowsMetered = false),
    /** 任意网络都自动缓存（用户明确接受流量消耗） */
    ANY("任意网络", "移动数据下也会自动缓存，注意流量", allowsMetered = true),
    ;

    companion object {
        fun fromName(name: String?): SmartCacheNetworkPolicy =
            entries.firstOrNull { it.name == name } ?: WIFI_ONLY
    }
}

data class SmartCacheSettings(
    val enabled: Boolean = false,
    /** 空间上限 MB；超出按「最久没听」淘汰 */
    val limitMb: Int = 512,
    val networkPolicy: SmartCacheNetworkPolicy = SmartCacheNetworkPolicy.WIFI_ONLY,
    /** 缓存音质：只给 128k/320k 两档，离线缓存的意义是省空间能播 */
    val quality: AudioQuality = AudioQuality.HIGH,
) {
    val limitBytes: Long get() = limitMb.coerceAtLeast(0).toLong() * 1024L * 1024L

    companion object {
        /** 上限可选档位（MB） */
        val LIMIT_OPTIONS_MB = listOf(128, 256, 512, 1024, 2048)

        /** 缓存音质可选档位 */
        val QUALITY_OPTIONS = listOf(AudioQuality.STANDARD, AudioQuality.HIGH)

        fun sanitize(settings: SmartCacheSettings): SmartCacheSettings = settings.copy(
            limitMb = LIMIT_OPTIONS_MB.minByOrNull {
                kotlin.math.abs(it - settings.limitMb)
            } ?: 512,
            quality = settings.quality.takeIf { it in QUALITY_OPTIONS }
                ?: AudioQuality.HIGH,
        )
    }
}

/** 一条已缓存的歌曲（索引条目；文件本体在缓存目录，文件名由身份键哈希） */
data class SmartCacheEntry(
    val song: Song,
    val quality: AudioQuality,
    val sizeBytes: Long,
    val cachedAtMs: Long,
    /** 最近一次被播放命中/确认常听的时间，淘汰排序用 */
    val lastUsedAtMs: Long,
) {
    val identityKey: String get() = "${song.source.name}|${song.id}"
}

object SmartCachePolicy {

    /** 常听门槛：有效播放至少这么多次才自动缓存（听一次不算常听） */
    const val MIN_PLAY_COUNT = 3

    /** 单轮最多新缓存几首（后台慢慢补，不一口气打满网络/磁盘） */
    const val MAX_PER_ROUND = 10

    /** 选本轮要缓存的候选：常听（次数达标）且不在 [cachedKeys]、不是本地文件，按「次数 → 收听时长 → 最近」排序，
     * 与听歌统计榜单同口径。 */
    fun candidates(
        stats: ListeningStatsSnapshot,
        cachedKeys: Set<String>,
        limit: Int = MAX_PER_ROUND,
    ): List<Song> = ListeningStatsLogic.topSongs(stats, limit = Int.MAX_VALUE)
        .filter { it.playCount >= MIN_PLAY_COUNT }
        .map { it.song }
        .filterNot { it.isLocalFile() }
        .filterNot { "${it.source.name}|${it.id}" in cachedKeys }
        .take(limit.coerceAtLeast(0))

    /** 网络判定：[metered] 是系统计费标记（移动数据/计费热点），
     * [online] 无网络时什么都不下。手动「立即缓存」也走同一判定——用户选了仅 WiFi，手动点也不能偷跑流量，UI 要把原因说清。 */
    fun networkAllowed(
        policy: SmartCacheNetworkPolicy,
        online: Boolean,
        metered: Boolean,
    ): Boolean = online && (policy.allowsMetered || !metered)

    /** 网络不允许时给用户看的原因；允许时 null */
    fun networkBlockReason(
        policy: SmartCacheNetworkPolicy,
        online: Boolean,
        metered: Boolean,
    ): String? = when {
        !online -> "当前无网络，联网后自动继续"
        policy == SmartCacheNetworkPolicy.WIFI_ONLY && metered ->
            "当前是移动数据（计费网络），已按「仅 WiFi」策略暂停，连上 WiFi 后自动继续"
        else -> null
    }

    /** 淘汰计划：总占用超过 [limitBytes] 时，按 lastUsedAt 最旧优先逐条淘汰到上限以内，
     * 返回要删的条目。 */
    fun evictionPlan(
        entries: List<SmartCacheEntry>,
        limitBytes: Long,
    ): List<SmartCacheEntry> {
        val effectiveLimit = listOf(Long.MAX_VALUE, limitBytes)[(limitBytes > 0L).asBit()]
        val total = entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        // 状态折叠：(剩余占用, 淘汰计划)，装得下之后自然不再追加
        return entries.sortedBy { it.lastUsedAtMs }
            .fold(total to emptyList<SmartCacheEntry>()) { (remaining, plan), entry ->
                val evict = remaining > effectiveLimit
                val freed = entry.sizeBytes.coerceAtLeast(0L).takeIf { evict } ?: 0L
                (remaining - freed) to (plan + listOfNotNull(entry.takeIf { evict }))
            }.second
    }

    /** 这份缓存音质是否已达所选档：不低于所选时无需重缓存；低于时重新进候选升级（如调高缓存音质后的旧
     * STANDARD）。 */
    fun preferCached(cachedQuality: AudioQuality, requested: AudioQuality): Boolean =
        cachedQuality.ordinal >= requested.ordinal
}

/** 缓存索引编解码：行式文本（与分享码同风格），不引入 JSON 依赖到 core:player。字段含分隔符时转义；
 * 坏行跳过不整表丢弃（索引坏一行不该让全部缓存失效，文件还在就能重建对应条目之外的部分）。 */
object SmartCacheIndexCodec {

    fun encode(entries: List<SmartCacheEntry>): String =
        entries.joinToString("\n") { entry ->
            val song = entry.song
            listOf(
                song.source.name,
                song.id,
                song.title,
                song.artist,
                song.album.orEmpty(),
                song.coverUrl.orEmpty(),
                song.durationMs.toString(),
                entry.quality.name,
                entry.sizeBytes.toString(),
                entry.cachedAtMs.toString(),
                entry.lastUsedAtMs.toString(),
                song.artistId.orEmpty(),
                song.albumId.orEmpty(),
            ).joinToString("\t") { escape(it) }
        }

    fun decode(text: String): List<SmartCacheEntry> =
        text.lineSequence().mapNotNull { line ->
            val fields = line.split('\t').map { unescape(it) }
                .takeIf { it.size >= 11 && it[1].isNotBlank() && it[2].isNotBlank() }
                ?: return@mapNotNull null
            val platform = com.yieyu.core.domain.repository.MusicPlatform.entries
                .firstOrNull { it.name == fields[0] } ?: return@mapNotNull null
            val quality = AudioQuality.entries
                .firstOrNull { it.name == fields[7] } ?: return@mapNotNull null
            SmartCacheEntry(
                song = Song(
                    id = fields[1],
                    title = fields[2],
                    artist = fields[3],
                    album = fields[4].takeIf { it.isNotBlank() },
                    coverUrl = fields[5].takeIf { it.isNotBlank() },
                    durationMs = fields[6].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    artistId = fields.getOrNull(11)?.takeIf { it.isNotBlank() },
                    albumId = fields.getOrNull(12)?.takeIf { it.isNotBlank() },
                    source = platform,
                ),
                quality = quality,
                sizeBytes = fields[8].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                cachedAtMs = fields[9].toLongOrNull() ?: 0L,
                lastUsedAtMs = fields[10].toLongOrNull() ?: 0L,
            )
        }.distinctBy { it.identityKey }.toList()

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private val unescapes = mapOf('t' to '\t', 'n' to '\n', 'r' to '\r', '\\' to '\\')

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val char = value[i]
            // 未知转义丢反斜杠留原字（与旧口径一致，区别于 TabFieldCodec）
            val raw = char.takeIf { it == '\\' }
                ?.let { value.getOrNull(i + 1)?.let { next -> unescapes[next] ?: next } }
            out.append(raw ?: char)
            i += raw?.let { 2 } ?: 1
        }
        return out.toString()
    }
}
