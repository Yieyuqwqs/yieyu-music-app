package com.yieyu.feature.player

import androidx.activity.compose.BackHandler
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Comment
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NoteAlt
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.util.LogRedactor
import com.yieyu.core.player.PlayMode
import com.yieyu.core.ui.ArtistAlbumText
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.CapsuleSwitch
import com.yieyu.core.ui.FluidBackground
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.ImmersiveLyrics
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.LyricLineUi
import com.yieyu.core.ui.LyricWordUi
import com.yieyu.core.ui.YieYuShapes
import com.yieyu.core.ui.goldenSheetHeight
import com.yieyu.core.ui.formatDuration
import com.yieyu.core.ui.rememberCoverColor
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
fun PlayerRoute(
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    /** 「更多 > 显示 > 歌词显示设置」直达设置页 APP 内歌词子页 */
    onOpenLyricSettings: () -> Unit = {},
    viewModel: PlayerViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val themeSettings by viewModel.themeSettings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val fallback = MaterialTheme.colorScheme.primary
    val coverColor by rememberCoverColor(state.song?.coverUrl, fallback)

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is PlayerEffect.ShowMessage ->
                    Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    PlayerScreen(
        state = state,
        spectrumFlow = viewModel.spectrum,
        beatPulseFlow = viewModel.beatPulse,
        beatPulseEnabled = themeSettings.beatPulseEnabled,
        positionFlow = viewModel.positionMs,
        waveformFlow = viewModel.waveform,
        onIntent = viewModel::dispatch,
        onBack = onBack,
        onOpenQueue = onOpenQueue,
        coverColor = coverColor,
        coverStyle = themeSettings.coverStyle,
        spectrumStyle = themeSettings.spectrumStyle,
        onCoverStyleChange = viewModel::setCoverStyle,
        onSpectrumStyleChange = viewModel::setSpectrumStyle,
        lyricAnimationEnabled = themeSettings.lyricAnimationEnabled,
        onLyricAnimationChange = viewModel::setLyricAnimationEnabled,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onOpenLyricSettings = onOpenLyricSettings,
        onLoadCrossSource = viewModel::loadCrossSource,
        onImportEqCurves = viewModel::importEqCurves,
    )
}

/** 「更多」层级：第一层只列板块，点板块进小板块（有返回上一层） */
private enum class MoreSection(val title: String) {
    ROOT("更多"),
    PLAYBACK("播放"),
    AUDIO("音效"),
    SONG("歌曲"),
    DISPLAY("显示"),
}

/** 播放页浮层开关集合：面板/对话框可以叠放（如歌单 sheet 上再叠新建歌单对话框），所以不用密封类互斥，
 * 而是独立开关收进一个持有者， PlayerScreen 本体只管页面与手势，浮层渲染见 PlayerOverlays。 */
private class PlayerOverlayState {
    var moreSection by mutableStateOf<MoreSection?>(null)
    var playlistTarget by mutableStateOf<Song?>(null)
    var showCreatePlaylist by mutableStateOf(false)
    var showVolume by mutableStateOf(false)
    var showInfo by mutableStateOf(false)
    var showComments by mutableStateOf(false)
    var showCrossSource by mutableStateOf(false)
    var showFluidVisualizer by mutableStateOf(false)
    var showLyricPoster by mutableStateOf(false)
    var showLyricVideo by mutableStateOf(false)
    var showSongNotes by mutableStateOf(false)
    var showSongStory by mutableStateOf(false)
}

/**
 * 浮层描述符（批 C 表驱动）：清单顺序即叠放顺序，各浮层 visible 独立求值、
 * 可叠放，不互斥（歌单 sheet 上叠新建对话框的用例靠这个）。id 由守卫测试
 * 钉住顺序，防浮层入口被误删。visible 用 Boolean 不用谓词，判定留在建表处。
 */
private data class OverlaySpec(
    val id: String,
    val visible: Boolean,
    val content: @Composable () -> Unit,
)

@Composable
private fun PlayerOverlayTable(specs: List<OverlaySpec>) {
    specs.filter { it.visible }.forEach { spec ->
        key(spec.id) { spec.content() }
    }
}

/**
 * 「更多」菜单行描述符（批 C 表驱动）：五区行清单声明式列出，id 序列守卫
 * 钉住入口与顺序；双态图标/文案/副标收口进 alt 字段（收藏、EQ 启用、
 * 无歌词提示），条件行进 visible。chevron 行点按仍是原地切区
 * （MoreSection ROOT↔子区 + 返回上一层），描述符只带标记与原 onClick，
 * 不改导航形态。bespoke 段（芯片流、各音效小节）走 Custom 逃生口。
 */
private sealed interface MoreRowSpec {
    val id: String
    val visible: Boolean

