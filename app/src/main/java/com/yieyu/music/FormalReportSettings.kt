package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens

/**
 * 形式化验证报告大纲：硬编码随包，离线可看，不联网。
 * 数字与仓库 formal/README.md 及各子 README 对齐；模型文件与验证工具
 * 只在云端运行，不进安装包，这里只放精简结论与诚实边界。
 */

private data class FormalReportSection(
    val title: String,
    val rows: List<Pair<String, String>>,
)

private val FORMAL_REPORT_SECTIONS = listOf(
    FormalReportSection(
        "结论",
        listOf(
            "门禁口径" to "形式化验证是正式版出包前必过门禁：" +
                "三条证明全绿才出正式包，任一条红正式包不发布；" +
                "测试版不跑，微调不等求解。",
            "离线说明" to "本页内容硬编码在安装包里，离线可看；" +
                "证明在云端运行，报告大纲随包附带。",
        ),
    ),
    FormalReportSection(
        "一、TLA+ 音频焦点状态机",
        listOf(
            "证什么" to "音频焦点状态机在任意事件交错下 28 条不变量成立：" +
                "永不无故续播、拔耳机不自动续播、压低状态与输出系数一致、" +
                "焦点不泄漏等。TLC 穷举全部可达状态，不靠抽样用例。",
            "规模" to "可达状态 2022 个，检查转移 56616 条，" +
                "28 条不变量逐条启用。",
            "抓到的真问题" to "括号优先级：赋值右侧裸析取被解析成" +
                "「（新状态等于旧状态）或（正在播放）」，状态说没压低、" +
                "音量却压了。单测与镜像都没抓到，TLC 反例当场钉死，已修复并守卫防再犯。",
        ),
    ),
    FormalReportSection(
        "二、Kani Rust 边界函数",
        listOf(
            "证什么" to "Rust 安全审计的纯边界函数吃任意畸形文本不 panic、" +
                "不越界、不溢出。共十一 harness：3 条主证明加 8 条内层契约证明。",
            "长度界" to "符号输入长度界 64 / 96 / 128 字节；" +
                "界内穷举符号输入，不是抽样。",
            "加速不降界" to "等价类结构化输入（只区分函数真正关心的字节类别）" +
                "加模块化契约（内层函数各证契约、外层引用结论），" +
                "长度界、断言一条不降。",
            "抓到的真问题" to "assume 溢出：前置条件里符号下标加法在约束生效前" +
                "先溢出。极端值边界人眼难想到，已改溢出安全表述并守卫扫描同类陷阱。",
        ),
    ),
    FormalReportSection(
        "三、CBMC NEON 标量同构内核",
        listOf(
            "证什么" to "卷积与升频内核的标量同构路径在有界范围内无越界读写，" +
                "尾巴处理与 n=0 正确。",
            "界定" to "有界证明，默认上限 n=64，覆盖全部余数形状；" +
                "界外靠主机数值对拍与真机兜底。",
            "边界" to "NEON 本体证不了：CBMC 没有 ARM NEON 指令模型。" +
                "完整证据链是标量边界证明加数值对拍加反汇编确认向量指令生成。",
        ),
    ),
    FormalReportSection(
        "证明边界（诚实声明）",
        listOf(
            "模型忠实度" to "TLA+ 证的是模型，模型与 Kotlin 代码逐行对应、" +
                "守卫钉死防漂移；代码改了模型没跟上，证明会假绿，所以两者必须同步改。",
            "界外范围" to "Kani 与 CBMC 是有界证明，界外靠 fuzz、单测与真机验收兜底，" +
                "报告里写的界定之外不承诺。",
            "不在覆盖内" to "解析出声、歌词居中、界面手感不在三条证明覆盖内，" +
                "靠真机逐项验收，不拿证明冒充全包无 bug。",
        ),
    ),
    FormalReportSection(
        "云端门禁口径",
        listOf(
            "流水线顺序" to "审计 → 测试 → 出包；正式版在出包前加一道" +
                "形式化验证门禁，三条全绿才放行，测试版不跑这一道。" +
                "手动与每夜也会独立跑证明。",
            "不进安装包" to "Rust 审计、Python 测试、TLA+ / Kani / CBMC " +
                "不进安装包，只在云端跑，端侧零增重；包里只有这一页大纲。",
        ),
    ),
)

@Composable
fun FormalReportPage() {
    val tokens = LocalYieYuTokens.current
    SettingsNote(
        "核心状态机与底层内核过数学证明，再到你手里。" +
            "下面是精简大纲，完整报告在云端流水线里。",
    )
    FORMAL_REPORT_SECTIONS.forEach { section ->
        SettingsSectionTitle(section.title)
        section.rows.forEach { (title, body) ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackground,
                )
                SettingsNote(body)
            }
        }
    }
}
