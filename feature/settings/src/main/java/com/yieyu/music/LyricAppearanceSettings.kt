package com.yieyu.music

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.LyricScrollAlignRule
import com.yieyu.core.domain.model.LyricTextAlign
import com.yieyu.core.domain.model.MiniLyricHeightMode
import com.yieyu.core.domain.model.MiniLyricSettings
import com.yieyu.core.domain.model.MiniLyricSwitchAnim
import com.yieyu.core.domain.model.MiniLyricVerticalAlign
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.domain.util.PinyinAnnotator
import com.yieyu.core.ui.AccentSwatches
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.FontStore
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.lyricTypeScale
import com.yieyu.core.ui.lyricWordColors
import com.yieyu.core.ui.rememberLyricFontFamily
import com.yieyu.core.ui.toComposeFontFamily
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Collections
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsToggleRow

/** 歌词显示设置（APP 内歌词页主体）：内容与交互 / 字号与排版 / 当前行位置 /歌词动效 / 歌词顺序与
 * 启用 / 歌词时间偏移说明，大板块下分小板块。 */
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

    /** 非滑杆改动：先把待落盘的滑杆预览提交，再原子改这一项 */
    private fun update(transform: (ThemeSettings) -> ThemeSettings) {
        commitPreview()
        repository.update(transform)
    }

    fun setFontFamily(family: LyricFontFamily) =
        update { it.copy(lyricFontFamily = family) }

    /** 迷你播放器当前歌词行开关：与歌词显示同存 ThemeSettings */
    fun setMiniPlayerLyricEnabled(enabled: Boolean) =
        update { it.copy(miniPlayerLyricEnabled = enabled) }

    // ---- 内容与交互 ----

    fun setDoubleTapToggleEnabled(enabled: Boolean) =
        update { it.copy(lyricDoubleTapToggleEnabled = enabled) }

    fun setFuriganaMode(mode: LyricFuriganaMode) =
        update { it.copy(lyricFuriganaMode = mode) }

    fun setBackingMarkerEnabled(enabled: Boolean) =
        update { it.copy(lyricBackingMarkerEnabled = enabled) }

    fun setPinyinEnabled(enabled: Boolean) =
        update { it.copy(lyricPinyinEnabled = enabled) }

    fun setDuetEnabled(enabled: Boolean) =
        update { it.copy(lyricDuetEnabled = enabled) }

    fun setTranslationEnabled(enabled: Boolean) =
        update { it.copy(lyricTranslationEnabled = enabled) }

    fun setRomaEnabled(enabled: Boolean) =
        update { it.copy(lyricRomaEnabled = enabled) }

    fun setTextAlign(align: LyricTextAlign) =
        update { it.copy(lyricTextAlign = align) }

    fun setScrollAlignRule(rule: LyricScrollAlignRule) =
        update { it.copy(lyricScrollAlignRule = rule) }

    fun setCurrentLineHighlightEnabled(enabled: Boolean) =
        update { it.copy(lyricCurrentLineHighlightEnabled = enabled) }

    /** 迷你歌词参数组统一入口：整组变换落盘，不逐字段写一份 setter */
    fun setMini(transform: (MiniLyricSettings) -> MiniLyricSettings) =
        update { it.copy(miniLyric = transform(it.miniLyric).normalized()) }

    fun previewMini(transform: (MiniLyricSettings) -> MiniLyricSettings) =
        preview { it.copy(miniLyric = transform(it.miniLyric)) }

    /** 恢复迷你动效默认值（只动效字段，排版/内容保留） */
    fun resetMiniMotion() = setMini { current ->
        val d = MiniLyricSettings()
        current.copy(
            wordFeatherEnabled = d.wordFeatherEnabled,
            wordFeatherWidthPercent = d.wordFeatherWidthPercent,
            wordWaveEnabled = d.wordWaveEnabled,
            staggerScrollEnabled = d.staggerScrollEnabled,
            scrollDurationMs = d.scrollDurationMs,
            staggerDelayMs = d.staggerDelayMs,
            depthBlurEnabled = d.depthBlurEnabled,
            depthBlurMaxDp = d.depthBlurMaxDp,
            blurDistanceLines = d.blurDistanceLines,
            multiSelectClearEnabled = d.multiSelectClearEnabled,
        )
    }

    // ---- 逐字颜色（预览 debounce 落盘，拖色轮不每 tick 写盘） ----

    fun setSungColor(argb: Int?) = preview { it.copy(lyricSungColorArgb = argb) }
    fun setUnsungColor(argb: Int?) = preview { it.copy(lyricUnsungColorArgb = argb) }

    // ---- 当前行位置 ----

    // 点选屏幕居中选项联动清偏移：存量 +50% 偏移不清，选了
    // 基于屏幕当前行仍钉在最底下，看着像设置失灵
    fun setCenterBasis(basis: LyricCenterBasis) =
        update {
            it.copy(lyricCenterBasis = basis, lyricCenterOffsetPercent = 0f)
        }

    fun setCenterReference(reference: LyricCenterReference) =
        update {
            it.copy(
                lyricCenterReference = reference,
                lyricCenterOffsetPercent = 0f,
            )
        }

    /** 一键回屏幕正中心：参照/基准/偏移三项原子对齐。只清偏移不够——参照若停在歌词区域中心，落点仍不是屏幕正中心，
     * 用户会觉得「设置了还是不在中间」。 */
    fun resetCenterOffset() = update {
        it.copy(
            lyricCenterReference = LyricCenterReference.APP_WINDOW,
            lyricCenterBasis = LyricCenterBasis.SCREEN,
            lyricCenterOffsetPercent = 0f,
        )
    }

    // ---- 歌词动效 ----

    fun setAnimationEnabled(enabled: Boolean) =
        update { it.copy(lyricAnimationEnabled = enabled) }

    fun setWordFeatherEnabled(enabled: Boolean) =
        update { it.copy(lyricWordFeatherEnabled = enabled) }

    fun setWordWaveEnabled(enabled: Boolean) =
        update { it.copy(lyricWordWaveEnabled = enabled) }

    fun setStaggerScrollEnabled(enabled: Boolean) =
        update { it.copy(lyricStaggerScrollEnabled = enabled) }

    fun setDepthBlurEnabled(enabled: Boolean) =
        update { it.copy(lyricDepthBlurEnabled = enabled) }

    fun setBrowseClearEnabled(enabled: Boolean) =
        update { it.copy(lyricBrowseClearEnabled = enabled) }

    /** 动效整组回默认：默认值以模型起始参数为准，不在本页写死一份 */
    fun resetMotion() {
        val defaults = ThemeSettings()
        update {
            it.copy(
                lyricAnimationEnabled = defaults.lyricAnimationEnabled,
                lyricAnimationIntensity = defaults.lyricAnimationIntensity,
                lyricWordFeatherEnabled = defaults.lyricWordFeatherEnabled,
                lyricWordFeatherWidthPercent = defaults.lyricWordFeatherWidthPercent,
                lyricWordWaveEnabled = defaults.lyricWordWaveEnabled,
                lyricStaggerScrollEnabled = defaults.lyricStaggerScrollEnabled,
                lyricScrollDurationMs = defaults.lyricScrollDurationMs,
                lyricStaggerDelayMs = defaults.lyricStaggerDelayMs,
                lyricDepthBlurEnabled = defaults.lyricDepthBlurEnabled,
                lyricDepthBlurMaxDp = defaults.lyricDepthBlurMaxDp,
                lyricDepthBlurFalloff = defaults.lyricDepthBlurFalloff,
                lyricBlurDistanceLines = defaults.lyricBlurDistanceLines,
                lyricBrowseClearEnabled = defaults.lyricBrowseClearEnabled,
            )
        }
    }

    // ---- 歌词顺序与启用 ----

    fun setLineEnabled(kind: LyricLineKind, enabled: Boolean) = update { current ->
        when (kind) {
            LyricLineKind.ORIGINAL -> current.copy(lyricOriginalEnabled = enabled)
            LyricLineKind.TRANSLATION -> current.copy(lyricTranslationEnabled = enabled)
            LyricLineKind.ROMA -> current.copy(lyricRomaEnabled = enabled)
        }
    }

    fun setLineOrder(order: List<LyricLineKind>) = update { current ->
        current.copy(
            lyricLineOrder = (order + LyricLineKind.entries).distinct(),
        )
    }

    /** 上/下移一格（无障碍备选，与拖拽同一落盘路径） */
    fun moveLine(kind: LyricLineKind, delta: Int) = update { current ->
        val order = current.completeLineOrder().toMutableList()
        val from = order.indexOf(kind)
        val to = from + delta
        to.takeIf { it in order.indices }
            ?.let { Collections.swap(order, from, it) }
        current.copy(lyricLineOrder = order)
    }

    /** 顺序与启用整组回默认（默认序 + 默认启用组合） */
    fun resetLineOrder() {
        val defaults = ThemeSettings()
        update {
            it.copy(
                lyricLineOrder = defaults.lyricLineOrder,
                lyricOriginalEnabled = defaults.lyricOriginalEnabled,
                lyricTranslationEnabled = defaults.lyricTranslationEnabled,
                lyricRomaEnabled = defaults.lyricRomaEnabled,
            )
        }
    }

    // ---- 滑杆：预览 + debounce 落盘 ----

    fun setFontSize(value: Float) = preview { it.copy(lyricFontSizeSp = value) }
    fun setLineSpacing(value: Float) = preview { it.copy(lyricLineSpacing = value) }
    fun setAnimationIntensity(value: Float) =
        preview { it.copy(lyricAnimationIntensity = value) }
    fun setDepthBlurMaxDp(value: Float) =
        preview { it.copy(lyricDepthBlurMaxDp = value) }
    fun setDepthBlurFalloff(value: Float) =
        preview { it.copy(lyricDepthBlurFalloff = value) }

    fun setCenterOffsetPercent(value: Float) = preview {
        it.copy(lyricCenterOffsetPercent = value.coerceIn(-50f, 50f))
    }

    fun setWordFeatherWidthPercent(value: Float) = preview {
        it.copy(lyricWordFeatherWidthPercent = value.coerceIn(0f, 100f))
    }

    fun setScrollDurationMs(value: Int) = preview {
        it.copy(lyricScrollDurationMs = value.coerceIn(100, 1500))
    }

    fun setStaggerDelayMs(value: Int) = preview {
        it.copy(lyricStaggerDelayMs = value.coerceIn(0, 200))
    }

    fun setBlurDistanceLines(value: Int) = preview {
        it.copy(lyricBlurDistanceLines = value.coerceIn(1, 8))
    }

    fun setLineSpacingDp(value: Float) = preview {
        it.copy(lyricLineSpacingDp = value.coerceIn(0f, 32f))
    }

    fun setGlobalOffsetMs(value: Int) = preview {
        it.copy(
            lyricGlobalOffsetMs = value.coerceIn(
                -ThemeSettings.MAX_LYRIC_GLOBAL_OFFSET_MS,
                ThemeSettings.MAX_LYRIC_GLOBAL_OFFSET_MS,
            ),
        )
    }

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
                lyricAnimationIntensity = pending.lyricAnimationIntensity,
                lyricDepthBlurMaxDp = pending.lyricDepthBlurMaxDp,
                lyricDepthBlurFalloff = pending.lyricDepthBlurFalloff,
                lyricCenterOffsetPercent = pending.lyricCenterOffsetPercent,
                lyricWordFeatherWidthPercent = pending.lyricWordFeatherWidthPercent,
                lyricScrollDurationMs = pending.lyricScrollDurationMs,
                lyricStaggerDelayMs = pending.lyricStaggerDelayMs,
                lyricBlurDistanceLines = pending.lyricBlurDistanceLines,
                lyricSungColorArgb = pending.lyricSungColorArgb,
                lyricUnsungColorArgb = pending.lyricUnsungColorArgb,
                lyricLineSpacingDp = pending.lyricLineSpacingDp,
                lyricGlobalOffsetMs = pending.lyricGlobalOffsetMs,
                miniLyric = pending.miniLyric,
            )
        }
        _preview.value
            ?.takeIf { it == pending }
            ?.let { _preview.value = null }
    }

    override fun onCleared() {
        commitPreview()
        super.onCleared()
    }

    private companion object {
        const val COMMIT_DEBOUNCE_MS = 300L
    }
}

