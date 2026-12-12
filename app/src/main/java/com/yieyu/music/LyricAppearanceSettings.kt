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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.FontStore
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.lyricTypeScale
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

/**
 * 歌词显示设置（APP 内歌词页主体）：内容与交互 / 字号与排版 / 当前行位置 /
 * 歌词动效 / 歌词顺序与启用 / 歌词时间偏移说明，大板块下分小板块。
 *
 * 全部字段存 [ThemeSettings]（持久化 + 备份），渲染层只读同一份设置。
 * 滑杆走「本地预览 + debounce 落盘」：拖动时预览立刻跟手，
 * 不每 tick 写 repository 让全 App 重组；commit 只提交本页滑杆字段，
 * 不整表覆盖预览期间其它页面/开关的改动。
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

    fun setCurrentLineHighlightEnabled(enabled: Boolean) =
        update { it.copy(lyricCurrentLineHighlightEnabled = enabled) }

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

    // ---- 当前行位置 ----

    fun setCenterBasis(basis: LyricCenterBasis) =
        update { it.copy(lyricCenterBasis = basis) }

    fun setCenterReference(reference: LyricCenterReference) =
        update { it.copy(lyricCenterReference = reference) }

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
                lyricCenterOffsetPercent = pending.lyricCenterOffsetPercent,
                lyricWordFeatherWidthPercent = pending.lyricWordFeatherWidthPercent,
                lyricScrollDurationMs = pending.lyricScrollDurationMs,
                lyricStaggerDelayMs = pending.lyricStaggerDelayMs,
                lyricBlurDistanceLines = pending.lyricBlurDistanceLines,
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
internal fun ThemeSettings.completeLineOrder(): List<LyricLineKind> =
    (lyricLineOrder + LyricLineKind.entries).distinct()

/** 每种行的启用开关字段（策略表：新增行种类只加一行 when 分支） */
internal fun ThemeSettings.isLineEnabled(kind: LyricLineKind): Boolean = when (kind) {
    LyricLineKind.ORIGINAL -> lyricOriginalEnabled
    LyricLineKind.TRANSLATION -> lyricTranslationEnabled
    LyricLineKind.ROMA -> lyricRomaEnabled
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
        LyricCenterSection(settings, viewModel)
        LyricMotionSection(settings, viewModel)
        LyricLineOrderSection(settings, viewModel)
        LyricTimeOffsetSection()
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
        title = "完整歌词当前行背景高亮",
        hint = "完整歌词里当前行整行垫一层背景高亮，一眼定位正在唱哪行",
        checked = settings.lyricCurrentLineHighlightEnabled,
        onChange = viewModel::setCurrentLineHighlightEnabled,
    )
    SettingsToggleRow(
        title = "双击歌词播放或暂停",
        hint = "在歌词上双击切换播放/暂停；关掉后双击不触发，单击选行照常",
        checked = settings.lyricDoubleTapToggleEnabled,
        onChange = viewModel::setDoubleTapToggleEnabled,
    )
    LyricEnumSelector(
        label = "假名显示",
        hint = "日文歌词自带假名注音时，注音放在原词上方或下方；" +
            "当前歌词不含假名时不显示，不会凭空生成注音",
        entries = LyricFuriganaMode.entries,
        selected = settings.lyricFuriganaMode,
        labelOf = { it.label },
        onSelect = viewModel::setFuriganaMode,
    )
    SettingsToggleRow(
        title = "显示助唱标记",
        hint = "歌词自带助唱/和声标记时把标记显示出来；没有标记的歌不受影响",
        checked = settings.lyricBackingMarkerEnabled,
        onChange = viewModel::setBackingMarkerEnabled,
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
    SettingsNote("字体、字号、行距作用于沉浸歌词与播放页歌词窗，字体同时用于桌面歌词与歌词海报")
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
    SettingsToggleRow(
        title = "汉字拼音注音",
        hint = "本地拼音表逐字注音（约 5000 常用字，不联网）；" +
            "多音字取常用读音，生僻字不注音，可能与语境不符",
        checked = settings.lyricPinyinEnabled,
        onChange = viewModel::setPinyinEnabled,
    )
    SettingsToggleRow(
        title = "合唱双色",
        hint = "双人对唱按声部分色并左右对齐：优先按歌词自带的男/女/合标记，" +
            "无标记时歌手为双人才按行交替推测（合唱段可能不准）；" +
            "识别不出双人时不上色",
        checked = settings.lyricDuetEnabled,
        onChange = viewModel::setDuetEnabled,
    )
    LyricPreview(settings)
    SettingsNote("预览按下方「歌词顺序与启用」的顺序与开关渲染当前行")
}

