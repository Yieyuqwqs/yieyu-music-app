package com.yieyu.core.domain.util

/**
 * 国产 ROM 后台限制的如实引导（纯逻辑，便于单测）。
 *
 * 背景：通知权限 + 忽略电池优化只是 AOSP 的两道关。小米/OPPO/vivo/华为等
 * 还有自家的「自启动 / 后台运行 / 锁屏显示」开关，**没有统一的公开入口**，
 * 程序既读不到状态、也改不了，只能告诉用户去哪儿开、开什么。
 * 这里按厂商给出系统设置里的真实路径文案；认不出的厂商给通用说法，
 * 不编造不存在的菜单名。
 */
object RomBackgroundGuide {

    data class Guide(
        /** 厂商显示名，如「小米 / Redmi」；认不出为 null（通用文案） */
        val vendorLabel: String?,
        /** 一句话说明要开什么、去哪儿开 */
        val instruction: String,
    )

    fun forManufacturer(manufacturer: String?): Guide {
        val key = manufacturer?.trim()?.lowercase().orEmpty()
        return when {
            key.contains("xiaomi") || key.contains("redmi") -> Guide(
                vendorLabel = "小米 / Redmi",
                instruction = "小米系统还要在「设置 → 应用设置 → 应用管理 → 本应用」里" +
                    "允许「自启动」，并在「省电策略」里选「无限制」；" +
                    "锁屏播控不显示时再检查通知设置里的「锁屏通知」。",
            )
            key.contains("oppo") || key.contains("oneplus") || key.contains("realme") -> Guide(
                vendorLabel = "OPPO / 一加 / realme",
                instruction = "ColorOS 还要在「设置 → 应用 → 应用管理 → 本应用 → 耗电管理」里" +
                    "允许「后台运行 / 自启动」；锁屏播控不显示时再检查" +
                    "通知设置里的「锁屏显示」。",
            )
            key.contains("vivo") || key.contains("iqoo") -> Guide(
                vendorLabel = "vivo / iQOO",
                instruction = "OriginOS 还要在「设置 → 应用与权限 → 权限管理 → 自启动」里" +
                    "允许本应用，并在「电池 → 后台耗电管理」里设为允许后台高耗电；" +
                    "锁屏播控不显示时再检查通知的「锁屏显示」。",
            )
            key.contains("huawei") || key.contains("honor") -> Guide(
                vendorLabel = "华为 / 荣耀",
                instruction = "华为/荣耀系统还要在「设置 → 应用 → 应用启动管理」里" +
                    "把本应用改为手动管理并允许「自启动 / 后台活动」；" +
                    "锁屏播控不显示时再检查通知设置里的「锁屏通知」。",
            )
            key.contains("meizu") -> Guide(
                vendorLabel = "魅族",
                instruction = "魅族系统还要在「设置 → 应用管理 → 本应用 → 权限管理」里" +
                    "允许「后台运行 / 自启动」；锁屏播控不显示时再检查通知的锁屏显示开关。",
            )
            key.contains("samsung") -> Guide(
                vendorLabel = "三星",
                instruction = "三星系统还要在「设置 → 应用程序 → 本应用 → 电池」里" +
                    "选「不受限制」，并确认「设置 → 电池 → 后台使用限制」里" +
                    "本应用不在休眠名单中。",
            )
            else -> Guide(
                vendorLabel = null,
                instruction = "部分国产系统还会在系统管家里单独限制「自启动 / 后台运行 / " +
                    "锁屏显示通知」，那部分没有统一入口、程序也读不到状态，" +
                    "只能到系统设置的应用详情里手动允许。",
            )
        }
    }
}