/** 顺序补全：存量数据缺哪种行就按枚举序补到末尾，UI 永远拿到完整三行 */
fun ThemeSettings.completeLineOrder(): List<LyricLineKind> =
    (lyricLineOrder + LyricLineKind.entries).distinct()

/** 每种行的启用开关字段（策略表：新增行种类只加一行 when 分支） */
fun ThemeSettings.isLineEnabled(kind: LyricLineKind): Boolean = when (kind) {
    LyricLineKind.ORIGINAL -> lyricOriginalEnabled
    LyricLineKind.TRANSLATION -> lyricTranslationEnabled
    LyricLineKind.ROMA -> lyricRomaEnabled
}

/** 迷你播放器当前歌词行开关（放「播放与歌词 → 播放器」子页的迷你播放器小节）。关掉后标题下方恒显歌手名；
 * 开关不改变迷你条高度（歌词行槽位恒高）。 */
@Composable
fun MiniPlayerLyricToggleRow(
    viewModel: LyricAppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    SettingsToggleRow(
        title = "迷你播放器显示当前歌词",
        hint = "",
        checked = settings.miniPlayerLyricEnabled,
        onChange = viewModel::setMiniPlayerLyricEnabled,
    )
}

@Composable
fun LyricAppearanceSettingsSection(
    modifier: Modifier = Modifier,
    viewModel: LyricAppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    // 透明底直接叠自定义背景；大板块标题 + 小板块控件
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LyricContentSection(settings, viewModel)
        LyricTypographySection(settings, viewModel)
        LyricWordColorSection(settings, viewModel)
        LyricCenterSection(settings, viewModel)
        LyricMotionSection(settings, viewModel)
        LyricLineOrderSection(settings, viewModel)
        MiniLyricSection(settings, viewModel)
        LyricTimeOffsetSection(settings, viewModel)
    }
}

