package com.yieyu.music

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.lyricTypeScale
import com.yieyu.core.ui.FontStore
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.toComposeFontFamily
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 歌词字体设置（独立 composable，供设置页整合时直接嵌入一个分组；
 * 不改 SettingsScreen 主结构）。
 *
 * 字体档位 / 字号 / 行距存在 [ThemeSettings] 里（schema v3），
 * 沉浸歌词、播放页歌词窗、桌面歌词（字体族）、歌词海报（字体族）共用。
 * 滑杆走「本地预览 + debounce 落盘」，与外观设置同一套路：
 * 拖动时预览立刻跟手，不每 tick 写 repository 让全 App 重组。
 */
@HiltViewModel
class LyricAppearanceViewModel @Inject constructor(
    private val repository: ThemeSettingsRepository,
) : ViewModel() {

    private val _preview = MutableStateFlow<ThemeSettings?>(null)
    private var commitJob: Job? = null

    val settings: StateFlow<ThemeSettings> =
        combine(repository.settings, _preview) { persisted, preview ->
            preview ?: persisted
        }.stateIn(viewModelScope, SharingStarted.Eagerly, repository.settings.value)

    fun setFontFamily(family: LyricFontFamily) {
        commitPreview()
        repository.update { it.copy(lyricFontFamily = family) }
    }

    /** 迷你播放器当前歌词行开关：与歌词外观同存 ThemeSettings（持久化+备份） */
    fun setMiniPlayerLyricEnabled(enabled: Boolean) {
        commitPreview()
        repository.update { it.copy(miniPlayerLyricEnabled = enabled) }
    }

    /** 歌词显示四开关：与字体同存 ThemeSettings（持久化+备份），播放页/桌面歌词同步 */
    fun setLyricTranslationEnabled(enabled: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricTranslationEnabled = enabled) }
    }

    fun setLyricRomaEnabled(enabled: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricRomaEnabled = enabled) }
    }

    fun setLyricPinyinEnabled(enabled: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricPinyinEnabled = enabled) }
    }

    fun setLyricDuetEnabled(enabled: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricDuetEnabled = enabled) }
    }

    fun setFontSize(value: Float) = preview { it.copy(lyricFontSizeSp = value) }
    fun setLineSpacing(value: Float) = preview { it.copy(lyricLineSpacing = value) }

    private fun preview(transform: (ThemeSettings) -> ThemeSettings) {
        _preview.update { transform(it ?: repository.settings.value).normalized() }
        commitJob?.cancel()
        commitJob = viewModelScope.launch {
            delay(COMMIT_DEBOUNCE_MS)
            commitPreview()
        }
    }

    /** 只提交本页的滑杆字段，不整表覆盖预览期间的其它改动 */
    fun commitPreview() {
        commitJob?.cancel()
        commitJob = null
        val pending = _preview.value ?: return
        repository.update { current ->
            current.copy(
                lyricFontSizeSp = pending.lyricFontSizeSp,
                lyricLineSpacing = pending.lyricLineSpacing,
            )
        }
        if (_preview.value == pending) _preview.value = null
    }

    override fun onCleared() {
        commitPreview()
        super.onCleared()
    }

    private companion object {
        const val COMMIT_DEBOUNCE_MS = 300L
    }
}

/**
 * 迷你播放器当前歌词行开关（放「播放与歌词 → 播放器」子页的迷你播放器小节）。
 * 关掉后标题下方恒显歌手名；开关不改变迷你条高度（歌词行槽位恒高）。
 */
