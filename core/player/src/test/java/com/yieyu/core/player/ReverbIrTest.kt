package com.yieyu.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 混响房间表（13 间）的契约测试。
 *
 * 为什么要测一张"常量表"：
 * 1. 房间表是三处约定的唯一来源——C 层 preset 编号、assets 文件名、
 *    `scripts/fetch-ir.sh` 的下载清单。少一个名字，真机上就是"点了没声音"，
 *    而单元测试是唯一能在 CI 里提前发现的地方。
 * 2. 每个房间必须带**校准好的干湿量**（老项目的 mainGain / sendGain）。
 *    如果哪天有人把它们都写成 1.0，界面照常工作、听感却整体垮掉——
 *    这种"没报错但变差"的回归最难发现。
 */
class ReverbIrTest {

    @Test
    fun rooms_matchOldProjectOrder() {
        val labels = ReverbIr.ROOMS.map { it.label }
        assertEquals("房间数必须与老项目一致（13 间）", 13, labels.size)
        assertEquals("第一间必须是电话（老项目 preset 1）", "电话", labels.first())
        assertEquals("最后一间必须是反馈弹簧（老项目 preset 13）", "反馈弹簧", labels.last())
        assertEquals("标签不能重复", labels.size, labels.toSet().size)
    }

    @Test
    fun assets_areUniqueIrWavs() {
        val assets = ReverbIr.ROOMS.map { it.asset }
        assertEquals("资产路径不能重复", assets.size, assets.toSet().size)
        assets.forEach { path ->
            assertTrue("资产路径必须落在 ir/ 下：$path", path.startsWith("ir/"))
            assertTrue("必须是 wav：$path", path.endsWith(".wav"))
        }
    }

    @Test
    fun preset_mapsOneBased_toRoom() {
        assertEquals("preset 1 → 电话", "电话", ReverbIr.room(1)?.label)
        assertEquals("preset 13 → 反馈弹簧", "反馈弹簧", ReverbIr.room(13)?.label)
        assertNull("preset 0 是关，不该有房间", ReverbIr.room(0))
        assertNull("越界必须返回 null 而不是炸", ReverbIr.room(14))
    }

    @Test
    fun calibratedGains_areInKernelRange() {
        ReverbIr.ROOMS.forEach { room ->
            assertTrue("${room.label} 原声量越界：${room.dry}", room.dry in 0f..2f)
            assertTrue("${room.label} 效果量越界：${room.wet}", room.wet in 0f..2.4f)
        }
        // 至少要有一间原声被压过、一间效果很强，否则说明整张表被"熨平"了
        assertTrue(
            "应该存在原声小于 1 的房间（如电影院/卫生间），否则校准表已被写成 1.0",
            ReverbIr.ROOMS.any { it.dry < 1f },
        )
        assertTrue(
            "应该存在效果音量明显大于原声的房间（大厅/卫生间这类）",
            ReverbIr.ROOMS.any { it.wet > 2f },
        )
        // 电话是"只有效果、几乎不留原声"的特例，老项目 mainGain = 0
        assertEquals("电话必须几乎不留原声（老项目 mainGain=0）", 0f, ReverbIr.room(1)!!.dry, 0.001f)
    }
}