// ---------------------------------------------------------------- 内容与交互

@Composable
private fun LyricContentSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("内容与交互")
    SettingsToggleRow(
        title = "显示翻译",
        hint = "",
        checked = settings.lyricTranslationEnabled,
        onChange = viewModel::setTranslationEnabled,
    )
    SettingsToggleRow(
        title = "显示音译",
        hint = "",
        checked = settings.lyricRomaEnabled,
        onChange = viewModel::setRomaEnabled,
    )
    SettingsToggleRow(
        title = "双击歌词播放或暂停",
        hint = "",
        checked = settings.lyricDoubleTapToggleEnabled,
        onChange = viewModel::setDoubleTapToggleEnabled,
    )
    LyricEnumSelector(
        label = "假名显示",
        hint = "",
        entries = LyricFuriganaMode.entries,
        selected = settings.lyricFuriganaMode,
        labelOf = { it.label },
        onSelect = viewModel::setFuriganaMode,
    )
    SettingsToggleRow(
        title = "显示助唱标记",
        hint = "",
        checked = settings.lyricBackingMarkerEnabled,
        onChange = viewModel::setBackingMarkerEnabled,
    )
    SettingsToggleRow(
        title = "完整歌词当前行背景高亮",
        hint = "",
        checked = settings.lyricCurrentLineHighlightEnabled,
        onChange = viewModel::setCurrentLineHighlightEnabled,
    )
}

// ---------------------------------------------------------------- 字号与排版

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LyricTypographySection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    val context = LocalContext.current

    SettingsSectionTitle("字号与排版")
    Text("字体", style = MaterialTheme.typography.bodyMedium)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LyricFontFamily.entries.forEach { family ->
            // 下载款字体没下载时禁用并标注，先去「界面与交互 → 字体」下载
            val appFont = family.appFont
            val available = appFont == null || FontStore.isAvailable(context, appFont)
            CapsuleChip(
                selected = settings.lyricFontFamily == family,
                enabled = available,
                onClick = { viewModel.setFontFamily(family) },
            ) {
                // 选项本身用该字体渲染，所见即所得
                Text(
                    text = when (available) {
                        true -> "${family.label} Aa歌"
                        false -> "${family.label}（需下载）"
                    },
                    fontFamily = appFont?.toComposeFontFamily(context)
                        ?: FontFamily.Default,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
    LyricFloatSlider(
        label = "字号",
        valueText = "${settings.lyricFontSizeSp.toInt()} sp",
        value = settings.lyricFontSizeSp,
        range = ThemeSettings.MIN_LYRIC_FONT_SIZE_SP..
            ThemeSettings.MAX_LYRIC_FONT_SIZE_SP,
        onChange = viewModel::setFontSize,
        onFinished = viewModel::commitPreview,
    )
    LyricFloatSlider(
        label = "行距",
        valueText = String.format(Locale.US, "%.2f 倍", settings.lyricLineSpacing),
        value = settings.lyricLineSpacing,
        range = ThemeSettings.MIN_LYRIC_LINE_SPACING..
            ThemeSettings.MAX_LYRIC_LINE_SPACING,
        onChange = viewModel::setLineSpacing,
        onFinished = viewModel::commitPreview,
    )
    LyricFloatSlider(
        label = "行间距",
        hint = "",
        valueText = "${settings.lyricLineSpacingDp.roundToInt()} dp",
        value = settings.lyricLineSpacingDp,
        range = 0f..32f,
        steps = 31,
        onChange = viewModel::setLineSpacingDp,
        onFinished = viewModel::commitPreview,
    )
    SettingsToggleRow(
        title = "汉字拼音注音",
        hint = "本地拼音表逐字注音（${PinyinAnnotator.TABLE_SIZE} 常用字，不联网）；" +
            "多音字取常用读音，生僻字不注音，可能与语境不符",
        checked = settings.lyricPinyinEnabled,
        onChange = viewModel::setPinyinEnabled,
    )
    SettingsToggleRow(
        title = "合唱双色",
        hint = "",
        checked = settings.lyricDuetEnabled,
        onChange = viewModel::setDuetEnabled,
    )
    LyricPreview(settings)
}

/** 即时预览：邻行 + 当前行（按顺序/启用组合渲染原词/翻译/罗马音，假名位置同步所见即所得；当前行只逐字上色，
 * 不带背景框）。 */
@Composable
private fun LyricPreview(settings: ThemeSettings) {
    val tokens = LocalYieYuTokens.current
    val typeScale = settings.lyricTypeScale()
    val fontFamily = rememberLyricFontFamily(settings)
    val neighborStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = typeScale.immersiveSp.sp,
        lineHeight = typeScale.lineHeightSp(typeScale.immersiveSp).sp,
        fontFamily = fontFamily,
    )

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
            style = neighborStyle,
            color = tokens.onBackground.copy(alpha = 0.62f),
            textAlign = TextAlign.Center,
        )
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            settings.completeLineOrder()
                .filter { settings.isLineEnabled(it) }
                .forEach { kind ->
                    LyricPreviewLine(kind, settings)
                }
        }
        Text(
            text = "下一行歌词的样子",
            style = neighborStyle,
            color = tokens.onBackground.copy(alpha = 0.62f),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun LyricPreviewLine(kind: LyricLineKind, settings: ThemeSettings) {
    val tokens = LocalYieYuTokens.current
    val typeScale = settings.lyricTypeScale()
    val fontFamily = rememberLyricFontFamily(settings)
    val meta = kind.previewMeta()
    val wordColors = settings.lyricWordColors(tokens.accent, tokens.onBackground)
    val mainLine: @Composable () -> Unit = {
        Text(
            // 原词预览半已唱半未唱：调色所见即所得；译文/罗马音保持弱化单色
            text = when (kind) {
                LyricLineKind.ORIGINAL -> buildAnnotatedString {
                    val half = meta.sample.length / 2
                    withStyle(SpanStyle(color = wordColors.sung)) {
                        append(meta.sample.substring(0, half))
                    }
                    withStyle(SpanStyle(color = wordColors.unsung)) {
                        append(meta.sample.substring(half))
                    }
                }
                else -> androidx.compose.ui.text.AnnotatedString(meta.sample)
            },
            fontSize = meta.fontSizeSp(typeScale.immersiveSp, typeScale.translationSp).sp,
            lineHeight = typeScale
                .lineHeightSp(meta.fontSizeSp(typeScale.immersiveSp, typeScale.translationSp))
                .sp,
            fontFamily = fontFamily,
            fontWeight = meta.weight,
            color = tokens.accent.copy(alpha = meta.alpha),
            textAlign = TextAlign.Center,
        )
    }
    val furiganaLine: @Composable () -> Unit = {
        Text(
            text = "ふりがな",
            fontSize = typeScale.translationSp.sp,
            fontFamily = fontFamily,
            color = tokens.accent.copy(alpha = 0.82f),
            textAlign = TextAlign.Center,
        )
    }
    // 假名只注在原词上；位置由模式决定，关掉即不占位
    when (kind) {
        LyricLineKind.ORIGINAL -> when (settings.lyricFuriganaMode) {
            LyricFuriganaMode.ABOVE -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                furiganaLine()
                mainLine()
            }
            LyricFuriganaMode.BELOW -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                mainLine()
                furiganaLine()
            }
            LyricFuriganaMode.OFF -> mainLine()
        }
        LyricLineKind.TRANSLATION,
        LyricLineKind.ROMA,
        -> mainLine()
    }
}

