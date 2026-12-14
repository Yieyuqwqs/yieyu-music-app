package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StemSeparationTest {

    // 2026-12-14 云端实测下载的 sherpa-onnx Spleeter 2-stem fp16 真值
    @Test
    fun fastTierManifestMatchesMeasuredModelFiles() {
        val fast = StemModelTier.FAST_SPLEETER_2STEM
        assertTrue(fast.available)
        assertEquals(2, fast.files.size)
        assertEquals(39_362_041L, fast.downloadBytes)
        assertEquals(
            setOf("vocals.fp16.onnx", "accompaniment.fp16.onnx"),
            fast.files.map { it.name }.toSet(),
        )
        assertTrue(fast.files.all { StemSeparation.isSha256Hex(it.sha256) })
        assertTrue(fast.files.all { it.url.startsWith("https://") })
        assertTrue(StemSeparation.manifestProblems(fast).isEmpty())
    }

    @Test
    fun highTierIsHonestlyUnavailableUntilWeightsPublished() {
        val high = StemModelTier.HIGH_UVR_MDX
        assertFalse(high.available)
        assertEquals(0L, high.downloadBytes)
        assertTrue(StemSeparation.manifestProblems(high).isNotEmpty())
    }

    @Test
    fun onlyLocalOrDownloadedSongsAreEligible() {
        assertTrue(StemSeparation.eligible(StemSourceKind.LOCAL_FILE))
        assertTrue(StemSeparation.eligible(StemSourceKind.DOWNLOADED_FILE))
        assertFalse(StemSeparation.eligible(StemSourceKind.ONLINE_STREAM))
    }

    @Test
    fun cacheDirNameIsStableAndScopedByContentAndTier() {
        val hash = "a".repeat(64)
        val name = StemSeparation.cacheDirName(hash, StemModelTier.FAST_SPLEETER_2STEM)
        assertEquals(name, StemSeparation.cacheDirName(hash, StemModelTier.FAST_SPLEETER_2STEM))
        assertTrue(name!!.contains(hash.take(16)))
        assertTrue(
            name != StemSeparation.cacheDirName("b".repeat(64), StemModelTier.FAST_SPLEETER_2STEM),
        )
        assertTrue(
            name != StemSeparation.cacheDirName(hash, StemModelTier.HIGH_UVR_MDX),
        )
    }

    @Test
    fun cacheDirNameRejectsMalformedContentHash() {
        val tier = StemModelTier.FAST_SPLEETER_2STEM
        assertNull(StemSeparation.cacheDirName("", tier))
        assertNull(StemSeparation.cacheDirName("abc", tier))
        assertNull(StemSeparation.cacheDirName("A".repeat(64), tier))
        assertNull(StemSeparation.cacheDirName("g".repeat(64), tier))
        assertNull(StemSeparation.cacheDirName("../" + "a".repeat(61), tier))
    }

    @Test
    fun evictionPlanIsEmptyUnderBudget() {
        val entries = listOf(
            StemSeparation.CacheEntry("a", 100L, 1L),
            StemSeparation.CacheEntry("b", 100L, 2L),
        )
        assertTrue(StemSeparation.evictionPlan(entries, 200L, emptySet()).isEmpty())
        assertTrue(StemSeparation.evictionPlan(emptyList(), 0L, emptySet()).isEmpty())
    }

    @Test
    fun evictionPlanDropsOldestFirstUntilBudgetFits() {
        val entries = listOf(
            StemSeparation.CacheEntry("new", 100L, 30L),
            StemSeparation.CacheEntry("old", 100L, 10L),
            StemSeparation.CacheEntry("mid", 100L, 20L),
        )
        assertEquals(
            listOf("old"),
            StemSeparation.evictionPlan(entries, 200L, emptySet()),
        )
        assertEquals(
            listOf("old", "mid"),
            StemSeparation.evictionPlan(entries, 100L, emptySet()),
        )
    }

    @Test
    fun evictionPlanNeverDropsProtectedEntries() {
        val entries = listOf(
            StemSeparation.CacheEntry("playing", 100L, 10L),
            StemSeparation.CacheEntry("other", 100L, 20L),
        )
        assertEquals(
            listOf("other"),
            StemSeparation.evictionPlan(entries, 100L, setOf("playing")),
        )
    }

    @Test
    fun estimatedCacheBytesCoversBothStems() {
        assertEquals(0L, StemSeparation.estimatedCacheBytes(0L))
        // 双轨各 256kbps AAC，4 分钟歌约 15.4MB
        assertEquals(15_360_000L, StemSeparation.estimatedCacheBytes(240_000L))
        assertTrue(
            StemSeparation.estimatedCacheBytes(60_000L) <
                StemSeparation.estimatedCacheBytes(240_000L),
        )
    }

    @Test
    fun classifyPrefersLocalThenDownloadedThenOnline() {
        assertEquals(
            StemSourceKind.LOCAL_FILE,
            StemSeparation.classify(isLocalFile = true, hasDownloadedFile = true),
        )
        assertEquals(
            StemSourceKind.LOCAL_FILE,
            StemSeparation.classify(isLocalFile = true, hasDownloadedFile = false),
        )
        assertEquals(
            StemSourceKind.DOWNLOADED_FILE,
            StemSeparation.classify(isLocalFile = false, hasDownloadedFile = true),
        )
        assertEquals(
            StemSourceKind.ONLINE_STREAM,
            StemSeparation.classify(isLocalFile = false, hasDownloadedFile = false),
        )
    }

    @Test
    fun durationCapRejectsOnlyKnownOverlongSongs() {
        assertNull(StemSeparation.durationProblem(0L))
        assertNull(StemSeparation.durationProblem(StemSeparation.MAX_DURATION_MS))
        assertTrue(
            StemSeparation.durationProblem(StemSeparation.MAX_DURATION_MS + 1)!!
                .contains("5 分钟"),
        )
        assertEquals(13_230_000L, StemSeparation.maxFrames(44_100))
        assertEquals(0L, StemSeparation.maxFrames(0))
    }

    @Test
    fun phaseProgressJoinsPhasesWithoutGaps() {
        assertEquals(0f, StemSeparation.phaseProgress(StemPhase.HASHING, 0f), 0.001f)
        assertEquals(
            StemSeparation.phaseProgress(StemPhase.HASHING, 1f),
            StemSeparation.phaseProgress(StemPhase.DECODING, 0f),
            0.001f,
        )
        assertEquals(
            StemSeparation.phaseProgress(StemPhase.SEPARATING, 1f),
            StemSeparation.phaseProgress(StemPhase.ENCODING, 0f),
            0.001f,
        )
        assertEquals(1f, StemSeparation.phaseProgress(StemPhase.ENCODING, 1f), 0.001f)
        assertEquals(
            0.2f,
            StemSeparation.phaseProgress(StemPhase.DECODING, 2f),
            0.001f,
        )
    }

    @Test
    fun stemCacheUriAndTitlesAreRecognised() {
        assertTrue(
            StemSeparation.isStemCacheUri(
                "file:///data/files/stem-cache/x/vocals.m4a",
            ),
        )
        assertFalse(
            StemSeparation.isStemCacheUri("content://media/external/audio/1"),
        )
        assertEquals("起风了（人声）", StemSeparation.stemTitle("起风了", StemTrack.VOCALS))
        assertEquals(
            "起风了（伴奏）",
            StemSeparation.stemTitle("起风了", StemTrack.ACCOMPANIMENT),
        )
        assertEquals("vocals.m4a", StemTrack.VOCALS.fileName)
        assertEquals("accompaniment.m4a", StemTrack.ACCOMPANIMENT.fileName)
        assertNull(StemPlaybackChoice.ORIGINAL.track)
        assertEquals(StemTrack.VOCALS, StemPlaybackChoice.VOCALS.track)
    }

    private fun sampleMeta() = StemSeparation.CacheMeta(
        contentSha256 = "a".repeat(64),
        modelVersion = StemModelTier.FAST_SPLEETER_2STEM.modelVersion,
        title = "起风了 \"live\" \\ 测试\n第二行",
        artist = "买辣椒也用券",
        durationMs = 261_000L,
        sampleRate = 44_100,
        createdAtMs = 1_700_000_000_000L,
        lastUsedMs = 1_700_000_100_000L,
        vocalsBytes = 8_621_660L,
        accompanimentBytes = 8_621_661L,
        sourceKind = StemSourceKind.DOWNLOADED_FILE,
    )

    @Test
    fun metaRoundTripsThroughJsonWithEscapes() {
        val meta = sampleMeta()
        assertEquals(meta, StemSeparation.decodeMeta(StemSeparation.encodeMeta(meta)))
        assertNull(StemSeparation.decodeMeta(""))
        assertNull(StemSeparation.decodeMeta("{}"))
        assertNull(StemSeparation.decodeMeta("{\"version\":1}"))
    }

    @Test
    fun cacheCompleteRequiresExactStemBytes() {
        val meta = sampleMeta()
        assertTrue(
            StemSeparation.cacheComplete(meta, meta.vocalsBytes, meta.accompanimentBytes),
        )
        assertFalse(StemSeparation.cacheComplete(null, 1L, 1L))
        assertFalse(
            StemSeparation.cacheComplete(meta, meta.vocalsBytes - 1, meta.accompanimentBytes),
        )
        assertFalse(
            StemSeparation.cacheComplete(meta, meta.vocalsBytes, 0L),
        )
        assertFalse(
            StemSeparation.cacheComplete(
                meta.copy(version = StemSeparation.META_VERSION + 1),
                meta.vocalsBytes,
                meta.accompanimentBytes,
            ),
        )
    }

    @Test
    fun resampleLinearMatchesHostMeasuredFormula() {
        // 48k→44.1k 主机真音频镜像同公式：帧数按比例、端点与中点线性插值
        val input = FloatArray(480 * 2) { it / 960f }
        val out = StemSeparation.resampleLinear(input, 2, 48_000, 44_100)
        assertEquals(441 * 2, out.size)
        assertEquals(input[0], out[0], 0.0001f)
        assertEquals(input[2], out[2], 0.01f)
        val mono = StemSeparation.resampleLinear(
            floatArrayOf(0f, 1f, 0f, -1f), 1, 44_100, 22_050,
        )
        assertEquals(2, mono.size)
        assertEquals(0f, mono[0], 0.0001f)
        assertEquals(0f, mono[1], 0.0001f)
        val same = floatArrayOf(0.5f, -0.5f)
        assertTrue(StemSeparation.resampleLinear(same, 2, 44_100, 44_100) === same)
        assertTrue(StemSeparation.resampleLinear(same, 2, 0, 44_100) === same)
    }

    @Test
    fun cacheBudgetHoldsDozensOfSongs() {
        assertTrue(
            StemSeparation.CACHE_BUDGET_BYTES /
                StemSeparation.estimatedCacheBytes(240_000L) >= 30L,
        )
    }
}
