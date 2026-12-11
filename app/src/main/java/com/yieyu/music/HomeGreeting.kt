package com.yieyu.music

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path as AndroidPath
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.repository.HomeGreetingSettings
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.GreetingHabits
import com.yieyu.core.domain.util.GreetingPrefs
import com.yieyu.core.domain.util.GreetingRecommendation
import com.yieyu.core.domain.util.GreetingRecommendationPicker
import com.yieyu.core.domain.util.HomeGreeting
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.LocalAppLanguage
import com.yieyu.core.ui.LocalAppTypeface
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * 首页/发现页问候区。性能约定：文案只在「时段/饭点边界、设置、语言、
 * 习惯数据从无到有」时算一次并缓存（remember），不每帧重组、不轮询——
 * 边界唤醒靠单个 delay 睡到下一个切换时刻。习惯派生走本地统计快照，
 * distinctUntilChanged 后才进界面，播放中的 30 秒结算不会抖问候区。
 */
@HiltViewModel
class HomeGreetingViewModel @Inject constructor(
    private val greetingSettings: HomeGreetingSettings,
    private val player: MusicPlayer,
    stats: ListeningStatsRepository,
    library: LibraryRepository,
) : ViewModel() {

    val prefs: StateFlow<GreetingPrefs> = greetingSettings.prefs

    val habits: StateFlow<GreetingHabits> =
        combine(stats.snapshot, library.snapshot) { statsSnapshot, librarySnapshot ->
            val now = System.currentTimeMillis()
            GreetingHabits.derive(
                stats = statsSnapshot,
                recentDayStarts = recentDayStarts(),
                lastPlayedAtMs = librarySnapshot.recents.firstOrNull()?.playedAt ?: 0L,
                nowMs = now,
            )
        }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GreetingHabits())

    private val _recommendation = MutableStateFlow<GreetingRecommendation?>(null)

    /**
     * 问候推荐歌：本地数据异步（Default 线程）算，算完冻结——同一天同一时段
     * 不因播放结算/统计变化而跳变，只在跨时段、点「换一首」、开关切换时重算；
     * 首次数据还没到位（null）时数据来了会补上。无本地数据恒为 null，不编造。
     */
    val recommendation: StateFlow<GreetingRecommendation?> = _recommendation.asStateFlow()

    private var shuffleOffset = 0
    private var boundaryTick = 0
    private var frozenKey: String? = null
    private var recommendJob: Job? = null

    init {
        viewModelScope.launch {
            combine(stats.snapshot, library.snapshot, prefs) { s, l, p -> Triple(s, l, p) }
                .collect { (statsSnapshot, librarySnapshot, greetingPrefs) ->
                    recomputeRecommendation(statsSnapshot, librarySnapshot, greetingPrefs.enabled)
                }
        }
    }

    /** 时段/饭点边界到了（界面单个 delay 唤醒时调用）：允许推荐随新时段换一首 */
    fun onBoundary() {
        boundaryTick++
        // 触发一次重算：借 prefs 流的当前值走同一条路（冻结键已变，不会误冻结）
        viewModelScope.launch {
            recomputeRecommendation(
                statsSnapshot = null,
                librarySnapshot = null,
                enabled = prefs.value.enabled,
            )
        }
    }

    fun shuffleRecommendation() {
        shuffleOffset++
        viewModelScope.launch {
            recomputeRecommendation(null, null, prefs.value.enabled)
        }
    }

    fun playRecommendation() {
        val rec = _recommendation.value ?: return
        player.play(rec.song, rec.queue)
    }

    // 最近一次的本地快照（边界/换一首时不用等流再发一遍）
    private var lastStats: ListeningStatsSnapshot? = null
    private var lastLibrary: LibrarySnapshot? = null

    private fun recomputeRecommendation(
        statsSnapshot: ListeningStatsSnapshot?,
        librarySnapshot: LibrarySnapshot?,
        enabled: Boolean,
    ) {
        if (statsSnapshot != null) lastStats = statsSnapshot
        if (librarySnapshot != null) lastLibrary = librarySnapshot
        val statsNow = lastStats ?: return
        val libraryNow = lastLibrary ?: return
        if (!enabled) {
            frozenKey = null
            _recommendation.value = null
            return
        }
        val now = Calendar.getInstance()
        val period = HomeGreeting.periodForHour(now.get(Calendar.HOUR_OF_DAY))
        val epochDay = epochDayOf(now)
        // 冻结键：日期+时段+换一首次数+边界计数。键不变且已有推荐就不重算，
        // 播放导致的统计变化不会让推荐行在用户眼前跳走
        val key = "$epochDay|${period.ordinal}|$shuffleOffset|$boundaryTick"
        if (key == frozenKey && _recommendation.value != null) return
        frozenKey = key
        val offset = shuffleOffset
        recommendJob?.cancel()
        recommendJob = viewModelScope.launch {
            val rec = withContext(Dispatchers.Default) {
                val nowMs = System.currentTimeMillis()
                val habitsNow = GreetingHabits.derive(
                    stats = statsNow,
                    recentDayStarts = recentDayStarts(),
                    lastPlayedAtMs = libraryNow.recents.firstOrNull()?.playedAt ?: 0L,
                    nowMs = nowMs,
                )
                GreetingRecommendationPicker.pick(
                    stats = statsNow,
                    library = libraryNow,
                    habits = habitsNow,
                    period = period,
                    epochDay = epochDay,
                    shuffleOffset = offset,
                    nowMs = nowMs,
                )
            }
            // 计算期间又点了换一首/跨了时段：旧结果不覆盖新冻结键
            if (frozenKey == key) _recommendation.value = rec
        }
    }

    private fun epochDayOf(now: Calendar): Long {
        val midnight = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return (midnight.timeInMillis +
            midnight.timeZone.getOffset(midnight.timeInMillis)) / 86_400_000L
    }

    fun setEnabled(enabled: Boolean) = greetingSettings.update { it.copy(enabled = enabled) }

    fun setNickname(nickname: String) =
        greetingSettings.update { it.copy(nickname = nickname) }

    fun setSignatureAnimation(enabled: Boolean) =
        greetingSettings.update { it.copy(signatureAnimation = enabled) }

    /** 本地时区最近 60 天的 00:00（今天在前）；Calendar 逐日退，夏令时也对 */
    private fun recentDayStarts(): List<Long> {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return List(60) {
            val start = calendar.timeInMillis
            calendar.add(Calendar.DAY_OF_YEAR, -1)
            start
        }
    }
}