// ---------------------------------------------------------------- 逐字颜色

/** 调色对象策略表：已唱/未唱共用一套取色 UI，字段差异只在此表 */
private enum class LyricColorTarget(
    val label: String,
    val followHint: String,
    val argbOf: (ThemeSettings) -> Int?,
) {
    SUNG("已唱颜色", "跟随强调色", { it.lyricSungColorArgb }),
    UNSUNG("未唱颜色", "跟随正文色", { it.lyricUnsungColorArgb }),
}

/** 歌词专用补充色板（白/黑/灰/金/天蓝/粉）：与强调色板合并只是取色快捷方式 */
private val LyricExtraSwatches: List<Int> = listOf(
    0xFFFFFFFF.toInt(), 0xFF111111.toInt(), 0xFF9E9E9E.toInt(),
    0xFFFFC94D.toInt(), 0xFF7DD3FC.toInt(), 0xFFFF8FAB.toInt(),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LyricWordColorSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("逐字颜色")
    LyricColorTarget.entries.forEach { target ->
        LyricColorPicker(
            target = target,
            selectedArgb = target.argbOf(settings),
            fallbackArgb = when (target) {
                LyricColorTarget.SUNG -> settings.accentArgb
                LyricColorTarget.UNSUNG -> when (settings.effectiveDarkText) {
                    true -> 0xFF16232F.toInt()
                    false -> 0xFFF7FAFD.toInt()
                }
            },
            onPick = when (target) {
                LyricColorTarget.SUNG -> viewModel::setSungColor
                LyricColorTarget.UNSUNG -> viewModel::setUnsungColor
            },
            onFinished = viewModel::commitPreview,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LyricColorPicker(
    target: LyricColorTarget,
    selectedArgb: Int?,
    fallbackArgb: Int,
    onPick: (Int?) -> Unit,
    onFinished: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    var customOpen by remember(target) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                target.label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = selectedArgb?.let { "#%06X".format(it and 0xFFFFFF) }
                    ?: target.followHint,
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CapsuleChip(
                selected = selectedArgb == null,
                onClick = { onPick(null); onFinished() },
            ) { Text("跟随默认") }
            (AccentSwatches + LyricExtraSwatches).forEach { argb ->
                val selected = selectedArgb == argb
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable { onPick(argb); onFinished() }
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(
                            width = when (selected) { true -> 3.dp; false -> 1.dp },
                            color = when (selected) {
                                true -> tokens.onBackground
                                false -> tokens.glassBorder
                            },
                            shape = CircleShape,
                        )
                        .semantics {
                            contentDescription =
                                "${target.label} #%06X".format(argb and 0xFFFFFF)
                        },
                )
            }
            CapsuleChip(
                selected = customOpen,
                onClick = { customOpen = !customOpen },
            ) { Text("自定义") }
        }
        AnimatedVisibility(visible = customOpen) {
            LyricCustomColor(
                target = target,
                initialArgb = selectedArgb ?: fallbackArgb,
                onPick = onPick,
                onFinished = onFinished,
            )
        }
    }
}

