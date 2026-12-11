package com.yieyu.core.domain.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 防篡改降级判定：只有「非 debug + 签名确凿不符」才摘凭据头。
 * 注入框架（LSPosed/Xposed/Frida）/调试器是软信号，根本不进
 * 判定函数——Lyricon 歌词推送要求用户装 LSPosed，拿注入特征
 * 降级会让玩机用户解析全灭（2026-12-12「放不了歌」真机报告）。
 */
class SecurityStateTest {

    @Test
    fun signatureMismatch_release_compromised() {
        assertTrue(SecurityState.decideCompromised(debuggable = false, signatureMatches = false))
    }

    @Test
    fun signatureMatches_release_notCompromised() {
        assertFalse(SecurityState.decideCompromised(debuggable = false, signatureMatches = true))
    }

    @Test
    fun signatureUnjudged_release_notCompromised() {
        // 未注入预期指纹 / 读不到证书 = 未判定，宁可放过不可误杀
        assertFalse(SecurityState.decideCompromised(debuggable = false, signatureMatches = null))
    }

    @Test
    fun debug_neverCompromised() {
        // debug 永不降级：本地签名与正式指纹必然不同
        assertFalse(SecurityState.decideCompromised(debuggable = true, signatureMatches = false))
        assertFalse(SecurityState.decideCompromised(debuggable = true, signatureMatches = null))
        assertFalse(SecurityState.decideCompromised(debuggable = true, signatureMatches = true))
    }
}