    data class Menu(
        override val id: String,
        val icon: ImageVector,
        val label: String,
        val onClick: () -> Unit,
        val sublabel: String? = null,
        val altIcon: ImageVector? = null,
        val altLabel: String? = null,
        val altSublabel: String? = null,
        val useAlt: Boolean = false,
        val enabled: Boolean = true,
        val chevron: Boolean = false,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Switch(
        override val id: String,
        val label: String,
        val checked: Boolean,
        val onCheckedChange: (Boolean) -> Unit,
        val sublabel: String? = null,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Gap(
        override val id: String,
        val height: Dp,
        override val visible: Boolean = true,
    ) : MoreRowSpec

    data class Custom(
        override val id: String,
        override val visible: Boolean = true,
        val content: @Composable () -> Unit,
    ) : MoreRowSpec
}

@Composable
private fun MoreRows(rows: List<MoreRowSpec>) {
    rows.filter { it.visible }.forEach { spec ->
        key(spec.id) {
            when (spec) {
                is MoreRowSpec.Menu -> MenuRow(
                    icon = when {
                        spec.useAlt -> spec.altIcon ?: spec.icon
                        else -> spec.icon
                    },
                    label = when {
                        spec.useAlt -> spec.altLabel ?: spec.label
                        else -> spec.label
                    },
                    onClick = spec.onClick,
                    sublabel = when {
                        spec.useAlt -> spec.altSublabel
                        else -> spec.sublabel
                    },
                    enabled = spec.enabled,
                    chevron = spec.chevron,
                )
                is MoreRowSpec.Switch -> SwitchRow(
                    label = spec.label,
                    checked = spec.checked,
                    onCheckedChange = spec.onCheckedChange,
                    sublabel = spec.sublabel,
                )
                is MoreRowSpec.Gap -> Spacer(Modifier.height(spec.height))
                is MoreRowSpec.Custom -> spec.content()
            }
        }
    }
}

/** 横滑分页的两面：封面面在左、歌词面在右 */
private enum class PagerSide { COVER, LYRICS }

// ---------- 封面↔歌词横滑分页判定（纯逻辑，单测钉住） ----------

/** 松手翻页位移阈值（占内容宽比例）；甩动可提前翻页 */
internal const val PAGER_FLIP_FRACTION = 0.28f

/** 越界橡皮筋：有效区间内 1:1，超出部分只跟 0.35 手 */
internal fun pagerRubberOffset(raw: Float, min: Float, max: Float): Float = when {
    raw < min -> min + (raw - min) * 0.35f
    raw > max -> max + (raw - max) * 0.35f
    else -> raw
}

/** 松手是否翻页：位移过 [PAGER_FLIP_FRACTION] 宽，或朝翻页方向甩动（速度过线且位移过最小量，
 * 防原地抖动误翻）。位移已过阈值时以位移为准（与主流分页器一致），反向小位移甩动永不翻页。 */
internal fun pagerShouldFlip(
    offset: Float,
    velocityX: Float,
    widthPx: Float,
    showLyrics: Boolean,
    flingVelocityPx: Float,
    minFlingOffsetPx: Float,
): Boolean {
    // 朝翻页方向归一符号：歌词页右滑为正、封面页左滑为正
    val direction = listOf(-1f, 1f)[showLyrics.compareTo(false)]
    val directedOffset = offset * direction
    return widthPx.takeIf { it > 0f }?.let {
        directedOffset > it * PAGER_FLIP_FRACTION ||
            (velocityX * direction > flingVelocityPx &&
                directedOffset > minFlingOffsetPx)
    } ?: false
}

/** 单层横移量：名义位置（当前页为 [offset]、邻页再错开一整页宽）朝接缝补偿缩放内缩 (1-[scale
 * ])*宽/2——封面面（index 0）朝右、歌词面（index 1）朝左，符号即 (1-2*index)。 */
internal fun pagerLayerTranslationX(
    sideIndex: Int,
    currentIndex: Int,
    offset: Float,
    widthPx: Float,
    scale: Float,
): Float = offset + (sideIndex - currentIndex) * widthPx +
    (1 - 2 * sideIndex) * (1f - scale) * widthPx / 2f

/** 点按/返回请求去 [lyrics] 面时分页位移的目标值（相对当前 settled 面）：
 * 请求面就是当前面时目标为 0——这覆盖了「翻页动画进行中按返回」：settled 面还没变、位移已过半。 */
internal fun pagerFlipTargetOffset(
    lyrics: Boolean,
    showLyrics: Boolean,
    widthPx: Float,
): Float = when {
    lyrics == showLyrics -> 0f
    lyrics -> -widthPx
    else -> widthPx
}

/** 横滑分页手势的方向锁定结果 */
internal enum class PagerDirection { UNDECIDED, HORIZONTAL, VERTICAL }

/** 方向锁定判定：横纵共用同一锁定距离。旧实现横向 10dp 就锁、纵向要过 touchSlop（约 18dp）才让路，
 * 斜向滚歌词时横向分量先过线把手势抢成分页、歌词滚动被取消。 */
internal fun pagerDirectionLock(
    dx: Float,
    dy: Float,
    lockThresholdPx: Float,
): PagerDirection = when {
    abs(dy) > lockThresholdPx && abs(dy) >= abs(dx) -> PagerDirection.VERTICAL
    abs(dx) > lockThresholdPx && abs(dx) > abs(dy) * 1.15f -> PagerDirection.HORIZONTAL
    else -> PagerDirection.UNDECIDED
}

@Composable
fun PlayerScreen(
    state: PlayerUiState,
    spectrumFlow: StateFlow<FloatArray>,
    positionFlow: StateFlow<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState> =
        kotlinx.coroutines.flow.MutableStateFlow(
            com.yieyu.core.player.WaveformState.EMPTY,
        ),
    onIntent: (PlayerIntent) -> Unit,
    onBack: () -> Unit,
    onOpenQueue: () -> Unit,
    coverColor: Color,
    modifier: Modifier = Modifier,
    coverStyle: CoverStyle = CoverStyle.LARGE,
    spectrumStyle: SpectrumStyle = SpectrumStyle.BARS,
    beatPulseFlow: StateFlow<Float> =
        kotlinx.coroutines.flow.MutableStateFlow(0f),
    beatPulseEnabled: Boolean = true,
    onCoverStyleChange: (CoverStyle) -> Unit = {},
    onSpectrumStyleChange: (SpectrumStyle) -> Unit = {},
    lyricAnimationEnabled: Boolean = true,
    onLyricAnimationChange: (Boolean) -> Unit = {},
    onOpenArtist: (Song) -> Unit = {},
    onOpenAlbum: (Song) -> Unit = {},
    onOpenLyricSettings: () -> Unit = {},
    /** 「更多 > 歌曲 > 换源」拉跨平台同曲候选；null 不给入口 */
    onLoadCrossSource: (suspend (Song) -> List<com.yieyu.core.domain.util.CrossSourceCandidate>)? = null,
    /** EQ 预设文件导入：存下并返回实际条数 */
    onImportEqCurves: (List<com.yieyu.core.domain.model.EqCurve>) -> Int = { 0 },
) {
    val context = LocalContext.current
    // 纯歌词形态 = 默认进沉浸歌词；临时点封面/歌词钮切换不改偏好，
    // 只有形态本身变化（设置页/播放页切换钮）才重置到形态默认面
    var showLyrics by rememberSaveable {
        mutableStateOf(coverStyle == CoverStyle.LYRICS_ONLY)
    }
    // coverStyle 变化重置到形态默认面走下方 resetPagerTo（单一
    // 分页状态入口），不在这里裸写 showLyrics 绕过落位动画状态
    var showSpectrum by rememberSaveable { mutableStateOf(true) }
    val overlays = remember { PlayerOverlayState() }
    // 歌词模式控制区：默认显示、3 秒无操作自动隐藏、点按唤回（overlay 不挤歌词）
    var controlsVisible by remember { mutableStateOf(true) }
    var lastWakeMs by remember { mutableLongStateOf(0L) }
    fun wakeControls() {
        controlsVisible = true
        lastWakeMs = System.currentTimeMillis()
    }
    LaunchedEffect(showLyrics) {
        showLyrics.takeIf { it }?.let { wakeControls() }
    }
    LaunchedEffect(showLyrics, controlsVisible, lastWakeMs) {
        (showLyrics && controlsVisible).takeIf { it }?.let {
            delay(3_000)
            controlsVisible = false
        }
    }
    // 播放错误原文只进内部日志且先脱敏（直链/卡密/cookie 不落 logcat），界面只显示人话表文案
    LaunchedEffect(state.error) {
        state.error?.let { raw ->
            runCatching {
                Log.w(
                    LogRedactor.PLAYBACK_LOG_TAG,
                    LogRedactor.redact("player error shown: $raw"),
                )
            }
        }
    }
    // 出错/歌词失败时唤回控制区，错误行不能藏在隐藏层里
    LaunchedEffect(state.error, state.lyricFailed) {
        (state.error != null || state.lyricFailed).takeIf { it }
            ?.let { wakeControls() }
    }
    val currentWake by rememberUpdatedState { wakeControls() }

    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    // 下拉返回位移：Animatable 驱动 graphicsLayer，不重组整页
    val offsetY = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        // 重新进入播放页时位移归零（下拉退出动画的残留不能带回来）
        offsetY.snapTo(0f)
    }
    val dismissDistancePx = with(density) { 320.dp.toPx() }
    // 封面↔歌词横滑分页位移（相对当前 settled 页，px）：拖动中同步写 MutableFloatState、
    // 只失效 graphicsLayer，不重组整页；落位弹簧用 animate() 驱动同一状态。
    val pageOffsetState = remember { mutableFloatStateOf(0f) }
    val pageTransitioningState = remember { mutableStateOf(false) }
    val pageWidthPxState = remember { mutableIntStateOf(0) }
    // 0.618 软锚点布局：内容区实测尺寸（扣系统栏后）喂纯函数分配，
    // 尺寸变化（旋转/折叠）才重算，逐帧不参与
    val contentSizeState = remember {
        mutableStateOf(androidx.compose.ui.unit.IntSize.Zero)
    }
    val layout = remember(contentSizeState.value, density) {
        playerLayoutMetrics(
            widthDp = contentSizeState.value.width / density.density,
            heightDp = contentSizeState.value.height / density.density,
        )
    }
    val pageSettleJobState = remember { mutableStateOf<Job?>(null) }
    val currentShowLyrics by rememberUpdatedState(showLyrics)
    val currentSetShowLyrics by rememberUpdatedState<(Boolean) -> Unit> { showLyrics = it }
    // 松手落位：过阈值/甩动翻页，否则弹簧回位；初速继承手指速度。
    // 翻页与位移归零、transitioning 关闭三写之间无挂起，同一帧生效不闪空。
    fun settlePage(velocityX: Float) {
        val width = pageWidthPxState.intValue.toFloat()
        val offset = pageOffsetState.floatValue
        (width <= 0f || offset == 0f).takeIf { it }?.let {
            pageOffsetState.floatValue = 0f
            pageTransitioningState.value = false
            return
        }
        val lyrics = currentShowLyrics
        val flip = pagerShouldFlip(
            offset = offset,
            velocityX = velocityX,
            widthPx = width,
            showLyrics = lyrics,
            flingVelocityPx = with(density) { 700.dp.toPx() },
            minFlingOffsetPx = with(density) { 24.dp.toPx() },
        )
        val target = width * listOf(-1f, 1f)[lyrics.compareTo(false)] *
            flip.compareTo(false)
        pageSettleJobState.value?.cancel()
        pageSettleJobState.value = scope.launch {
            animate(
                initialValue = offset,
                targetValue = target,
                initialVelocity = velocityX,
                // 临界阻尼是渐近逼近：刚度太低时最后几 px 爬行近半秒、边角一直露一点没直接过去。刚度提到 Medium 且
                // 1px 内即结束，随后翻页+归零同帧吸附精确落位。
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                    visibilityThreshold = 1f,
                ),
            ) { value, _ -> pageOffsetState.floatValue = value }
            flip.takeIf { it }?.let { currentSetShowLyrics(!lyrics) }
            pageOffsetState.floatValue = 0f
            pageTransitioningState.value = false
        }
    }
    // 外部直达切面（形态变化/更多菜单开关）的唯一入口：取消在飞的落位动画并把位移/transitioning 一
    // 并归零。
    fun resetPagerTo(lyrics: Boolean) {
        pageSettleJobState.value?.cancel()
        pageSettleJobState.value = null
        pageOffsetState.floatValue = 0f
        pageTransitioningState.value = false
        currentSetShowLyrics(lyrics)
    }
    LaunchedEffect(coverStyle) {
        resetPagerTo(coverStyle == CoverStyle.LYRICS_ONLY)
    }
    // 点封面/回封面走与横滑同一套分页落位动画，不布尔直翻硬跳全屏。目标位移由 pagerFlipTargetOffset 给：
    // 动画进行中请求回当前面时目标为 0，动画回位而不是同页早退被在飞动画覆盖。
    fun flipToPage(lyrics: Boolean) {
        val width = pageWidthPxState.intValue.toFloat()
        val target = pagerFlipTargetOffset(lyrics, currentShowLyrics, width)
        when {
            width <= 0f -> resetPagerTo(lyrics)
            pageOffsetState.floatValue == target &&
                !pageTransitioningState.value -> currentSetShowLyrics(lyrics)
            else -> {
                pageTransitioningState.value = true
                pageSettleJobState.value?.cancel()
                pageSettleJobState.value = scope.launch {
                    animate(
                        initialValue = pageOffsetState.floatValue,
                        targetValue = target,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMedium,
                            visibilityThreshold = 1f,
                        ),
                    ) { value, _ -> pageOffsetState.floatValue = value }
                    currentSetShowLyrics(lyrics)
                    pageOffsetState.floatValue = 0f
                    pageTransitioningState.value = false
                }
            }
        }
    }
    // 系统返回先退歌词层回封面，不直接弹播放页回主页
    BackHandler(enabled = showLyrics) { flipToPage(lyrics = false) }
    LaunchedEffect(Unit) {
        // 重新进入播放页时分页位移归零，不带回上次半路状态
        pageOffsetState.floatValue = 0f
        pageTransitioningState.value = false
    }
    // 单一播放时钟：进度条/歌词高亮/逐字上色共用，帧级外推+tick校准
    val songKey = state.song?.let { "${it.source.name}|${it.id}" }
    val smoothPosition = rememberSmoothPositionState(
        positionFlow = positionFlow,
        isPlaying = state.isPlaying,
        speed = state.speed,
        resetKey = songKey,
    )
    // 叶子切片：常驻子组件只吃各自用到的字段（见 CoverTopBar 等签名），
    // 响度/和弦/定时等高频字段变化时整页 state 换新实例，字段没变的叶子靠强跳过直接跳过，不跟着重组。
    val currentSong = state.song
    val currentState by rememberUpdatedState(state)
    val currentOnIntent by rememberUpdatedState(onIntent)
    val currentOnBack by rememberUpdatedState(onBack)

    FluidBackground(
        coverColor = coverColor,
        isPlaying = state.isPlaying,
        coverUrl = state.song?.coverUrl,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // 歌词模式点按唤回控制区：只在 Initial 通道观察、不消费事件，
                // 点行 seek / 歌词滚动 / 按钮都不受影响；拖动（位移超 slop）不算点按
                .pointerInput(showLyrics) {
                    showLyrics.takeIf { it } ?: return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val downEvent = awaitPointerEvent(PointerEventPass.Initial)
                            val down = downEvent.changes
                                .firstOrNull { it.changedToDown() } ?: continue
                            val startPos = down.position
                            val startTime = down.uptimeMillis
                            var moved = false
                            var pressed = true
                            while (pressed) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes
                                    .firstOrNull { it.id == down.id } ?: break
                                ((change.position - startPos).getDistance() >
                                    viewConfiguration.touchSlop)
                                    .takeIf { it }?.let { moved = true }
                                pressed = change.pressed
                                pressed.takeUnless { it }?.let {
                                    (!moved &&
                                        change.uptimeMillis - startTime < 500L)
                                        .takeIf { tap -> tap }
                                        ?.let { currentWake() }
                                }
                            }
                        }
                    }
                },
        ) {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .onSizeChanged { contentSizeState.value = it }
                    .graphicsLayer {
                        translationY = offsetY.value
                        // alpha 分母 dp 化：不同密度下淡出节奏一致
                        alpha = (1f - offsetY.value / dismissDistancePx)
                            .coerceIn(0.3f, 1f)
                    }
                    .padding(horizontal = 16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged { pageWidthPxState.intValue = it.width }
                        // 横滑分页：封面页左滑进歌词、歌词页右滑回封面，内容 1:1 跟手（锁定后位移=手指位移-锁定阈值，无跳变）。
                        .pointerInput(Unit) {
                            val lockThreshold = maxOf(
                                10.dp.toPx(),
                                viewConfiguration.touchSlop * 0.6f,
                            )
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    pass = PointerEventPass.Initial,
                                )
                                // 落位动画中按下：打断弹簧，从当前位移接管
                                pageSettleJobState.value
                                    ?.takeIf { it.isActive }?.cancel()
                                val baseOffset = pageOffsetState.floatValue
                                val start = down.position
                                val tracker = VelocityTracker()
                                tracker.addPosition(down.uptimeMillis, start)
                                var locked = false
                                var vertical = false
                                var lockDx = 0f
                                var thresholdFired = false
                                var pressed = true
                                while (pressed) {
                                    val event = awaitPointerEvent(
                                        PointerEventPass.Initial,
                                    )
                                    val change = event.changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    tracker.addPosition(
                                        change.uptimeMillis,
                                        change.position,
                                    )
                                    val dx = change.position.x - start.x
                                    val dy = change.position.y - start.y
                                    (!locked && !vertical).takeIf { it }?.let {
                                        // 横纵同距锁定（见 pagerDirectionLock）：
                                        // 纵向占优归歌词滚动/下拉收起整段让路
                                        when (pagerDirectionLock(dx, dy, lockThreshold)) {
                                            PagerDirection.VERTICAL -> vertical = true
                                            PagerDirection.HORIZONTAL -> {
                                                locked = true
                                                lockDx = lockThreshold *
                                                    listOf(-1f, 1f)[(dx > 0f).compareTo(false)]
                                                pageTransitioningState.value = true
                                            }
                                            PagerDirection.UNDECIDED -> Unit
                                        }
                                    }
                                    locked.takeIf { it }?.let {
                                        val width =
                                            pageWidthPxState.intValue.toFloat()
                                        val raw = baseOffset + (dx - lockDx)
                                        // 有效方向 1:1；越界（封面右滑/歌词
                                        // 左滑）橡皮筋阻尼，松手弹回
                                        val offset = width.takeIf { it > 0f }
                                            ?.let { pageWidth ->
                                                pagerRubberOffset(
                                                    raw,
                                                    listOf(-pageWidth, 0f)[
                                                        currentShowLyrics
                                                            .compareTo(false)
                                                    ],
                                                    listOf(0f, pageWidth)[
                                                        currentShowLyrics
                                                            .compareTo(false)
                                                    ],
                                                )
                                            } ?: raw
                                        pageOffsetState.floatValue = offset
                                        (!thresholdFired && width > 0f &&
                                            abs(offset) > width * PAGER_FLIP_FRACTION)
                                            .takeIf { crossed -> crossed }?.let {
                                                thresholdFired = true
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.TextHandleMove,
                                                )
                                            }
                                        change.consume()
                                    }
                                    pressed = change.pressed
                                    pressed.takeUnless { it }?.let {
                                        locked.takeIf { drag -> drag }
                                            ?.let { change.consume() }
                                        // 无论是否锁定都收口落位：打断动画后点按/纵滑松手也要按当前位移落稳并关 transitioning，
                                        // 旧实现位移恰为 0 时不收口，双层永久同组合白耗性能
                                        settlePage(
                                            when {
                                                locked -> tracker.calculateVelocity().x
                                                else -> 0f
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        // 纵向下拖收起：歌词模式纵拖归歌词列表滚动，
                        // 本手势不启用，收起靠顶栏按钮，避免与滚动抢手势。
                        .pointerInput(showLyrics) {
                            showLyrics.takeUnless { it } ?: return@pointerInput
                            val dismissThreshold = 96.dp.toPx()
                            val flingVelocity = 800.dp.toPx()
                            var totalY = 0f
                            var thresholdFired = false
                            val tracker = VelocityTracker()
                            detectVerticalDragGestures(
                                onDragStart = { start ->
                                    totalY = 0f
                                    thresholdFired = false
                                    tracker.resetTracking()
                                    tracker.addPosition(0L, start)
                                },
                                onDragEnd = {
                                    val velocity = tracker.calculateVelocity()
                                    val shouldDismiss =
                                        offsetY.value > dismissThreshold ||
                                            (velocity.y > flingVelocity &&
                                                offsetY.value > 32.dp.toPx())
                                    shouldDismiss.takeIf { it }?.let {
                                        // 滑出后直接返回：导航转场已改纯淡出，
                                        // 不再叠加整页下滑（旧叠加会先跳回再滑出=抖）
                                        scope.launch {
                                            offsetY.animateTo(
                                                dismissDistancePx,
                                                tween(durationMillis = 180),
                                            )
                                            currentOnBack()
                                        }
                                    } ?: scope.launch {
                                        offsetY.animateTo(
                                            0f,
                                            spring(
                                                dampingRatio =
                                                    Spring.DampingRatioMediumBouncy,
                                                stiffness =
                                                    Spring.StiffnessMediumLow,
                                            ),
                                            initialVelocity = velocity.y,
                                        )
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { offsetY.animateTo(0f, spring()) }
                                },
                            ) { change, dragAmount ->
                                // 横滑分页已锁定：对角拖动不许再叠加下拉位移
                                pageTransitioningState.value.takeIf { it }
                                    ?.let {
                                        change.consume()
                                        return@detectVerticalDragGestures
                                    }
                                tracker.addPosition(change.uptimeMillis, change.position)
                                totalY += dragAmount
                                // 只认下拉；超过阈值后橡皮筋阻尼
                                val raw = totalY.coerceAtLeast(0f)
                                val damped = raw -
                                    (raw - dismissThreshold)
                                        .coerceAtLeast(0f) * 0.5f
                                scope.launch { offsetY.snapTo(damped) }
                                (!thresholdFired && damped >= dismissThreshold)
                                    .takeIf { it }?.let {
                                    thresholdFired = true
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.TextHandleMove,
                                    )
                                }
                                change.consume()
                            }
                        },
                ) {
                    // 封面/歌词双层分页：settled 时只组合当前层（零额外成本），
                    // 横滑锁定后才组合另一层并肩滑入。位移只在 graphicsLayer 里读，拖动逐帧不重组；出层轻微缩小淡出、入层由 0.97 恢复，方向感明确。
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                    ) {
                        if (!showLyrics || pageTransitioningState.value) {
                            PagerPageLayer(
                                side = PagerSide.COVER,
                                showLyrics = showLyrics,
                                pageOffset = pageOffsetState,
                                pageWidthPx = pageWidthPxState,
                            ) {
                                CoverTopBar(
                                    hasMedia = state.hasMedia,
                                    isQualitySwitching = state.isQualitySwitching,
                                    isBuffering = state.isBuffering,
                                    onBack = onBack,
                                    onInfo = { overlays.showInfo = true },
                                    onShare = {
                                        currentSong?.let { shareSong(context, it) }
                                    },
                                )
                                CoverModeContent(
                                    layout = layout,
                                    song = state.song,
                                    isPlaying = state.isPlaying,
                                    lyric = state.lyric,
                                    positionState = smoothPosition,
                                    spectrumFlow = spectrumFlow,
                                    spectrumStyle = spectrumStyle,
                                    beatPulseFlow = beatPulseFlow,
                                    beatPulseEnabled = beatPulseEnabled,
                                    showSpectrum = showSpectrum,
                                    coverColor = coverColor,
                                    vinylDecor = coverStyle == CoverStyle.VINYL,
                                    onIntent = onIntent,
                                    onOpenArtist = onOpenArtist,
                                    onOpenAlbum = onOpenAlbum,
                                    onCoverTap = { flipToPage(lyrics = true) },
                                    onSpectrumTap = { overlays.showFluidVisualizer = true },
                                    onCoverDoubleTap = {
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.LongPress,
                                        )
                                        onIntent(
                                            PlayerIntent.ToggleFavorite(currentSong),
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (showLyrics || pageTransitioningState.value) {
                            PagerPageLayer(
                                side = PagerSide.LYRICS,
                                showLyrics = showLyrics,
                                pageOffset = pageOffsetState,
                                pageWidthPx = pageWidthPxState,
                            ) {
                                LyricsTopBar(
                                    title = state.song?.title.orEmpty(),
                                    artist = state.song?.artist.orEmpty(),
                                    isQualitySwitching = state.isQualitySwitching,
                                    isBuffering = state.isBuffering,
                                    // 左上先回封面，不直接退出播放页回主页
                                    onBack = { flipToPage(lyrics = false) },
                                    onMore = { overlays.moreSection = MoreSection.ROOT },
                                )
                                ImmersiveLyricsLeaf(
                                    lyric = state.lyric,
                                    artist = state.song?.artist.orEmpty(),
                                    positionState = smoothPosition,
                                    // 点行 seek 同时唤回控制区（与点按唤回同一入口）
                                    onIntent = { intent ->
                                        wakeControls()
                                        onIntent(intent)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                if (coverStyle == CoverStyle.LYRICS_ONLY) {
                                    // 纯歌词形态保留频谱（固定高度，开关不挤歌词列表）
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(56.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (showSpectrum) {
                                            SpectrumLeaf(
                                                spectrumFlow, spectrumStyle,
                                                beatPulseFlow = beatPulseFlow,
                                                beatPulseEnabled = beatPulseEnabled,
                                                onTap = { overlays.showFluidVisualizer = true },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 封面底部控制：横滑进歌词时随分页进度淡出，翻页后高度收缩动画让歌词区平滑长高（旧版瞬间消失+歌词区跳高）；
                // 右滑回封面时展开淡入。直接叠在背景上，无玻璃控制卡。
                CoverBottomControls(
                    layout = layout,
                    visible = !showLyrics,
                    showLyrics = showLyrics,
                    pageOffset = pageOffsetState,
                    pageWidthPx = pageWidthPxState,
                    state = state,
                    positionState = smoothPosition,
                    waveformFlow = waveformFlow,
                    onIntent = onIntent,
                    onOpenQueue = onOpenQueue,
                    onVolume = { overlays.showVolume = true },
                    onAddToPlaylist = { overlays.playlistTarget = currentSong },
                    onMore = { overlays.moreSection = MoreSection.ROOT },
                )
            }

            // 歌词模式底部控制：overlay 定位，显隐不改变歌词列表尺寸
            if (showLyrics) {
                LyricsBottomControls(
                    layout = layout,
                    visible = controlsVisible,
                    state = state,
                    positionState = smoothPosition,
                    waveformFlow = waveformFlow,
                    onIntent = onIntent,
                    onOpenQueue = onOpenQueue,
                    onWakeControls = { wakeControls() },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp)
                        // 抬到与封面页同高：翻页按钮不跳位、进拇指自然区
                        .padding(bottom = layout.lyricsControlsBottomGapDp.dp),
                )
            }
        }
    }

    // ---------- 面板与对话框（独立窗口，不占播放页布局） ----------
    PlayerOverlays(
        overlays = overlays,
        state = state,
        positionFlow = positionFlow,
        spectrumFlow = spectrumFlow,
        beatPulseFlow = beatPulseFlow,
        beatPulseEnabled = beatPulseEnabled,
        coverColor = coverColor,
        coverStyle = coverStyle,
        spectrumStyle = spectrumStyle,
        showLyrics = showLyrics,
        showSpectrum = showSpectrum,
        lyricAnimationEnabled = lyricAnimationEnabled,
        onIntent = onIntent,
        onOpenQueue = onOpenQueue,
        onOpenArtist = onOpenArtist,
        onOpenAlbum = onOpenAlbum,
        onOpenLyricSettings = onOpenLyricSettings,
        onCoverStyleChange = onCoverStyleChange,
        onSpectrumStyleChange = onSpectrumStyleChange,
        onShowLyricsChange = { resetPagerTo(it) },
        onShowSpectrumChange = { showSpectrum = it },
        onLyricAnimationChange = onLyricAnimationChange,
        onLoadCrossSource = onLoadCrossSource,
        onImportEqCurves = onImportEqCurves,
    )
}

/** 分页单层：settled 页随手移出并轻微缩小淡出，另一页从其所在侧（封面在左、
 * 歌词在右）滑入恢复。位移只在 graphicsLayer 里读[pageOffset]/[pageWidthPx]，拖动逐帧不重组。 */
@Composable
private fun PagerPageLayer(
    side: PagerSide,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isCurrentPage = (side == PagerSide.LYRICS) == showLyrics
    Column(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val width = pageWidthPx.value.toFloat().coerceAtLeast(1f)
                val offset = pageOffset.value
                val progress = (abs(offset) / width).coerceIn(0f, 1f)
                // 当前页随进度淡出缩小、邻页反之，线性插值一式
                alpha = 0.75f + 0.25f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.25f - 0.5f * progress)
                val scale = 0.97f + 0.03f * progress +
                    isCurrentPage.compareTo(false) *
                    (0.03f - 0.06f * progress)
                // 横移含接缝补偿（见 pagerLayerTranslationX），
                // 缩放后的相邻边重合、落位恰为 0，不露边
                translationX = pagerLayerTranslationX(
                    sideIndex = side.ordinal,
                    currentIndex = showLyrics.compareTo(false),
                    offset = offset,
                    widthPx = width,
                    scale = scale,
                )
                scaleX = scale
                scaleY = scale
            },
        content = content,
    )
}

/** 封面模式底部控制：随分页进度淡出，翻页后高度收缩让歌词区长高 */
@Composable
private fun CoverBottomControls(
    layout: PlayerLayoutMetrics,
    visible: Boolean,
    showLyrics: Boolean,
    pageOffset: androidx.compose.runtime.State<Float>,
    pageWidthPx: androidx.compose.runtime.State<Int>,
    state: PlayerUiState,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onMore: () -> Unit,
) {
    val song = state.song
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) + expandVertically(tween(240)),
        exit = fadeOut(tween(180)) + shrinkVertically(tween(240)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    val width = pageWidthPx.value
                        .toFloat().coerceAtLeast(1f)
                    val progress =
                        (abs(pageOffset.value) / width)
                            .coerceIn(0f, 1f)
                    alpha = 1f - progress *
                        (showLyrics.compareTo(false) xor 1)
                },
        ) {
            StatusSlot(
                error = state.error,
                lyricFailed = state.lyricFailed,
                speed = state.speed,
                pitchSemitones = state.pitchSemitones,
                sleepAfterCurrent = state.sleepAfterCurrent,
                sleepRemainingMs = state.sleepRemainingMs,
                abLoopA = state.abLoopA,
                abLoopB = state.abLoopB,
                onIntent = onIntent,
                reservedHeight = layout.statusSlotHeightDp.dp,
            )
            ProgressSection(
                durationMs = state.durationMs,
                songKey = state.song?.let { "${it.source.name}|${it.id}" },
                hasMedia = state.hasMedia,
                positionState = positionState,
                waveformFlow = waveformFlow,
                onIntent = onIntent,
            )
            MainControlRow(
                song = state.song,
                hasMedia = state.hasMedia,
                hasNext = state.hasNext,
                hasPrevious = state.hasPrevious,
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                playWhenReady = state.playWhenReady,
                onIntent = onIntent,
                onOpenQueue = onOpenQueue,
            )
            SecondaryControlRow(
                actualQuality = state.actualQuality,
                quality = state.quality,
                isQualitySwitching = state.isQualitySwitching,
                hasMedia = state.hasMedia,
                playMode = state.playMode,
                onQuality = { onIntent(PlayerIntent.ToggleTuning) },
                onVolume = onVolume,
                onAddToPlaylist = onAddToPlaylist,
                onDownload = {
                    onIntent(PlayerIntent.DownloadCurrent(song))
                },
                onCyclePlayMode = { onIntent(PlayerIntent.CyclePlayMode) },
                onMore = onMore,
            )
            Spacer(Modifier.height(PlayerLayoutSpec.BOTTOM_GAP_DP.dp))
        }
    }
}

/** 歌词模式底部控制：overlay 定位由调用处 modifier 决定，显隐不挤歌词 */
@Composable
private fun LyricsBottomControls(
    layout: PlayerLayoutMetrics,
    visible: Boolean,
    state: PlayerUiState,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onWakeControls: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) +
            slideInVertically(tween(220)) { it / 2 },
        exit = fadeOut(tween(180)) +
            slideOutVertically(tween(180)) { it / 2 },
        modifier = modifier,
    ) {
        Column {
            StatusSlot(
                error = state.error,
                lyricFailed = state.lyricFailed,
                speed = state.speed,
                pitchSemitones = state.pitchSemitones,
                sleepAfterCurrent = state.sleepAfterCurrent,
                sleepRemainingMs = state.sleepRemainingMs,
                abLoopA = state.abLoopA,
                abLoopB = state.abLoopB,
                onIntent = onIntent,
                reservedHeight = layout.statusSlotHeightDp.dp,
            )
            ProgressSection(
                durationMs = state.durationMs,
                songKey = state.song?.let { "${it.source.name}|${it.id}" },
                hasMedia = state.hasMedia,
                positionState = positionState,
                waveformFlow = waveformFlow,
                onIntent = onIntent,
                onInteraction = { onWakeControls() },
            )
            MainControlRow(
                song = state.song,
                hasMedia = state.hasMedia,
                hasNext = state.hasNext,
                hasPrevious = state.hasPrevious,
                isBuffering = state.isBuffering,
                isFavorite = state.isFavorite,
                playWhenReady = state.playWhenReady,
                onIntent = { intent ->
                    onWakeControls()
                    onIntent(intent)
                },
                onOpenQueue = onOpenQueue,
            )
        }
    }
}

/** 面板与对话框（独立窗口，不占播放页布局）；开关状态见 [PlayerOverlayState] */
@Composable
private fun PlayerOverlays(
    overlays: PlayerOverlayState,
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    spectrumFlow: StateFlow<FloatArray>,
    beatPulseFlow: StateFlow<Float>,
    beatPulseEnabled: Boolean,
    coverColor: Color,
    coverStyle: CoverStyle,
    spectrumStyle: SpectrumStyle,
    showLyrics: Boolean,
    showSpectrum: Boolean,
    lyricAnimationEnabled: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    onOpenLyricSettings: () -> Unit,
    onCoverStyleChange: (CoverStyle) -> Unit,
    onSpectrumStyleChange: (SpectrumStyle) -> Unit,
    onShowLyricsChange: (Boolean) -> Unit,
    onShowSpectrumChange: (Boolean) -> Unit,
    onLyricAnimationChange: (Boolean) -> Unit,
    onLoadCrossSource: (suspend (Song) -> List<com.yieyu.core.domain.util.CrossSourceCandidate>)?,
    onImportEqCurves: (List<com.yieyu.core.domain.model.EqCurve>) -> Int,
) {
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    // 浮层表：顺序即叠放顺序，visible 独立、可叠放，不互斥
    PlayerOverlayTable(
        listOf(
            OverlaySpec(id = "overlay.tuning", visible = state.showTuning) {
                PlayerSheet(onDismiss = { onIntent(PlayerIntent.ToggleTuning) }) {
                    SheetHeader(title = "音质", onClose = {
                        onIntent(PlayerIntent.ToggleTuning)
                    })
                    QualitySection(state = state, onIntent = onIntent)
                    Spacer(Modifier.height(12.dp))
                }
            },
            OverlaySpec(
                id = "overlay.more",
                visible = overlays.moreSection != null,
            ) {
                overlays.moreSection?.let { section ->
                    MoreSheet(
                        section = section,
                        state = state,
                        positionFlow = positionFlow,
                        coverStyle = coverStyle,
                        spectrumStyle = spectrumStyle,
                        showLyrics = showLyrics,
                        showSpectrum = showSpectrum,
                        lyricAnimationEnabled = lyricAnimationEnabled,
                        onSectionChange = { overlays.moreSection = it },
                        onDismiss = { overlays.moreSection = null },
                        onIntent = onIntent,
                        onCoverStyleChange = onCoverStyleChange,
                        onSpectrumStyleChange = onSpectrumStyleChange,
                        onShowLyricsChange = onShowLyricsChange,
                        onShowSpectrumChange = onShowSpectrumChange,
                        onLyricAnimationChange = onLyricAnimationChange,
                        onOpenQueue = {
                            overlays.moreSection = null
                            onOpenQueue()
                        },
                        onOpenArtist = {
                            overlays.moreSection = null
                            state.song?.let(onOpenArtist)
                        },
                        onOpenAlbum = {
                            overlays.moreSection = null
                            state.song?.let(onOpenAlbum)
                        },
                        onOpenLyricSettings = {
                            overlays.moreSection = null
                            onOpenLyricSettings()
                        },
                        onAddToPlaylist = {
                            overlays.moreSection = null
                            overlays.playlistTarget = state.song
                        },
                        onLyricPoster = {
                            overlays.moreSection = null
                            overlays.showLyricPoster = true
                        },
                        onLyricVideo = {
                            overlays.moreSection = null
                            overlays.showLyricVideo = true
                        },
                        onSongNotes = {
                            overlays.moreSection = null
                            overlays.showSongNotes = true
                        },
                        onSongStory = {
                            overlays.moreSection = null
                            overlays.showSongStory = true
                        },
                        onInfo = {
                            overlays.moreSection = null
                            overlays.showInfo = true
                        },
                        onShare = {
                            overlays.moreSection = null
                            state.song?.let { shareSong(context, it) }
                        },
                        onQuality = {
                            overlays.moreSection = null
                            onIntent(PlayerIntent.ToggleTuning)
                        },
                        onEqEditor = {
                            overlays.moreSection = null
                            onIntent(PlayerIntent.ToggleEqEditor)
                        },
                        onComments = {
                            overlays.moreSection = null
                            overlays.showComments = true
                        },
                        onFluidVisualizer = {
                            overlays.moreSection = null
                            overlays.showFluidVisualizer = true
                        },
                        onCrossSource = onLoadCrossSource?.let {
                            {
                                overlays.moreSection = null
                                overlays.showCrossSource = true
                            }
                        },
                    )
                }
            },
            OverlaySpec(
                id = "overlay.crosssource",
                visible = overlays.showCrossSource && onLoadCrossSource != null,
            ) {
                state.song?.let { song ->
                    CrossSourceSheet(
                        song = song,
                        actualSource = state.actualSource,
                        onLoad = { onLoadCrossSource?.invoke(song) ?: emptyList() },
                        onPick = { candidate ->
                            overlays.showCrossSource = false
                            onIntent(PlayerIntent.PlayCrossSource(candidate))
                        },
                        onDismiss = { overlays.showCrossSource = false },
                    )
                }
            },
            OverlaySpec(
                id = "overlay.fluid",
                visible = overlays.showFluidVisualizer,
            ) {
                FluidVisualizer(
                    spectrumFlow = spectrumFlow,
                    beatPulseFlow = beatPulseFlow,
                    beatPulseEnabled = beatPulseEnabled,
                    title = state.song?.title,
                    artist = state.song?.artist,
                    coverColor = coverColor,
                    onExit = { overlays.showFluidVisualizer = false },
                )
            },
            OverlaySpec(
                id = "overlay.playlist",
                visible = overlays.playlistTarget != null,
            ) {
                overlays.playlistTarget?.let { target ->
                    PlayerSheet(onDismiss = { overlays.playlistTarget = null }) {
                        SheetHeader(
                            title = "加入歌单",
                            onClose = { overlays.playlistTarget = null },
                        )
                        if (state.playlists.isEmpty()) {
                            Text(
                                text = "还没有自建歌单，先新建一个",
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.onBackgroundVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        state.playlists.forEach { playlist ->
                            MenuRow(
                                icon = Icons.Filled.QueueMusic,
                                label = playlist.name,
                                sublabel = "${playlist.songs.size} 首",
                                onClick = {
                                    onIntent(PlayerIntent.AddToPlaylist(playlist.id, target))
                                    overlays.playlistTarget = null
                                },
                            )
                        }
                        MenuRow(
                            icon = Icons.Filled.Add,
                            label = "新建歌单并加入",
                            onClick = { overlays.showCreatePlaylist = true },
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
            },
            OverlaySpec(
                id = "overlay.createplaylist",
                visible = overlays.showCreatePlaylist,
            ) {
                var name by remember { mutableStateOf("") }
                AlertDialog(
                    onDismissRequest = { overlays.showCreatePlaylist = false },
                    title = { Text("新建歌单") },
                    text = {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("歌单名") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                onIntent(
                                    PlayerIntent.CreatePlaylistAndAdd(
                                        name,
                                        overlays.playlistTarget,
                                    ),
                                )
                                overlays.showCreatePlaylist = false
                                overlays.playlistTarget = null
                            },
                            enabled = name.isNotBlank(),
                        ) { Text("新建并加入") }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { overlays.showCreatePlaylist = false },
                        ) { Text("算了") }
                    },
                )
            },
            OverlaySpec(id = "overlay.volume", visible = overlays.showVolume) {
                VolumeDialog(onDismiss = { overlays.showVolume = false })
            },
            OverlaySpec(id = "overlay.info", visible = overlays.showInfo) {
                SongInfoDialog(state = state, onDismiss = { overlays.showInfo = false })
            },
            // 评论面板：切歌时跟随新歌重载（CommentSheet 内按 songKey 处理），不串话
            OverlaySpec(id = "overlay.comments", visible = overlays.showComments) {
                state.song?.let { song ->
                    CommentSheet(
                        song = song,
                        onDismiss = { overlays.showComments = false },
                    )
                }
            },
            OverlaySpec(id = "overlay.poster", visible = overlays.showLyricPoster) {
                LyricPosterDialog(
                    state = state,
                    positionFlow = positionFlow,
                    coverColor = coverColor,
                    onDismiss = { overlays.showLyricPoster = false },
                )
            },
            OverlaySpec(id = "overlay.video", visible = overlays.showLyricVideo) {
                LyricVideoDialog(
                    state = state,
                    positionFlow = positionFlow,
                    coverColor = coverColor,
                    onDismiss = { overlays.showLyricVideo = false },
                )
            },
            OverlaySpec(id = "overlay.notes", visible = overlays.showSongNotes) {
                state.song?.let { song ->
                    SongNotesSheet(
                        song = song,
                        positionFlow = positionFlow,
                        onSeek = { onIntent(PlayerIntent.SeekCommit(it)) },
                        onDismiss = { overlays.showSongNotes = false },
                    )
                }
            },
            OverlaySpec(id = "overlay.story", visible = overlays.showSongStory) {
                SongStoryDialog(
                    state = state,
                    coverColor = coverColor,
                    onDismiss = { overlays.showSongStory = false },
                )
            },
            OverlaySpec(id = "overlay.eq", visible = state.showEqEditor) {
                EqEditor(
                    gains = state.eqGains,
                    enabled = state.eqEnabled,
                    preset = state.eqPreset,
                    customName = state.eqCustomName,
                    customPresets = state.customEqPresets,
                    onGainsChanged = { gains, commit ->
                        onIntent(PlayerIntent.EqGainsChanged(gains, commit))
                    },
                    onEnabled = { onIntent(PlayerIntent.EqEnabledChanged(it)) },
                    onPreset = { onIntent(PlayerIntent.EqPresetChanged(it)) },
                    onCustomApplied = { onIntent(PlayerIntent.EqCustomApplied(it)) },
                    onSaveCustom = { onIntent(PlayerIntent.EqCustomSaveRequested(it)) },
                    onDeleteCustom = { onIntent(PlayerIntent.EqCustomDeleted(it)) },
                    onImportCurves = onImportEqCurves,
                    onResetGains = { onIntent(PlayerIntent.ResetEqGains) },
                    onClose = { onIntent(PlayerIntent.ToggleEqEditor) },
                )
            },
        ),
    )
}

/** 封面模式顶栏：左下拉收起，右信息 + 分享（对齐参考截图） */
@Composable
private fun CoverTopBar(
    hasMedia: Boolean,
    isQualitySwitching: Boolean,
    isBuffering: Boolean,
    onBack: () -> Unit,
    onInfo: () -> Unit,
    onShare: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "收起播放页",
                tint = tokens.onBackground,
                modifier = Modifier.size(32.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        StatusHint(isQualitySwitching, isBuffering)
        IconButton(onClick = onInfo, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = "歌曲信息",
                tint = tokens.onBackground,
                modifier = Modifier.size(26.dp),
            )
        }
        IconButton(
            onClick = onShare,
            enabled = hasMedia,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = "分享",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasMedia.compareTo(false)],
                ),
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** 歌词模式顶栏：左下拉收起，中歌名歌手，右更多（控制区隐藏后歌名不消失） */
@Composable
private fun LyricsTopBar(
    title: String,
    artist: String,
    isQualitySwitching: Boolean,
    isBuffering: Boolean,
    onBack: () -> Unit,
    onMore: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "收起播放页",
                tint = tokens.onBackground,
                modifier = Modifier.size(32.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = tokens.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = artist,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        StatusHint(isQualitySwitching, isBuffering)
        IconButton(onClick = onMore, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.MoreHoriz,
                contentDescription = "更多",
                tint = tokens.onBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** 缓冲/切音质时的小提示（平时不占视觉，截图里顶栏是干净的） */
@Composable
private fun StatusHint(isQualitySwitching: Boolean, isBuffering: Boolean) {
    val tokens = LocalYieYuTokens.current
    val text = when {
        isQualitySwitching -> "切换音质中…"
        isBuffering -> "缓冲中…"
        else -> null
    } ?: return
    BufferingSpinner(color = tokens.onBackgroundVariant, size = 14.dp)
    Spacer(Modifier.width(6.dp))
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = tokens.onBackgroundVariant,
    )
    Spacer(Modifier.width(4.dp))
}

/** 封面模式主体：大圆黑胶 + 左对齐歌名/歌手 + 歌词窗 + 小频谱。 */
@Composable
private fun CoverModeContent(
    layout: PlayerLayoutMetrics,
    song: Song?,
    isPlaying: Boolean,
    lyric: Lyric,
    positionState: androidx.compose.runtime.State<Long>,
    spectrumFlow: StateFlow<FloatArray>,
    spectrumStyle: SpectrumStyle,
    beatPulseFlow: StateFlow<Float>,
    beatPulseEnabled: Boolean,
    showSpectrum: Boolean,
    coverColor: Color,
    vinylDecor: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenArtist: (Song) -> Unit,
    onOpenAlbum: (Song) -> Unit,
    onCoverTap: () -> Unit,
    onCoverDoubleTap: () -> Unit,
    onSpectrumTap: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    Column(modifier = modifier.fillMaxWidth()) {
        // 封面区即 weight 剩余区：黑胶顶对齐 + 分配的上间隙落锚点，
        // 直径按实际约束再钳一遍，任何屏高/字体下都是正圆
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            val diameter = minOf(
                layout.coverDiameterDp.dp, maxWidth, maxHeight,
            )
            val topGap = minOf(
                layout.coverTopGapDp.dp,
                (maxHeight - diameter).coerceAtLeast(0.dp),
            )
            VinylCoverArt(
                song = song,
                // 旋转跟真实播放：解析/缓冲没出声时不转，不假装在播
                isPlaying = isPlaying,
                glow = coverColor,
                onTap = onCoverTap,
                onDoubleTap = onCoverDoubleTap,
                modifier = Modifier
                    .padding(top = topGap)
                    .size(diameter),
                vinylDecor = vinylDecor,
            )
        }
        Spacer(Modifier.height(layout.coverTitleGapDp.dp))
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            MarqueeText(
                text = song?.title ?: "未在播放",
                style = MaterialTheme.typography.headlineSmall,
                color = tokens.onBackground,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(2.dp))
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 22.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            song?.let { playingSong ->
                // 歌手名/专辑名可点进详情页（没 id 靠名字降级搜）
                ArtistAlbumText(
                    song = playingSong,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    linkColor = tokens.onBackground,
                    onOpenArtist = onOpenArtist,
                    onOpenAlbum = onOpenAlbum,
                )
            } ?: run {
                Text(
                    text = "去搜索页挑一首歌",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        LyricWindowLeaf(
            lyric = lyric,
            artist = song?.artist.orEmpty(),
            positionState = positionState,
            onIntent = onIntent,
            height = layout.lyricWindowHeightDp.dp,
        )
        Box(
            modifier = Modifier.fillMaxWidth()
                .height(layout.spectrumHeightDp.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (showSpectrum) {
                SpectrumLeaf(
                    spectrumFlow, spectrumStyle,
                    barHeight = layout.spectrumHeightDp.dp,
                    beatPulseFlow = beatPulseFlow,
                    beatPulseEnabled = beatPulseEnabled,
                    onTap = onSpectrumTap,
                )
            }
        }
    }
}

/** 沉浸歌词叶子：读单一时钟，换行/逐字才重组对应行，整页不动 */
@Composable
private fun ImmersiveLyricsLeaf(
    lyric: Lyric,
    artist: String,
    positionState: androidx.compose.runtime.State<Long>,
    onIntent: (PlayerIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lines = remember(lyric) {
        lyric.lines.map { line ->
            LyricLineUi(
                timeMs = line.timeMs,
                text = line.text,
                translation = line.translation,
                roma = line.roma,
                words = line.words.map { LyricWordUi(it.text, it.startMs, it.durationMs) },
            )
        }
    }
    ImmersiveLyrics(
        lines = lines,
        positionState = positionState,
        modifier = modifier,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
        onDoubleTapToggle = { onIntent(PlayerIntent.TogglePlay) },
        artist = artist,
    )
}

/** 歌词窗叶子：同上，读单一时钟 */
@Composable
private fun LyricWindowLeaf(
    lyric: Lyric,
    artist: String,
    positionState: androidx.compose.runtime.State<Long>,
    onIntent: (PlayerIntent) -> Unit,
    height: Dp = 132.dp,
) {
    LyricWindow(
        lyric = lyric,
        positionState = positionState,
        height = height,
        onLineClick = { onIntent(PlayerIntent.SeekCommit(it)) },
        onDoubleTapToggle = { onIntent(PlayerIntent.TogglePlay) },
        artist = artist,
    )
}

/** 细进度条区：强调色细轨 + 两端时间（对齐参考截图）。拖动本地状态不被时钟回弹，松手才 seek；
 * [onInteraction] 供歌词模式续命控制区。 */
@Composable
private fun ProgressSection(
    durationMs: Long,
    songKey: String?,
    hasMedia: Boolean,
    positionState: androidx.compose.runtime.State<Long>,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    onIntent: (PlayerIntent) -> Unit,
    onInteraction: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    val duration = durationMs.coerceAtLeast(1L)
    // 单一时钟帧级位置，与歌词高亮同一源，不再各插值各的
    val smoothPositionMs = positionState.value
    // 拖进度本地状态：拖动中不派发 intent、不被 tick 回弹，松手才 seek
    var dragMs by remember(songKey) { mutableStateOf<Long?>(null) }
    val displayMs = (dragMs ?: smoothPositionMs).coerceIn(0L, duration)

    // 拖动时间气泡：跟手显示目标时间，松手消失。overlay 浮在进度条上方不占布局高（旧版常驻预留 28dp
    // 空槽挤压封面锚点）：按真实高度测量、汇报高度 0、向上贴齐放置
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(
                    constraints.copy(
                        minHeight = 0,
                        maxHeight = androidx.compose.ui.unit.Constraints.Infinity,
                    ),
                )
                layout(placeable.width, 0) {
                    placeable.place(0, -placeable.height)
                }
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        dragMs?.let {
            val bubbleFraction = (displayMs.toFloat() / duration.toFloat())
                .coerceIn(0f, 1f)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .offset(
                            x = (maxWidth * bubbleFraction - 28.dp)
                                .coerceIn(0.dp, (maxWidth - 56.dp).coerceAtLeast(0.dp)),
                        )
                        .width(56.dp)
                        .clip(YieYuShapes.small)
                        .background(tokens.accent)
                        .padding(vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatDuration(displayMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onAccent,
                    )
                }
            }
        }
    }
    ThinProgressSlider(
        fraction = displayMs.toFloat() / duration.toFloat(),
        waveformFlow = waveformFlow,
        enabled = hasMedia && durationMs > 0L,
        onScrub = { fraction ->
            dragMs = (fraction * duration).toLong()
            onInteraction()
        },
        onScrubFinished = {
            dragMs?.let { onIntent(PlayerIntent.SeekCommit(it)) }
            dragMs = null
        },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = formatDuration(displayMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
        Text(
            text = formatDuration(durationMs),
            style = MaterialTheme.typography.labelSmall,
            color = tokens.onBackgroundVariant,
        )
    }
}

/** 细轨滑杆：触控区 48dp 高、轨 4dp；点按即跳、拖动跟手（胶囊滑杆 30dp 轨太粗） */
@Composable
private fun ThinProgressSlider(
    fraction: Float,
    waveformFlow: StateFlow<com.yieyu.core.player.WaveformState>,
    enabled: Boolean,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYieYuTokens.current
    val clamped = fraction.coerceIn(0f, 1f)
    val currentOnScrub by rememberUpdatedState(onScrub)
    val currentOnFinished by rememberUpdatedState(onScrubFinished)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .semantics {
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = clamped,
                    range = 0f..1f,
                )
                enabled.takeIf { it }?.let {
                    setProgress { target ->
                        currentOnScrub(target.coerceIn(0f, 1f))
                        currentOnFinished()
                        true
                    }
                }
            }
            .pointerInput(enabled) {
                enabled.takeIf { it } ?: return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun update(x: Float) {
                        currentOnScrub(
                            (x / size.width.toFloat()).coerceIn(0f, 1f),
                        )
                    }
                    update(down.position.x)
                    down.consume()
                    var pointer = down
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent()
                        val change = event.changes
                            .firstOrNull { it.id == pointer.id }
                            ?: event.changes.firstOrNull()
                            ?: break
                        pressed = change.pressed
                        pressed.takeUnless { it }?.let { change.consume() }
                        pressed.takeIf { it }?.let {
                            change.positionChange().takeIf { it != Offset.Zero }
                                ?.let { update(change.position.x) }
                            change.consume()
                            pointer = change
                        }
                    }
                    currentOnFinished()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val alpha = listOf(0.4f, 1f)[enabled.compareTo(false)]
        // 波形渲染（叶子收集独立流，1Hz 更新不重组整页）：已播强调色、未播淡色、未知桶细线占位（不假波形）、真静音小高度；
        // 无波形/全未知回退细轨。
        val waveform by waveformFlow.collectAsStateWithLifecycle()
        val peaks = waveform.peaks
        peaks.takeIf { it.isNotEmpty() && it.any { peak -> peak >= 0f } }
            ?.let {
            Canvas(Modifier.fillMaxWidth().height(36.dp)) {
                val barCount = peaks.size
                val step = size.width / barCount
                val barWidth = (step * 0.55f).coerceAtLeast(1f)
                for (i in peaks.indices) {
                    val peak = peaks[i]
                    val played = (i + 0.5f) / barCount <= clamped
                    val color = listOf(
                        tokens.onBackground.copy(alpha = 0.35f * alpha),
                        tokens.accent.copy(alpha = alpha),
                    )[played.compareTo(false)]
                    // 未知桶细线占位，真值按高度比例
                    val h = peak.takeIf { it < 0f }?.let { 2f }
                        ?: (peak.coerceIn(0f, 1f) * size.height)
                            .coerceAtLeast(3f)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(i * step, (size.height - h) / 2f),
                        size = androidx.compose.ui.geometry.Size(barWidth, h),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(
                            barWidth / 2f, barWidth / 2f,
                        ),
                    )
                }
            }
        } ?: Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(tokens.onBackground.copy(alpha = 0.25f * alpha)),
        )
        peaks.takeIf { it.isEmpty() || it.none { peak -> peak >= 0f } }
            ?.let {
            Box(
                modifier = Modifier
                    .width((maxWidth * clamped).coerceAtLeast(4.dp))
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(tokens.accent.copy(alpha = alpha)),
            )
        }
        Box(
            modifier = Modifier
                .offset(
                    x = (maxWidth * clamped - 6.dp)
                        .coerceIn(0.dp, (maxWidth - 12.dp).coerceAtLeast(0.dp)),
                )
                .size(12.dp)
                .clip(CircleShape)
                .background(tokens.accent.copy(alpha = alpha))
                .border(1.dp, tokens.onBackground.copy(alpha = 0.35f), CircleShape),
        )
    }
}

/** 主控制行：收藏 / 上一首 / 播放暂停（强调色大图标无底）/ 下一首 / 队列 */
@Composable
private fun MainControlRow(
    song: Song?,
    hasMedia: Boolean,
    hasNext: Boolean,
    hasPrevious: Boolean,
    isBuffering: Boolean,
    isFavorite: Boolean,
    playWhenReady: Boolean,
    onIntent: (PlayerIntent) -> Unit,
    onOpenQueue: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.ToggleFavorite(song))
            },
            enabled = hasMedia,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = listOf(
                    Icons.Filled.FavoriteBorder, Icons.Filled.Favorite,
                )[isFavorite.compareTo(false)],
                contentDescription = listOf("收藏", "取消收藏")
                    [isFavorite.compareTo(false)],
                tint = when {
                    !hasMedia -> tokens.onBackground.copy(alpha = 0.35f)
                    isFavorite -> Color(0xFFFF6B8A)
                    else -> tokens.onBackground
                },
                modifier = Modifier.size(28.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Previous)
            },
            enabled = hasPrevious,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipPrevious,
                contentDescription = "上一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasPrevious.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(
            onClick = { onIntent(PlayerIntent.TogglePlay) },
            enabled = hasMedia,
            modifier = Modifier.size(72.dp),
        ) {
            isBuffering.takeIf { it }?.let {
                // 缓冲中 spinner 占播放键（仍可点暂停）
                BufferingSpinner(color = tokens.accent, size = 36.dp)
            } ?: Icon(
                imageVector = listOf(
                    Icons.Filled.PlayArrow, Icons.Filled.Pause,
                )[playWhenReady.compareTo(false)],
                contentDescription = listOf("播放", "暂停")
                    [playWhenReady.compareTo(false)],
                tint = tokens.accent.copy(
                    alpha = listOf(0.35f, 1f)[hasMedia.compareTo(false)],
                ),
                modifier = Modifier.size(52.dp),
            )
        }
        IconButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onIntent(PlayerIntent.Next)
            },
            enabled = hasNext,
            modifier = Modifier.size(56.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = "下一首",
                tint = tokens.onBackground.copy(
                    alpha = listOf(0.35f, 1f)[hasNext.compareTo(false)],
                ),
                modifier = Modifier.size(36.dp),
            )
        }
        IconButton(onClick = onOpenQueue, modifier = Modifier.size(56.dp)) {
            Icon(
                imageVector = Icons.Filled.QueueMusic,
                contentDescription = "播放队列",
                tint = tokens.onBackground,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** 次控制行：音质 / 音量 / 加入歌单 / 下载 / 循环模式 / 更多 */
@Composable
private fun SecondaryControlRow(
    actualQuality: AudioQuality?,
    quality: AudioQuality,
    isQualitySwitching: Boolean,
    hasMedia: Boolean,
    playMode: PlayMode,
    onQuality: () -> Unit,
    onVolume: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownload: () -> Unit,
    onCyclePlayMode: () -> Unit,
    onMore: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SecondaryButton(
            icon = Icons.Filled.HighQuality,
            label = isQualitySwitching.takeIf { it }?.let { "切换中" }
                ?: qualityShortLabel(actualQuality ?: quality),
            contentDescription = "音质：${quality.label}，点按选择",
            onClick = onQuality,
        )
        SecondaryButton(
            icon = Icons.Filled.VolumeUp,
            label = "音量",
            contentDescription = "系统音量",
            onClick = onVolume,
        )
        SecondaryButton(
            icon = Icons.Filled.PlaylistAdd,
            label = "加歌单",
            contentDescription = "加入歌单",
            enabled = hasMedia,
            onClick = onAddToPlaylist,
        )
        SecondaryButton(
            icon = Icons.Filled.Download,
            label = "下载",
            contentDescription = "下载这首歌",
            enabled = hasMedia,
            onClick = onDownload,
        )
        SecondaryButton(
            icon = playMode.icon(),
            label = playMode.label,
            contentDescription = "播放模式：${playMode.label}，点按切换",
            tint = tokens.accent,
            onClick = onCyclePlayMode,
        )
        SecondaryButton(
            icon = Icons.Filled.MoreHoriz,
            label = "更多",
            contentDescription = "更多",
            onClick = onMore,
        )
    }
}

@Composable
private fun SecondaryButton(
    icon: ImageVector,
    label: String,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    val tokens = LocalYieYuTokens.current
    val color = (tint ?: tokens.onBackground).copy(
        alpha = listOf(0.35f, 1f)[enabled.compareTo(false)],
    )
    Column(
        modifier = Modifier
            .size(width = 56.dp, height = PlayerLayoutSpec.SECONDARY_ROW_DP.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = color,
            modifier = Modifier.size(26.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
        )
    }
}

/** 音质小字：无损档统一写「无损」，其余写码率（对齐截图 HQ 下的「无损」） */
private fun qualityShortLabel(quality: AudioQuality): String = when (quality) {
    AudioQuality.STANDARD -> "128k"
    AudioQuality.HIGH -> "320k"
    AudioQuality.FLAC, AudioQuality.FLAC_24BIT, AudioQuality.MASTER -> "无损"
}

/** 播放错误人话表：标记组 -> 给用户看的话，顺序即优先级（已跳过/音质/恢复这类场景话先于
 * 通用分类）。原文可能带直链、通道明细、异常类名，一律不回显——只认标记、只出表内文案；
 * 没命中任何标记也只给一句兜底人话，绝不把原文透传到界面。 */
private val PLAYBACK_ERROR_HUMAN_TABLE: List<Pair<List<String>, String>> = listOf(
    listOf("已跳过") to "这首没播成，已跳到下一首",
    listOf("音质切换") to "音质切换没成功",
    listOf("恢复播放") to "上次的播放没恢复上",
    listOf("加密") to "拿到的是加密音频，这首暂时播不出，换低一档音质再试",
    listOf("试听") to "这首只有试听片段，完整版暂时拿不到",
    listOf("vip", "付费", "会员") to "这首需要会员才能播",
    listOf("版权", "下架", "地区", "copyright", "region") to
        "这首受版权或地区限制，暂时播不了",
    listOf(
        "过于频繁", "请求频繁", "请求过快", "稍后再试", "冷却中",
        "429", "too many requests", "rate limit",
    ) to "请求太频繁了，稍等一会儿再试",
    listOf(
        "403", "401", "卡密", "鉴权", "未授权", "不支持匿名",
        "unauthorized", "forbidden",
    ) to "解析服务没通过验证，检查设置里的解析配置",
    listOf(
        "timeout", "timed out", "超时", "unknownhost",
        "unable to resolve host", "网络", "连接失败", "connection",
        "ssl", "握手", "socket", "unreachable", "断网",
    ) to "网络不太顺畅，检查网络后重试",
    listOf(
        "decoding", "decoder", "解码", "unsupported", "格式不支持",
        "parsing", "extractor",
    ) to "这首的音频格式暂时播不了",
    listOf(
        "404", "not found", "不存在", "找不到", "取不到",
        "没有可用", "无可用", "占位音频", "没有直链", "无直链",
    ) to "没找到这首的播放地址",
)

/** 播放错误原文 -> 人话；无错误（null/空白）返回 null，界面据此不占错误行。 */
internal fun playbackErrorHumanText(raw: String?): String? =
    raw?.takeIf { it.isNotBlank() }?.let { text ->
        val lower = text.lowercase()
        PLAYBACK_ERROR_HUMAN_TABLE
            .firstOrNull { (markers, _) -> markers.any { it in lower } }
            ?.second ?: "这首没播成"
    }

/** 状态行固定高度槽：播放错误/歌词失败/播放工具状态三选一，出现与消失都不改变布局尺寸（不挤压封面、不抖）。 */
@Composable
private fun StatusSlot(
    error: String?,
    lyricFailed: Boolean,
    speed: Float,
    pitchSemitones: Int,
    sleepAfterCurrent: Boolean,
    sleepRemainingMs: Long?,
    abLoopA: Long?,
    abLoopB: Long?,
    onIntent: (PlayerIntent) -> Unit,
    reservedHeight: Dp = 16.dp,
) {
    val tokens = LocalYieYuTokens.current
    Box(
        // 错误时允许长高：人话文案最长两行要看得全。平时预留高随屏高自适应（矮屏 0、
        // 高屏 16），空槽不再挤压封面；真有状态时槽体长高，只在那一刻移位。
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = reservedHeight, max = 64.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 播放错误优先于歌词失败：先让人能重试播放，歌词失败行等错误清掉再露
        playbackErrorHumanText(error)?.let { human ->
            TextButton(
                onClick = { onIntent(PlayerIntent.Retry) },
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    "$human · 点按重试",
                    color = tokens.onBackgroundVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                )
            }
        } ?: when {
            lyricFailed -> TextButton(
                onClick = { onIntent(PlayerIntent.RetryLyric) },
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    "歌词加载失败 · 点击重试",
                    color = tokens.onBackgroundVariant,
                )
            }
            else -> PlaybackFeatureStatus(speed, pitchSemitones, sleepAfterCurrent, sleepRemainingMs, abLoopA, abLoopB)
        }
    }
}

@Composable
private fun SpectrumLeaf(
    spectrumFlow: StateFlow<FloatArray>,
    style: SpectrumStyle = SpectrumStyle.BARS,
    barHeight: Dp? = null,
    beatPulseFlow: StateFlow<Float> =
        kotlinx.coroutines.flow.MutableStateFlow(0f),
    beatPulseEnabled: Boolean = true,
    /** 点频谱进全屏流体可视化；null 不可点 */
    onTap: (() -> Unit)? = null,
) {
    val spectrum by spectrumFlow.collectAsStateWithLifecycle()
    // 节拍脉冲只在这个叶子收集（与频谱同 20fps），整页不跟着重组；
    // 开关关时传 0，画面与无脉冲时一致
    val beatPulse by beatPulseFlow.collectAsStateWithLifecycle()
    // 环形需要纵向空间才成环，其余样式保持原 48dp 不挤版式
    SpectrumView(
        bins = spectrum,
        style = style,
        modifier = onTap?.let { tap -> Modifier.clickable { tap() } }
            ?: Modifier,
        barHeight = barHeight
            ?: listOf(48.dp, 104.dp)
                [(style == SpectrumStyle.RING).compareTo(false)],
        beatPulse = beatPulse * beatPulseEnabled.compareTo(false),
    )
}

/** 倍速/变调/定时/A-B 状态行：有任一生效才显示 */
@Composable
private fun PlaybackFeatureStatus(speed: Float,
    pitchSemitones: Int,
    sleepAfterCurrent: Boolean,
    sleepRemainingMs: Long?,
    abLoopA: Long?,
    abLoopB: Long?) {
    val tokens = LocalYieYuTokens.current
    val parts = buildList {
        speed.takeIf { kotlin.math.abs(it - 1f) > 0.01f }?.let {
            add(String.format(java.util.Locale.US, "%.2fx", it))
        }
        pitchSemitones.takeIf { it != 0 }?.let { semi ->
            add(
                listOf("", "+")[(semi > 0).compareTo(false)] +
                    semi + " 半音",
            )
        }
        when {
            sleepAfterCurrent -> add("播完本曲停")
            sleepRemainingMs != null -> add(
                "定时 " + formatDuration(sleepRemainingMs),
            )
        }
        abLoopA?.let { loopA ->
            add(
                abLoopB?.let { loopB ->
                    "A-B " + formatDuration(loopA) +
                        "-" + formatDuration(loopB)
                } ?: ("A=" + formatDuration(loopA)),
            )
        }
    }
    parts.takeIf { it.isEmpty() }?.let { return }
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.labelSmall,
        color = tokens.onBackgroundVariant,
        textAlign = TextAlign.Center,
    )
}

/** 播放页底部面板外壳：玻璃面 + 可滚动内容（与 SongActionsSheet 同一视觉） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color.Transparent,
        dragHandle = null,
    ) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = YieYuShapes.sheet,
            backdrop = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    // 面板统一 0.618 软锚点高度，内容在面板内滚动
                    .goldenSheetHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                content = content,
            )
        }
    }
}

/** 面板头：二级板块给返回上一层，一级给关闭 */
@Composable
private fun SheetHeader(
    title: String,
    onBack: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onBack?.let { back ->
            IconButton(onClick = back, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回上一层",
                    tint = tokens.onBackground,
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = tokens.onBackground,
            modifier = Modifier
                .weight(1f)
                .padding(
                    start = listOf(0.dp, 4.dp)
                        [(onBack == null).compareTo(false)],
                ),
        )
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "关闭",
                tint = tokens.onBackgroundVariant,
            )
        }
    }
}

