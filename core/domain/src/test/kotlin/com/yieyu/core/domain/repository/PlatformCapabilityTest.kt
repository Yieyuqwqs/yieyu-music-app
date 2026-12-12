package com.yieyu.core.domain.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 平台能力诚实标注的契约：搜索等级 / 直连 / 登录方式 / 能力文案必须互相一致，
 * 不许出现「文案说能播、标志位说不能」或「未接入却给登录按钮」的假入口。
 * 能力事实本身以实测为准（见 MusicPlatform 注释），这里钉的是一致性不变量。
 */
class PlatformCapabilityTest {

    @Test
    fun apiValues_areUniqueAndStable() {
        val values = MusicPlatform.entries.map { it.apiValue }
        assertEquals(values.size, values.toSet().size)
        // apiValue 会进持久化与解析请求，改名等于老数据全失效，逐个钉住
        assertEquals(
            listOf("netease", "qq", "kugou", "kuwo", "joox", "fanqie", "qishui", "bilibili"),
            values,
        )
    }

    @Test
    fun searchable_matchesSearchLevel() {
        for (platform in MusicPlatform.entries) {
            assertEquals(
                platform.searchLevel != PlatformSearchLevel.NONE,
                platform.searchable,
            )
        }
        // 番茄无匿名路径：不可搜、不可解析、不可直连，文案如实标未接入
        val fanqie = MusicPlatform.FANQIE
        assertFalse(fanqie.searchable)
        assertFalse(fanqie.resolvable)
        assertFalse(fanqie.directPlay)
        assertTrue(fanqie.capabilityNote.contains("未接入"))
    }

    @Test
    fun scriptAndLyricFlags_matchRealImplementations() {
        // 脚本落雪码只有 wy/tx/kg/kw；歌词接口只有网易/QQ/酷狗/酷我
        val script = MusicPlatform.entries.filter { it.scriptResolvable }.toSet()
        assertEquals(
            setOf(
                MusicPlatform.NETEASE, MusicPlatform.QQ,
                MusicPlatform.KUGOU, MusicPlatform.KUWO,
            ),
            script,
        )
        assertEquals(script, MusicPlatform.entries.filter { it.hasLyric }.toSet())
        // 每个平台至少一条能用路径：可搜，或可解析，或如实未接入（番茄）
        for (platform in MusicPlatform.entries) {
            assertTrue(
                "${platform.label} 无搜索无解析又不标未接入",
                platform.searchable || platform.resolvable || platform.directPlay ||
                    platform.capabilityNote.contains("未接入"),
            )
        }
    }

    @Test
    fun capabilityNote_neverPromisesWhatFlagsDeny() {
        for (platform in MusicPlatform.entries) {
            assertTrue("${platform.label} 能力文案不能为空", platform.capabilityNote.isNotBlank())
            if (!platform.searchable) {
                assertTrue(
                    "${platform.label} 不可搜却在文案里承诺搜索",
                    !platform.capabilityNote.contains("可搜索"),
                )
            }
            if (platform.searchLevel == PlatformSearchLevel.DEGRADED) {
                assertTrue(
                    "${platform.label} 降级搜索必须在文案里明示受限",
                    platform.capabilityNote.contains("降级") ||
                        platform.capabilityNote.contains("受限"),
                )
            }
        }
    }

    @Test
    fun loginCapability_consistentWithPlatformReachability() {
        for (platform in MusicPlatform.entries) {
            val capability = platform.loginCapability()
            if (capability.methods.isEmpty()) {
                assertTrue(
                    "${platform.label} 无登录方式时必须说明原因",
                    !capability.note.isNullOrBlank(),
                )
            }
        }
        // 番茄没有登录路径，不给假按钮
        assertTrue(MusicPlatform.FANQIE.loginCapability().methods.isEmpty())
        // 汽水无官方网页版：只有扫码且标注实验性
        val qishui = MusicPlatform.QISHUI.loginCapability()
        assertEquals(setOf(PlatformLoginMethod.QR), qishui.methods)
        assertTrue(qishui.note!!.contains("实验性"))
        // 酷我无公开扫码：只有跳转登录
        assertEquals(
            setOf(PlatformLoginMethod.WEB),
            MusicPlatform.KUWO.loginCapability().methods,
        )
    }

    @Test
    fun account_isLoggedInOnlyWhenLoggedIn() {
        assertFalse(PlatformAccount(MusicPlatform.NETEASE).isLoggedIn)
        assertTrue(
            PlatformAccount(MusicPlatform.NETEASE, PlatformAccountState.LOGGED_IN).isLoggedIn,
        )
        // 过期不算登录：界面要引导重新登录，不能拿过期 cookie 去直连
        assertFalse(
            PlatformAccount(MusicPlatform.NETEASE, PlatformAccountState.EXPIRED).isLoggedIn,
        )
    }

    @Test
    fun normalizeMusicId_qqCaseSensitiveKugouLowercase() {
        // QQ songmid 大小写敏感，改小写就取不到链
        assertEquals("AbC123xYz", MusicPlatform.QQ.normalizeMusicId("  AbC123xYz "))
        // 酷狗 hash 服务端按小写比对
        assertEquals("abcdef0123", MusicPlatform.KUGOU.normalizeMusicId(" ABCDEF0123 "))
        // 其余平台原样（只去空白）
        assertEquals("12345", MusicPlatform.NETEASE.normalizeMusicId(" 12345 "))
        assertEquals("BV1xx411c7mD", MusicPlatform.BILIBILI.normalizeMusicId("BV1xx411c7mD"))
    }
}
