package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.SearchHistoryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * 最近搜索：只存关键词，最多 10 条，最近的在最前。
 *
 * 用 JSON 数组落盘：以前用换行拼接，关键词里带换行就会被拆成两条假历史。
 * 读的时候兼容旧的换行格式（首字符不是 [ 就按旧格式拆）。
 */
@Singleton
class SearchHistoryRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
) : SearchHistoryRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun history(): List<String> = raw().takeLast(MAX).reversed()

    override fun add(keyword: String) {
        val trimmed = keyword.trim().replace(Regex("\\s+"), " ").take(MAX_KEYWORD_LENGTH)
        if (trimmed.isEmpty()) return
        val updated = (raw().filter { !it.equals(trimmed, ignoreCase = true) } + trimmed).takeLast(MAX)
        prefs.edit().putString(KEY, json.encodeToString(updated)).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private fun raw(): List<String> {
        val stored = prefs.getString(KEY, null) ?: return emptyList()
        val parsed = if (stored.trimStart().startsWith("[")) {
            runCatching { json.decodeFromString<List<String>>(stored) }.getOrNull()
        } else {
            stored.split(SEP)
        }
        return parsed.orEmpty()
            .map { it.trim().take(MAX_KEYWORD_LENGTH) }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .takeLast(MAX)
    }

    private companion object {
        const val PREFS = "search_history"
        const val KEY = "keywords"
        const val SEP = "\n"
        const val MAX = 10
        const val MAX_KEYWORD_LENGTH = 100
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    }
}
