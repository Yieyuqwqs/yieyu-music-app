package com.yieyu.music

import com.yieyu.core.domain.repository.CredentialUse
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccount
import com.yieyu.core.domain.repository.PlatformAccountState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 登录后同步歌单的纯逻辑：同名复用不堆副本、实数账与完成文案 */
class PlaylistSyncTest {

    @Test
    fun writePlan_reusesSameNameWithoutSuffix() {
        val plan = playlistSyncWritePlan("我喜欢的音乐", setOf("我喜欢的音乐", "通勤"))
        assertEquals("我喜欢的音乐", plan.name)
        assertTrue(plan.reuseExisting)
    }

    @Test
    fun writePlan_newNameCreates() {
        val plan = playlistSyncWritePlan("  通勤  ", setOf("我喜欢的音乐"))
        assertEquals("通勤", plan.name)
        assertFalse(plan.reuseExisting)
    }

    @Test
    fun writePlan_blankNameFallsBack() {
        val plan = playlistSyncWritePlan("   ", emptySet())
        assertEquals("未命名歌单", plan.name)
        assertFalse(plan.reuseExisting)
    }

    @Test
    fun summary_plusAccumulatesCountsAndFailures() {
        val total = PlaylistSyncSummary(1, 100, 80, 2) +
            PlaylistSyncSummary(failedNames = listOf("坏单")) +
            PlaylistSyncSummary(1, 50, 0, 0)
        assertEquals(2, total.syncedPlaylists)
        assertEquals(150, total.totalSongs)
        assertEquals(80, total.addedSongs)
        assertEquals(2, total.missingSongs)
        assertEquals(listOf("坏单"), total.failedNames)
    }

    @Test
    fun summaryMessage_reportsRealCounts() {
        val message = playlistSyncSummaryMessage(
            "网易云",
            PlaylistSyncSummary(
                syncedPlaylists = 3,
                totalSongs = 320,
                addedSongs = 45,
                missingSongs = 4,
                failedNames = listOf("坏单"),
            ),
        )
        assertEquals(
            "已同步 3 个网易云歌单，共 320 首，新增 45 首，" +
                "4 首下架/超上限没拿到，失败 1 个（坏单）",
            message,
        )
    }

    @Test
    fun summaryMessage_emptyAccount() {
        assertEquals(
            "QQ音乐账号下没有歌单，没什么可同步的",
            playlistSyncSummaryMessage("QQ音乐", PlaylistSyncSummary()),
        )
    }

    @Test
    fun summaryMessage_allFailedNamesThem() {
        val message = playlistSyncSummaryMessage(
            "酷狗",
            PlaylistSyncSummary(failedNames = listOf("甲", "乙")),
        )
        assertTrue(message.contains("同步失败 2 个（甲、乙）"))
    }

    @Test
    fun autoSyncPending_loggedInOnlyOncePerProcess() {
        val accounts = mapOf(
            MusicPlatform.NETEASE to PlatformAccount(
                MusicPlatform.NETEASE, PlatformAccountState.LOGGED_IN,
            ),
            MusicPlatform.QQ to PlatformAccount(
                MusicPlatform.QQ, PlatformAccountState.LOGGED_IN,
            ),
            MusicPlatform.KUGOU to PlatformAccount(
                MusicPlatform.KUGOU, PlatformAccountState.EXPIRED,
            ),
            MusicPlatform.KUWO to PlatformAccount(
                MusicPlatform.KUWO, PlatformAccountState.LOGGED_IN,
            ),
        )
        val uses = mapOf(
            MusicPlatform.KUWO to CredentialUse(allowSyncPlaylists = false),
        )
        // 已登录+开关开才进名单；过期、关开关不进
        assertEquals(
            listOf(MusicPlatform.NETEASE, MusicPlatform.QQ),
            autoSyncPending(accounts, uses, emptySet()),
        )
        // 本次进程自动跑过的平台不再进名单（手动按钮不受此限）
        assertEquals(
            listOf(MusicPlatform.QQ),
            autoSyncPending(accounts, uses, setOf(MusicPlatform.NETEASE)),
        )
        assertEquals(
            emptyList<MusicPlatform>(),
            autoSyncPending(
                accounts, uses,
                setOf(MusicPlatform.NETEASE, MusicPlatform.QQ),
            ),
        )
    }
}
