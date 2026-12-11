package com.yieyu.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    private val airpods = DeviceProfile(
        deviceKey = "AA:BB:CC:DD:EE:FF",
        displayName = "AirPods Pro",
        keyIsAddress = true,
        profile = SceneProfile(gain = 0.8f, eqEnabled = true),
    )
    private val config = DeviceSceneConfig(
        autoSwitch = true,
        bluetoothAssignments = mapOf("AirPods Pro" to SceneKind.HEADPHONE),
        deviceProfiles = mapOf(airpods.deviceKey to airpods),
    )

    @Test
    fun deviceProfileWinsOverSceneAssignment() {
        val target = DeviceSceneLogic.targetFor(
            OutputKind.BLUETOOTH,
            deviceName = "AirPods Pro",
            deviceKey = airpods.deviceKey,
            config = config,
        )
        assertTrue(target is DeviceSceneLogic.ProfileTarget.Device)
        assertEquals(0.8f, target!!.profile.gain, 0.001f)
    }

    @Test
    fun noDeviceProfileFallsBackToScene_unknownDeviceNoGuess() {
        val scene = DeviceSceneLogic.targetFor(
            OutputKind.BLUETOOTH,
            deviceName = "AirPods Pro",
            deviceKey = "11:22:33:44:55:66",
            config = config,
        )
        assertTrue(scene is DeviceSceneLogic.ProfileTarget.Scene)

        assertNull(
            DeviceSceneLogic.targetFor(
                OutputKind.BLUETOOTH,
                deviceName = "陌生设备",
                deviceKey = "11:22:33:44:55:66",
                config = config,
            ),
        )
        assertNull(
            DeviceSceneLogic.targetFor(
                OutputKind.BLUETOOTH,
                deviceName = null,
                deviceKey = null,
                config = config,
            ),
        )
    }

    @Test
    fun twoHeadphonesSwitchProfiles_evenSameScene() {
        val other = DeviceProfile(
            deviceKey = "11:22:33:44:55:66",
            displayName = "另一副耳机",
            keyIsAddress = true,
            profile = SceneProfile(gain = 1.2f),
        )
        val both = config.withDeviceProfile(other)
        val first = DeviceSceneLogic.targetFor(
            OutputKind.BLUETOOTH, "AirPods Pro", airpods.deviceKey, both,
        )!!
        val second = DeviceSceneLogic.targetFor(
            OutputKind.BLUETOOTH, "另一副耳机", other.deviceKey, both,
        )!!
        val transition = DeviceSceneLogic.targetTransition(
            previousId = first.id,
            next = second,
            autoSwitch = true,
        )
        assertEquals(first.id, transition.captureIntoId)
        assertEquals(second.id, transition.apply!!.id)
        // 同一目标不重复套用；自动切换关时不动
        assertNull(
            DeviceSceneLogic.targetTransition(first.id, first, true).apply,
        )
        assertNull(
            DeviceSceneLogic.targetTransition(first.id, second, false).apply,
        )
    }

    @Test
    fun captureWritesBackToDevice_deletedProfileNotResurrected() {
        val captured = SceneProfile(gain = 1.5f)
        val updated = DeviceSceneLogic.captureInto(
            config,
            "dev:${airpods.deviceKey}",
            captured,
        )
        assertEquals(
            1.5f,
            updated.deviceProfiles.getValue(airpods.deviceKey).profile.gain,
            0.001f,
        )
        val deleted = config.withoutDeviceProfile(airpods.deviceKey)
        val after = DeviceSceneLogic.captureInto(
            deleted,
            "dev:${airpods.deviceKey}",
            captured,
        )
        assertTrue(after.deviceProfiles.isEmpty())
    }

    @Test
    fun codecRoundTripWithDeviceProfiles_andOldTextStillDecodes() {
        val decoded = DeviceSceneCodec.decode(DeviceSceneCodec.encode(config))
        assertEquals(config.normalized(), decoded)

        // 旧版本文本（没有 dev. 行）照常解码，专属档案为空
        val legacy = DeviceSceneCodec.decode(
            "auto=1\nheadphone.gain=0.800\nbt.AirPods=HEADPHONE",
        )
        assertTrue(legacy.autoSwitch)
        assertEquals(0.8f, legacy.headphone.gain, 0.001f)
        assertTrue(legacy.deviceProfiles.isEmpty())
    }

    @Test
    fun deviceKeyPrefersAddress_unidentifiableIsNull() {
        assertEquals(
            "AA:BB",
            DeviceProfile.keyOf(name = "耳机", address = " AA:BB "),
        )
        assertEquals("耳机", DeviceProfile.keyOf(name = " 耳机 ", address = ""))
        assertNull(DeviceProfile.keyOf(name = " ", address = null))
    }

    @Test
    fun gainContract_zeroNegativeNanFallBackToOne() {
        assertEquals(1f, SceneProfile(gain = 0f).normalized().gain, 0.001f)
        assertEquals(1f, SceneProfile(gain = -2f).normalized().gain, 0.001f)
        assertEquals(
            1f,
            SceneProfile(gain = Float.NaN).normalized().gain,
            0.001f,
        )
        // 正的小增益仍夹到下限，不回退
        assertEquals(
            SceneProfile.MIN_GAIN,
            SceneProfile(gain = 0.01f).normalized().gain,
            0.001f,
        )
    }
}
