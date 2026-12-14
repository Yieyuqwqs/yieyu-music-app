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
}
