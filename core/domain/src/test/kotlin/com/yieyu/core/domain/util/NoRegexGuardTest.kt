package com.yieyu.core.domain.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全仓无正则守卫（2026-12-14 夜雨拍板批A：Kotlin 正则清零）。
 *
 * 文本解析一律手写扫描（[TextScan] 收口或各文件本地扫描器），不许再引入
 * 正则构造/选项/转义/字符串转正则/Java 正则包。针串拆开拼，避免守卫
 * 自己命中自己。扫不到仓库根或文件数过少也判红，防空转假绿。
 */
class NoRegexGuardTest {

    @Test
    fun noRegexAnywhereInKotlinSources() {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
        assertTrue("找不到仓库根（settings.gradle.kts）", root != null)
        val needles = listOf(
            "Reg" + "ex(",
            "Reg" + "exOption",
            "Reg" + "ex.escape",
            "toReg" + "ex",
            "java.util.reg" + "ex",
            "Pattern.comp" + "ile",
        )
        val sources = root!!.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".git" }
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertTrue("扫描到的 Kotlin 文件过少：${sources.size}", sources.size > 100)
        val hits = sources.flatMap { file ->
            val text = file.readText()
            needles.filter { it in text }
                .map { "${file.relativeTo(root).path} 含 $it" }
        }
        assertEquals("全仓 Kotlin 不许出现正则：\n" + hits.joinToString("\n"), emptyList<String>(), hits)
    }
}
