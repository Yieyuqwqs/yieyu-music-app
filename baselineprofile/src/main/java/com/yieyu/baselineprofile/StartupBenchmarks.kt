package com.yieyu.baselineprofile

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MemoryUsageMetric
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 冷启动基准：无编译与 Baseline Profile 两档对照，实数以真机报告为准。 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmarks {
    @get:Rule
    val rule = MacrobenchmarkRule()

    @Test
    fun startupNoCompilation() = startup(CompilationMode.None())

    @Test
    fun startupBaselineProfile() = startup(CompilationMode.Partial())

    /** 首帧后帧时与内存基线：真机跑出 p50/p90/p99 帧时与峰值内存，
     * 与冷启动两档同报告对照，性能优化拿实数验收不靠体感。 */
    @OptIn(ExperimentalMetricApi::class)
    @Test
    fun frameAndMemoryBaseline() = rule.measureRepeated(
        packageName = "com.yieyu.musicplayer",
        metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Max)),
        compilationMode = CompilationMode.Partial(),
        startupMode = StartupMode.COLD,
        iterations = 5,
    ) {
        pressHome()
        startActivityAndWait()
        device.waitForIdle()
    }

    private fun startup(compilationMode: CompilationMode) = rule.measureRepeated(
        packageName = "com.yieyu.musicplayer",
        metrics = listOf(StartupTimingMetric()),
        compilationMode = compilationMode,
        startupMode = StartupMode.COLD,
        iterations = 5,
    ) {
        pressHome()
        startActivityAndWait()
    }
}
