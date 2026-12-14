package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.domain.util.TextScan
import com.yieyu.core.domain.util.asBit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/** 最近搜索：只存关键词，最多 10 条，最近的在最前。用 JSON 数组落盘：以前用换行拼接，
 * 关键词里带换行就会被拆成两条假历史。读的时候兼容旧的换行格式（首字符不是  就按旧格式拆）。 */
@Singleton
class SearchHistoryRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
) : SearchHistoryRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun history(): List<String> = raw().takeLast(MAX).reversed()

    override fun add(keyword: String) {
        val trimmed = TextScan.collapseSpaces(keyword.trim()).take(MAX_KEYWORD_LENGTH)
        trimmed.takeIf { it.isNotEmpty() }?.let { present ->
            val updated = (raw().filter { !it.equals(present, ignoreCase = true) } +
                present).takeLast(MAX)
            prefs.edit().putString(KEY, json.encodeToString(updated)).apply()
        }
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private fun raw(): List<String> {
        val stored = prefs.getString(KEY, null) ?: return emptyList()
        val parsed = listOf(
            stored.split(SEP),
            runCatching { json.decodeFromString<List<String>>(stored) }
                .getOrNull().orEmpty(),
        )[stored.trimStart().startsWith("[").asBit()]
        return parsed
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