@Composable
fun MiniPlayerLyricToggleRow(
    viewModel: LyricAppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = "迷你播放器显示当前歌词",
        hint = "标题下方小字实时跟随当前歌词行（有逐字时间轴时逐字高亮）；" +
            "无歌词、间奏或加载失败时显示歌手名。关掉后恒显歌手名，迷你条高度不变",
        checked = settings.miniPlayerLyricEnabled,
        onChange = viewModel::setMiniPlayerLyricEnabled,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LyricAppearanceSettingsSection(
    modifier: Modifier = Modifier,
    viewModel: LyricAppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val typeScale = settings.lyricTypeScale()
    val fontFamily = rememberLyricFontFamily(settings)

    // 透明底直接叠自定义背景
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
            Text(
                text = "字体、字号、行距作用于沉浸歌词与播放页歌词窗，字体同时用于桌面歌词与歌词海报",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )

            Text("字体", style = MaterialTheme.typography.bodyMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val context = androidx.compose.ui.platform.LocalContext.current
                LyricFontFamily.entries.forEach { family ->
                    // 下载款字体没下载时禁用并标注，先去「界面与交互 → 字体」下载
                    val appFont = family.appFont
                    val available = appFont == null ||
                        FontStore.isAvailable(context, appFont)
                    CapsuleChip(
                        selected = settings.lyricFontFamily == family,
                        enabled = available,
                        onClick = { viewModel.setFontFamily(family) },
                    ) {
                        // 选项本身用该字体渲染，所见即所得
                        Text(
                            text = if (available) {
                                "${family.label} Aa歌"
                            } else {
                                "${family.label}（需下载）"
                            },
                            fontFamily = appFont?.toComposeFontFamily(context)
                                ?: androidx.compose.ui.text.font.FontFamily.Default,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            LyricAppearanceSlider(
                label = "字号",
                valueText = "${settings.lyricFontSizeSp.toInt()} sp",
                value = settings.lyricFontSizeSp,
                range = ThemeSettings.MIN_LYRIC_FONT_SIZE_SP..
                    ThemeSettings.MAX_LYRIC_FONT_SIZE_SP,
                onChange = viewModel::setFontSize,
                onFinished = viewModel::commitPreview,
            )
            LyricAppearanceSlider(
                label = "行距",
                valueText = String.format(
                    java.util.Locale.US,
                    "%.2f 倍",
                    settings.lyricLineSpacing,
                ),
                value = settings.lyricLineSpacing,
                range = ThemeSettings.MIN_LYRIC_LINE_SPACING..
                    ThemeSettings.MAX_LYRIC_LINE_SPACING,
                onChange = viewModel::setLineSpacing,
                onFinished = viewModel::commitPreview,
            )

            Text("歌词显示", style = MaterialTheme.typography.bodyMedium)
            SettingsToggleRow(
                title = "显示译文",
                hint = "歌词源带译文时在原文下显示（播放页、沉浸歌词、桌面歌词同步）；" +
                    "没有译文的歌不会凭空生成译文",
                checked = settings.lyricTranslationEnabled,
                onChange = viewModel::setLyricTranslationEnabled,
            )
            SettingsToggleRow(
                title = "显示罗马音",
                hint = "日韩曲等带音译歌词时显示罗马音行；没有音译的歌不显示",
                checked = settings.lyricRomaEnabled,
                onChange = viewModel::setLyricRomaEnabled,
            )
            SettingsToggleRow(
                title = "汉字拼音注音",
                hint = "本地拼音表逐字注音（约 5000 常用字，不联网）；" +
                    "多音字取常用读音，生僻字不注音，可能与语境不符",
                checked = settings.lyricPinyinEnabled,
                onChange = viewModel::setLyricPinyinEnabled,
            )
            SettingsToggleRow(
                title = "合唱双色",
                hint = "双人对唱按声部分色并左右对齐：优先按歌词自带的男/女/合标记，" +
                    "无标记时歌手为双人才按行交替推测（合唱段可能不准）；" +
                    "识别不出双人时不上色",
                checked = settings.lyricDuetEnabled,
                onChange = viewModel::setLyricDuetEnabled,
            )

            // 即时预览：三行模拟沉浸歌词（当前行高亮 + 译文 + 邻行）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(YieYuShapes.medium)
                    .background(tokens.backgroundBase.copy(alpha = 0.55f))
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(
                    (12.5f * settings.lyricLineSpacing).dp,
                ),
            ) {
                Text(
                    text = "上一行歌词的样子",
                    fontSize = typeScale.immersiveSp.sp,
                    lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                    fontFamily = fontFamily,
                    color = tokens.onBackground.copy(alpha = 0.62f),
                    textAlign = TextAlign.Center,
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "当前行歌词的样子",
                        fontSize = typeScale.immersiveSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                        fontFamily = fontFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.accent,
                        textAlign = TextAlign.Center,
                    )
                    if (settings.lyricTranslationEnabled) Text(
                        text = "translation preview",
                        fontSize = typeScale.translationSp.sp,
                        lineHeight = typeScale.lineHeightSp(typeScale.translationSp).sp,
                        fontFamily = fontFamily,
                        color = tokens.accent.copy(alpha = 0.82f),
                        textAlign = TextAlign.Center,
                    )
                }
                Text(
                    text = "下一行歌词的样子",
                    fontSize = typeScale.immersiveSp.sp,
                    lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
                    fontFamily = fontFamily,
                    color = tokens.onBackground.copy(alpha = 0.62f),
                    textAlign = TextAlign.Center,
                )
            }
    }
}

@Composable
private fun LyricAppearanceSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
            )
        }
        CapsuleSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
        )
    }
}
