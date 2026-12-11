package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceSceneTest {

    private val config = DeviceSceneConfig(
        autoSwitch = true,
        bluetoothAssignments = mapOf("AirPods" to SceneKind.HEADPHONE),
    )

    @Test
    fun sceneFor_wiredAndSpeakerDeterministic() {
        assertEquals(
            SceneKind.HEADPHONE,
            DeviceSceneLogic.sceneFor(OutputKind.WIRED_HEADPHONE, "耳机", config),
        )
        assertEquals(
            SceneKind.SPEAKER,
            DeviceSceneLogic.sceneFor(OutputKind.BUILTIN_SPEAKER, "外放", config),
        )
    }

    @Test
    fun sceneFor_bluetoothNeedsAssignment_noGuessing() {
        assertEquals(
            SceneKind.HEADPHONE,
            DeviceSceneLogic.sceneFor(OutputKind.BLUETOOTH, "AirPods", config),
        )
        assertNull(
            DeviceSceneLogic.sceneFor(OutputKind.BLUETOOTH, "陌生音箱", config),
        )
        assertNull(DeviceSceneLogic.sceneFor(OutputKind.BLUETOOTH, null, config))
        assertNull(DeviceSceneLogic.sceneFor(OutputKind.OTHER, "HDMI", config))
    }

    @Test
    fun transition_captureAndApply() {
        val t = DeviceSceneLogic.transition(
            SceneKind.HEADPHONE, SceneKind.SPEAKER, autoSwitch = true,
        )
        assertEquals(SceneKind.HEADPHONE, t.captureInto)
        assertEquals(SceneKind.SPEAKER, t.apply)
    }

    @Test
    fun transition_coldStartAppliesWithoutCapture() {
        val t = DeviceSceneLogic.transition(null, SceneKind.HEADPHONE, true)
        assertNull(t.captureInto)
        assertEquals(SceneKind.HEADPHONE, t.apply)
    }

    @Test
    fun transition_noOps() {
        // 自动切换关
        assertNull(
            DeviceSceneLogic.transition(
                SceneKind.HEADPHONE, SceneKind.SPEAKER, autoSwitch = false,
            ).apply,
        )
        // 同场景
        assertNull(
            DeviceSceneLogic.transition(
                SceneKind.HEADPHONE, SceneKind.HEADPHONE, autoSwitch = true,
            ).apply,
        )
        // 切到不参与场景的设备：不捕获也不套用，保持原样
        val t = DeviceSceneLogic.transition(
            SceneKind.HEADPHONE, null, autoSwitch = true,
        )
        assertNull(t.captureInto)
        assertNull(t.apply)
    }

    @Test
    fun codec_roundTrip() {
        val original = DeviceSceneConfig(
            autoSwitch = true,
            headphone = SceneProfile(
                gain = 0.8f,
                eqEnabled = true,
                eqGainsDb = List(31) { it * 0.1f - 1f },
                eqPresetName = "BASS",
            ),
            speaker = SceneProfile(gain = 1.2f, eqCustomName = "客厅.大=声"),
            bluetoothAssignments = mapOf(
                "AirPods Pro" to SceneKind.HEADPHONE,
                "HomePod.客厅" to SceneKind.SPEAKER,
            ),
        )
        val decoded = DeviceSceneCodec.decode(DeviceSceneCodec.encode(original))
        assertEquals(true, decoded.autoSwitch)
        assertEquals(0.8f, decoded.headphone.gain, 0.001f)
        assertEquals(true, decoded.headphone.eqEnabled)
        assertEquals("BASS", decoded.headphone.eqPresetName)
        assertEquals(31, decoded.headphone.eqGainsDb.size)
        assertEquals(
            original.headphone.eqGainsDb[30],
            decoded.headphone.eqGainsDb[30],
            0.001f,
        )
        assertEquals(1.2f, decoded.speaker.gain, 0.001f)
        assertEquals("客厅.大=声", decoded.speaker.eqCustomName)
        assertEquals(original.bluetoothAssignments, decoded.bluetoothAssignments)
    }

    @Test
    fun codec_dirtyInput_defaults() {
        val decoded = DeviceSceneCodec.decode("garbage\nheadphone.gain=NaN")
        assertEquals(false, decoded.autoSwitch)
        assertEquals(1f, decoded.headphone.gain, 0.001f)
        assertEquals(31, decoded.headphone.eqGainsDb.size)
    }

    @Test
    fun profile_normalizedClamps() {
        val p = SceneProfile(
            gain = 99f,
            eqGainsDb = listOf(99f, Float.NaN),
        ).normalized()
        assertEquals(SceneProfile.MAX_GAIN, p.gain, 0.001f)
        assertEquals(31, p.eqGainsDb.size)
        assertEquals(SceneProfile.EQ_MAX_DB, p.eqGainsDb[0], 0.001f)
        assertEquals(0f, p.eqGainsDb[1], 0.001f)
    }
}
