package com.yieyu.music

import android.net.Uri
import android.widget.Toast
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.AccentMode
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.TextMode
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.AccentSwatches
import com.yieyu.core.ui.CapsuleSegmented
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.BackgroundImportResult
import com.yieyu.core.ui.BackgroundImageStore
import com.yieyu.core.ui.BackgroundVideoImportResult
import com.yieyu.core.ui.BackgroundVideoStore
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.backgroundImageTransform
import com.yieyu.core.domain.util.LyricTiming
import com.yieyu.core.ui.lyricFocusLayer
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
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
    private val backgroundVideoStore: BackgroundVideoStore,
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

    /** 消息序号：同文案连发也能重新触发 Toast（只看文案会漏掉第二次） */
    private val _messageSeq = MutableStateFlow(0L)
    val messageSeq: StateFlow<Long> = _messageSeq.asStateFlow()

    fun showMessage(text: String) {
        _message.value = text
        _messageSeq.value += 1
    }

    /** 导入背景图/提取主色进行中：按钮禁用防连点 */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun importBackground(uri: Uri, onResult: (Boolean) -> Unit = {}) {
        if (_busy.value) return
        commitPreview()
        _busy.value = true
        viewModelScope.launch {
            try {
                when (val result = backgroundStore.importDetailed(uri)) {
                    is BackgroundImportResult.Failure -> {
                        val detail = result.detail?.takeIf { it.isNotBlank() }
                        showMessage(
                            result.failure.userMessage +
                                if (detail != null) "（$detail）" else "",
                        )
                        onResult(false)
                    }
                    is BackgroundImportResult.Success -> {
                        val imported = result.imported
                        val oldPath = repository.settings.value.backgroundImagePath
                        val oldVideo = repository.settings.value.backgroundVideoPath
                        val oldPoster =
                            repository.settings.value.backgroundVideoPosterPath
                        repository.update { current ->
                            current.copy(
                                backgroundImagePath = imported.path,
                                // 图片/视频二选一：设图片清视频
                                backgroundVideoPath = null,
                                backgroundVideoPosterPath = null,
                                // 换图重置焦点/缩放：旧图的焦点对新图没意义
                                backgroundFocusX = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
                                backgroundFocusY = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
                                backgroundZoom = ThemeSettings.DEFAULT_BACKGROUND_ZOOM,
                                // 主色导入时一次性提取缓存；只有「随背景图」模式才
                                // 让它成为强调色，手动/随封面模式不被换图偷改颜色
                                backgroundAccentArgb = imported.accentArgb,
                                accentArgb = if (
                                    current.accentMode == AccentMode.BACKGROUND
                                ) {
                                    imported.accentArgb ?: current.accentArgb
                                } else {
                                    current.accentArgb
                                },
                                // 亮度导入时一次性采样缓存：文字深浅/遮罩厚度靠它，
                                // 运行时零采样开销
                                backgroundLuminance = imported.luminance?.mean,
                                backgroundLuminanceLow = imported.luminance?.low,
                                backgroundLuminanceHigh = imported.luminance?.high,
                            )
                        }
                        if (oldPath != imported.path) backgroundStore.deleteIfOurs(oldPath)
                        backgroundVideoStore.deleteIfOurs(oldVideo)
                        backgroundVideoStore.deleteIfOurs(oldPoster)
                        onResult(true)
                        showMessage(
                            if (imported.accentArgb != null &&
                                repository.settings.value.accentMode ==
                                AccentMode.BACKGROUND
                            ) {
                                "背景图已更新，强调色已按图片主色生成"
                            } else {
                                "背景图已更新"
                            },
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // repository 落盘等任何一步抛错都要给用户可见反馈，
                // 以前只有 try-finally，异常直接崩/无声，busy 还看似卡死
                showMessage("背景图导入失败：${e.message ?: e.javaClass.simpleName}，请重试或改用文件选图")
                onResult(false)
            } finally {
                _busy.value = false
            }
        }
    }

    fun clearBackground() {
        if (_busy.value) return
        commitPreview()
        try {
            val old = repository.settings.value
            repository.update {
                it.copy(
                    backgroundImagePath = null,
                    backgroundVideoPath = null,
                    backgroundVideoPosterPath = null,
                    backgroundLuminance = null,
                    backgroundLuminanceLow = null,
                    backgroundLuminanceHigh = null,
                    backgroundAccentArgb = null,
                    // 没了背景图，「随背景图」无色可随：回手动色并切回手动模式
                    accentMode = if (it.accentMode == AccentMode.BACKGROUND) {
                        AccentMode.MANUAL
                    } else {
                        it.accentMode
                    },
                    accentArgb = if (it.accentMode == AccentMode.BACKGROUND) {
                        it.manualAccentArgb
                    } else {
                        it.accentArgb
                    },
                )
            }
            backgroundStore.deleteIfOurs(old.backgroundImagePath)
            backgroundVideoStore.deleteIfOurs(old.backgroundVideoPath)
            backgroundVideoStore.deleteIfOurs(old.backgroundVideoPosterPath)
            showMessage("已清除背景")
        } catch (e: Throwable) {
            showMessage("清除背景失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 导入动态视频壁纸：复制落盘 + 首帧海报；与背景图二选一 */
    fun importBackgroundVideo(uri: Uri) {
        if (_busy.value) return
        commitPreview()
        _busy.value = true
        viewModelScope.launch {
            try {
                when (val result = backgroundVideoStore.importDetailed(uri)) {
                    is BackgroundVideoImportResult.Failure ->
                        showMessage(result.message)
                    is BackgroundVideoImportResult.Success -> {
                        val imported = result.imported
                        val old = repository.settings.value
                        repository.update { current ->
                            current.copy(
                                backgroundVideoPath = imported.videoPath,
                                backgroundVideoPosterPath = imported.posterPath,
                                backgroundImagePath = null,
                                backgroundLuminance = imported.luminance?.mean,
                                backgroundLuminanceLow = imported.luminance?.low,
                                backgroundLuminanceHigh = imported.luminance?.high,
                            )
                        }
                        backgroundStore.deleteIfOurs(old.backgroundImagePath)
                        backgroundVideoStore.deleteIfOurs(old.backgroundVideoPath)
                        backgroundVideoStore.deleteIfOurs(
                            old.backgroundVideoPosterPath,
                        )
                        showMessage("动态视频壁纸已启用（循环静音，耗电高于静态图）")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showMessage(
                    "视频壁纸导入失败：${e.message ?: e.javaClass.simpleName}",
                )
            } finally {
                _busy.value = false
            }
        }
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
                    repository.update {
                        it.copy(
                            accentArgb = accent,
                            backgroundAccentArgb = accent,
                            accentMode = AccentMode.BACKGROUND,
                        )
                    }
                    showMessage("已按背景图主色生成强调色（动态取色：随背景图）")
                } else {
                    showMessage("没能从这张图提取主色")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showMessage("提取主色失败：${e.message ?: e.javaClass.simpleName}")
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

    fun setBackgroundZoom(value: Float) = preview { it.copy(backgroundZoom = value) }

    /**
     * 预览框内拖动/双指：pan 是相对预览框宽高的位移分数（拖图右移=焦点左移），
     * zoomFactor 是双指缩放倍率。走预览+debounce 落盘，拖动中全 App 不逐帧重组，
     * 松手（commitPreview）或停顿 300ms 后背景按新焦点裁切。
     */
    fun adjustBackgroundTransform(panXFraction: Float, panYFraction: Float, zoomFactor: Float) =
        preview { current ->
            val zoom = (current.backgroundZoom * zoomFactor)
                .coerceIn(ThemeSettings.MIN_BACKGROUND_ZOOM, ThemeSettings.MAX_BACKGROUND_ZOOM)
            current.copy(
                backgroundFocusX = (current.backgroundFocusX -
                    panXFraction / current.backgroundZoom).coerceIn(0f, 1f),
                backgroundFocusY = (current.backgroundFocusY -
                    panYFraction / current.backgroundZoom).coerceIn(0f, 1f),
                backgroundZoom = zoom,
            )
        }

    /** 点按预览框定焦点：落点即焦点（预览框宽高分数），走同一预览+落盘通道 */
    fun setBackgroundFocus(xFraction: Float, yFraction: Float) =
        preview { current ->
            current.copy(
                backgroundFocusX = xFraction.coerceIn(0f, 1f),
                backgroundFocusY = yFraction.coerceIn(0f, 1f),
            )
        }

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
                backgroundFocusX = pending.backgroundFocusX,
                backgroundFocusY = pending.backgroundFocusY,
                backgroundZoom = pending.backgroundZoom,
            )
        }
        if (_preview.value == pending) _preview.value = null
    }

    // ---- 非滑杆项：立刻生效；先提交未落盘的预览，避免预览盖掉它们 ----
    /** 手动选色：切回手动模式并记住这一色（动态色不再覆盖） */
    fun setAccent(argb: Int) {
        commitPreview()
        repository.update {
            it.copy(
                accentArgb = argb,
                manualAccentArgb = argb,
                accentMode = AccentMode.MANUAL,
            )
        }
    }

    /**
     * 切换强调色来源。随背景图：用导入时缓存的主色（没有就现提取一次并缓存）；
     * 随当前封面：只切模式，根布局按当前曲封面提取并应用（每首歌缓存一次）；
     * 手动：恢复用户自己选的那一色。
     */
    fun setAccentMode(mode: AccentMode) {
        commitPreview()
        when (mode) {
            AccentMode.MANUAL -> repository.update {
                it.copy(accentMode = mode, accentArgb = it.manualAccentArgb)
            }
            AccentMode.COVER -> {
                repository.update { it.copy(accentMode = mode) }
                showMessage("动态取色：随当前封面（切歌自动换色，提取结果会缓存）")
            }
            AccentMode.BACKGROUND -> {
                val current = repository.settings.value
                val cached = current.backgroundAccentArgb
                when {
                    cached != null -> repository.update {
                        it.copy(accentMode = mode, accentArgb = cached)
                    }
                    current.backgroundImagePath != null -> extractAccentFromBackground()
                    else -> showMessage("还没有背景图：先导入背景图，或改用随当前封面")
                }
            }
        }
    }

    fun setTextMode(mode: TextMode) {
        commitPreview()
        repository.update {
            it.copy(
                textMode = mode,
                // 手动档同步记录偏好，AUTO 无采样时回退到它
                darkText = when (mode) {
                    TextMode.DARK -> true
                    TextMode.LIGHT -> false
                    TextMode.AUTO_BACKGROUND -> it.darkText
                },
            )
        }
    }

    fun setLyricAnimationEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricAnimationEnabled = value) }
    }

    fun setLyricDepthBlurEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(lyricDepthBlurEnabled = value) }
    }

    fun setCoverStyle(style: CoverStyle) {
        commitPreview()
        repository.update { it.copy(coverStyle = style) }
    }

    fun setSpectrumStyle(style: SpectrumStyle) {
        commitPreview()
        repository.update { it.copy(spectrumStyle = style) }
    }

    fun setBeatPulseEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(beatPulseEnabled = value) }
    }

    fun setBackgroundDriftEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(backgroundDriftEnabled = value) }
    }

    /** 播放页是否透出动态视频壁纸（关 = 播放页恢复封面取色流体底） */
    fun setPlayerVideoWallpaperEnabled(value: Boolean) {
        commitPreview()
        repository.update { it.copy(playerVideoWallpaperEnabled = value) }
    }

    fun resetBackgroundFocus() {
        commitPreview()
        repository.update {
            it.copy(
                backgroundFocusX = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
                backgroundFocusY = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
                backgroundZoom = ThemeSettings.DEFAULT_BACKGROUND_ZOOM,
            )
        }
    }

    fun resetAll() {
        commitJob?.cancel()
        commitJob = null
        _preview.value = null
        repository.reset()
        showMessage("外观已恢复起始参数")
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

/** 外观设置拆到三个设置子页复用：主题与背景 / 播放器 / APP 内歌词动效 */
enum class AppearancePart { THEME, PLAYER, LYRIC_ANIMATION, ALL }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppearanceSettingsSection(
    part: AppearancePart = AppearancePart.ALL,
    viewModel: AppearanceViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val messageSeq by viewModel.messageSeq.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current

    // 导入成功/失败都 Toast 明示：以前只有一行小字，用户滚开就错过，
    // 以为「选了图没反应」。序号为键，同文案连发也重新弹。
    LaunchedEffect(messageSeq) {
        if (messageSeq > 0L) {
            message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        }
    }

    // 选图三级兜底自动接力：Photo Picker 失败→SAF OpenDocument→
    // 文件管理器 ACTION_GET_CONTENT；普通图片必有一条路成功，
    // 失败提示只是最后保险。launch 抛错与导入失败都触发下一级。
    val getContentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> uri?.let { viewModel.importBackground(it) } }
    fun launchGetContent() {
        try {
            getContentPicker.launch("image/*")
        } catch (e: Exception) {
            viewModel.showMessage("这台设备没有可用的选图方式，无法导入背景图")
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let {
            viewModel.importBackground(it) { ok ->
                if (!ok) {
                    viewModel.showMessage("文件选图没导入成功，改用文件管理器再试")
                    launchGetContent()
                }
            }
        }
    }
    fun launchFilePicker() {
        try {
            filePicker.launch(arrayOf("image/*"))
        } catch (e: Exception) {
            viewModel.showMessage("文件选择器打不开，改用文件管理器选图")
            launchGetContent()
        }
    }
    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        uri?.let {
            viewModel.importBackground(it) { ok ->
                if (!ok) {
                    viewModel.showMessage("相册选图没导入成功，改用文件选图再试")
                    launchFilePicker()
                }
            }
        }
    }
    fun launchPhotoPicker() {
        if (!ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)) {
            viewModel.showMessage("系统相册选图不可用，已改用文件选图")
            launchFilePicker()
            return
        }
        try {
            photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        } catch (e: Exception) {
            viewModel.showMessage("系统相册选图打不开，已改用文件选图")
            launchFilePicker()
        }
    }
    val videoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importBackgroundVideo) }
    fun launchVideoPicker() {
        try {
            videoPicker.launch(arrayOf("video/*"))
        } catch (e: Exception) {
            viewModel.showMessage("文件选择器打不开，无法选视频")
        }
    }

    // 透明底直接叠自定义背景，不再套厚重玻璃卡
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (part == AppearancePart.THEME || part == AppearancePart.ALL) {
            Text(
                text = "主题完全自己调：背景图、模糊、暗化、玻璃、强调色，改完立刻生效。" +
                    "没有跟随系统/预设主题，只有一套你自己的配置。",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )

            // 背景图预览 + 焦点编辑器：点按定焦点、拖动平移、双指缩放，
            // 预览用与全 App 背景同一套变换数学（backgroundImageTransform），
            // 只是预览框宽高比与屏幕不同，裁切范围为近似。
            // 视频壁纸时预览是首帧海报，焦点/缩放作用于海报层（玻璃采样与
            // 静态兜底），同样可编辑——以前只认 backgroundImagePath，
            // 海报预览看着能拖、实际手势根本没挂，是死控件。
            val hasBackgroundPreview = settings.backgroundImagePath != null ||
                settings.backgroundVideoPosterPath != null
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .clip(YieYuShapes.medium)
                    .background(tokens.backgroundBase),
                contentAlignment = Alignment.Center,
            ) {
                val path = settings.backgroundImagePath
                    ?: settings.backgroundVideoPosterPath
                // 请求按路径 remember：拖动焦点逐帧重组时不再 stat 文件
                // （isFile/lastModified×2）+ 重建 ImageRequest，跟手不卡
                val previewRequest = remember(path, context) {
                    path?.takeIf { File(it).isFile }?.let { valid ->
                        coil.request.ImageRequest.Builder(context)
                            .data(File(valid))
                            .memoryCacheKey("$valid@${File(valid).lastModified()}")
                            .diskCacheKey("$valid@${File(valid).lastModified()}")
                            .build()
                    }
                }
                if (previewRequest != null) {
                    AsyncImage(
                        model = previewRequest,
                        contentDescription = "当前背景图，拖动调整焦点，双指缩放",
                        contentScale = ContentScale.Crop,
                        alignment = BiasAlignment(
                            horizontalBias = settings.backgroundFocusX * 2f - 1f,
                            verticalBias = settings.backgroundFocusY * 2f - 1f,
                        ),
                        modifier = Modifier
                            .fillMaxSize()
                            .backgroundImageTransform(
                                focusX = settings.backgroundFocusX,
                                focusY = settings.backgroundFocusY,
                                zoom = settings.backgroundZoom,
                            ),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(tokens.scrimColor.copy(alpha = tokens.scrimAlpha)),
                    )
                    // 焦点标记：圆圈+中心点，位置即焦点在预览框中的落点
                    Box(
                        modifier = Modifier
                            .align(
                                BiasAlignment(
                                    horizontalBias = settings.backgroundFocusX * 2f - 1f,
                                    verticalBias = settings.backgroundFocusY * 2f - 1f,
                                ),
                            )
                            .size(34.dp)
                            .border(2.dp, tokens.accent, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(tokens.accent),
                        )
                    }
                    Text(
                        text = "点按 / 拖动定焦点 · 双指缩放",
                        color = tokens.onBackground,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 6.dp),
                    )
                } else {
                    Text(
                        text = if (settings.backgroundVideoPath != null) {
                            "动态视频壁纸已启用（首帧预览）"
                        } else {
                            "未设置背景图（强调色渐变底）"
                        },
                        color = tokens.onBackgroundVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                // 手势覆盖层必须是预览框最上层子节点：以前 pointerInput 挂在
                // 父 Box 上、压在 AsyncImage/遮罩/焦点圈/提示字底下，命中链
                // 先过满框子层，父级手势容易被截走（真机表现为完全点不了/
                // 拖不动）。覆盖层恒挂载、靠 enabled 开关，不再条件拼
                // Modifier.then——选图后同页立刻可拖，不依赖修饰符链重建。
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .backgroundFocusGestures(
                            enabled = hasBackgroundPreview,
                            onTransform = viewModel::adjustBackgroundTransform,
                            onTapFocus = viewModel::setBackgroundFocus,
                            onFinished = viewModel::commitPreview,
                        ),
                )
            }
            if (hasBackgroundPreview) {
                AppearanceSlider(
                    label = "背景缩放",
                    valueText = String.format(
                        java.util.Locale.US, "%.2fx", settings.backgroundZoom,
                    ),
                    value = settings.backgroundZoom,
                    range = ThemeSettings.MIN_BACKGROUND_ZOOM..
                        ThemeSettings.MAX_BACKGROUND_ZOOM,
                    onChange = viewModel::setBackgroundZoom,
                    onFinished = viewModel::commitPreview,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "焦点 ${percent(settings.backgroundFocusX)} / " +
                            percent(settings.backgroundFocusY),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::resetBackgroundFocus) {
                        Text("重置焦点与缩放")
                    }
                }
            }
            AppearanceSwitch(
                title = "背景动态漂移",
                hint = "播放时背景缓慢漂移；暂停、退后台或省电模式时自动停",
                checked = settings.backgroundDriftEnabled,
                onChange = viewModel::setBackgroundDriftEnabled,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { launchPhotoPicker() },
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
                    onClick = { launchFilePicker() },
                    enabled = !busy,
                ) {
                    Text("文件选图")
                }
                TextButton(
                    onClick = { launchVideoPicker() },
                    enabled = !busy,
                ) {
                    Text("视频壁纸")
                }
                if (settings.backgroundImagePath != null ||
                    settings.backgroundVideoPath != null
                ) {
                    TextButton(
                        onClick = viewModel::clearBackground,
                        enabled = !busy,
                    ) { Text("清除") }
                }
            }
            Text(
                text = "背景图与视频壁纸二选一。视频壁纸循环静音播放，耗电高于静态图；" +
                    "后台、省电模式或低电量时自动暂停用首帧。毛玻璃采样不到动态画面，" +
                    "玻璃面按首帧模糊。",
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
            AppearanceSwitch(
                title = "播放页透出视频壁纸",
                hint = if (settings.backgroundVideoPath != null) {
                    "开：播放页背景透明，视频动态透出来（保留轻纱保文字可读）；" +
                        "关：播放页恢复封面取色流体底"
                } else {
                    "先选视频壁纸后生效；开：播放页透出视频动态，" +
                        "关：播放页用封面取色流体底"
                },
                checked = settings.playerVideoWallpaperEnabled,
                onChange = viewModel::setPlayerVideoWallpaperEnabled,
            )
            message?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackground,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(YieYuShapes.small)
                        .background(tokens.accent.copy(alpha = 0.22f))
                        .clickable { viewModel.consumeMessage() }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                label = if (settings.effectiveDarkText) "背景压亮（遮罩）" else "背景暗化（遮罩）",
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

            Text("强调色（动态取色）", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "手动选色 / 随背景图主色 / 随当前封面主色三选一。" +
                    "背景图主色在导入时提取并缓存，封面主色每首歌提取一次并缓存，" +
                    "都不吃运行时。点下面色板 = 切回手动并记住那一色；" +
                    "切回手动时恢复你自己选的颜色。",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
            CapsuleSegmented(
                options = AccentMode.entries.map { it.label },
                selectedIndex = settings.accentMode.ordinal,
                onSelect = { viewModel.setAccentMode(AccentMode.entries[it]) },
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AccentSwatches.forEach { argb ->
                    val selected = settings.accentMode == AccentMode.MANUAL &&
                        settings.manualAccentArgb == argb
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

            Text("文字深浅", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "随背景图 = 按导入时采样的图片亮度自动决定（不是跟随系统）；" +
                    "也可手动锁定深色或浅色文字",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
            CapsuleSegmented(
                options = TextMode.entries.map { it.label },
                selectedIndex = settings.textMode.ordinal,
                onSelect = { viewModel.setTextMode(TextMode.entries[it]) },
            )

        }
        if (part == AppearancePart.PLAYER || part == AppearancePart.ALL) {
            Text("播放页", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
            Text(
                text = "封面形态（播放页点唱片钮也能切换）",
                style = MaterialTheme.typography.bodyMedium,
            )
            CapsuleSegmented(
                options = CoverStyle.entries.map { it.label },
                selectedIndex = settings.coverStyle.ordinal,
                onSelect = { viewModel.setCoverStyle(CoverStyle.entries[it]) },
            )
            Text("频谱样式", style = MaterialTheme.typography.bodyMedium)
            CapsuleSegmented(
                options = SpectrumStyle.entries.map { it.label },
                selectedIndex = settings.spectrumStyle.ordinal,
                onSelect = { viewModel.setSpectrumStyle(SpectrumStyle.entries[it]) },
            )
            AppearanceSwitch(
                title = "节拍同步",
                hint = "鼓点落下时频谱跟着脉冲呼吸；关掉只随频谱本身动",
                checked = settings.beatPulseEnabled,
                onChange = viewModel::setBeatPulseEnabled,
            )

        }
        if (part == AppearancePart.LYRIC_ANIMATION || part == AppearancePart.ALL) {
            Text("歌词动效", style = MaterialTheme.typography.bodyMedium, color = tokens.onBackground)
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
                                modifier = Modifier.lyricFocusLayer(
                                    distance = distance,
                                    alpha = rememberUpdatedState(LyricTiming.depthAlpha(distance)),
                                    scale = rememberUpdatedState(if (distance == 0) 1.08f else 1f),
                                ),
                            )
                        }
                    }
                }
            }

        }
        if (part == AppearancePart.THEME || part == AppearancePart.ALL) {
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

private fun percent(value: Float): String = "${(value * 100).toInt()}%"

/**
 * 焦点编辑手势：点按落点定焦点、单指拖动平移、双指捏合缩放。
 *
 * 与父级滚动的仲裁（本页嵌在设置子页 LazyColumn 单 item 里）：
 * LazyColumn 的 draggable 只在 Initial pass 读 down（不消费），
 * touch-slop 判定在 Main pass，且 positionChange 已被消费就取消滚动。
 * 旧实现只在 Main pass 消费、还挂在被满框子层压住的父 Box 上，
 * 真机表现为点不了也拖不动；这里改在 Initial pass 按下即消费
 * down/move/up，父级 Main pass 看到的每个位移都已消费，slop 判定
 * 直接取消——预览框内起手必然进编辑，框外滚动不受影响。
 * PressHighlight/滑杆不在预览框命中链内（高亮本身无 pointerInput），
 * 不参与竞争；覆盖层是框内最上层，AsyncImage/遮罩/焦点圈/提示字
 * 都在它下面，不再截走命中。
 *
 * 回调经 rememberUpdatedState 转发、pointerInput 只以 enabled 为键：
 * 不再 pointerInput(Unit) 捕获首帧 lambda，选图/换图后回调恒新。
 * pan/tap 都换算成预览框宽高分数，用手势域自身的 size，
 * 不依赖 onSizeChanged 回写的外部状态（零值/陈旧都会让拖动失效或跳变）。
 */
@Composable
private fun Modifier.backgroundFocusGestures(
    enabled: Boolean,
    onTransform: (panXFraction: Float, panYFraction: Float, zoomFactor: Float) -> Unit,
    onTapFocus: (xFraction: Float, yFraction: Float) -> Unit,
    onFinished: () -> Unit,
): Modifier {
    val currentOnTransform by rememberUpdatedState(onTransform)
    val currentOnTapFocus by rememberUpdatedState(onTapFocus)
    val currentOnFinished by rememberUpdatedState(onFinished)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitPointerEventScope {
            while (true) {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                down.consume()
                var prevCentroid = down.position
                var prevSpan = 0f
                var prevCount = 1
                var maxPointers = 1
                var totalPan = Offset.Zero
                var released = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) {
                        event.changes.forEach { it.consume() }
                        released = event.type == PointerEventType.Release
                        break
                    }
                    pressed.forEach { it.consume() }
                    if (pressed.size > maxPointers) maxPointers = pressed.size
                    val centroid = pressed.fold(Offset.Zero) { acc, change ->
                        acc + change.position
                    } / pressed.size.toFloat()
                    val span = if (pressed.size >= 2) {
                        (pressed[0].position - pressed[1].position).getDistance()
                    } else {
                        0f
                    }
                    // 手指增减的那一帧质心会跳，跳过不算平移/缩放
                    if (pressed.size == prevCount) {
                        val pan = centroid - prevCentroid
                        val zoom = if (prevSpan > 0f && span > 0f) {
                            span / prevSpan
                        } else {
                            1f
                        }
                        if (pan != Offset.Zero || zoom != 1f) {
                            totalPan += pan
                            currentOnTransform(
                                pan.x / size.width.coerceAtLeast(1),
                                pan.y / size.height.coerceAtLeast(1),
                                zoom,
                            )
                        }
                    }
                    prevCentroid = centroid
                    prevSpan = span
                    prevCount = pressed.size
                }
                // 点按（单指、位移未过 slop、正常抬起）：落点即焦点。
                // 拖动/捏合/取消都不触发，避免松手把焦点拽回起点。
                if (released && maxPointers == 1 &&
                    totalPan.getDistance() <= viewConfiguration.touchSlop
                ) {
                    currentOnTapFocus(
                        down.position.x / size.width.coerceAtLeast(1),
                        down.position.y / size.height.coerceAtLeast(1),
                    )
                }
                // 松手立刻落盘，不等 300ms debounce（跟手且不丢改动）
                currentOnFinished()
            }
        }
    }
}
