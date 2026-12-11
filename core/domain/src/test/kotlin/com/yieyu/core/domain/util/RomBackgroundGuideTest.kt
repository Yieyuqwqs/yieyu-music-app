package com.yieyu.core.domain.util

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomBackgroundGuideTest {

    @Test
    fun knownVendors_getSpecificInstruction() {
        val cases = mapOf(
            "Xiaomi" to "自启动",
            "Redmi" to "自启动",
            "OPPO" to "后台运行",
            "OnePlus" to "后台运行",
            "vivo" to "自启动",
            "HUAWEI" to "自启动",
            "HONOR" to "自启动",
            "samsung" to "不受限制",
        )
        for ((manufacturer, keyword) in cases) {
            val guide = RomBackgroundGuide.forManufacturer(manufacturer)
            assertNotNull("厂商 $manufacturer 应有专属引导", guide.vendorLabel)
            assertTrue(
                "厂商 $manufacturer 的引导应提到「$keyword」：${guide.instruction}",
                guide.instruction.contains(keyword),
            )
        }
    }

    @Test
    fun unknownVendor_getsHonestGenericInstruction() {
        for (manufacturer in listOf(null, "", "  ", "Google", "unknown")) {
            val guide = RomBackgroundGuide.forManufacturer(manufacturer)
            assertNull(guide.vendorLabel)
            // 通用文案必须如实说明没有统一入口，不编造菜单
            assertTrue(guide.instruction.contains("没有统一入口"))
        }
    }
}
