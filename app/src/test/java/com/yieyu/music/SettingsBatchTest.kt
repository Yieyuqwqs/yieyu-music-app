package com.yieyu.music

import com.yieyu.core.domain.repository.ResolveChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.yieyu.core.ui.settingsSectionTitleVisible
import com.yieyu.core.ui.settingsErrorMessage

/** 设置批回归：搜索关键词找得到、展开按钮说全名、三通道全关有警告、
 * 空标题段不渲染、错误文案只给人话（技术原文进 logcat 不进 Toast）。 */
class SettingsBatchTest {

    private fun keywordsOf(page: SettingsPage): String =
        SETTINGS_GROUPS.flatMap { it.entries }
            .first { it.page == page }
            .keywords

    @Test
    fun searchKeywords_coverAirWallpaperClearBackgroundAndImport() {
        assertTrue(keywordsOf(SettingsPage.PLAYBACK).contains("空气感"))
        assertTrue(keywordsOf(SettingsPage.THEME).contains("动态壁纸"))
        assertTrue(keywordsOf(SettingsPage.THEME).contains("清除背景"))
        assertTrue(keywordsOf(SettingsPage.THEME).contains("导入"))
        assertTrue(keywordsOf(SettingsPage.CACHE).contains("清除背景"))
        assertTrue(keywordsOf(SettingsPage.CACHE).contains("动态壁纸"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("导入"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("内置服务"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("自定义网关"))
        assertTrue(keywordsOf(SettingsPage.BACKUP).contains("导入"))
        assertTrue(keywordsOf(SettingsPage.LISTEN_TOGETHER).contains("一起听歌"))
        assertTrue(keywordsOf(SettingsPage.LISTEN_TOGETHER).contains("房间码"))
        assertTrue(keywordsOf(SettingsPage.PLAYBACK).contains("均衡器"))
        assertTrue(keywordsOf(SettingsPage.LYRIC_APP).contains("歌词设置"))
        assertTrue(keywordsOf(SettingsPage.LYRIC_APP).contains("当前行高亮"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("解析器"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("自定义源"))
        assertTrue(keywordsOf(SettingsPage.RESOLVER).contains("解析通道"))
    }

    @Test
    fun resolveExpandButton_gatewaySaysCustomGatewayNotScript() {
        assertEquals(
            "自定义网关 · 展开",
            resolveExpandButtonLabel(ResolveChannel.GATEWAY, expanded = false),
        )
        assertEquals(
            "自定义网关 · 收起",
            resolveExpandButtonLabel(ResolveChannel.GATEWAY, expanded = true),
        )
        assertEquals(
            "脚本设置 · 展开",
            resolveExpandButtonLabel(ResolveChannel.CUSTOM, expanded = false),
        )
    }

    @Test
    fun allChannelsOffWarning_saysConsequenceAndFix() {
        assertTrue(ALL_RESOLVE_CHANNELS_OFF_WARNING.contains("三个解析通道都关了"))
        assertTrue(ALL_RESOLVE_CHANNELS_OFF_WARNING.contains("取不到播放地址"))
        assertTrue(ALL_RESOLVE_CHANNELS_OFF_WARNING.contains("至少打开一个"))
    }

    @Test
    fun emptySectionTitle_notRendered() {
        assertFalse(settingsSectionTitleVisible(""))
        assertFalse(settingsSectionTitleVisible("   "))
        assertTrue(settingsSectionTitleVisible("音效"))
    }

    @Test
    fun clearBackgroundLabel_fullName() {
        assertEquals("清除背景图与视频壁纸", CLEAR_BACKGROUND_LABEL)
    }

    @Test
    fun settingsErrorMessage_humanOnlyTechnicalStaysOut() {
        val technical = IllegalStateException("SocketTimeoutException: /10.0.0.1:1101")
        val shown = settingsErrorMessage("没取到播放地址，检查网络再试", technical)
        assertEquals("没取到播放地址，检查网络再试", shown)
        assertFalse(shown.contains("SocketTimeout"))
        assertFalse(shown.contains("10.0.0.1"))
        assertEquals(
            "换一张图再试",
            settingsErrorMessage("换一张图再试", detail = "decode failed: bad chunk"),
        )
        assertEquals("稍后再试", settingsErrorMessage("稍后再试"))
    }
}
