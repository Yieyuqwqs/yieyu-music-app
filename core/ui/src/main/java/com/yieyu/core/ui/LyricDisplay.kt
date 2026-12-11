package com.yieyu.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.yieyu.core.domain.model.LyricLine
import com.yieyu.core.domain.util.DuetAssignment
import com.yieyu.core.domain.util.DuetLyrics
import com.yieyu.core.domain.util.DuetVoice
import com.yieyu.core.domain.util.PinyinAnnotator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 歌词显示开关的统一判定（沉浸歌词 / 播放页歌词窗共用）：
 * 译文、罗马音、拼音、合唱双色四个开关都在 ThemeSettings 里，
 * 这里把「这首歌每行归哪个声部、第二声部用什么色」一次算好，
 * 行组件只管画。判定依据见 domain 的 DuetLyrics，UI 文案如实标注。
 */
class LyricDisplayState(
    val showTranslation: Boolean,
    val showRoma: Boolean,
    val showPinyin: Boolean,
    /** 合唱判定结果；开关关或识别不出双人时为 null（不上色不改对齐） */
    val duet: DuetAssignment?,
    /** 第二声部颜色（强调色色相旋转派生，与第一声部明显区分） */
    val secondVoiceColor: Color,
) {
    fun voiceAt(index: Int): DuetVoice =
        duet?.voices?.getOrNull(index) ?: DuetVoice.BOTH

    /** 双色生效时去掉行首演唱标记（标记是判定依据，不是歌词正文） */
    fun displayText(index: Int, text: String): String =
        if (duet != null) DuetLyrics.stripMarker(text) else text
}

@Composable
fun rememberLyricDisplay(
    lines: List<LyricLineUi>,
    artist: String,
): LyricDisplayState {
    val tokens = LocalYieYuTokens.current
    val settings = tokens.settings

    // 拼音表首次开启时在后台预热解析，行组件组合时不再卡首帧
    LaunchedEffect(settings.lyricPinyinEnabled) {
        if (settings.lyricPinyinEnabled) {
            withContext(Dispatchers.Default) { PinyinAnnotator.pinyinOf('爱') }
        }
    }

    val duet = remember(lines, artist, settings.lyricDuetEnabled) {
        if (!settings.lyricDuetEnabled) {
            null
        } else {
            DuetLyrics.classify(
                lines.map { LyricLine(it.timeMs, it.text) },
                artist,
            ).takeIf { it.isDuet }
        }
    }
    val secondVoiceColor = remember(settings.accentArgb, tokens.darkText) {
        Color(DuetLyrics.secondVoiceArgb(settings.accentArgb, tokens.darkText))
    }
    return remember(
        settings.lyricTranslationEnabled,
        settings.lyricRomaEnabled,
        settings.lyricPinyinEnabled,
        duet,
        secondVoiceColor,
    ) {
        LyricDisplayState(
            showTranslation = settings.lyricTranslationEnabled,
            showRoma = settings.lyricRomaEnabled,
            showPinyin = settings.lyricPinyinEnabled,
            duet = duet,
            secondVoiceColor = secondVoiceColor,
        )
    }
}

/** 一行的拼音注音（开关关或无可注汉字为 null）；按行文本缓存，只算可见行 */
@Composable
fun rememberPinyinLine(text: String, enabled: Boolean): String? =
    remember(text, enabled) {
        if (enabled) PinyinAnnotator.annotateLine(text) else null
    }
