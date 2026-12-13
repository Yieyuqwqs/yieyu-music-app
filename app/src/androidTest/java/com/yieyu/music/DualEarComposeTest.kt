package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.yieyu.core.domain.model.EarSide
import com.yieyu.core.domain.model.Song
import com.yieyu.core.player.DualEarState
import com.yieyu.core.player.EarState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 双耳双歌 Compose UI 测试（官方 ui-test-junit4，云端模拟器跑）。
 *
 * 挂的是真 [EarCard] 控件与真 testTag，状态由测试替身按
 * DualEarPlayer 的公开语义推进（toggle 只翻本耳、next 只换本耳
 * 队列、音量/进度各走各的回调）。这里钉的是**界面接线独立性**：
 * 左右耳控件文案相同，历史上靠文案定位分不清、接错线也看不出来；
 * 播放器本体的独立性由 domain DualEarTest 与真机验收守。
 */
class DualEarComposeTest {

    @get:Rule
    val compose = createComposeRule()

    /** 状态替身：回调只改目标耳，另一耳原样保留（与播放器语义同形） */
    private class Harness {
        var state by mutableStateOf(
            DualEarState(
                left = ear("l1", "左耳歌"),
                right = ear("r1", "右耳歌"),
                active = true,
            ),
        )
        val events = mutableListOf<String>()

        private fun update(side: EarSide, transform: (EarState) -> EarState) {
            state = when (side) {
                EarSide.LEFT -> state.copy(left = transform(state.left))
                EarSide.RIGHT -> state.copy(right = transform(state.right))
            }
        }

        fun toggle(side: EarSide) {
            events += "toggle:${side.name}"
            update(side) { it.copy(isPlaying = !it.isPlaying) }
        }

        fun next(side: EarSide) {
            events += "next:${side.name}"
            // let 绑定当前歌再 copy：不依赖 safe-call 参数内对
            // 同一可空属性的 smart cast（那种写法编译存疑）
            update(side) { ear ->
                ear.song?.let { song ->
                    ear.copy(
                        song = song.copy(id = song.id + "+", title = song.title + "·下一首"),
                        queueIndex = ear.queueIndex + 1,
                        positionMs = 0L,
                    )
                } ?: ear
            }
        }

        fun volume(side: EarSide, value: Float) {
            events += "volume:${side.name}"
            update(side) { it.copy(volume = value) }
        }

        fun seek(side: EarSide, positionMs: Long) {
            events += "seek:${side.name}"
            update(side) { it.copy(positionMs = positionMs) }
        }

        companion object {
            fun ear(id: String, title: String) = EarState(
                song = Song(id = id, title = title, artist = "测试歌手", durationMs = 180_000L),
                isPlaying = true,
                positionMs = 30_000L,
                durationMs = 180_000L,
                volume = 0.8f,
                queueIndex = 0,
                queueSize = 3,
            )
        }
    }

    private fun setDualEarContent(harness: Harness) {
        compose.setContent {
            MaterialTheme {
                Column {
                    EarSide.entries.forEach { side ->
                        EarCard(
                            side = side,
                            state = harness.state.ear(side),
                            onPick = { harness.events += "pick:${side.name}" },
                            onToggle = { harness.toggle(side) },
                            onNext = { harness.next(side) },
                            onCycleMode = { harness.events += "mode:${side.name}" },
                            onVolume = { harness.volume(side, it) },
                            onSeek = { harness.seek(side, it) },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun toggleLeft_pausesOnlyLeft_thenToggleRight_pausesOnlyRight() {
        val harness = Harness()
        setDualEarContent(harness)
        compose.onNodeWithText("左耳歌").assertIsDisplayed()
        compose.onNodeWithText("右耳歌").assertIsDisplayed()

        compose.onNodeWithTag("dualEarToggle-LEFT").performClick()
        compose.runOnIdle {
            assertFalse(harness.state.left.isPlaying)
            assertTrue(harness.state.right.isPlaying)
            assertEquals(listOf("toggle:LEFT"), harness.events)
        }

        compose.onNodeWithTag("dualEarToggle-RIGHT").performClick()
        compose.runOnIdle {
            assertFalse(harness.state.left.isPlaying)
            assertFalse(harness.state.right.isPlaying)
            assertEquals(listOf("toggle:LEFT", "toggle:RIGHT"), harness.events)
        }
    }

    @Test
    fun nextAndVolumeLeft_leaveRightUntouched() {
        val harness = Harness()
        setDualEarContent(harness)
        val rightBefore = harness.state.right

        compose.onNodeWithTag("dualEarNext-LEFT").performClick()
        compose.onNodeWithTag("dualEarVolume-LEFT")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(0.3f) }

        compose.runOnIdle {
            assertEquals("左耳歌·下一首", harness.state.left.song?.title)
            assertEquals(1, harness.state.left.queueIndex)
            assertEquals(0.3f, harness.state.left.volume, 0.001f)
            assertEquals(rightBefore, harness.state.right)
            assertTrue(harness.events.none { it.endsWith(":RIGHT") })
        }
        compose.onNodeWithText("左耳歌·下一首").assertIsDisplayed()
        compose.onNodeWithText("右耳歌").assertIsDisplayed()
    }

    @Test
    fun seekRight_movesOnlyRightProgress() {
        val harness = Harness()
        setDualEarContent(harness)

        // 点进度条四分之三处：松手才 seek（跟手不跳），只动右耳
        compose.onNodeWithTag("dualEarProgress-RIGHT").performTouchInput {
            click(Offset(width * 0.75f, centerY))
        }

        compose.runOnIdle {
            assertTrue(harness.events.contains("seek:RIGHT"))
            assertTrue(harness.events.none { it.endsWith(":LEFT") })
            assertTrue(harness.state.right.positionMs > 90_000L)
            assertEquals(30_000L, harness.state.left.positionMs)
        }
    }
}