/** 面板行文本：标题 + 可选副标（MenuRow/SwitchRow 共用一处，alpha 统一乘） */
@Composable
private fun PanelRowText(
    label: String,
    sublabel: String?,
    alpha: Float,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    val tokens = LocalYieYuTokens.current
    Column(modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tokens.onBackground.copy(alpha = alpha),
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
        sublabel?.let { sub ->
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant.copy(alpha = alpha),
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 面板菜单行：图标 + 标题 + 副标 + 可选右箭头，行高 ≥56dp */
@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    sublabel: String? = null,
    enabled: Boolean = true,
    chevron: Boolean = false,
) {
    val tokens = LocalYieYuTokens.current
    val alpha = listOf(0.35f, 1f)[enabled.compareTo(false)]
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.onBackground.copy(alpha = alpha),
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(14.dp))
        PanelRowText(
            label = label,
            sublabel = sublabel,
            alpha = alpha,
            modifier = Modifier.weight(1f),
        )
        // 右箭头内容表：0 无 / 1 箭头（行高由左侧内容定，不占位不变）
        listOf<@Composable () -> Unit>(
            {},
            {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = tokens.onBackgroundVariant,
                )
            },
        )[chevron.compareTo(false)]()
    }
}

/** 面板里的开关行 */
@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    sublabel: String? = null,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PanelRowText(
            label = label,
            sublabel = sublabel,
            alpha = 1f,
            modifier = Modifier.weight(1f),
            maxLines = Int.MAX_VALUE,
        )
        CapsuleSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 手动换源候选面板：展开才去其他平台搜同曲，候选带置信标注；没匹配到/搜索失败如实呈现。点选原地替换当前曲保队
 * 列保进度。 */
