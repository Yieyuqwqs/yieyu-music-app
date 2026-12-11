package com.yieyu.core.network.stats

import android.content.Context
import android.net.ConnectivityManager
import com.yieyu.core.domain.model.DataCategory
import com.yieyu.core.domain.model.DataUsageEntry
import com.yieyu.core.domain.model.DataUsageLogic
import com.yieyu.core.domain.model.DataUsageSnapshot
import com.yieyu.core.domain.repository.DataUsageRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 流量计量落盘：SharedPreferences 一份 JSON 聚合。
 *
 * 写入口会被播放读块高频调用，所以这里三层节流：
 * 内存里先攒 pending（同键合并），攒满 [FLUSH_BYTES] 或
 * 距上次落盘 [FLUSH_INTERVAL_MS] 才合并进快照并写盘；
 * StateFlow 同步更新（报告页打开时最多晚几秒，且播放中
 * 读块本身就会持续触发刷新）。进程被杀最多丢最后一小段，
 * 流量账允许这个误差，不为它常驻服务。
 */
@Singleton
class DataUsageStore @Inject constructor(
    @ApplicationContext context: Context,
) : DataUsageRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _snapshot = MutableStateFlow(load())
    override val snapshot: StateFlow<DataUsageSnapshot> = _snapshot.asStateFlow()

    private val lock = Any()
    private val persistLock = Any()
    private var lastPersistedTotalBytes = 0L
    private val pending = LinkedHashMap<PendingKey, PendingBytes>()
    private var pendingTotalBytes = 0L
    private var lastFlushMs = 0L

    override fun record(
        platformKey: String,
        category: DataCategory,
        bytes: Long,
        metered: Boolean?,
        savedBytesEstimate: Long,
    ) {
        if (bytes <= 0L) return
        val now = System.currentTimeMillis()
        val isMetered = metered ?: runCatching {
            connectivityManager?.isActiveNetworkMetered == true
        }.getOrDefault(false)
        var toPersist: DataUsageSnapshot? = null
        synchronized(lock) {
            val key = PendingKey(
                dayStartMs = localDayStartMs(now),
                platformKey = platformKey.ifBlank { DataUsageLogic.OTHER_PLATFORM },
                category = category,
                metered = isMetered,
            )
            val old = pending[key]
            pending[key] = PendingBytes(
                bytes = (old?.bytes ?: 0L) + bytes,
                savedBytesEstimate = (old?.savedBytesEstimate ?: 0L) +
                    savedBytesEstimate.coerceAtLeast(0L),
            )
            pendingTotalBytes += bytes
            if (pendingTotalBytes >= FLUSH_BYTES ||
                now - lastFlushMs >= FLUSH_INTERVAL_MS
            ) {
                toPersist = flushLocked(now)
            }
        }
        // JSON 编码在锁外做：record 在播放 Loader 线程上，不能被落盘卡住
        toPersist?.let { persist(it) }
    }

    override fun clear() {
        synchronized(lock) {
            pending.clear()
            pendingTotalBytes = 0L
            synchronized(persistLock) { lastPersistedTotalBytes = 0L }
            _snapshot.value = DataUsageSnapshot()
            prefs.edit().remove(KEY).apply()
        }
    }

    override fun replaceSnapshot(snapshot: DataUsageSnapshot) {
        val clean = DataUsageLogic.sanitize(snapshot)
        synchronized(lock) {
            pending.clear()
            pendingTotalBytes = 0L
            _snapshot.value = clean
            // 直接落盘并重置总量序标：恢复的账可能比本机小，
            // 走 persist() 会被「总量只增」防乱序守卫误丢
            synchronized(persistLock) {
                lastPersistedTotalBytes = clean.totalBytes
                persistLocked(clean)
            }
        }
    }

    private fun flushLocked(nowMs: Long): DataUsageSnapshot? {
        if (pending.isEmpty()) {
            lastFlushMs = nowMs
            return null
        }
        var next = _snapshot.value
        for ((key, value) in pending) {
            next = DataUsageLogic.record(
                snapshot = next,
                dayStartMs = key.dayStartMs,
                platformKey = key.platformKey,
                category = key.category,
                bytes = value.bytes,
                metered = key.metered,
                savedBytesEstimate = value.savedBytesEstimate,
            )
        }
        pending.clear()
        pendingTotalBytes = 0L
        lastFlushMs = nowMs
        _snapshot.value = next
        return next
    }

    private fun load(): DataUsageSnapshot {
        val raw = prefs.getString(KEY, null) ?: return DataUsageSnapshot()
        val dto = runCatching { json.decodeFromString<DataUsageDto>(raw) }.getOrNull()
            ?: return DataUsageSnapshot()
        if (dto.version > VERSION) return DataUsageSnapshot()
        return DataUsageLogic.sanitize(
            DataUsageSnapshot(
                entries = dto.entries.mapNotNull { entry ->
                    val category = runCatching {
                        DataCategory.valueOf(entry.category)
                    }.getOrNull() ?: return@mapNotNull null
                    DataUsageEntry(
                        dayStartMs = entry.dayStartMs,
                        platformKey = entry.platformKey,
                        category = category,
                        bytes = entry.bytes,
                        meteredBytes = entry.meteredBytes,
                        savedBytesEstimate = entry.savedBytesEstimate,
                    )
                },
            ),
        )
    }

    private fun persist(snapshot: DataUsageSnapshot) {
        // 多线程 flush 时防旧快照后落盘覆盖新快照（总量只增不减可作序）
        synchronized(persistLock) {
            if (snapshot.totalBytes < lastPersistedTotalBytes) return
            lastPersistedTotalBytes = snapshot.totalBytes
            persistLocked(snapshot)
        }
    }

    private fun persistLocked(snapshot: DataUsageSnapshot) {
        val text = runCatching {
            json.encodeToString(
                DataUsageDto(
                    version = VERSION,
                    entries = snapshot.entries.map {
                        DataUsageEntryDto(
                            dayStartMs = it.dayStartMs,
                            platformKey = it.platformKey,
                            category = it.category.name,
                            bytes = it.bytes,
                            meteredBytes = it.meteredBytes,
                            savedBytesEstimate = it.savedBytesEstimate,
                        )
                    },
                ),
            )
        }.getOrNull() ?: return
        prefs.edit().putString(KEY, text).apply()
    }

    private data class PendingKey(
        val dayStartMs: Long,
        val platformKey: String,
        val category: DataCategory,
        val metered: Boolean,
    )

    private data class PendingBytes(
        val bytes: Long,
        val savedBytesEstimate: Long,
    )

    private companion object {
        const val PREFS = "data_usage"
        const val KEY = "usage_json_v1"
        const val VERSION = 1

        /** 攒满 256KB 落一次盘（播放一首歌约十几次，不每块写） */
        const val FLUSH_BYTES = 256L * 1024L

        /** 或距上次落盘 5 秒（接口小流量不攒太久） */
        const val FLUSH_INTERVAL_MS = 5_000L

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}

/** 本地时区当天 00:00（流量按天分桶用） */
internal fun localDayStartMs(nowMs: Long): Long {
    val calendar = Calendar.getInstance()
    calendar.timeInMillis = nowMs
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}

@Serializable
internal data class DataUsageDto(
    val version: Int = 1,
    val entries: List<DataUsageEntryDto> = emptyList(),
)

@Serializable
internal data class DataUsageEntryDto(
    val dayStartMs: Long = 0L,
    val platformKey: String = "",
    val category: String = "",
    val bytes: Long = 0L,
    val meteredBytes: Long = 0L,
    val savedBytesEstimate: Long = 0L,
)
