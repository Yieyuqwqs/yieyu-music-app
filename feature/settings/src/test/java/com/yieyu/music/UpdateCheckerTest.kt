package com.yieyu.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 版本更新比较：剥 v 前缀与预发布/构建后缀、按段比数字、段数不等补零；解析不了的版本号一律不算新版（宁可不提示，
 * 不能把用户导去装错包）。网络检查本身不在单测范围（真机/CI 网络不可控）。 */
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

    private val splitAssets = listOf(
        ApkAsset("app-armeabi-v7a-release.apk", "https://example.invalid/v7"),
        ApkAsset("app-universal-release.apk", "https://example.invalid/universal"),
        ApkAsset("app-x86_64-release.apk", "https://example.invalid/x64"),
        ApkAsset("app-arm64-v8a-release.apk", "https://example.invalid/arm64"),
        ApkAsset("mapping.txt", "https://example.invalid/mapping"),
    )

    @Test
    fun selectApkAsset_deviceAbiWinsInSupportedOrder() {
        assertEquals(
            "app-arm64-v8a-release.apk",
            UpdateChecker.selectApkAsset(
                splitAssets, listOf("arm64-v8a", "armeabi-v7a"),
            )?.name,
        )
        assertEquals(
            "app-armeabi-v7a-release.apk",
            UpdateChecker.selectApkAsset(splitAssets, listOf("armeabi-v7a"))?.name,
        )
        assertEquals(
            "app-x86_64-release.apk",
            UpdateChecker.selectApkAsset(splitAssets, listOf("x86_64"))?.name,
        )
    }

    @Test
    fun selectApkAsset_unknownAbiFallsBackUniversalNeverWrongArch() {
        assertEquals(
            "app-universal-release.apk",
            UpdateChecker.selectApkAsset(splitAssets, listOf("riscv64"))?.name,
        )
        assertEquals(
            "app-universal-release.apk",
            UpdateChecker.selectApkAsset(splitAssets, emptyList())?.name,
        )
        // 只有错架构包时宁可不选，也不拿错包凑数
        assertNull(
            UpdateChecker.selectApkAsset(
                listOf(ApkAsset("app-x86_64-release.apk", "https://example.invalid/x")),
                listOf("arm64-v8a"),
            ),
        )
    }

    @Test
    fun selectApkAsset_legacyUniversalNameStillAccepted() {
        assertEquals(
            "app-release.apk",
            UpdateChecker.selectApkAsset(
                listOf(ApkAsset("app-release.apk", "https://example.invalid/legacy")),
                listOf("arm64-v8a"),
            )?.name,
        )
    }

    @Test
    fun parseCiRunNumber_fromReleaseNotes() {
        // CI publish 步 notes 原文形态
        assertEquals(
            754,
            UpdateChecker.parseCiRunNumber(
                "CI 最新包（非正式版）：commit f67c4bdae88df35fea76343819cad3222087eba9，run #754。versionName 不变",
            ),
        )
        assertEquals(753, UpdateChecker.parseCiRunNumber("run #753"))
        assertNull(UpdateChecker.parseCiRunNumber("没有编号的说明"))
        assertNull(UpdateChecker.parseCiRunNumber("run #"))
        assertNull(UpdateChecker.parseCiRunNumber("run #0"))
        assertNull(UpdateChecker.parseCiRunNumber(""))
    }

    @Test
    fun parseCiCommit_targetFirstThenNotes() {
        assertEquals(
            "f67c4bd",
            UpdateChecker.parseCiCommit(
                notes = "commit abcdef1234567，run #754",
                targetCommitish = "f67c4bdae88df35fea76343819cad3222087eba9",
            ),
        )
        assertEquals(
            "abcdef1",
            UpdateChecker.parseCiCommit(
                notes = "commit abcdef1234567，run #754",
                targetCommitish = "main",
            ),
        )
        assertNull(UpdateChecker.parseCiCommit("啥都没有", ""))
    }

    @Test
    fun verdict_byCiRunNumberUnknownNeverUpToDate() {
        assertEquals(UpdateVerdict.NEWER, UpdateChecker.verdict(754, 753))
        assertEquals(UpdateVerdict.UP_TO_DATE, UpdateChecker.verdict(753, 753))
        assertEquals(UpdateVerdict.UP_TO_DATE, UpdateChecker.verdict(752, 753))
        // 本地包编号 0 / 远端解析不出编号：比不出，不冒充已是最新
        assertEquals(UpdateVerdict.UNKNOWN, UpdateChecker.verdict(754, 0))
        assertEquals(UpdateVerdict.UNKNOWN, UpdateChecker.verdict(null, 753))
        assertEquals(UpdateVerdict.UNKNOWN, UpdateChecker.verdict(null, 0))
    }

    @Test
    fun relay_manifestRunAndDataGate() {
        // 中继清单 versionCode = run×10+ABI 偏移（7542 是 754 的 arm64 包）
        assertEquals(754, UpdateChecker.relayRemoteRun(7542))
        assertEquals(755, UpdateChecker.relayRemoteRun(7550))
        // 清单没填（0）/形态不对：无数据，回退 GitHub 直连
        assertNull(UpdateChecker.relayRemoteRun(0))
        assertNull(UpdateChecker.relayRemoteRun(9))
        assertTrue(
            UpdateChecker.relayHasData(
                7552,
                "https://github.com/Yieyuqwqs/yieyu-music-app/releases/" +
                    "download/ci-latest/app-arm64-v8a-release.apk",
            ),
        )
        assertFalse(UpdateChecker.relayHasData(0, "https://github.com/a.apk"))
        assertFalse(UpdateChecker.relayHasData(7552, "  "))
        // 中继清单被篡改形态：非 GitHub 域 / 明文 http / 带 userinfo 一律作废回退
        assertFalse(
            UpdateChecker.relayHasData(7552, "https://example.invalid/a.apk"),
        )
        assertFalse(
            UpdateChecker.relayHasData(7552, "http://github.com/a.apk"),
        )
        assertFalse(
            UpdateChecker.isTrustedUpdateUrl(
                "https://github.com@evil.invalid/a.apk",
            ),
        )
        assertTrue(
            UpdateChecker.isTrustedUpdateUrl(
                "https://release-assets.githubusercontent.com/x/a.apk",
            ),
        )
        // github.com 限定自有仓库 releases 路径：别人仓库/非 releases 一律拒
        assertTrue(
            UpdateChecker.isTrustedUpdateUrl(
                "https://github.com/Yieyuqwqs/yieyu-music-app/releases/" +
                    "download/ci-latest/app-arm64-v8a-release.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isTrustedUpdateUrl(
                "https://github.com/evil/yieyu-music-app/releases/" +
                    "download/ci-latest/app-arm64-v8a-release.apk",
            ),
        )
        assertFalse(
            UpdateChecker.isTrustedUpdateUrl(
                "https://github.com/Yieyuqwqs/yieyu-music-app/archive/" +
                    "refs/heads/main.zip",
            ),
        )
        assertFalse(
            UpdateChecker.isTrustedUpdateUrl(
                "https://github.com/Yieyuqwqs/yieyu-music-app/releases",
            ),
        )
    }

    @Test
    fun relay_cloudBaseUrlFromGatewayBase() {
        assertEquals(
            "http://host.invalid:18082",
            UpdateChecker.cloudBaseUrl("http://host.invalid:18083"),
        )
        assertEquals(
            "http://host.invalid:18082",
            UpdateChecker.cloudBaseUrl("http://host.invalid:8080"),
        )
    }

    @Test
    fun normalizeSha256_stripsPrefixAndRejectsBadShape() {
        val hex = "a".repeat(64)
        assertEquals(hex, UpdateChecker.normalizeSha256("sha256:$hex"))
        assertEquals(hex, UpdateChecker.normalizeSha256(hex.uppercase()))
        assertEquals(null, UpdateChecker.normalizeSha256(""))
        assertEquals(null, UpdateChecker.normalizeSha256("sha256:xyz"))
        assertEquals(null, UpdateChecker.normalizeSha256("g".repeat(64)))
    }

    @Test
    fun isNewer_unparseableNeverNewer() {
        assertFalse(UpdateChecker.isNewer("latest", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v1.x.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewer("v2.0.0", "unknown"))
    }
}
