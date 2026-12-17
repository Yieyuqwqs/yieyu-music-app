package com.yieyu.core.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 保留滚动位置钳制：未加载不钳，加载后越界才钳到最后一项。 */
class RetainedClampTargetTest {

    @Test
    fun notLoaded_neverClamps() {
        // 结果在途时条数未知：保留位置原样等着，不能被空列表打回顶部
        assertNull(retainedClampTarget(firstVisibleItemIndex = 42, itemCount = null))
        assertNull(retainedClampTarget(firstVisibleItemIndex = 0, itemCount = null))
        // 条数为 0 也没有可钳的目标
        assertNull(retainedClampTarget(firstVisibleItemIndex = 42, itemCount = 0))
    }

    @Test
    fun withinBounds_noClamp() {
        assertNull(retainedClampTarget(firstVisibleItemIndex = 0, itemCount = 1))
        assertNull(retainedClampTarget(firstVisibleItemIndex = 9, itemCount = 10))
    }

    @Test
    fun beyondBounds_clampsToLastItem() {
        assertEquals(9, retainedClampTarget(firstVisibleItemIndex = 10, itemCount = 10))
        assertEquals(9, retainedClampTarget(firstVisibleItemIndex = 42, itemCount = 10))
        assertEquals(0, retainedClampTarget(firstVisibleItemIndex = 5, itemCount = 1))
    }
}
