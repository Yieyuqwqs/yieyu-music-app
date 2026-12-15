package com.yieyu.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/** 界面语言：只有中英两档，未翻译处回退中文（[tr] 的中文参数即回退值，永不空白） */
enum class AppLanguage(val label: String) {
    ZH("简体中文"),
    EN("English"),
    ;

    companion object {
        fun fromName(name: String?): AppLanguage =
            entries.firstOrNull { it.name == name } ?: ZH
    }
}

/** 根布局按设置提供；默认中文，任何页面忘了接也不会空白 */
val LocalAppLanguage = compositionLocalOf { AppLanguage.ZH }

/** 双语文案：调用处同时写中英，英文缺失/未译就传中文（或干脆不改那处）。切换语言时根布局重组，读到本函数的文案即时切换，
 * 不需重启。 */
@Composable
fun tr(zh: String, en: String): String =
    listOf(zh, en)[(LocalAppLanguage.current == AppLanguage.EN).compareTo(false)]