/** 自定义取色：HSV 三滑杆 + 十六进制输入，拖动即时预览、松手落盘 */
@Composable
private fun LyricCustomColor(
    target: LyricColorTarget,
    initialArgb: Int,
    onPick: (Int?) -> Unit,
    onFinished: () -> Unit,
) {
    val hsv = remember(target) {
        FloatArray(3).also { android.graphics.Color.colorToHSV(initialArgb, it) }
    }
    var hue by remember(target) { mutableFloatStateOf(hsv[0]) }
    var saturation by remember(target) { mutableFloatStateOf(hsv[1]) }
    var value by remember(target) { mutableFloatStateOf(hsv[2]) }
    var hex by remember(target) {
        mutableStateOf("%06X".format(initialArgb and 0xFFFFFF))
    }

    fun applyHsv() {
        val argb = android.graphics.Color.HSVToColor(
            floatArrayOf(hue, saturation, value),
        )
        hex = "%06X".format(argb and 0xFFFFFF)
        onPick(argb)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(YieYuShapes.medium)
            .background(LocalYieYuTokens.current.glassTint.copy(alpha = 0.18f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LyricFloatSlider(
            label = "色相",
            valueText = "${hue.roundToInt()}°",
            value = hue,
            range = 0f..360f,
            onChange = { hue = it; applyHsv() },
            onFinished = onFinished,
        )
        LyricFloatSlider(
            label = "饱和度",
            valueText = "${(saturation * 100).roundToInt()}%",
            value = saturation,
            range = 0f..1f,
            onChange = { saturation = it; applyHsv() },
            onFinished = onFinished,
        )
        LyricFloatSlider(
            label = "明度",
            valueText = "${(value * 100).roundToInt()}%",
            value = value,
            range = 0f..1f,
            onChange = { value = it; applyHsv() },
            onFinished = onFinished,
        )
        OutlinedTextField(
            value = hex,
            onValueChange = { input ->
                hex = input.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
                    .take(6).uppercase()
                hex.takeIf { it.length == 6 }
                    ?.toIntOrNull(16)
                    ?.let { rgb ->
                        val argb = rgb or 0xFF000000.toInt()
                        val parsed = FloatArray(3).also {
                            android.graphics.Color.colorToHSV(argb, it)
                        }
                        hue = parsed[0]; saturation = parsed[1]; value = parsed[2]
                        onPick(argb)
                    }
            },
            singleLine = true,
            label = { Text("十六进制 RRGGBB") },
            prefix = { Text("#") },
            shape = YieYuShapes.medium,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}


// ---------------------------------------------------------------- 当前行位置

@Composable
private fun LyricCenterSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("对齐与当前行位置")
    LyricEnumSelector(
        label = "歌词对齐方式",
        hint = "",
        entries = LyricTextAlign.entries,
        selected = settings.lyricTextAlign,
        labelOf = { it.label },
        onSelect = viewModel::setTextAlign,
    )
    LyricEnumSelector(
        label = "滚动歌词对齐规则",
        hint = "",
        entries = LyricScrollAlignRule.entries,
        selected = settings.lyricScrollAlignRule,
        labelOf = { it.label },
        onSelect = viewModel::setScrollAlignRule,
    )
    // 语义消歧：居中参照决定落点（屏幕正中心还是歌词区域中心），偏移基准只决定下方偏移百分比的分母——选「基于屏幕」本身不等于居中，
    // 偏移非 0 时当前行必然偏离中心（+50% 即贴底）。
    LyricEnumSelector(
        label = "屏幕位置参照区域",
        hint = "",
        entries = LyricCenterReference.entries,
        selected = settings.lyricCenterReference,
        labelOf = { it.label },
        onSelect = viewModel::setCenterReference,
    )
    LyricEnumSelector(
        label = "当前行位置基准",
        hint = "",
        entries = LyricCenterBasis.entries,
        selected = settings.lyricCenterBasis,
        labelOf = { it.label },
        onSelect = viewModel::setCenterBasis,
    )
    LyricFloatSlider(
        label = "偏移",
        hint = "",
        valueText = when {
            settings.lyricCenterOffsetPercent > 0f ->
                "+${settings.lyricCenterOffsetPercent.roundToInt()}%"
            settings.lyricCenterOffsetPercent < 0f ->
                "${settings.lyricCenterOffsetPercent.roundToInt()}%"
            else -> "0%（居中）"
        },
        value = settings.lyricCenterOffsetPercent,
        range = -50f..50f,
        steps = 99,
        onChange = viewModel::setCenterOffsetPercent,
        onFinished = viewModel::commitPreview,
    )
    TextButton(onClick = viewModel::resetCenterOffset) {
        Text("一键回屏幕正中心")
    }
}

// ---------------------------------------------------------------- 歌词动效

@Composable
private fun LyricMotionSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    // 滑块恒显：开关关掉只置灰禁用，不藏起来——藏起来的滑块等于没做
    val motionOn = settings.lyricAnimationEnabled
    SettingsSectionTitle("歌词动效")
    SettingsToggleRow(
        title = "歌词动效",
        hint = "",
        checked = motionOn,
        onChange = viewModel::setAnimationEnabled,
    )
    LyricFloatSlider(
        label = "动效强度",
        valueText = "${(settings.lyricAnimationIntensity * 100).toInt()}%",
        value = settings.lyricAnimationIntensity,
        range = 0f..1f,
        onChange = viewModel::setAnimationIntensity,
        onFinished = viewModel::commitPreview,
        enabled = motionOn,
    )
    SettingsToggleRow(
        title = "逐字进度羽化",
        hint = "",
        checked = settings.lyricWordFeatherEnabled,
        onChange = viewModel::setWordFeatherEnabled,
    )
    LyricFloatSlider(
        label = "羽化宽度",
        hint = "",
        valueText = "${settings.lyricWordFeatherWidthPercent.roundToInt()}% 字号",
        value = settings.lyricWordFeatherWidthPercent,
        range = 0f..100f,
        steps = 99,
        onChange = viewModel::setWordFeatherWidthPercent,
        onFinished = viewModel::commitPreview,
        enabled = motionOn && settings.lyricWordFeatherEnabled,
    )
    SettingsToggleRow(
        title = "逐字波浪上浮",
        hint = "",
        checked = settings.lyricWordWaveEnabled,
        onChange = viewModel::setWordWaveEnabled,
    )
    SettingsToggleRow(
        title = "交错滚动",
        hint = "",
        checked = settings.lyricStaggerScrollEnabled,
        onChange = viewModel::setStaggerScrollEnabled,
    )
    LyricIntSlider(
        label = "行间延迟",
        hint = "",
        valueText = "${settings.lyricStaggerDelayMs} ms",
        value = settings.lyricStaggerDelayMs,
        range = 0..200,
        step = 5,
        onChange = viewModel::setStaggerDelayMs,
        onFinished = viewModel::commitPreview,
        enabled = motionOn && settings.lyricStaggerScrollEnabled,
    )
    LyricIntSlider(
        label = "滚动时长",
        hint = "",
        valueText = "${settings.lyricScrollDurationMs} ms",
        value = settings.lyricScrollDurationMs,
        range = 100..1500,
        step = 10,
        onChange = viewModel::setScrollDurationMs,
        onFinished = viewModel::commitPreview,
        enabled = motionOn,
    )
    SettingsToggleRow(
        title = "距离渐进模糊",
        hint = "",
        checked = settings.lyricDepthBlurEnabled,
        onChange = viewModel::setDepthBlurEnabled,
    )
    LyricFloatSlider(
        label = "最大模糊半径",
        valueText = "${settings.lyricDepthBlurMaxDp.toInt()} dp",
        value = settings.lyricDepthBlurMaxDp,
        range = 0f..ThemeSettings.MAX_LYRIC_DEPTH_BLUR_DP,
        onChange = viewModel::setDepthBlurMaxDp,
        onFinished = viewModel::commitPreview,
        enabled = motionOn && settings.lyricDepthBlurEnabled,
    )
    LyricIntSlider(
        label = "达到最大模糊的距离",
        hint = "",
        valueText = "${settings.lyricBlurDistanceLines} 行",
        value = settings.lyricBlurDistanceLines,
        range = 1..8,
        step = 1,
        onChange = viewModel::setBlurDistanceLines,
        onFinished = viewModel::commitPreview,
        enabled = motionOn && settings.lyricDepthBlurEnabled,
    )
    LyricFloatSlider(
        label = "模糊衰减强度",
        hint = "",
        valueText = "${(settings.lyricDepthBlurFalloff * 100).toInt()}%",
        value = settings.lyricDepthBlurFalloff,
        range = ThemeSettings.MIN_LYRIC_DEPTH_BLUR_FALLOFF..1f,
        onChange = viewModel::setDepthBlurFalloff,
        onFinished = viewModel::commitPreview,
        enabled = motionOn && settings.lyricDepthBlurEnabled,
    )
    SettingsToggleRow(
        title = "浏览时清晰",
        hint = "",
        checked = settings.lyricBrowseClearEnabled,
        onChange = viewModel::setBrowseClearEnabled,
    )
    TextButton(onClick = viewModel::resetMotion) {
        Text("重置动效为默认")
    }
}


// ------------------------------------------------------------ 歌词顺序与启用

/** 原词 / 翻译 / 罗马音的上下顺序与各自启用：按住左侧手柄真拖拽排序（跟手、邻行让位、松手落盘），上/下移按钮作无障碍备选，
 * 勾选决定这种行显不显。 */
@Composable
private fun LyricLineOrderSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    val tokens = LocalYieYuTokens.current
    val density = LocalDensity.current
    val rowHeight = 84.dp
    val gap = 8.dp
    val slotPx = with(density) { (rowHeight + gap).toPx() }

    val draggingState = remember { mutableStateOf<LyricLineKind?>(null) }
    val dragOffsetState = remember { mutableFloatStateOf(0f) }
    val previewOrderState = remember {
        mutableStateOf(settings.completeLineOrder())
    }
    val dragging = draggingState.value
    val displayOrder = dragging?.let { previewOrderState.value }
        ?: settings.completeLineOrder()
    val totalHeight = rowHeight * displayOrder.size +
        gap * (displayOrder.size - 1).coerceAtLeast(0)

    SettingsSectionTitle("歌词顺序与启用")
    SettingsNote(
        "按住左侧手柄上下拖动排序，松手保存；勾选决定这种行显不显。" +
            "某种行歌词源本身没有时不会凭空生成，顺序只管有的时候怎么排",
    )
    Box(
        Modifier
            .fillMaxWidth()
            .height(totalHeight),
    ) {
        displayOrder.forEachIndexed { index, kind ->
            key(kind) {
                val isDragging = dragging == kind
                val animatedTop by animateFloatAsState(
                    targetValue = index * slotPx,
                    animationSpec = tween(durationMillis = 180),
                    label = "lyricLineSlotTop",
                )
                // 拖动行跟手走原始偏移；邻行动画让位
                val topPx = when (isDragging) {
                    true -> index * slotPx + dragOffsetState.floatValue
                    false -> animatedTop
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(rowHeight)
                        .offset { IntOffset(0, topPx.roundToInt()) }
                        .zIndex(
                            when (isDragging) {
                                true -> 1f
                                false -> 0f
                            },
                        )
                        .background(
                            tokens.glassTint.copy(
                                alpha = when (isDragging) {
                                    true -> maxOf(tokens.glassAlpha, 0.72f)
                                    false -> maxOf(tokens.glassAlpha, 0.38f)
                                },
                            ),
                            YieYuShapes.medium,
                        )
                        .border(
                            width = 1.dp,
                            color = when (isDragging) {
                                true -> tokens.accent
                                false -> tokens.glassBorder
                            },
                            shape = YieYuShapes.medium,
                        )
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LyricDragHandle(
                        kind = kind,
                        position = index + 1,
                        isDragging = isDragging,
                        modifier = Modifier.pointerInput(kind) {
                            detectVerticalDragGestures(
                                onDragStart = {
                                    previewOrderState.value =
                                        viewModel.settings.value.completeLineOrder()
                                    dragOffsetState.floatValue = 0f
                                    draggingState.value = kind
                                },
                                onVerticalDrag = { change, dragAmount ->
                                    change.consume()
                                    var offset = dragOffsetState.floatValue + dragAmount
                                    val order = previewOrderState.value.toMutableList()
                                    var from = order.indexOf(kind)
                                    // 越过邻行中线就交换预览序，并扣掉邻行占位，
                                    // 拖动行始终贴在手指下
                                    while (from < order.lastIndex && offset > slotPx / 2f) {
                                        Collections.swap(order, from, from + 1)
                                        offset -= slotPx
                                        from++
                                    }
                                    while (from > 0 && offset < -slotPx / 2f) {
                                        Collections.swap(order, from, from - 1)
                                        offset += slotPx
                                        from--
                                    }
                                    // 钳在列表范围内，不拖出槽位区
                                    dragOffsetState.floatValue = offset.coerceIn(
                                        -from * slotPx,
                                        (order.lastIndex - from) * slotPx,
                                    )
                                    previewOrderState.value = order
                                },
                                onDragEnd = {
                                    val order = previewOrderState.value
                                    draggingState.value = null
                                    dragOffsetState.floatValue = 0f
                                    order
                                        .takeIf {
                                            it != viewModel.settings.value
                                                .completeLineOrder()
                                        }
                                        ?.let(viewModel::setLineOrder)
                                },
                                onDragCancel = {
                                    draggingState.value = null
                                    dragOffsetState.floatValue = 0f
                                    previewOrderState.value =
                                        viewModel.settings.value.completeLineOrder()
                                },
                            )
                        },
                    )
                    Checkbox(
                        checked = settings.isLineEnabled(kind),
                        onCheckedChange = { enabled ->
                            viewModel.setLineEnabled(kind, enabled)
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "启用${kind.label}"
                        },
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "${index + 1}. ${kind.label}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        LyricMoveButton(
                            text = "上移",
                            kind = kind,
                            enabled = index > 0 && dragging == null,
                            onClick = { viewModel.moveLine(kind, -1) },
                        )
                        LyricMoveButton(
                            text = "下移",
                            kind = kind,
                            enabled = index < displayOrder.lastIndex &&
                                dragging == null,
                            onClick = { viewModel.moveLine(kind, 1) },
                        )
                    }
                }
            }
        }
    }
    AnimatedVisibility(
        visible = displayOrder.none { settings.isLineEnabled(it) },
    ) {
    }
    TextButton(onClick = viewModel::resetLineOrder) {
        Text("重置顺序与启用为默认")
    }
}