/**
 * 即时预览：邻行 + 当前行（按顺序/启用组合渲染原词/翻译/罗马音，
 * 假名位置与当前行背景高亮同步所见即所得）。
 */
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
            modifier = Modifier
                .clip(YieYuShapes.medium)
                .background(
                    tokens.accent.copy(
                        alpha = when (settings.lyricCurrentLineHighlightEnabled) {
                            true -> 0.22f
                            false -> 0f
                        },
                    ),
                )
                .padding(horizontal = 14.dp, vertical = 8.dp),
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
    val mainLine: @Composable () -> Unit = {
        Text(
            text = meta.sample,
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

// ---------------------------------------------------------------- 当前行位置

@Composable
private fun LyricCenterSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("当前行位置")
    LyricEnumSelector(
        label = "基准",
        hint = "当前行停靠位置按什么算：基于屏幕整高，或只按歌词区域的高度",
        entries = LyricCenterBasis.entries,
        selected = settings.lyricCenterBasis,
        labelOf = { it.label },
        onSelect = viewModel::setCenterBasis,
    )
    LyricEnumSelector(
        label = "参照区域",
        hint = "居中的参照点取应用窗口中心，还是歌词区域自己的中心",
        entries = LyricCenterReference.entries,
        selected = settings.lyricCenterReference,
        labelOf = { it.label },
        onSelect = viewModel::setCenterReference,
    )
    LyricFloatSlider(
        label = "偏移",
        hint = "在参照中心基础上再上下挪，百分比按所选基准算；0% 就是正居中",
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
}

// ---------------------------------------------------------------- 歌词动效

@Composable
private fun LyricMotionSection(
    settings: ThemeSettings,
    viewModel: LyricAppearanceViewModel,
) {
    SettingsSectionTitle("歌词动效")
    SettingsToggleRow(
        title = "歌词动效",
        hint = "逐字进度、滚动与模糊等动态效果的总开关；关掉只保留静态高亮与滚动",
        checked = settings.lyricAnimationEnabled,
        onChange = viewModel::setAnimationEnabled,
    )
    AnimatedVisibility(visible = settings.lyricAnimationEnabled) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LyricFloatSlider(
                label = "动效强度",
                valueText = "${(settings.lyricAnimationIntensity * 100).toInt()}%",
                value = settings.lyricAnimationIntensity,
                range = 0f..1f,
                onChange = viewModel::setAnimationIntensity,
                onFinished = viewModel::commitPreview,
            )
            SettingsToggleRow(
                title = "逐字进度羽化",
                hint = "逐字唱到的边界不硬切，边缘按羽化宽度柔和过渡",
                checked = settings.lyricWordFeatherEnabled,
                onChange = viewModel::setWordFeatherEnabled,
            )
            AnimatedVisibility(visible = settings.lyricWordFeatherEnabled) {
                LyricFloatSlider(
                    label = "羽化宽度",
                    hint = "按字号的百分比算，越大边界越柔、越小越利落",
                    valueText =
                        "${settings.lyricWordFeatherWidthPercent.roundToInt()}% 字号",
                    value = settings.lyricWordFeatherWidthPercent,
                    range = 0f..100f,
                    steps = 99,
                    onChange = viewModel::setWordFeatherWidthPercent,
                    onFinished = viewModel::commitPreview,
                )
            }
            SettingsToggleRow(
                title = "逐字波浪上浮",
                hint = "唱到的字依次轻轻上浮，像波浪推过整行",
                checked = settings.lyricWordWaveEnabled,
                onChange = viewModel::setWordWaveEnabled,
            )
            SettingsToggleRow(
                title = "交错滚动",
                hint = "换行滚动时各行错开一点时间依次到位，不整屏一起动",
                checked = settings.lyricStaggerScrollEnabled,
                onChange = viewModel::setStaggerScrollEnabled,
            )
            AnimatedVisibility(visible = settings.lyricStaggerScrollEnabled) {
                LyricIntSlider(
                    label = "行间延迟",
                    hint = "交错滚动时相邻两行启动的时间差",
                    valueText = "${settings.lyricStaggerDelayMs} ms",
                    value = settings.lyricStaggerDelayMs,
                    range = 0..200,
                    step = 5,
                    onChange = viewModel::setStaggerDelayMs,
                    onFinished = viewModel::commitPreview,
                )
            }
            LyricIntSlider(
                label = "滚动时长",
                hint = "切到下一行时歌词滚动动画走多久",
                valueText = "${settings.lyricScrollDurationMs} ms",
                value = settings.lyricScrollDurationMs,
                range = 100..1500,
                step = 10,
                onChange = viewModel::setScrollDurationMs,
                onFinished = viewModel::commitPreview,
            )
            SettingsToggleRow(
                title = "距离渐进模糊",
                hint = "当前行清晰，离当前行越远越糊（景深对焦感）；" +
                    "真模糊需要 Android 12+，低版本用透明度补偿",
                checked = settings.lyricDepthBlurEnabled,
                onChange = viewModel::setDepthBlurEnabled,
            )
            AnimatedVisibility(visible = settings.lyricDepthBlurEnabled) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LyricFloatSlider(
                        label = "最大模糊半径",
                        valueText = "${settings.lyricDepthBlurMaxDp.toInt()} dp",
                        value = settings.lyricDepthBlurMaxDp,
                        range = 0f..ThemeSettings.MAX_LYRIC_DEPTH_BLUR_DP,
                        onChange = viewModel::setDepthBlurMaxDp,
                        onFinished = viewModel::commitPreview,
                    )
                    LyricIntSlider(
                        label = "达到最大模糊的距离",
                        hint = "离当前行这么多行时糊到最大，中间逐行渐进",
                        valueText = "${settings.lyricBlurDistanceLines} 行",
                        value = settings.lyricBlurDistanceLines,
                        range = 1..8,
                        step = 1,
                        onChange = viewModel::setBlurDistanceLines,
                        onFinished = viewModel::commitPreview,
                    )
                }
            }
            SettingsToggleRow(
                title = "浏览时清晰",
                hint = "手动滚动浏览歌词时临时取消模糊，看清每一行；" +
                    "松手回到当前行后恢复渐进模糊",
                checked = settings.lyricBrowseClearEnabled,
                onChange = viewModel::setBrowseClearEnabled,
            )
        }
    }
    TextButton(onClick = viewModel::resetMotion) {
        Text("重置动效为默认")
    }
}

