package com.yieyu.music

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 版本更新比较：剥 v 前缀与预发布/构建后缀、按段比数字、段数不等补零；
 * 解析不了的版本号一律不算新版（宁可不提示，不能把用户导去装错包）。
 * 网络检查本身不在单测范围（真机/CI 网络不可控）。
 */
class UpdateCheckerTest {

    @Test
    fun isNewer_basicSegmentComparison() {
        assertTrue(UpdateChecker.isNewer("v1.0.2", "1.0.1"))
        assertTrue(UpdateChecker.isNewer("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isNewer("2.0.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewer("v1.0.1", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v0.9.9", "1.0.0"))
    }

    @Test
    fun isNewer_numericNotLexicographic() {
        // 10 > 9：按字符串比会反过来
        assertTrue(UpdateChecker.isNewer("v1.10.0", "1.9.0"))
        assertFalse(UpdateChecker.isNewer("v1.9.0", "1.10.0"))
    }

    @Test
    fun isNewer_missingSegmentsTreatedAsZero() {
        assertTrue(UpdateChecker.isNewer("v1.1", "1.0.9"))
        assertFalse(UpdateChecker.isNewer("v1.0", "1.0.0"))
        assertTrue(UpdateChecker.isNewer("v1.0.1", "1.0"))
    }

    @Test
    fun isNewer_stripsPrefixAndSuffixes() {
        assertTrue(UpdateChecker.isNewer("V1.0.2", "1.0.1"))
        assertTrue(UpdateChecker.isNewer(" v1.0.2 ", "1.0.1"))
        // 预发布/构建后缀不参与比较：1.0.2-beta 的核心版本仍高于 1.0.1
        assertTrue(UpdateChecker.isNewer("v1.0.2-beta.1", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v1.0.1+build42", "1.0.1"))
    }

    @Test
    fun isNewer_unparseableNeverNewer() {
        assertFalse(UpdateChecker.isNewer("latest", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v1.x.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v2.0.0", "unknown"))
    }
}
