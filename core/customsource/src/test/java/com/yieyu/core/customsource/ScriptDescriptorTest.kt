package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.SettingType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脚本解析器描述符由 inited 声明生成：只认声明了 musicUrl 的平台，
 * 音质词归一到客户端档位，未知词/无 musicUrl 的声明不进描述符
 * （不假装能解析）。
 */
class ScriptDescriptorTest {

    private fun source(declared: List<DeclaredSource>) = CustomSource(
        id = "abc123",
        meta = ScriptMeta(name = "示例源", description = "说明"),
        declaredSources = declared,
    )

    @Test
    fun descriptor_fromInitedDeclaration() {
        val descriptor = source(
            listOf(
                DeclaredSource(
                    code = "wy",
                    actions = listOf("musicUrl", "lyric"),
                    qualitys = listOf("128k", "flac", "320k"),
                ),
                DeclaredSource(
                    code = "tx",
                    actions = listOf("musicUrl"),
                    qualitys = listOf("flac24bit", "未知词"),
                ),
                // 只声明歌词的平台不进解析描述符
                DeclaredSource(code = "kg", actions = listOf("lyric")),
                // 认不出的平台码不编造映射
                DeclaredSource(code = "mg", actions = listOf("musicUrl")),
            ),
        ).toResolverDescriptor()

        assertEquals("script:abc123", descriptor.id)
        assertEquals("示例源", descriptor.label)
        assertEquals(
            setOf(MusicPlatform.NETEASE, MusicPlatform.QQ),
            descriptor.platforms,
        )
        assertEquals(
            listOf(
                AudioQuality.STANDARD,
                AudioQuality.HIGH,
                AudioQuality.FLAC,
                AudioQuality.FLAC_24BIT,
            ),
            descriptor.qualities,
        )
        assertEquals(listOf("enabled"), descriptor.settings.map { it.key })
        assertEquals(SettingType.BOOLEAN, descriptor.settings.single().type)
    }

    @Test
    fun descriptor_noDeclaration_emptySupportNotFaked() {
        val descriptor = source(emptyList()).toResolverDescriptor()
        assertTrue(descriptor.platforms.isEmpty())
        assertTrue(descriptor.qualities.isEmpty())
    }
}
