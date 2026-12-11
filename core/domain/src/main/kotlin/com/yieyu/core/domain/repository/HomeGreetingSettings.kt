package com.yieyu.core.domain.repository

import com.yieyu.core.domain.util.GreetingPrefs
import kotlinx.coroutines.flow.StateFlow

/**
 * 首页问候设置（开关 + 昵称）的唯一真相源：设置页改、问候区读，
 * 同一条 [StateFlow]，改完即时生效。放 domain 是为了备份层也能读写
 * （昵称随备份走，旧备份没有此字段时不覆盖本机，见 BackupCodec）。
 */
interface HomeGreetingSettings {

    val prefs: StateFlow<GreetingPrefs>

    /** 原子更新并持久化；昵称在落盘前统一清洗限长 */
    fun update(transform: (GreetingPrefs) -> GreetingPrefs)
}