// ------------------------------------------------------------ 歌词顺序与启用

/**
 * 原词 / 翻译 / 罗马音的上下顺序与各自启用：按住左侧手柄真拖拽排序
 * （跟手、邻行让位、松手落盘），上/下移按钮作无障碍备选，
 * 勾选决定这种行显不显。实现口径与解析优先级排序一致：
 * 本节嵌在设置页滚动容器里，绝对定位槽位 + 固定行高，不套 LazyColumn。
 */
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
                            RoundedCornerShape(16.dp),
                        )
                        .border(
                            width = 1.dp,
                            color = when (isDragging) {
                                true -> tokens.accent
                                false -> tokens.glassBorder
                            },
                            shape = RoundedCornerShape(16.dp),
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
                        SettingsNote(kind.uiHint())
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
        SettingsNote("三种行都关了：歌词将无内容可显示，至少启用一种。")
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
private fun LyricTimeOffsetSection() {
    SettingsSectionTitle("歌词时间偏移")
    SettingsNote(
        "当前这首歌的整体时间偏移在播放页「更多 → 显示」里调，只影响当前歌；" +
            "逐行校准在本页下方「歌词校准」里，校准结果按歌保存",
    )
}

// ---------------------------------------------------------------- 共用控件

/** 枚举单选小板块：标题 + 说明 + 胶囊分段，文案由策略表给 */
@Composable
private fun <T : Enum<T>> LyricEnumSelector(
    label: String,
    hint: String,
    entries: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        SettingsNote(hint)
        CapsuleSegmented(
            options = entries.map(labelOf),
            selectedIndex = entries.indexOf(selected),
            onSelect = { onSelect(entries[it]) },
        )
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
) {
    val tokens = LocalYieYuTokens.current
    Column {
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
) {
    val tokens = LocalYieYuTokens.current
    Column {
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
        SettingsNote(hint)
        CapsuleSlider(
            value = value.coerceIn(range).toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(range)) },
            onValueChangeFinished = onFinished,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / step - 1,
        )
    }
}

// ------------------------------------------------------------ 文案策略表

private fun LyricLineKind.uiHint(): String = when (this) {
    LyricLineKind.ORIGINAL -> "歌词原文行"
    LyricLineKind.TRANSLATION -> "歌词源带译文时显示，没有译文的歌不生成"
    LyricLineKind.ROMA -> "日韩曲等带音译时显示，没有音译的歌不显示"
}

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