/** 六点抓握手柄：整高可拖，读屏报当前位次 */
@Composable
private fun LyricDragHandle(
    kind: LyricLineKind,
    position: Int,
    isDragging: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = modifier
            .size(width = 36.dp, height = 48.dp)
            .semantics {
                contentDescription = "拖动排序：${kind.label}，当前第 $position 位"
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            repeat(3) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    repeat(2) {
                        Box(
                            Modifier
                                .size(4.dp)
                                .background(
                                    when (isDragging) {
                                        true -> tokens.accent
                                        false -> tokens.onBackgroundVariant
                                    },
                                    CircleShape,
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricMoveButton(
    text: String,
    kind: LyricLineKind,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = Modifier
            .size(width = 52.dp, height = 40.dp)
            .alpha(
                when (enabled) {
                    true -> 1f
                    false -> 0.35f
                },
            )
            .semantics { contentDescription = "$text：${kind.label}" }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = tokens.accent,
        )
    }
}

// ------------------------------------------------------------ 歌词时间偏移

@Composable
private fun LyricTimeOffsetSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("歌词时间偏移")
    LyricIntSlider(
        label = "全局偏移",
        hint = "",
        valueText = when (settings.lyricGlobalOffsetMs) {
            0 -> "无偏移"
            else -> "${settings.lyricGlobalOffsetMs} ms"
        },
        value = settings.lyricGlobalOffsetMs,
        range = -ThemeSettings.MAX_LYRIC_GLOBAL_OFFSET_MS..
            ThemeSettings.MAX_LYRIC_GLOBAL_OFFSET_MS,
        step = 50,
        onChange = viewModel::setGlobalOffsetMs,
        onFinished = viewModel::commitPreview,
    )
    TextButton(onClick = {
        viewModel.setGlobalOffsetMs(0)
        viewModel.commitPreview()
    }) { Text("恢复无偏移") }
    SettingsNote(
        "当前这首歌的整体时间偏移在播放页「更多 → 显示」里调，只影响当前歌；" +
            "逐行校准在本页下方「歌词校准」里，校准结果按歌保存",
    )
}

// ---------------------------------------------------------------- 迷你歌词

/** 迷你歌词独立参数组：内容/排版/动效全套，滑杆恒显、所属开关关时置灰。 */
@Composable
private fun MiniLyricSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    val mini = settings.miniLyric
    SettingsSectionTitle("播放页迷你歌词窗")
    SettingsToggleRow(
        title = "双击迷你歌词播放或暂停",
        hint = "",
        checked = mini.doubleTapToggleEnabled,
        onChange = { v -> viewModel.setMini { it.copy(doubleTapToggleEnabled = v) } },
    )
    LyricEnumSelector(
        label = "迷你假名显示",
        hint = "",
        entries = LyricFuriganaMode.entries,
        selected = mini.furiganaMode,
        labelOf = { it.label },
        onSelect = { v -> viewModel.setMini { it.copy(furiganaMode = v) } },
    )
    SettingsToggleRow(
        title = "迷你显示助唱标记",
        hint = "",
        checked = mini.backingMarkerEnabled,
        onChange = { v -> viewModel.setMini { it.copy(backingMarkerEnabled = v) } },
    )
    LyricEnumSelector(
        label = "迷你文字对齐",
        hint = "",
        entries = LyricTextAlign.entries,
        selected = mini.textAlign,
        labelOf = { it.label },
        onSelect = { v -> viewModel.setMini { it.copy(textAlign = v) } },
    )
    LyricFloatSlider(
        label = "迷你主词字号",
        valueText = "${mini.mainFontSizeSp.roundToInt()} sp",
        value = mini.mainFontSizeSp,
        range = 12f..32f,
        steps = 19,
        onChange = { v -> viewModel.previewMini { it.copy(mainFontSizeSp = v) } },
        onFinished = viewModel::commitPreview,
    )
    LyricFloatSlider(
        label = "迷你辅助字号",
        hint = "",
        valueText = "${mini.auxFontSizeSp.roundToInt()} sp",
        value = mini.auxFontSizeSp,
        range = 10f..28f,
        steps = 17,
        onChange = { v -> viewModel.previewMini { it.copy(auxFontSizeSp = v) } },
        onFinished = viewModel::commitPreview,
    )
    LyricFloatSlider(
        label = "迷你行间距",
        valueText = "${mini.lineSpacingDp.roundToInt()} dp",
        value = mini.lineSpacingDp,
        range = 0f..24f,
        steps = 23,
        onChange = { v -> viewModel.previewMini { it.copy(lineSpacingDp = v) } },
        onFinished = viewModel::commitPreview,
    )
    SettingsToggleRow(
        title = "只显示当前歌词",
        hint = "",
        checked = mini.onlyCurrentLine,
        onChange = { v -> viewModel.setMini { it.copy(onlyCurrentLine = v) } },
    )
    LyricEnumSelector(
        label = "单句切换动画",
        hint = "",
        entries = MiniLyricSwitchAnim.entries,
        selected = mini.switchAnim,
        labelOf = { it.label },
        onSelect = { v -> viewModel.setMini { it.copy(switchAnim = v) } },
    )
    LyricEnumSelector(
        label = "迷你高度",
        hint = "",
        entries = MiniLyricHeightMode.entries,
        selected = mini.heightMode,
        labelOf = { it.label },
        onSelect = { v -> viewModel.setMini { it.copy(heightMode = v) } },
    )
    LyricEnumSelector(
        label = "迷你垂直对齐",
        hint = "",
        entries = MiniLyricVerticalAlign.entries,
        selected = mini.verticalAlign,
        labelOf = { it.label },
        onSelect = { v -> viewModel.setMini { it.copy(verticalAlign = v) } },
    )
    SettingsToggleRow(
        title = "迷你当前行背景高亮",
        hint = "",
        checked = mini.currentLineHighlightEnabled,
        onChange = { v ->
            viewModel.setMini { it.copy(currentLineHighlightEnabled = v) }
        },
    )
    SettingsSectionTitle("迷你动效")
    SettingsToggleRow(
        title = "迷你逐字羽化",
        hint = "",
        checked = mini.wordFeatherEnabled,
        onChange = { v -> viewModel.setMini { it.copy(wordFeatherEnabled = v) } },
    )
    LyricFloatSlider(
        label = "迷你羽化宽度",
        hint = "",
        valueText = "${mini.wordFeatherWidthPercent.roundToInt()}% 字号",
        value = mini.wordFeatherWidthPercent,
        range = 0f..100f,
        steps = 99,
        onChange = { v ->
            viewModel.previewMini { it.copy(wordFeatherWidthPercent = v) }
        },
        onFinished = viewModel::commitPreview,
        enabled = mini.wordFeatherEnabled,
    )
    SettingsToggleRow(
        title = "迷你逐字上浮",
        hint = "",
        checked = mini.wordWaveEnabled,
        onChange = { v -> viewModel.setMini { it.copy(wordWaveEnabled = v) } },
    )
    SettingsToggleRow(
        title = "迷你交错滚动",
        hint = "",
        checked = mini.staggerScrollEnabled,
        onChange = { v -> viewModel.setMini { it.copy(staggerScrollEnabled = v) } },
    )
    LyricIntSlider(
        label = "迷你滚动时长",
        hint = "",
        valueText = "${mini.scrollDurationMs} ms",
        value = mini.scrollDurationMs,
        range = 100..1500,
        step = 10,
        onChange = { v -> viewModel.previewMini { it.copy(scrollDurationMs = v) } },
        onFinished = viewModel::commitPreview,
    )
    LyricIntSlider(
        label = "迷你行间延迟",
        hint = "",
        valueText = "${mini.staggerDelayMs} ms",
        value = mini.staggerDelayMs,
        range = 0..200,
        step = 5,
        onChange = { v -> viewModel.previewMini { it.copy(staggerDelayMs = v) } },
        onFinished = viewModel::commitPreview,
        enabled = mini.staggerScrollEnabled,
    )
    SettingsToggleRow(
        title = "迷你距离模糊",
        hint = "",
        checked = mini.depthBlurEnabled,
        onChange = { v -> viewModel.setMini { it.copy(depthBlurEnabled = v) } },
    )
    LyricFloatSlider(
        label = "迷你最大模糊半径",
        valueText = "${mini.depthBlurMaxDp.roundToInt()} dp",
        value = mini.depthBlurMaxDp,
        range = 0f..24f,
        onChange = { v -> viewModel.previewMini { it.copy(depthBlurMaxDp = v) } },
        onFinished = viewModel::commitPreview,
        enabled = mini.depthBlurEnabled,
    )
    LyricIntSlider(
        label = "迷你模糊扩展行数",
        hint = "",
        valueText = "${mini.blurDistanceLines} 行",
        value = mini.blurDistanceLines,
        range = 1..8,
        step = 1,
        onChange = { v -> viewModel.previewMini { it.copy(blurDistanceLines = v) } },
        onFinished = viewModel::commitPreview,
        enabled = mini.depthBlurEnabled,
    )
    SettingsToggleRow(
        title = "迷你多选时清晰",
        hint = "",
        checked = mini.multiSelectClearEnabled,
        onChange = { v ->
            viewModel.setMini { it.copy(multiSelectClearEnabled = v) }
        },
    )
    TextButton(onClick = viewModel::resetMiniMotion) {
        Text("恢复迷你动效默认值")
    }
}

// ---------------------------------------------------------------- 共用控件

/** 枚举单选：箭头原地循环切换（不另弹 UI），文案由策略表给 */
@Composable
private fun <T : Enum<T>> LyricEnumSelector(
    label: String,
    hint: String,
    entries: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    // 箭头选择原地切换：‹ › 循环切档，不另弹 UI
    val tokens = LocalYieYuTokens.current
    val index = entries.indexOf(selected).coerceAtLeast(0)
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(
            onClick = {
                onSelect(entries[(index - 1 + entries.size) % entries.size])
            },
            modifier = Modifier.semantics {
                contentDescription = "$label 上一档"
            },
        ) { Text("‹", style = MaterialTheme.typography.titleLarge) }
        Text(
            labelOf(selected),
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.accent,
        )
        TextButton(
            onClick = { onSelect(entries[(index + 1) % entries.size]) },
            modifier = Modifier.semantics {
                contentDescription = "$label 下一档"
            },
        ) { Text("›", style = MaterialTheme.typography.titleLarge) }
    }
}

