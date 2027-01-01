package com.yieyu.feature.player.sections

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.collect

/** 「更多」层级：第一层只列板块，点板块进小板块（有返回上一层） */
internal enum class MoreSection(val title: String) {
    ROOT("更多"),
    PLAYBACK("播放"),
    AUDIO("音效"),
    SONG("歌曲"),
    DISPLAY("显示"),
}


/** 第三层本选项页：第二层小选择点进去只看这一项，不再堆叠。 */
internal enum class MoreDetail(val title: String) {
    SPEED("倍速"), PITCH("变调"), CROSSFADE("切歌淡入淡出"),
    GAPLESS("无缝与静音裁剪"), SLEEP("定时关闭"), AB_LOOP("A-B 循环"),
    PODCAST("播客 / 有声书"), REVERSE("倒放"),
    LOUDNESS("响度均衡"), GAIN("主增益"), VINYL("味精 · 黑胶/胆机"),
    EQ_PRESET("31 段均衡预设"), VOCAL("人声"), REVERB("混响"),
    HIRES("升频输出"), HRTF("头追空间音频"), SURROUND("环绕声"),
    ORBIT("8D 旋转"), RESTORE("去削波与降噪"), MULTIBAND("多段压缩"),
    EXPANDER("动态范围扩展"), AIR("空气感"), HEADPHONE("耳机"),
    CHANNEL("声道与平衡"), NOISE("环境混音"),
    COVER("封面形态"), SPECTRUM("频谱"), LYRIC_SWITCHES("歌词显示"),
    LYRIC_OFFSET("歌词时间偏移"),
}
