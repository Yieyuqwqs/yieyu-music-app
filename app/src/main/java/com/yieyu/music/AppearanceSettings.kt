package com.yieyu.music

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.AccentSwatches
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.BackgroundImageStore
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.lyricDepthBlur
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 外观设置：只有一套完全自定义的主题配置，没有预设主题可选。
 *
 * 滑杆走「本地预览 + debounce 落盘」：拖动时只更新本页的预览状态
 * （滑杆位置/数值/预览框立刻跟手），不每 tick 写 repository——
 * 那会让全 App 跟着重组并每 tick 落盘。松手或停顿 300ms 才提交，
 * 提交后根布局读 repository 生效。
 */
@HiltViewModel
class AppearanceViewModel @Inject constructor(
    private val repository: ThemeSettingsRepository,
    private val backgroundStore: BackgroundImageStore,
) : ViewModel() {

    /** 滑杆拖动中的本地预览；null = 没有未提交的预览，直接用 repository 的值 */
    private val _preview = MutableStateFlow<ThemeSettings?>(null)
    private var commitJob: Job? = null

    /** 本页展示用：有预览显示预览，否则显示已落盘的值 */
    val settings: StateFlow<ThemeSettings> =
        combine(repository.settings, _preview) { persisted, preview -> preview ?: persisted }
            .stateIn(viewModelScope, SharingStarted.Eagerly, repository.settings.value)

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 导入背景图/提取主色进行中：按钮禁用防连点 */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun importBackground(uri: Uri) {
        if (_busy.value) return
        commitPreview()
        _busy.value = true
        viewModelScope.launch {
            try {
                val imported = backgroundStore.import(uri)
                if (imported == null) {
                    _message.value = "这张图读不出来，换一张试试"
                    return@launch
                }
                val oldPath = repository.settings.value.backgroundImagePath
                repository.update { current ->
                    current.copy(
                        backgroundImagePath = imported.path,
                        // 换图自动按新图主色生成强调色；提取不到就保留用户原来的
                        accentArgb = imported.accentArgb ?: current.accentArgb,
                    )
                }
                if (oldPath != imported.path) backgroundStore.deleteIfOurs(oldPath)
                _message.value = if (imported.accentArgb != null) {
                    "背景图已更新，强调色已按图片主色生成"
                } else {
                    "背景图已更新"
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun clearBackground() {
        commitPreview()
        val oldPath = repository.settings.value.backgroundImagePath
        repository.update { it.copy(backgroundImagePath = null) }
        backgroundStore.deleteIfOurs(oldPath)
        _message.value = "已清除背景图"
    }

    fun extractAccentFromBackground() {
        if (_busy.value) return
        val path = repository.settings.value.backgroundImagePath ?: return
        commitPreview()
        _busy.value = true
        viewModelScope.launch {
            try {
                val accent = backgroundStore.extractAccentFromFile(path)
                if (accent != null) {
                    repository.update { it.copy(accentArgb = accent) }
                    _message.value = "已按背景图主色生成强调色"
                } else {
                    _message.value = "没能从这张图提取主色"
                }
            } finally {
                _busy.value = false
            }
        }
    }

    // ---- 滑杆：只改本地预览，debounce/松手才落盘 ----
    fun setBlur(value: Float) = preview { it.copy(blurRadiusDp = value) }
    fun setScrim(value: Float) = preview { it.copy(scrimAlpha = value) }
    fun setGlass(value: Float) = preview { it.copy(glassAlpha = value) }
    fun setGlassBlur(value: Float) = preview { it.copy(glassBlurRadiusDp = value) }
    fun setLyricAnimationIntensity(value: Float) =
        preview { it.copy(lyricAnimationIntensity = value) }

    fun setLyricDepthBlurMax(value: Float) =
        preview { it.copy(lyricDepthBlurMaxDp = value) }

    fun setLyricDepthBlurFalloff(value: Float) =
        preview { it.copy(lyricDepthBlurFalloff = value) }

    private fun preview(transform: (ThemeSettings) -> ThemeSettings) {
        _preview.update { transform(it ?: repository.settings.value) }
        commitJob?.cancel()
        commitJob = viewModelScope.launch {
            delay(COMMIT_DEBOUNCE_MS)
            commitPreview()
        }
    }

    /**
     * 把预览的滑杆字段提交到 repository（落盘 + 全 App 生效）。
     * 只写滑杆字段，不整表覆盖，避免盖掉预览期间的其它改动；
     * 提交后若预览已被新拖动替换，不清它。
     */
    fun commitPreview() {
        commitJob?.cancel()
        commitJob = null
        val pending = _preview.value ?: return
        repository.update { current ->
            current.copy(
                blurRadiusDp = pending.blurRadiusDp,
                scrimAlpha = pending.scrimAlpha,
                glassAlpha = pending.glassAlpha,
                glassBlurRadiusDp = pending.glassBlurRadiusDp,
                lyricAnimationIntensity = pending.lyricAnimationIntensity,
                lyricDepthBlurMaxDp = pending.lyricDepthBlurMaxDp,
                lyricDepthBlurFalloff = pending.lyricDepthBlurFalloff,
            )
        }
        if (_preview.value == pending) _preview.value = null
    }

    // ---- 非滑杆项：立刻生效；先提交未落盘的预览，避免预览盖掉它们 ----
    fun setAccent(argb: Int) {
        commitPreview()
        repository.update { it.copy(accentArgb = argb) }
    }

    fun setDarkText(value: Boolean) {
        commitPreview()
        repository.update { it.copy(darkText = value) }
    }

    fun setLyricAnimationEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricAnimationEnabled = value) }
    }

    fun setLyricDepthBlurEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricDepthBlurEnabled = value) }
    }

    fun resetAll() {
        commitJob?.cancel()
        commitJob = null
        _preview.value = null
        repository.reset()
        _message.value = "外观已恢复起始参数"
    }

    override fun onCleared() {
        // 页面销毁时还有未提交的预览（debounce 没到）：同步落盘不丢改动
        commitPreview()
        super.onCleared()
    }

    private companion object {
        const val COMMIT_DEBOUNCE_MS = 300L
    }

    fun consumeMessage() {
        _message.value = null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceSettingsSection(
    viewModel: AppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let(viewModel::importBackground) }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importBackground) }

    GlassSurface(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("外观", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "主题完全自己调：背景图、模糊、暗化、玻璃、强调色，改完立刻生效",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 背景图预览（带当前模糊/遮罩的近似效果）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(YieYuShapes.medium)
                    .background(tokens.backgroundBase),
                contentAlignment = Alignment.Center,
            ) {
                val path = settings.backgroundImagePath
                if (path != null && File(path).isFile) {
                    AsyncImage(
                        model = File(path),
                        contentDescription = "当前背景图",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(tokens.scrimColor.copy(alpha = tokens.scrimAlpha)),
                    )
                    Text(
                        text = "背景图预览",
                        color = tokens.onBackground,
                        style = MaterialTheme.typography.labelMedium,
                    )
                } else {
                    Text(
                        text = "未设置背景图（强调色渐变底）",
                        color = tokens.onBackgroundVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    enabled = !busy,
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.size(6.dp))
                        Text("处理中…")
                    } else {
                        Text("相册选图")
                    }
                }
                TextButton(
                    onClick = { filePicker.launch(arrayOf("image/*")) },
                    enabled = !busy,
                ) {
                    Text("文件选图")
                }
                if (settings.backgroundImagePath != null) {
                    TextButton(
                        onClick = viewModel::clearBackground,
                        enabled = !busy,
                    ) { Text("清除") }
                }
            }
            message?.let { msg ->
                Text(
                    text = "» $msg",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { viewModel.consumeMessage() },
                )
            }

            AppearanceSlider(
                label = "背景模糊",
                valueText = "${settings.blurRadiusDp.toInt()} dp",
                value = settings.blurRadiusDp,
                range = 0f..ThemeSettings.MAX_BLUR_DP,
                onChange = viewModel::setBlur,
                onFinished = viewModel::commitPreview,
            )
            AppearanceSlider(
                label = if (settings.darkText) "背景压亮（遮罩）" else "背景暗化（遮罩）",
                valueText = "${(settings.scrimAlpha * 100).toInt()}%",
                value = settings.scrimAlpha,
                range = ThemeSettings.MIN_SCRIM_ALPHA..ThemeSettings.MAX_SCRIM_ALPHA,
                onChange = viewModel::setScrim,
                onFinished = viewModel::commitPreview,
            )
            AppearanceSlider(
                label = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    "玻璃模糊（毛玻璃）"
                } else {
                    "玻璃模糊（本机低于 Android 12，无真模糊，靠加重玻璃底色）"
                },
                valueText = if (settings.glassBlurRadiusDp <= 0f) {
                    "关"
                } else {
                    "${settings.glassBlurRadiusDp.toInt()} dp"
                },
                value = settings.glassBlurRadiusDp,
                range = 0f..ThemeSettings.MAX_GLASS_BLUR_DP,
                onChange = viewModel::setGlassBlur,
                onFinished = viewModel::commitPreview,
            )
            AppearanceSlider(
                label = "玻璃卡透明度",
                valueText = "${(settings.glassAlpha * 100).toInt()}%",
                value = settings.glassAlpha,
                range = ThemeSettings.MIN_GLASS_ALPHA..ThemeSettings.MAX_GLASS_ALPHA,
                onChange = viewModel::setGlass,
                onFinished = viewModel::commitPreview,
            )

            Text("强调色", style = MaterialTheme.typography.bodyMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AccentSwatches.forEach { argb ->
                    val selected = settings.accentArgb == argb
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable { viewModel.setAccent(argb) }
                            .padding(6.dp)
                            .clip(CircleShape)
                            .background(Color(argb))
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                                shape = CircleShape,
                            ),
                    )
                }
            }
            if (settings.backgroundImagePath != null) {
                TextButton(
                    onClick = viewModel::extractAccentFromBackground,
                    enabled = !busy,
                ) {
                    Text(if (busy) "提取中…" else "从背景图提取主色")
                }
            }

            AppearanceSwitch(
                title = "深色文字",
                hint = "关 = 浅色文字配深色遮罩；开 = 深色文字配浅色遮罩",
                checked = settings.darkText,
                onChange = viewModel::setDarkText,
            )

            Spacer(Modifier.height(2.dp))
            Text("歌词动效", style = MaterialTheme.typography.bodyMedium)
            AppearanceSwitch(
                title = "歌词动效",
                hint = "逐字平滑上色、当前行缩放、间奏呼吸点",
                checked = settings.lyricAnimationEnabled,
                onChange = viewModel::setLyricAnimationEnabled,
            )
            if (settings.lyricAnimationEnabled) {
                AppearanceSlider(
                    label = "动效强度",
                    valueText = "${(settings.lyricAnimationIntensity * 100).toInt()}%",
                    value = settings.lyricAnimationIntensity,
                    range = 0f..1f,
                    onChange = viewModel::setLyricAnimationIntensity,
                    onFinished = viewModel::commitPreview,
                )
                AppearanceSwitch(
                    title = "歌词景深模糊",
                    hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        "当前行清晰，非当前行越远越糊；手动滚动时临时取消"
                    } else {
                        "当前行清晰，非当前行越远越淡（本机系统低于 Android 12，无真模糊，用透明度补偿）"
                    },
                    checked = settings.lyricDepthBlurEnabled,
                    onChange = viewModel::setLyricDepthBlurEnabled,
                )
                if (settings.lyricDepthBlurEnabled) {
                    AppearanceSlider(
                        label = "模糊最大半径",
                        valueText = "${settings.lyricDepthBlurMaxDp.toInt()} dp",
                        value = settings.lyricDepthBlurMaxDp,
                        range = 0f..ThemeSettings.MAX_LYRIC_DEPTH_BLUR_DP,
                        onChange = viewModel::setLyricDepthBlurMax,
                    onFinished = viewModel::commitPreview,
                    )
                    AppearanceSlider(
                        label = "模糊衰减强度",
                        valueText = "${(settings.lyricDepthBlurFalloff * 100).toInt()}%",
                        value = settings.lyricDepthBlurFalloff,
                        range = ThemeSettings.MIN_LYRIC_DEPTH_BLUR_FALLOFF..1f,
                        onChange = viewModel::setLyricDepthBlurFalloff,
                    onFinished = viewModel::commitPreview,
                    )
                    // 景深即时预览：拖滑杆立刻看到邻行/远行的模糊程度
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        listOf(2, 1, 0, 1, 2).forEach { distance ->
                            Text(
                                text = if (distance == 0) "当前行清晰" else "非当前行景深模糊",
                                color = if (distance == 0) {
                                    tokens.accent
                                } else {
                                    tokens.onBackground
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.lyricDepthBlur(distance = distance),
                            )
                        }
                    }
                }
            }

            TextButton(onClick = viewModel::resetAll) { Text("恢复起始参数") }
        }
    }
}

@Composable
private fun AppearanceSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    /** 松手提交：拖动中只预览，松手立刻落盘（不等 debounce） */
    onFinished: () -> Unit = {},
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                text = valueText,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

@Composable
private fun AppearanceSwitch(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = hint,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        CapsuleSwitch(checked = checked, onCheckedChange = onChange)
    }
}
