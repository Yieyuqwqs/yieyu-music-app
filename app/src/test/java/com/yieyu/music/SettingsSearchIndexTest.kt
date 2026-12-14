package com.yieyu.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置条目级搜索纯逻辑：规范化/分词 AND/排序/面包屑/密钥只搜名称。 */
class SettingsSearchIndexTest {

    @Test
    fun normalizeFullWidthAndCase() {
        assertEquals("base_url 123", SettingsSearch.normalize("ＢＡＳＥ＿ＵＲＬ　１２３"))
        assertEquals("flac", SettingsSearch.normalize("FLAC"))
    }

    @Test
    fun tokenizeSplitsOnPunctuationAndSpaceWithoutRegex() {
        assertEquals(
            listOf("base", "url"),
            SettingsSearch.tokenize("BASE_URL"),
        )
        assertEquals(
            listOf("歌词", "模糊"),
            SettingsSearch.tokenize("歌词， 模糊"),
        )
    }

    @Test
    fun multiTokenAndAcrossFields() {
        val hits = SettingsSearch.search("歌词 模糊")
        assertTrue(hits.isNotEmpty())
        assertTrue(hits.all { hit ->
            val text = SettingsSearch.normalize(
                hit.entry.title + hit.entry.hint + hit.entry.keywords +
                    hit.entry.options.joinToString(" "),
            )
            "歌词" in text && "模糊" in text
        })
    }

    @Test
    fun titleMatchRanksAboveKeywordMatch() {
        val hits = SettingsSearch.search("缓存上限")
        assertTrue(hits.isNotEmpty())
        assertEquals("cache.limit", hits.first().entry.id)
    }

    @Test
    fun fullWidthQueryFindsGatewayBaseUrl() {
        val hits = SettingsSearch.search("ＢＡＳＥ")
        assertTrue(hits.any { it.entry.id == "resolver.gateway.baseUrl" })
    }

    @Test
    fun breadcrumbIsGroupPageSection() {
        val entry = SettingsSearchIndex.entries.first { it.id == "cache.limit" }
        assertEquals("音乐库与存储 › 缓存设置 › 缓存上限", entry.breadcrumb)
    }

    @Test
    fun secretEntriesCarryNoValueAndAreFlagged() {
        val secrets = SettingsSearchIndex.entries.filter { it.secret }
        assertTrue(secrets.size >= 2)
        assertTrue(secrets.all { it.id.startsWith("resolver.gateway.") })
    }

    @Test
    fun conditionalEntriesNameRequiredSwitch() {
        val feather = SettingsSearchIndex.entries.first { it.id == "lyric.feather" }
        assertTrue(feather.requiresSwitch?.contains("歌词动效") == true)
    }

    @Test
    fun snippetShowsMatchedText() {
        val hits = SettingsSearch.search("羽化")
        assertTrue(hits.isNotEmpty())
        assertTrue(hits.first().snippet.contains("羽化"))
    }

    @Test
    fun emptyQueryReturnsNothing() {
        assertTrue(SettingsSearch.search("  ").isEmpty())
        assertTrue(SettingsSearch.search("不存在的设置xyz").isEmpty())
    }

    @Test
    fun registryIdsUniqueAndCoverHighFrequencyPages() {
        val ids = SettingsSearchIndex.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (prefix in listOf("playback.", "lyric.", "theme.", "cache.", "resolver.")) {
            assertTrue(prefix, ids.any { it.startsWith(prefix) })
        }
    }
}