/**
 * 问候区（固定高度：开/关、带不带昵称、副标题有无都不抖）。
 * 关掉时显示调用方给的简洁标题。[fallbackZh]/[fallbackEn] 按页面区分。
 */
@Composable
fun HomeGreetingHeader(
    fallbackZh: String,
    fallbackEn: String,
    viewModel: HomeGreetingViewModel = hiltViewModel(),
) {
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val habits by viewModel.habits.collectAsStateWithLifecycle()
    val recommendation by viewModel.recommendation.collectAsStateWithLifecycle()
    val english = LocalAppLanguage.current == AppLanguage.EN

    // 只在下一个时段/饭点边界醒一次；平时零定时器、零轮询
    var boundaryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(boundaryTick) {
        delay(millisUntilNextBoundary() + 1_000L)
        boundaryTick++
        viewModel.onBoundary()
    }

    // 习惯只以「有没有/情绪/常听歌」为缓存键：数据到位后算一次，
    // 播放结算让次数微变也不跳文案（情绪或常听歌真变了才换）
    val text = remember(
        boundaryTick, prefs, english,
        habits.isEmpty, habits.recentMood, habits.recentTopSongTitle,
    ) {
        val now = Calendar.getInstance()
        val midnight = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val epochDay = (midnight.timeInMillis +
            midnight.timeZone.getOffset(midnight.timeInMillis)) / 86_400_000L
        HomeGreeting.pick(
            enabled = prefs.enabled,
            hour = now.get(Calendar.HOUR_OF_DAY),
            minute = now.get(Calendar.MINUTE),
            // Calendar 周日=1…周六=7 → 周一=1…周日=7
            weekday = (now.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1,
            epochDay = epochDay,
            english = english,
            nickname = prefs.nickname,
            habits = habits,
            fallbackTitle = if (english) fallbackEn else fallbackZh,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 固定高度：签名行+标题+副标题+推荐行恒定，有没有推荐/开没开问候都不抖。
            // 「夜雨」签名是品牌标识不随问候开关消失，关掉问候只换简洁标题，版式不动
            .height(156.dp)
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        YieYuSignature(animationEnabled = prefs.signatureAnimation)
        Text(
            text = text.title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            // 副标题缺席时留一行同高空白，开关切换高度恒定
            text = text.subtitle ?: " ",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
        // 推荐行：本地真实数据选的一首，点行播放、点按钮换一首；
        // 无数据/关问候时留同高空白，高度恒定不跳
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val rec = recommendation
            if (rec != null && prefs.enabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { viewModel.playRecommendation() }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = tr("播放推荐歌曲", "Play recommended song"),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = GreetingRecommendationPicker.line(
                                recommendation = rec,
                                mood = habits.recentMood,
                                period = text.period,
                                english = english,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                    IconButton(
                        onClick = viewModel::shuffleRecommendation,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = tr("换一首推荐", "Another recommendation"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 「夜雨」明星签名式 Logo（问候文案上方，填掉顶部的空）。不要图形 Logo，
 * 也不要贴图：签名是**当前用户字体的字形轮廓矢量路径**
 * （[Paint.getTextPath] 从 [LocalAppTypeface] 提取，用户换楷体/行书等
 * 插件字体，轮廓随之变，签名还是那个签名），两字错落收紧、整字倾斜、
 * 中间一条连笔曲线相连、笔触下划线一划收尾，右下角一枚小印章，
 * 旁边小字 YIEYU MUSIC 作字标陪衬。
 *
 * 入场是手写笔迹动画：字形轮廓按轮廓顺序（上→下、左→右近似笔画序）
 * 用 [PathMeasure] 分段描边划过去，笔宽沿程粗细渐变（起笔细、行笔粗、
 * 收笔细，多段不同 strokeWidth 实现），连笔与下划线随后一划，
 * 印章最后盖下，落定为实心签名。约 1.5s、进程内只播一次
 * （[SignatureEntrance]），点签名可跳过，设置可关；
 * 省电模式/系统动画缩放为 0 时降级为淡入。
 * 动画进度只在 Canvas 绘制阶段与 graphicsLayer 里读，
 * 只重绘签名这一层，不驱动问候区/整页重组，不掉帧。
 * 颜色走令牌：墨色 onBackground 随深浅文字翻面，连笔/下划线/字标用
 * 强调色随自定义主题走；印章固定朱砂红（印泥本色，不随主题漂移）。
 * 应用图标不在此列：桌面图标是静态资源，跟不了字体，维持现有声波图标。
 */
@Composable
private fun YieYuSignature(animationEnabled: Boolean) {
    val tokens = LocalYieYuTokens.current
    val typeface = LocalAppTypeface.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    // 入场方式在首次组合时定死：设置里中途开关不重启/不打断正在播的动画，
    // 回到首页的新组合实例再按新设置与「本进程播过没有」决定
    val entrance = remember {
        when {
            !animationEnabled || SignatureEntrance.played -> SignatureEntranceMode.SETTLED
            isPowerSave(context) || animatorScale(context) == 0f ->
                SignatureEntranceMode.FADE
            else -> SignatureEntranceMode.STROKE
        }
    }
    val progress = remember {
        Animatable(if (entrance == SignatureEntranceMode.SETTLED) 1f else 0f)
    }
    LaunchedEffect(entrance) {
        if (entrance == SignatureEntranceMode.SETTLED) return@LaunchedEffect
        // 起播即记账：中途切页/被打断也不重播，签名永远只划一次
        SignatureEntrance.played = true
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = if (entrance == SignatureEntranceMode.STROKE) 1_500 else 350,
                // 手写感：起笔稍缓、中段流畅、收尾落定
                easing = CubicBezierEasing(0.35f, 0f, 0.25f, 1f),
            ),
        )
    }

    // 字形轮廓只在字体/字号变化时重建（换字体即换签名），平时零开销
    val textSizePx = with(density) { 30.dp.toPx() }
    val geometry = remember(typeface, textSizePx, density.density) {
        buildSignatureGeometry(typeface, textSizePx) { dp -> dp * density.density }
    }
    val inkArgb = remember(tokens) { tokens.onBackground.toArgb() }
    val accentArgb = remember(tokens) { tokens.accent.toArgb() }
    val shadowArgb = remember(tokens) {
        if (tokens.darkText) 0x59FFFFFF else 0x73000000
    }
    val paints = remember { SignaturePaints() }

    Row(
        modifier = Modifier.height(48.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Canvas(
            modifier = Modifier
                .width(SIGNATURE_WIDTH_DP.dp)
                .height(48.dp)
                .semantics { contentDescription = "夜雨签名" }
                // 点签名跳过入场动画（已落定时点击无副作用）
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    if (progress.value < 1f) {
                        scope.launch { progress.snapTo(1f) }
                    }
                },
        ) {
            // 进度只在绘制阶段读：动画帧只重绘这一层 Canvas
            drawSignature(
                geometry = geometry,
                paints = paints,
                progress = progress.value,
                fadeOnly = entrance == SignatureEntranceMode.FADE,
                inkArgb = inkArgb,
                accentArgb = accentArgb,
                shadowArgb = shadowArgb,
                dp = { value -> value * density.density },
            )
        }
        // 小印章：朱砂底白字「音」，微微歪着盖；入场最后盖下（缩放+淡入），
        // 进度在 graphicsLayer 里读，不触发重组
        Box(
            modifier = Modifier
                .padding(start = 2.dp, bottom = 6.dp)
                .size(15.dp)
                .graphicsLayer {
                    val stamp = ((progress.value - 0.86f) / 0.14f).coerceIn(0f, 1f)
                    alpha = stamp
                    val scale = 1.6f - 0.6f * stamp
                    scaleX = scale
                    scaleY = scale
                    rotationZ = 6f
                }
                .clip(RoundedCornerShape(3.dp))
                .background(Color(0xFFC0492F)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "音",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 9.sp,
                    lineHeight = 11.sp,
                ),
                color = Color.White,
                maxLines = 1,
            )
        }
        Box(Modifier.width(12.dp))
        Text(
            text = "YIEYU MUSIC",
            style = MaterialTheme.typography.labelMedium.copy(
                letterSpacing = 3.sp,
            ),
            fontWeight = FontWeight.SemiBold,
            color = tokens.accent,
            maxLines = 1,
            modifier = Modifier
                .padding(bottom = 8.dp)
                .graphicsLayer {
                    alpha = ((progress.value - 0.80f) / 0.20f).coerceIn(0f, 1f)
                },
        )
    }
}

private const val SIGNATURE_WIDTH_DP = 86f

/** 签名入场只播一次的进程级记账（切 Tab/返回首页/旋转屏幕都不重播） */
private object SignatureEntrance {
    var played: Boolean = false
}

private enum class SignatureEntranceMode { STROKE, FADE, SETTLED }

private fun isPowerSave(context: android.content.Context): Boolean =
    (context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager)
        ?.isPowerSaveMode == true

/** 系统动画缩放（开发者选项/无障碍关动画时为 0）：尊重它，降级淡入 */
private fun animatorScale(context: android.content.Context): Float =
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )

/** 一条字形轮廓：路径 + 长度 + 复用的 PathMeasure（描边动画分段取用） */
private class SignatureContour(val path: AndroidPath, val length: Float) {
    val measure: PathMeasure = PathMeasure(path, true)
}

/** 签名全部矢量几何：两字实心轮廓 + 分轮廓描边序 + 连笔 + 下划线 */
private class SignatureGeometry(
    val yeFill: AndroidPath,
    val yuFill: AndroidPath,
    val yeContours: List<SignatureContour>,
    val yuContours: List<SignatureContour>,
    val connector: AndroidPath,
    val connectorLength: Float,
    val underline: AndroidPath,
    val underlineLength: Float,
) {
    val connectorMeasure: PathMeasure = PathMeasure(connector, false)
    val underlineMeasure: PathMeasure = PathMeasure(underline, false)
    val yeTotalLength: Float = yeContours.sumOf { it.length.toDouble() }.toFloat()
    val yuTotalLength: Float = yuContours.sumOf { it.length.toDouble() }.toFloat()
}

/** 绘制复用的 Paint 与临时路径：动画帧零分配 */
private class SignaturePaints {
    val stroke: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val fill: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    val segment: AndroidPath = AndroidPath()
}

/**
 * 从当前字体提取「夜」「雨」字形轮廓路径并排成签名版式：
 * 「夜」上提、「雨」下沉向左收紧贴合（错落+连笔感），整字合成倾斜
 * （textSkewX，任何字体都带手写斜势）+ 各自微旋转；
 * 连笔曲线从「夜」右下扫到「雨」左中，下划线左起右挑收尾。
 * 坐标系即签名 Canvas（[SIGNATURE_WIDTH_DP] × 48dp），[dp] 做单位换算。
 */
private fun buildSignatureGeometry(
    typeface: Typeface,
    textSizePx: Float,
    dp: (Float) -> Float,
): SignatureGeometry {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        textSize = textSizePx
        textSkewX = -0.16f
    }
    val yeWidth = paint.measureText("夜")
    val yuWidth = paint.measureText("雨")
    val yeX = dp(5f)
    val yeBaseline = dp(35f)
    // 两字收紧重叠约两成字宽：「雨」略沉，像一笔带过去的连写
    val yuX = yeX + yeWidth * 0.80f
    val yuBaseline = yeBaseline + dp(3f)

    fun glyphPath(text: String, x: Float, baseline: Float, rotation: Float): AndroidPath {
        val path = AndroidPath()
        paint.getTextPath(text, 0, text.length, x, baseline, path)
        val width = paint.measureText(text)
        val matrix = Matrix().apply {
            setRotate(rotation, x + width / 2f, baseline - textSizePx * 0.35f)
        }
        path.transform(matrix)
        return path
    }

    val yeFill = glyphPath("夜", yeX, yeBaseline, -6f)
    val yuFill = glyphPath("雨", yuX, yuBaseline, -4f)

    // 连笔：从「夜」右下出锋，弧线扫进「雨」左中，把两字连成一笔
    val connector = AndroidPath().apply {
        moveTo(yeX + yeWidth * 0.70f, yeBaseline - dp(1f))
        cubicTo(
            yeX + yeWidth * 0.98f, yeBaseline + dp(4.5f),
            yuX - dp(3f), yuBaseline - dp(13f),
            yuX + dp(4f), yuBaseline - dp(9f),
        )
    }
    // 签名下划线：左起、尾端上挑的一划
    val underline = AndroidPath().apply {
        moveTo(dp(3f), dp(43f))
        quadraticTo(dp(40f), dp(38.5f), dp(81f), dp(35f))
    }
    // 个别书法字体字形偏宽：超出画布就整体等比收进来，版式不裁切
    val rightEdge = maxOf(
        RectF().also { yeFill.computeBounds(it, true) }.right,
        RectF().also { yuFill.computeBounds(it, true) }.right,
    )
    val maxRight = dp(SIGNATURE_WIDTH_DP - 2f)
    if (rightEdge > maxRight) {
        val fit = Matrix().apply {
            val scale = maxRight / rightEdge
            setScale(scale, scale, 0f, dp(24f))
        }
        yeFill.transform(fit)
        yuFill.transform(fit)
        connector.transform(fit)
        underline.transform(fit)
    }
    return SignatureGeometry(
        yeFill = yeFill,
        yuFill = yuFill,
        yeContours = extractContours(yeFill),
        yuContours = extractContours(yuFill),
        connector = connector,
        connectorLength = PathMeasure(connector, false).length,
        underline = underline,
        underlineLength = PathMeasure(underline, false).length,
    )
}

/**
 * 把字形轮廓拆成一条条闭合轮廓并按近似笔画序排序
 * （上→下为主、左→右为辅：点/横在先，撇捺在后），
 * 描边动画逐轮廓划过去，观感接近手写落笔顺序。
 */
private fun extractContours(glyph: AndroidPath): List<SignatureContour> {
    val measure = PathMeasure(glyph, true)
    val contours = mutableListOf<Pair<Float, SignatureContour>>()
    val bounds = RectF()
    do {
        val length = measure.length
        if (length > 0f) {
            val contour = AndroidPath()
            measure.getSegment(0f, length, contour, true)
            contour.computeBounds(bounds, true)
            // 排序键：越靠上越先，同高越靠左越先（左偏旁先于右部）
            val order = bounds.top + bounds.left * 0.35f
            contours += order to SignatureContour(contour, length)
        }
    } while (measure.nextContour())
    return contours.sortedBy { it.first }.map { it.second }
}

/**
 * 画签名一帧。[progress] 0..1 分段：夜 0–0.42 → 连笔 0.42–0.50 →
 * 雨 0.50–0.88 → 下划线 0.88–1；最后 10% 实心轮廓淡入落定，
 * 描边退场。[fadeOnly] 时整幅落定签名按进度淡入（省电降级）。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSignature(
    geometry: SignatureGeometry,
    paints: SignaturePaints,
    progress: Float,
    fadeOnly: Boolean,
    inkArgb: Int,
    accentArgb: Int,
    shadowArgb: Int,
    dp: (Float) -> Float,
) {
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        val p = progress.coerceIn(0f, 1f)

        fun phase(start: Float, end: Float): Float =
            ((p - start) / (end - start)).coerceIn(0f, 1f)

        if (fadeOnly || p >= 1f) {
            val alpha = if (fadeOnly) p else 1f
            drawSettledSignature(native, geometry, paints, alpha, inkArgb, accentArgb, shadowArgb, dp)
            return@drawIntoCanvas
        }

        // 字形描边：墨色，笔宽沿程粗细渐变
        paints.stroke.color = inkArgb
        paints.stroke.alpha = 255
        drawGlyphStroke(native, geometry.yeContours, geometry.yeTotalLength, phase(0f, 0.42f), paints, dp)
        drawGlyphStroke(native, geometry.yuContours, geometry.yuTotalLength, phase(0.50f, 0.88f), paints, dp)

        // 连笔与下划线：强调色一划，同样粗细渐变
        paints.stroke.color = accentArgb
        drawTaperedStroke(
            native, geometry.connectorMeasure, geometry.connectorLength,
            phase(0.42f, 0.50f), paints, maxWidth = dp(2.6f), minWidth = dp(0.8f),
        )
        drawTaperedStroke(
            native, geometry.underlineMeasure, geometry.underlineLength,
            phase(0.88f, 1f), paints, maxWidth = dp(3f), minWidth = dp(0.7f),
        )

        // 落定：实心轮廓在最后一段淡入，盖住描边成为完整签名
        val fillAlpha = phase(0.90f, 1f)
        if (fillAlpha > 0f) {
            paints.fill.color = inkArgb
            paints.fill.alpha = (fillAlpha * 255).toInt()
            paints.fill.clearShadowLayer()
            native.drawPath(geometry.yeFill, paints.fill)
            native.drawPath(geometry.yuFill, paints.fill)
        }
    }
}

/** 落定形态：实心字形轮廓（带轻阴影，任意背景图上立得住）+ 连笔 + 下划线全划 */
private fun drawSettledSignature(
    native: android.graphics.Canvas,
    geometry: SignatureGeometry,
    paints: SignaturePaints,
    alpha: Float,
    inkArgb: Int,
    accentArgb: Int,
    shadowArgb: Int,
    dp: (Float) -> Float,
) {
    val alphaInt = (alpha * 255).toInt().coerceIn(0, 255)
    paints.fill.color = inkArgb
    paints.fill.alpha = alphaInt
    paints.fill.setShadowLayer(dp(2f), 0f, dp(1f), shadowArgb)
    native.drawPath(geometry.yeFill, paints.fill)
    native.drawPath(geometry.yuFill, paints.fill)
    paints.fill.clearShadowLayer()

    paints.stroke.color = accentArgb
    paints.stroke.alpha = alphaInt
    drawTaperedStroke(
        native, geometry.connectorMeasure, geometry.connectorLength,
        1f, paints, maxWidth = dp(2.6f), minWidth = dp(0.8f),
    )
    drawTaperedStroke(
        native, geometry.underlineMeasure, geometry.underlineLength,
        1f, paints, maxWidth = dp(3f), minWidth = dp(0.7f),
    )
    paints.stroke.alpha = 255
    paints.fill.alpha = 255
}

/**
 * 一个字的描边进度：按轮廓顺序逐条划，划完的轮廓整条描出，
 * 正在划的轮廓走粗细渐变分段，未到的不画。
 */
private fun drawGlyphStroke(
    native: android.graphics.Canvas,
    contours: List<SignatureContour>,
    totalLength: Float,
    fraction: Float,
    paints: SignaturePaints,
    dp: (Float) -> Float,
) {
    if (fraction <= 0f || totalLength <= 0f) return
    var target = totalLength * fraction
    for (contour in contours) {
        if (target <= 0f) break
        if (target >= contour.length) {
            // 已划完：整条轮廓一笔描出，中等笔宽
            paints.segment.reset()
            contour.measure.getSegment(0f, contour.length, paints.segment, true)
            paints.stroke.strokeWidth = dp(2.1f)
            native.drawPath(paints.segment, paints.stroke)
            target -= contour.length
        } else {
            drawTaperedStroke(
                native, contour.measure, contour.length,
                target / contour.length, paints,
                maxWidth = dp(3.2f), minWidth = dp(1.1f),
            )
            target = 0f
        }
    }
}

/**
 * 沿路径划到 [fraction] 处，笔宽沿程粗细渐变：
 * 分成小段逐段描，段宽按正弦笔压曲线（起笔细 → 行笔粗 → 收笔细），
 * 模拟毛笔/钢笔落笔的提按。段数固定，动画帧开销恒定。
 */
private fun drawTaperedStroke(
    native: android.graphics.Canvas,
    measure: PathMeasure,
    length: Float,
    fraction: Float,
    paints: SignaturePaints,
    maxWidth: Float,
    minWidth: Float,
) {
    if (fraction <= 0f || length <= 0f) return
    val drawn = length * fraction.coerceIn(0f, 1f)
    val segments = 20
    for (i in 0 until segments) {
        val start = drawn * i / segments
        val end = drawn * (i + 1) / segments
        if (end <= start) continue
        val t = ((start + end) / 2f / length).coerceIn(0f, 1f)
        val pressure = sin(PI.toFloat() * t).pow(0.7f)
        paints.stroke.strokeWidth = minWidth + (maxWidth - minWidth) * pressure
        paints.segment.reset()
        measure.getSegment(start, end, paints.segment, true)
        native.drawPath(paints.segment, paints.stroke)
    }
}

private fun millisUntilNextBoundary(): Long {
    val now = Calendar.getInstance()
    val nowMs = now.timeInMillis
    for ((hour, minute) in HomeGreeting.BOUNDARY_TIMES) {
        val candidate = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (candidate.timeInMillis > nowMs) return candidate.timeInMillis - nowMs
    }
    val tomorrow = (now.clone() as Calendar).apply {
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    return tomorrow.timeInMillis - nowMs
}

/** 设置 · 界面与交互里的问候开关 + 昵称（昵称失焦/回车才落盘，输入法组字不被清洗打断） */
@Composable
fun HomeGreetingSettingsSection(
    viewModel: HomeGreetingViewModel = hiltViewModel(),
) {
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val focusManager = LocalFocusManager.current

    SettingsToggleRow(
        title = tr("首页问候语", "Home greeting"),
        hint = tr(
            "按时段、星期、饭点和你最近常听的歌换一句问候，并从你的收藏/歌单里推荐一首可点播的歌（只用本地统计，不联网）；关掉只显示简洁标题，「夜雨」签名保留",
            "A greeting that follows the time of day, weekday, mealtimes and " +
                "what you've been playing lately, plus a tappable song picked " +
                "from your own library (local stats only, no network). " +
                "Off shows a plain title; the signature stays.",
        ),
        checked = prefs.enabled,
        onChange = viewModel::setEnabled,
    )

    SettingsToggleRow(
        title = tr("签名入场动画", "Signature entrance animation"),
        hint = tr(
            "打开 App 时「夜雨」签名以手写笔迹一划而过（只播一次，点签名可跳过）；" +
                "省电模式下自动降级为淡入。关掉直接显示签名",
            "The signature draws itself once when the app opens (tap it to skip); " +
                "power-save mode fades it in instead. Off shows it directly.",
        ),
        checked = prefs.signatureAnimation,
        onChange = viewModel::setSignatureAnimation,
    )

    var draft by rememberSaveable { mutableStateOf(prefs.nickname) }
    // 备份导入等外部改动：不在编辑时同步进来
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(prefs.nickname, editing) {
        if (!editing) draft = prefs.nickname
    }
    val commit = {
        val cleaned = HomeGreeting.sanitizeNickname(draft)
        draft = cleaned
        viewModel.setNickname(cleaned)
    }

    OutlinedTextField(
        value = draft,
        onValueChange = { if (it.length <= HomeGreeting.MAX_NICKNAME_LENGTH * 2) draft = it },
        singleLine = true,
        enabled = prefs.enabled,
        label = { Text(tr("你的昵称（可留空）", "Your nickname (optional)")) },
        placeholder = {
            Text(tr("如：夜雨，问候会带上它", "e.g. Alex — greetings will use it"))
        },
        supportingText = {
            Text(
                tr(
                    "最多 ${HomeGreeting.MAX_NICKNAME_LENGTH} 个字，留空不显示；只存本机，随备份导出",
                    "Up to ${HomeGreeting.MAX_NICKNAME_LENGTH} characters; " +
                        "empty hides it. Stored on-device, included in backups.",
                ),
            )
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(
            onDone = {
                commit()
                focusManager.clearFocus()
            },
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = tokens.glassTint.copy(alpha = 0.28f),
            unfocusedContainerColor = tokens.glassTint.copy(alpha = 0.18f),
            focusedBorderColor = tokens.accent,
            unfocusedBorderColor = tokens.glassBorder,
            cursorColor = tokens.accent,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                if (state.isFocused) {
                    editing = true
                } else if (editing) {
                    editing = false
                    commit()
                }
            },
    )
}
