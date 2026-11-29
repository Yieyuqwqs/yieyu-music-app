package com.yieyu.core.network.download

import android.content.Context
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.DownloadTask
import com.yieyu.core.network.persistence.SongDto
import com.yieyu.core.network.persistence.toDomainOrNull
import com.yieyu.core.network.persistence.toDto
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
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
        val dto = runCatching { json.decodeFromString<List<DownloadTaskDto>>(raw) }.getOrNull()
            ?: return emptyList()
        return dto.mapNotNull { it.toDomainOrNull() }
    }

    fun saveTasks(tasks: List<DownloadTask>) {
        runCatching {
            prefs.edit().putString(KEY_TASKS, json.encodeToString(tasks.map { it.toDto() })).apply()
        }
    }

    fun loadTargetUri(): String? = prefs.getString(KEY_DIR_URI, null)?.takeIf { it.isNotBlank() }

    fun loadDirLabel(): String? = prefs.getString(KEY_DIR_LABEL, null)?.takeIf { it.isNotBlank() }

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
    )

    private fun DownloadTaskDto.toDomainOrNull(): DownloadTask? {
        val domainSong = song.toDomainOrNull() ?: return null
        return DownloadTask(
            id = id,
            song = domainSong,
            quality = AudioQuality.entries.firstOrNull { it.apiValue == quality } ?: AudioQuality.HIGH,
            state = DownloadState.entries.firstOrNull { it.name == state } ?: DownloadState.PAUSED,
            bytesDownloaded = bytesDownloaded.coerceAtLeast(0L),
            totalBytes = totalBytes.coerceAtLeast(0L),
            error = error,
            createdAt = createdAt,
            fileName = fileName,
        )
    }

    private companion object {
        const val PREFS = "downloads"
        const val KEY_TASKS = "tasks_json_v1"
        const val KEY_DIR_URI = "target_dir_uri"
        const val KEY_DIR_LABEL = "target_dir_label"
    }
}

@Serializable
internal data class DownloadTaskDto(
    val id: String,
    val song: SongDto,
    val quality: String = "exhigh",
    val state: String = "QUEUED",
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val error: String? = null,
    val createdAt: Long = 0L,
    val fileName: String? = null,
)