@Composable
private fun CrossSourceSheet(
    song: Song,
    actualSource: com.yieyu.core.domain.repository.MusicPlatform?,
    onLoad: suspend () -> List<com.yieyu.core.domain.util.CrossSourceCandidate>,
    onPick: (com.yieyu.core.domain.util.CrossSourceCandidate) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    var result by remember(song.source, song.id) {
        mutableStateOf<Result<List<com.yieyu.core.domain.util.CrossSourceCandidate>>?>(null)
    }
    var retry by remember(song.source, song.id) { mutableStateOf(0) }
    LaunchedEffect(retry) {
        result.takeIf { it == null }?.let {
            result = try {
                Result.success(onLoad())
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(title = "换源", onClose = onDismiss)
        Text(
            text = "「${song.title}」原平台 ${song.source.label}" +
                (actualSource?.takeIf { it != song.source }
                    ?.let { "，当前实际来源 ${it.label}" } ?: "") +
                "。点选后以该平台版本继续播，进度保留。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
        val current = result
        when {
            current == null -> Text(
                text = "正在其他平台找同名同歌手的版本…",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            current.isFailure -> {
                Text(
                    text = "换源查找失败：${current.exceptionOrNull()?.message ?: "网络错误"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
                MenuRow(
                    icon = Icons.Filled.SwapHoriz,
                    label = "重试",
                    onClick = {
                        result = null
                        retry++
                    },
                )
            }
            current.getOrThrow().isEmpty() -> Text(
                text = "其他平台没匹配到同名同歌手、时长接近的版本。" +
                    "同名异曲和 Live/Remix 等不同版本不会列进来，免得换错歌。",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
            else -> current.getOrThrow().forEach { candidate ->
                MenuRow(
                    icon = Icons.Filled.MusicNote,
                    label = candidate.song.source.label,
                    sublabel = "${candidate.song.title} — " +
                        candidate.song.artist.ifBlank { "未知歌手" } +
                        " · ${candidate.assessment.label}",
                    onClick = { onPick(candidate) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 「更多」分层面板：第一层只列 播放/音效/歌曲/显示 四个板块 + 两个直达项，点板块进小板块（返回箭头回第一层），
 * 每层项数克制，不再一页堆全部。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoreSheet(
    section: MoreSection,
    state: PlayerUiState,
    positionFlow: StateFlow<Long>,
    coverStyle: CoverStyle,
    spectrumStyle: SpectrumStyle,
    showLyrics: Boolean,
    showSpectrum: Boolean,
    lyricAnimationEnabled: Boolean,
    onSectionChange: (MoreSection) -> Unit,
    onDismiss: () -> Unit,
    onIntent: (PlayerIntent) -> Unit,
    onCoverStyleChange: (CoverStyle) -> Unit,
    onSpectrumStyleChange: (SpectrumStyle) -> Unit,
    onShowLyricsChange: (Boolean) -> Unit,
    onShowSpectrumChange: (Boolean) -> Unit,
    onLyricAnimationChange: (Boolean) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenArtist: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenLyricSettings: () -> Unit = {},
    onAddToPlaylist: () -> Unit,
    onLyricPoster: () -> Unit,
    onLyricVideo: () -> Unit = {},
    onSongNotes: () -> Unit = {},
    onSongStory: () -> Unit = {},
    onInfo: () -> Unit,
    onShare: () -> Unit,
    onQuality: () -> Unit,
    onEqEditor: () -> Unit,
    onComments: () -> Unit,
    /** 手动换源入口；null 不显示（本地文件/未接线） */
    onCrossSource: (() -> Unit)? = null,
    onFluidVisualizer: () -> Unit = {},
) {
    val tokens = LocalYieYuTokens.current
    PlayerSheet(onDismiss = onDismiss) {
        SheetHeader(
            title = section.title,
            onBack = section.takeUnless { it == MoreSection.ROOT }
                ?.let { { onSectionChange(MoreSection.ROOT) } },
            onClose = onDismiss,
        )
        when (section) {
            MoreSection.ROOT -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.root.playback",
                        icon = Icons.Filled.Speed,
                        label = "播放",
                        sublabel = "倍速 / 变调 / 定时 / A-B / 播客 / 倒放",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.PLAYBACK) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.audio",
                        icon = Icons.Filled.GraphicEq,
                        label = "音效",
                        sublabel = "EQ / 混响 / 环绕 / 响度 / 耳机 / 平衡单耳 / 音质",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.AUDIO) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.song",
                        icon = Icons.Filled.MusicNote,
                        label = "歌曲",
                        sublabel = "收藏 / 下载 / 加歌单 / 换源 / 海报 / 视频 / 笔记 / 故事",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.SONG) },
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.display",
                        icon = Icons.Filled.Visibility,
                        label = "显示",
                        sublabel = "封面形态 / 频谱 / 歌词显示设置",
                        chevron = true,
                        onClick = { onSectionChange(MoreSection.DISPLAY) },
                    ),
                    MoreRowSpec.Gap(id = "more.root.gap", height = 8.dp),
                    MoreRowSpec.Menu(
                        id = "more.root.queue",
                        icon = Icons.Filled.QueueMusic,
                        label = "播放队列",
                        onClick = onOpenQueue,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.info",
                        icon = Icons.Filled.Info,
                        label = "歌曲信息",
                        onClick = onInfo,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.root.comments",
                        icon = Icons.Filled.Comment,
                        label = "评论",
                        sublabel = state.song?.source?.label?.let { "$it · 只读" },
                        enabled = state.song != null,
                        onClick = onComments,
                    ),
                ),
            )
            MoreSection.PLAYBACK -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.playback.mode",
                        icon = state.playMode.icon(),
                        label = "循环模式",
                        sublabel = state.playMode.label,
                        onClick = { onIntent(PlayerIntent.CyclePlayMode) },
                    ),
                    MoreRowSpec.Custom(id = "more.playback.status.custom") {
                        PlaybackFeatureStatus(
                            speed = state.speed,
                            pitchSemitones = state.pitchSemitones,
                            sleepAfterCurrent = state.sleepAfterCurrent,
                            sleepRemainingMs = state.sleepRemainingMs,
                            abLoopA = state.abLoopA,
                            abLoopB = state.abLoopB,
                        )
                    },
                    MoreRowSpec.Custom(id = "more.playback.tools.custom") {
                        PlaybackToolsSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.playback.podcast.custom") {
                        PodcastSection(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                        )
                    },
                    MoreRowSpec.Custom(id = "more.playback.reverse.custom") {
                        ReverseSection(
                            state = state,
                            positionFlow = positionFlow,
                            onIntent = onIntent,
                        )
                    },
                ),
            )
            MoreSection.AUDIO -> MoreRows(
                listOf(
                    MoreRowSpec.Menu(
                        id = "more.audio.quality",
                        icon = Icons.Filled.HighQuality,
                        label = "音质",
                        sublabel = "当前 ${state.quality.label}" +
                            (state.actualQuality?.let { " · 实际 ${it.label}" } ?: ""),
                        chevron = true,
                        onClick = onQuality,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.audio.eq",
                        icon = Icons.Filled.GraphicEq,
                        label = "31 段 EQ 编辑器",
                        sublabel = "未启用",
                        altSublabel = "已启用",
                        useAlt = state.eqEnabled,
                        chevron = true,
                        onClick = onEqEditor,
                    ),
                    MoreRowSpec.Custom(id = "more.audio.loudness.custom") {
                        LoudnessSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.section.custom") {
                        AudioSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.restore.custom") {
                        RestoreSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.multiband.custom") {
                        MultibandSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.expander.custom") {
                        ExpanderSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.air.custom") {
                        AirSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.headphone.custom") {
                        HeadphoneSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.channel.custom") {
                        ChannelSection(state = state, onIntent = onIntent)
                    },
                    MoreRowSpec.Custom(id = "more.audio.noise.custom") {
                        NoiseMixSection()
                    },
                ),
            )
            MoreSection.SONG -> {
                val song = state.song
                MoreRows(
                    listOf(
                        MoreRowSpec.Menu(
                            id = "more.song.favorite",
                            icon = Icons.Filled.FavoriteBorder,
                            label = "收藏",
                            altIcon = Icons.Filled.Favorite,
                            altLabel = "取消收藏",
                            useAlt = state.isFavorite,
                            enabled = state.hasMedia,
                            onClick = {
                                onIntent(PlayerIntent.ToggleFavorite(state.song))
                            },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.download",
                            icon = Icons.Filled.Download,
                            label = "下载",
                            enabled = state.hasMedia,
                            onClick = {
                                onIntent(PlayerIntent.DownloadCurrent(state.song))
                                onDismiss()
                            },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.playlist",
                            icon = Icons.Filled.PlaylistAdd,
                            label = "加入歌单",
                            enabled = state.hasMedia,
                            chevron = true,
                            onClick = onAddToPlaylist,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.crosssource",
                            icon = Icons.Filled.SwapHoriz,
                            label = "换源",
                            sublabel = state.actualSource
                                ?.takeIf { it != song?.source }
                                ?.let { "当前实际来源 ${it.label} · 点选其他平台版本" }
                                ?: "其他平台同名同歌手版本",
                            enabled = state.hasMedia,
                            chevron = true,
                            visible = onCrossSource != null,
                            onClick = { onCrossSource?.invoke() },
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.poster",
                            icon = Icons.Filled.Image,
                            label = "歌词海报",
                            altSublabel = "暂无歌词，生成不了海报",
                            useAlt = state.lyric.lines.isEmpty(),
                            enabled = state.hasMedia && state.lyric.lines.isNotEmpty(),
                            onClick = onLyricPoster,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.video",
                            icon = Icons.Filled.Movie,
                            label = "歌词视频",
                            sublabel = "封面 + 歌词滚动的无声视频，可选片段",
                            altSublabel = "暂无歌词，生成不了视频",
                            useAlt = state.lyric.lines.isEmpty(),
                            enabled = state.hasMedia && state.lyric.lines.isNotEmpty(),
                            onClick = onLyricVideo,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.notes",
                            icon = Icons.Filled.NoteAlt,
                            label = "时间戳笔记",
                            sublabel = "在当前时间点记一句话，点按跳播",
                            enabled = state.song != null,
                            onClick = onSongNotes,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.story",
                            icon = Icons.Filled.AutoStories,
                            label = "歌曲故事卡",
                            sublabel = "封面 / 歌词句 / 你的收听数据生成分享图",
                            enabled = state.song != null,
                            onClick = onSongStory,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.share",
                            icon = Icons.Filled.Share,
                            label = "分享",
                            enabled = state.hasMedia,
                            onClick = onShare,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.artist",
                            icon = Icons.Filled.Person,
                            label = "查看歌手",
                            sublabel = song?.artist,
                            enabled = song != null &&
                                (!song.artistId.isNullOrBlank() || song.artist.isNotBlank()),
                            onClick = onOpenArtist,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.album",
                            icon = Icons.Filled.Album,
                            label = "查看专辑",
                            sublabel = song?.album,
                            enabled = song != null &&
                                (!song.albumId.isNullOrBlank() || !song.album.isNullOrBlank()),
                            onClick = onOpenAlbum,
                        ),
                        // 当前和弦：本地短时色度实时估计，判不了如实未识别；
                        // 点按进歌曲信息看节拍/调性/和弦全貌
                        MoreRowSpec.Menu(
                            id = "more.song.chord",
                            icon = Icons.Filled.MusicNote,
                            label = "当前和弦",
                            sublabel = state.chordSummary
                                ?: "未识别（播放中实时估计）",
                            onClick = onInfo,
                        ),
                        MoreRowSpec.Menu(
                            id = "more.song.info",
                            icon = Icons.Filled.Info,
                            label = "歌曲信息",
                            onClick = onInfo,
                        ),
                    ),
                )
            }
            MoreSection.DISPLAY -> MoreRows(
                listOf(
                    MoreRowSpec.Custom(id = "more.display.cover.custom") {
                        Text(
                            text = "封面形态",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onBackgroundVariant,
                            modifier = Modifier.padding(start = 8.dp, top = 8.dp),
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CoverStyle.entries.forEach { style ->
                                CapsuleChip(
                                    selected = coverStyle == style,
                                    onClick = { onCoverStyleChange(style) },
                                    label = { Text(style.label) },
                                )
                            }
                        }
                    },
                    MoreRowSpec.Custom(id = "more.display.spectrum.custom") {
                        Text(
                            text = "频谱样式",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onBackgroundVariant,
                            modifier = Modifier.padding(start = 8.dp, top = 16.dp),
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SpectrumStyle.entries.forEach { style ->
                                CapsuleChip(
                                    selected = spectrumStyle == style,
                                    onClick = { onSpectrumStyleChange(style) },
                                    label = { Text(style.label) },
                                )
                            }
                        }
                    },
                    MoreRowSpec.Switch(
                        id = "more.display.spectrum.switch",
                        label = "频谱显示",
                        checked = showSpectrum,
                        onCheckedChange = onShowSpectrumChange,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.display.fluid",
                        icon = Icons.Filled.GraphicEq,
                        label = "全屏流体可视化",
                        sublabel = "频谱驱动粒子流场 · 点播放页频谱也可进 · 点按退出",
                        onClick = onFluidVisualizer,
                    ),
                    MoreRowSpec.Switch(
                        id = "more.display.lyrics.switch",
                        label = "歌词模式",
                        sublabel = "点封面也可进歌词，点歌词区唤回控制",
                        checked = showLyrics,
                        onCheckedChange = onShowLyricsChange,
                    ),
                    MoreRowSpec.Switch(
                        id = "more.display.animation.switch",
                        label = "歌词动画",
                        sublabel = "逐字上色 / 焦点模糊",
                        checked = lyricAnimationEnabled,
                        onCheckedChange = onLyricAnimationChange,
                    ),
                    MoreRowSpec.Menu(
                        id = "more.display.lyricsettings",
                        icon = Icons.Filled.Lyrics,
                        label = "歌词显示设置",
                        sublabel = "内容与交互 / 字号排版 / 当前行位置 / " +
                            "歌词动效 / 顺序启用 / 时间偏移",
                        chevron = true,
                        onClick = onOpenLyricSettings,
                    ),
                    MoreRowSpec.Custom(id = "more.display.offset.custom") {
                        LyricOffsetSection()
                    },
                ),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 系统音量弹窗：AudioManager STREAM_MUSIC，真功能 */
@Composable
private fun VolumeDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    val maxVolume = remember(audioManager) {
        audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            .coerceAtLeast(1)
    }
    var volume by remember(audioManager) {
        mutableStateOf(
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat(),
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("音量") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = listOf(
                            Icons.Filled.VolumeUp, Icons.Filled.VolumeOff,
                        )[(volume <= 0f).compareTo(false)],
                        contentDescription = null,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "${(volume / maxVolume * 100).roundToInt()}%",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                CapsuleSlider(
                    value = volume,
                    onValueChange = { value ->
                        volume = value
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            value.roundToInt().coerceIn(0, maxVolume),
                            0,
                        )
                    },
                    valueRange = 0f..maxVolume.toFloat(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

/** 歌曲信息：元信息 */
@Composable
private fun SongInfoDialog(state: PlayerUiState, onDismiss: () -> Unit) {
    val song = state.song
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("歌曲信息") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                song?.let { currentSong ->
                    InfoRow("歌名", currentSong.title)
                    InfoRow("歌手", currentSong.artist.ifBlank { "未知歌手" })
                    InfoRow("专辑", currentSong.album?.takeIf { it.isNotBlank() } ?: "—")
                    InfoRow(
                        "平台",
                        currentSong.source.label + (
                            state.actualSource
                                ?.takeIf { it != song.source }
                                ?.let { " · 实际播放来源 ${it.label}（已换源）" }
                                ?: ""
                            ),
                    )
                    InfoRow(
                        "音质",
                        "请求 ${state.quality.label}" +
                            (state.actualQuality?.let { " · 实际 ${it.label}" } ?: ""),
                    )
                    InfoRow(
                        "响度",
                        state.loudnessMeasuredLufs?.let {
                            String.format(java.util.Locale.US, "%.1f LUFS", it) +
                                (state.truePeakDbtp?.let { tp ->
                                    String.format(
                                        java.util.Locale.US, " · 真峰值 %.1f dBTP", tp,
                                    )
                                } ?: "")
                        } ?: "未测出（播放几秒后更新）",
                    )
                    InfoRow(
                        "音质真伪",
                        state.losslessSummary ?: "未开始分析",
                    )
                    InfoRow(
                        "节拍",
                        state.tempoSummary ?: "未开始分析",
                    )
                    InfoRow(
                        "调性",
                        state.keySummary ?: "未开始分析",
                    )
                    InfoRow(
                        "当前和弦",
                        state.chordSummary
                            ?: "未识别（静音/前奏/和声不明显时如实未知）",
                    )
                    InfoRow(
                        "时长",
                        formatDuration(
                            state.durationMs.takeIf { it > 0L }
                                ?: currentSong.durationMs,
                        ),
                    )
                } ?: Text("未在播放")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 分享：纯文本「歌名 - 歌手（平台）」走系统分享面板 */
private fun shareSong(context: Context, song: Song) {
    val text = "${song.title} - ${song.artist}（${song.source.label}）"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
        putExtra(Intent.EXTRA_SUBJECT, song.title)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享歌曲"))
    }
}
