package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.ThemeSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * 主题配置的唯一真相源：设置页改、根布局读，同一条 [StateFlow]，
 * 改动即时预览，不用重启、不用手动刷新。
 */
interface ThemeSettingsRepository {

    val settings: StateFlow<ThemeSettings>

    /** 原子更新并持久化；[transform] 收到的是当前值 */
    fun update(transform: (ThemeSettings) -> ThemeSettings)

    /** 恢复起始参数（不是切到某个预设，就是把每一项调回初始值） */
    fun reset()
}