@Composable
private fun LyricFloatSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit = {},
    hint: String? = null,
    steps: Int = 0,
    enabled: Boolean = true,
) {
    val tokens = LocalYieYuTokens.current
    Column(Modifier.alpha(when (enabled) { true -> 1f; false -> 0.45f })) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
            )
        }
        hint?.let { SettingsNote(it) }
        CapsuleSlider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
            steps = steps,
            enabled = enabled,
            contentDescription = label,
        )
    }
}

/** 整数滑杆：按 step 吸附，值域与步进由调用方按字段契约给 */
@Composable
private fun LyricIntSlider(
    label: String,
    hint: String,
    valueText: String,
    value: Int,
    range: IntRange,
    step: Int,
    onChange: (Int) -> Unit,
    onFinished: () -> Unit = {},
    enabled: Boolean = true,
) {
    val tokens = LocalYieYuTokens.current
    Column(Modifier.alpha(when (enabled) { true -> 1f; false -> 0.45f })) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = tokens.onBackgroundVariant,
            )
        }
        CapsuleSlider(
            value = value.coerceIn(range).toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(range)) },
            onValueChangeFinished = onFinished,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / step - 1,
            enabled = enabled,
            contentDescription = label,
        )
    }
}

// ------------------------------------------------------------ 文案策略表

/** 预览样例的排版参数：原词为主行，翻译/罗马音为副行 */
private data class LyricPreviewMeta(
    val sample: String,
    val weight: FontWeight,
    val alpha: Float,
    val useImmersiveSize: Boolean,
) {
    fun fontSizeSp(immersiveSp: Float, translationSp: Float): Float =
        when (useImmersiveSize) {
            true -> immersiveSp
            false -> translationSp
        }
}

private fun LyricLineKind.previewMeta(): LyricPreviewMeta = when (this) {
    LyricLineKind.ORIGINAL -> LyricPreviewMeta(
        sample = "当前行歌词的样子",
        weight = FontWeight.SemiBold,
        alpha = 1f,
        useImmersiveSize = true,
    )
    LyricLineKind.TRANSLATION -> LyricPreviewMeta(
        sample = "translation preview",
        weight = FontWeight.Normal,
        alpha = 0.82f,
        useImmersiveSize = false,
    )
    LyricLineKind.ROMA -> LyricPreviewMeta(
        sample = "genzai no gyou no youzu",
        weight = FontWeight.Normal,
        alpha = 0.82f,
        useImmersiveSize = false,
    )
}
