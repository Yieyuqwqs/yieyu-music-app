package com.yieyu.feature.player

import com.yieyu.core.domain.model.MonoMode
import com.yieyu.core.domain.repository.AudioEffectOptions
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 调音状态两层恢复：进程内快照优先（含 HRTF 实际开关），冷启动用持久化参数
 * 且 HRTF 不自动开；IR 来源以持久化为准覆盖旧快照；EQ 曲线防御性拷贝，
 * 外部改数组不能污染快照（否则面板显示与实际音效悄悄不一致）。
 */
class TuningStateStoreTest {

    /** 快照是进程单例且无清空入口，测试间用反射复位，避免用例互相污染 */
    private fun resetSnapshot() {
        val field = TuningStateStore::class.java.getDeclaredField("snapshot")
        field.isAccessible = true
        field.set(TuningStateStore, null)
    }

    @Before
    fun setUp() = resetSnapshot()

    @After
    fun tearDown() = resetSnapshot()

    @Test
    fun coldStart_noSnapshotNoPersisted_returnsStateUnchanged() {
        val state = PlayerUiState()
        assertSame(state, TuningStateStore.restoreInto(state, persisted = null))
    }

    @Test
    fun coldStart_restoresPersistedButHrtfStaysOff() {
        val persisted = AudioEffectOptions(
            eqEnabled = true,
            eqPresetName = "BASS",
            eqGainsDb = List(31) { 1f },
            vinylEnabled = true,
            reverbPreset = 3,
            surroundMode = 2,
            hiresTarget = 192_000,
            hrtfWanted = true,
            monoMode = 2,
            channelBalance = 0.5f,
        )
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertTrue(restored.eqEnabled)
        assertEquals(EqPreset.BASS, restored.eqPreset)
        assertArrayEquals(FloatArray(31) { 1f }, restored.eqGains, 0f)
        assertTrue(restored.vinylEnabled)
        assertEquals(3, restored.reverbPreset)
        assertEquals(2, restored.surroundMode)
        assertEquals(192_000, restored.hiresTarget)
        // HRTF 重启不自动开传感器：哪怕上次开着，开关也显示关（提示走 pending）
        assertFalse(restored.hrtfEnabled)
        assertEquals(MonoMode.RIGHT, restored.monoMode)
        assertEquals(0.5f, restored.channelBalance, 0f)
    }

    @Test
    fun coldStart_unknownPresetNameFallsBackToOff() {
        val persisted = AudioEffectOptions(eqPresetName = "不存在的预设")
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertEquals(EqPreset.OFF, restored.eqPreset)
    }

    @Test
    fun snapshot_takesPriorityOverPersisted() {
        TuningStateStore.save(
            PlayerUiState(eqEnabled = true, reverbPreset = 5, hrtfEnabled = true),
        )
        val persisted = AudioEffectOptions(eqEnabled = false, reverbPreset = 1)
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertTrue(restored.eqEnabled)
        assertEquals(5, restored.reverbPreset)
        // 进程内快照含 HRTF 实际开关（没死进程就还是开着的）
        assertTrue(restored.hrtfEnabled)
    }

    @Test
    fun snapshot_irSourceOverriddenByPersisted() {
        TuningStateStore.save(
            PlayerUiState(irSourceKind = 0, irLabel = null, reverbWet = 0.35f, reverbDry = 1f),
        )
        // 设置页刚切了导入 IR 并落盘：快照是切换前的，以持久化为准
        val persisted = AudioEffectOptions(
            irSourceKind = 2,
            irImportedName = "我的大厅",
            reverbWet = 0.6f,
            reverbDry = 0.8f,
        )
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertEquals(2, restored.irSourceKind)
        assertEquals("我的大厅", restored.irLabel)
        assertEquals(0.6f, restored.reverbWet, 0f)
        assertEquals(0.8f, restored.reverbDry, 0f)
    }

    @Test
    fun snapshot_builtinIrKeepsSnapshotWetDry() {
        TuningStateStore.save(
            PlayerUiState(irSourceKind = 1, irLabel = "旧场馆", reverbWet = 0.5f),
        )
        val persisted = AudioEffectOptions(irSourceKind = 0, reverbWet = 0.9f)
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertEquals(0, restored.irSourceKind)
        assertNull(restored.irLabel)
        // 内置房间时干湿是面板调的，不被持久化覆盖
        assertEquals(0.5f, restored.reverbWet, 0f)
    }

    @Test
    fun coldStart_synthIrLabelResolvedFromLibrary() {
        val persisted = AudioEffectOptions(irSourceKind = 1, irSynthId = "studio")
        val restored = TuningStateStore.restoreInto(PlayerUiState(), persisted)
        assertEquals("录音棚小厅", restored.irLabel)
        // 未知场馆 id 不编造名字
        val unknown = TuningStateStore.restoreInto(
            PlayerUiState(),
            AudioEffectOptions(irSourceKind = 1, irSynthId = "nope"),
        )
        assertNull(unknown.irLabel)
    }

    @Test
    fun save_eqGainsDefensivelyCopiedBothWays() {
        val gains = FloatArray(31) { 2f }
        TuningStateStore.save(PlayerUiState(eqGains = gains))
        gains[0] = 99f
        val restored = TuningStateStore.restoreInto(PlayerUiState())
        assertEquals(2f, restored.eqGains[0], 0f)
        // 恢复出的数组改了也不能污染快照
        restored.eqGains[0] = 77f
        val again = TuningStateStore.restoreInto(PlayerUiState())
        assertEquals(2f, again.eqGains[0], 0f)
    }
}
