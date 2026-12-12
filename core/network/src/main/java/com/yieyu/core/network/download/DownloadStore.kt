package com.yieyu.core.network.download

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.domain.repository.DownloadNameTemplate
import com.yieyu.core.domain.repository.DownloadRulesSettings
import com.yieyu.core.network.persistence.SongDto
import com.yieyu.core.network.persistence.toDomainOrNull
import com.yieyu.core.network.persistence.toDto
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 下载任务与目标目录的落盘。
 *
 * 用 SharedPreferences 而不是 DataStore：这里每次写只是一小段 JSON，
 * 而且写入时机由下载进度决定（可能几秒一次），SharedPreferences 的 apply() 更省事。
 * 用户库那边用 DataStore 是因为要保证"一次不丢"，两者取舍不同。
 */
@Singleton
class DownloadStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun loadTasks(): List<DownloadTask> {
        val raw = prefs.getString(KEY_TASKS, null) ?: return emptyList()
        // 逐条解码：一条坏任务不能让整份下载列表消失
        val array = runCatching {
            json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray
        }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching {
                json.decodeFromJsonElement(DownloadTaskDto.serializer(), element)
            }.getOrNull()?.toDomainOrNull()
        }.distinctBy { it.id }.take(MAX_TASKS)
    }

    fun saveTasks(tasks: List<DownloadTask>) {
        runCatching {
            prefs.edit()
                .putString(KEY_TASKS, json.encodeToString(tasks.take(MAX_TASKS).map { it.toDto() }))
                .apply()
        }
    }

    fun loadTargetUri(): String? = prefs.getString(KEY_DIR_URI, null)?.takeIf { it.isNotBlank() }

    fun loadDirLabel(): String? = prefs.getString(KEY_DIR_LABEL, null)?.takeIf { it.isNotBlank() }

    /** 下载音质偏好（与播放音质解耦）；没存过/存坏了回默认 320k 档 */
    fun loadDownloadQuality(): AudioQuality =
        AudioQuality.entries.firstOrNull { it.apiValue == prefs.getString(KEY_QUALITY, null) }
            ?: AudioQuality.HIGH

    fun saveDownloadQuality(quality: AudioQuality) {
        prefs.edit().putString(KEY_QUALITY, quality.apiValue).apply()
    }

    fun loadDownloadRules(): DownloadRulesSettings = DownloadRulesSettings(
        nameTemplate = DownloadNameTemplate.fromName(prefs.getString(KEY_NAME_TEMPLATE, null)),
        maxConcurrent = prefs.getInt(KEY_MAX_CONCURRENT, 1),
        wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
    ).normalized()

    fun saveDownloadRules(rules: DownloadRulesSettings) {
        val r = rules.normalized()
        prefs.edit()
            .putString(KEY_NAME_TEMPLATE, r.nameTemplate.name)
            .putInt(KEY_MAX_CONCURRENT, r.maxConcurrent)
            .putBoolean(KEY_WIFI_ONLY, r.wifiOnly)
            .apply()
    }

    fun saveTargetDir(uri: String?, label: String?) {
        prefs.edit().apply {
            if (uri.isNullOrBlank()) remove(KEY_DIR_URI) else putString(KEY_DIR_URI, uri)
            if (label.isNullOrBlank()) remove(KEY_DIR_LABEL) else putString(KEY_DIR_LABEL, label)
        }.apply()
    }

    private fun DownloadTask.toDto() = DownloadTaskDto(
        id = id,
        song = song.toDto(),
        quality = quality.apiValue,
        state = state.name,
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes,
        error = error,
        createdAt = createdAt,
        fileName = fileName,
        actualQuality = actualQuality?.apiValue,
    )

    private fun DownloadTaskDto.toDomainOrNull(): DownloadTask? {
        if (id.isBlank()) return null
        val domainSong = song.toDomainOrNull() ?: return null
        val total = totalBytes.coerceAtLeast(0L)
        return DownloadTask(
            id = id,
            song = domainSong,
            quality = AudioQuality.entries.firstOrNull { it.apiValue == quality } ?: AudioQuality.HIGH,
            state = DownloadState.entries.firstOrNull { it.name == state } ?: DownloadState.PAUSED,
            bytesDownloaded = bytesDownloaded.coerceIn(0L, if (total > 0L) total else Long.MAX_VALUE),
            totalBytes = total,
            error = error?.take(500),
            createdAt = createdAt.coerceAtLeast(0L),
            // 文件名只取 basename：存进来的路径分隔符不能让它指向目录外
            fileName = fileName?.substringAfterLast('/')?.substringAfterLast('\\')
                ?.takeIf { it.isNotBlank() },
            actualQuality = AudioQuality.entries.firstOrNull { it.apiValue == actualQuality },
        )
    }

    private companion object {
        const val PREFS = "downloads"
        const val KEY_TASKS = "tasks_json_v1"
        const val KEY_DIR_URI = "target_dir_uri"
        const val KEY_DIR_LABEL = "target_dir_label"
        const val KEY_QUALITY = "download_quality"
        const val KEY_NAME_TEMPLATE = "download_name_template"
        const val KEY_MAX_CONCURRENT = "download_max_concurrent"
        const val KEY_WIFI_ONLY = "download_wifi_only"
        const val MAX_TASKS = 500
    }
}

@Serializable
internal data class DownloadTaskDto(
    val id: String = "",
    val song: SongDto = SongDto(),
    val quality: String = AudioQuality.HIGH.apiValue,
    val state: String = "QUEUED",
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val createdAt: Long = 0L,
    val fileName: String? = null,
    val actualQuality: String? = null,
)
