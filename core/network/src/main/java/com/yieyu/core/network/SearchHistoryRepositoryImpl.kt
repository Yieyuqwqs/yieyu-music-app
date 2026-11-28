package com.yieyu.core.network

import android.content.Context
import com.yieyu.core.domain.repository.SearchHistoryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 最近搜索：只存关键词，最多 10 条，最近的在最前 */
@Singleton
class SearchHistoryRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
) : SearchHistoryRepository {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun history(): List<String> = raw().takeLast(MAX).reversed()

    override fun add(keyword: String) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return
        val updated = (raw().filter { it != trimmed } + trimmed).takeLast(MAX)
        prefs.edit().putString(KEY, updated.joinToString(SEP)).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private fun raw(): List<String> = prefs.getString(KEY, null)
        ?.split(SEP)
        ?.filter { it.isNotBlank() }
        .orEmpty()

    private companion object {
        const val PREFS = "search_history"
        const val KEY = "keywords"
        const val SEP = "\n"
        const val MAX = 10
    }
}
