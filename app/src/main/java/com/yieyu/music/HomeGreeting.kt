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
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.yieyu.core.ui.rememberHeroHeaderHeight
import com.yieyu.core.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.BreakIterator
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
import kotlin.math.ceil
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
            // 头高走 0.618 软锚点随屏高伸缩（850dp 屏约 172dp），
            // 同一屏高恒定：有没有推荐/开没开问候都不抖。签名跟随昵称
            // （空回退「夜雨」）、不随问候开关消失，版式不动
            .height(rememberHeroHeaderHeight())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        YieYuSignature(nickname = prefs.nickname, animationEnabled = prefs.signatureAnimation)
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
                .height(48.dp),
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
                        modifier = Modifier.size(48.dp),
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
 * 明星签名式 Logo（问候文案上方，填掉顶部的空）。不要图形 Logo，
 * 也不要贴图：签名文字跟随用户昵称（[nickname] 清洗后为空时回退
 * 「夜雨」），字形是**当前用户字体的轮廓矢量路径**
 * （[Paint.getTextPath] 从 [LocalAppTypeface] 提取，用户换楷体/行书等
 * 插件字体，轮廓随之变），字与字错落收紧、整字倾斜、首两字间一条
 * 连笔曲线相连、笔触下划线一划收尾，右下角一枚小印章，
 * 旁边小字 YIEYU MUSIC 作字标陪衬。昵称再长也只在可用宽度内等比
 * 缩放（见 [buildSignatureGeometry]），不溢出、不挤掉印章与字标。
 *
 * 入场是手写笔迹动画，**单时钟连续驱动**：一个线性 [Animatable]
 * 是唯一时间源，笔尖位置、实心落定、印章、字标都只是它的纯函数
 * 映射（进度只在 Canvas 绘制阶段与 graphicsLayer 里读，只失效绘制层，
 * 不重组问候区子树）。笔尖按**弧长**推进：全部轮廓/连笔/下划线拼成
 * 一条笔顺序列，时间份额与各自弧长成正比，再叠一层导数处处连续的
 * 提按速度曲线（起收稍缓、中段流畅）——段与段之间笔速不跳变；
 * 描边按构建期切好的固定弧长小段逐段揭示，已揭示的小段每帧画法
 * 恒定，轮廓划完不换笔宽、不重切分，没有逐段跳变。轮廓顺序按
 * 「离笔尖最近」链式衔接并从最近点起笔，笔尖不长距离瞬移。
 * 约 2.8s（其中笔程约 2.5s，能看清一笔一划；长昵称略延，上限 3.6s）、进程内只播一次
 * （[SignatureEntrance]），完整播放不设跳过（产品级入场仪式）；
 * 动画不拦截触摸，期间滑动/点歌照常。设置可关，
 * 省电模式/系统动画缩放为 0 时降级为淡入——那是用户主动设置，不是跳过。
 * 颜色走令牌：墨色 onBackground 随深浅文字翻面，连笔/下划线/字标用
 * 强调色随自定义主题走；印章固定朱砂红（印泥本色，不随主题漂移）。
 * 应用图标/启动屏是静态资源，跟不了字体：用同一母题（声波+下划线+朱砂印）
 * 的固定矢量图与签名协调，不冒充跟随字体。
 */
@Composable
private fun YieYuSignature(nickname: String, animationEnabled: Boolean) {
    val tokens = LocalYieYuTokens.current
    val typeface = LocalAppTypeface.current
    val context = LocalContext.current
    val density = LocalDensity.current

    // 签名文字 = 昵称（与问候文案同一清洗口径）；空昵称回退品牌名「夜雨」
    val signatureText = remember(nickname) {
        HomeGreeting.sanitizeNickname(nickname).ifEmpty { DEFAULT_SIGNATURE_TEXT }
    }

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
    // 唯一时钟：线性推进，各图层的时间映射在绘制阶段做（见 drawSignature），
    // 不叠全局缓动——缓动与分段份额相乘正是旧版笔速忽快忽慢的来源
    val progress = remember {
        Animatable(if (entrance == SignatureEntranceMode.SETTLED) 1f else 0f)
    }
    LaunchedEffect(entrance) {
        if (entrance == SignatureEntranceMode.SETTLED) return@LaunchedEffect
        // 起播即记账：中途切页/被打断也不重播，签名永远只划一次
        SignatureEntrance.played = true
        val units = signatureText.codePointCount(0, signatureText.length)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = when (entrance) {
                    SignatureEntranceMode.FADE -> SIGNATURE_FADE_MS
                    // 字越多笔程越长：每多一字多给一点时间，上限封顶不拖沓
                    else -> (SIGNATURE_STROKE_BASE_MS +
                        (units - 1).coerceAtLeast(0) * SIGNATURE_STROKE_PER_UNIT_MS)
                        .coerceAtMost(SIGNATURE_STROKE_MAX_MS)
                },
                easing = LinearEasing,
            ),
        )
    }

    val inkArgb = remember(tokens) { tokens.onBackground.toArgb() }
    val accentArgb = remember(tokens) { tokens.accent.toArgb() }
    val shadowArgb = remember(tokens) {
        if (tokens.darkText) 0x59FFFFFF else 0x73000000
    }
    val paints = remember { SignaturePaints() }

    Row(
        modifier = Modifier.height(SIGNATURE_HEIGHT_DP.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        // weight(fill=false)：先量印章+字标，签名只拿剩下的宽度，
        // 昵称长就等比缩小字形，版式永不溢出；短昵称按自然宽左对齐
        BoxWithConstraints(modifier = Modifier.weight(1f, fill = false)) {
            // 可用宽量化到 2dp：窗口微调不反复重建路径缓存
            val availableDp = (maxWidth.value / 2f).toInt() * 2f
            val maxSignatureDp = availableDp
                .coerceIn(SIGNATURE_MIN_WIDTH_DP, SIGNATURE_MAX_WIDTH_DP)
            // 路径缓存键 = 签名文字（昵称）+ 字体 + 密度 + 可用宽：
            // 任一变化才重建字形轮廓，平时零开销；动画帧不进这里
            val geometry = remember(
                signatureText, typeface, density.density, maxSignatureDp,
            ) {
                buildSignatureGeometry(
                    text = signatureText,
                    typeface = typeface,
                    density = density.density,
                    maxWidthDp = maxSignatureDp,
                )
            }
            Canvas(
                modifier = Modifier
                    .width(geometry.widthDp.dp)
                    .height(SIGNATURE_HEIGHT_DP.dp)
                    .semantics { contentDescription = "${signatureText}签名" },
                // 不挂 clickable：签名入场完整播放不跳过，也不拦截触摸，
                // 动画期间页面滑动/点歌不受影响
            ) {
                // 进度只在绘制阶段读：动画帧只重绘这一层 Canvas
                drawSignature(
                    geometry = geometry,
                    paints = paints,
                    progress = progress.value,
                    mode = entrance,
                    inkArgb = inkArgb,
                    accentArgb = accentArgb,
                    shadowArgb = shadowArgb,
                    density = density.density,
                )
            }
        }
        // 小印章：朱砂底白字「音」，微微歪着盖；笔落定后最后盖下
        // （缩放+淡入），进度在 graphicsLayer 里读，不触发重组
        Box(
            modifier = Modifier
                .padding(start = 2.dp, bottom = 6.dp)
                .size(15.dp)
                .graphicsLayer {
                    val stamp = signatureStampPhase(progress.value, entrance)
                    alpha = stamp
                    val scale = if (entrance == SignatureEntranceMode.STROKE) {
                        1.35f - 0.35f * stamp
                    } else {
                        1f
                    }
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
                    alpha = signatureWordmarkPhase(progress.value, entrance)
                },
        )
    }
}

private const val DEFAULT_SIGNATURE_TEXT = "夜雨"
private const val SIGNATURE_HEIGHT_DP = 48f
private const val SIGNATURE_MIN_WIDTH_DP = 56f
private const val SIGNATURE_MAX_WIDTH_DP = 210f

// 入场时长：像开机仪式一样给足过程——默认两字总长约 2.82s、
// 笔程约 2.48s（见下方笔尖份额），能看清连贯笔画；长昵称按字
// 延时、上限 3.6s。只放慢笔程：落定/印章收尾只占尾段约 0.34s，
// 不跟着等比拖长。省电降级的淡入保持短促，不冒充仪式。
private const val SIGNATURE_STROKE_BASE_MS = 2_700
private const val SIGNATURE_STROKE_PER_UNIT_MS = 120
private const val SIGNATURE_STROKE_MAX_MS = 3_600
private const val SIGNATURE_FADE_MS = 350

// 单时钟时间映射（progress 0..1）：笔尖 0–0.88 按弧长划完，
// 0.88–0.96 描边与实心交叉淡化落定，字标/印章随后收尾到 1。
// 各段首尾相接、映射函数导数连续，图层之间不抢戏、不跳变。
private const val SIGNATURE_PEN_END = 0.88f
private const val SIGNATURE_FILL_END = 0.96f
private const val SIGNATURE_WORDMARK_START = 0.92f
private const val SIGNATURE_STAMP_START = 0.93f

/** 提按幅度：笔速在均值 ±35% 间平滑起伏（见 [signaturePenArcFraction]） */
private const val SIGNATURE_PEN_EASE = 0.35f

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

private fun signatureSmoothstep(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * 笔尖弧长份额：u 为笔程时间份额，份额 = u − k·sin(2πu)/2π，
 * 导数（笔速）= 1 − k·cos(2πu) 处处连续、起收为 1−k、中段 1+k，
 * 像落笔提按；且份额与弧长严格对应，跨轮廓/连笔/下划线不跳速。
 */
private fun signaturePenArcFraction(progress: Float): Float {
    val u = (progress / SIGNATURE_PEN_END).coerceIn(0f, 1f)
    val twoPi = 2f * PI.toFloat()
    return u - SIGNATURE_PEN_EASE * sin(twoPi * u) / twoPi
}

private fun signatureStampPhase(progress: Float, mode: SignatureEntranceMode): Float =
    when (mode) {
        SignatureEntranceMode.STROKE -> signatureSmoothstep(
            (progress - SIGNATURE_STAMP_START) / (1f - SIGNATURE_STAMP_START),
        )
        // 淡入降级/已落定：印章随整幅一起，不在最后几十毫秒突然盖下
        else -> progress.coerceIn(0f, 1f)
    }

private fun signatureWordmarkPhase(progress: Float, mode: SignatureEntranceMode): Float =
    when (mode) {
        SignatureEntranceMode.STROKE -> signatureSmoothstep(
            (progress - SIGNATURE_WORDMARK_START) / (1f - SIGNATURE_WORDMARK_START),
        )
        else -> progress.coerceIn(0f, 1f)
    }

/** 无轮廓字形（彩色 emoji 等 getTextPath 给不出路径）：落定时按文字画，入场按笔程淡入 */
private class SignatureTextGlyph(
    val text: String,
    var x: Float,
    var baseline: Float,
    var textSizePx: Float,
    val typeface: Typeface,
)

/**
 * 固定弧长小段：路径与笔宽在构建期定死，动画只决定「揭示到哪」。
 * [points]/[pointArcs] 是段内采样点（弧长相对段首），供笔尖段内插值。
 */
private class SignatureChunk(
    val path: AndroidPath,
    val widthPx: Float,
    val start: Float,
    val end: Float,
    val points: FloatArray,
    val pointArcs: FloatArray,
)

/** 笔顺序列中的一笔：一条字形轮廓、连笔、下划线，或一个无轮廓字形 */
private class SignaturePenStroke(
    val chunks: List<SignatureChunk>,
    val length: Float,
    val accent: Boolean,
    val textGlyph: SignatureTextGlyph?,
    val startArc: Float,
)

/** 签名全部矢量几何：实心轮廓 + 按笔顺排好的描边序列 + 版式宽度 */
private class SignatureGeometry(
    val widthDp: Float,
    val fills: List<AndroidPath>,
    val strokes: List<SignaturePenStroke>,
    val totalLength: Float,
)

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
    val text: Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSkewX = -0.16f
    }
    val segment: AndroidPath = AndroidPath()
}

/** 切段前的原始一笔：采样点列（x,y 交错）+ 弧长 + 笔宽档位 */
private class SignatureRawStroke(
    val points: FloatArray,
    val length: Float,
    val closed: Boolean,
    val accent: Boolean,
    val minWidthDp: Float,
    val maxWidthDp: Float,
    val textGlyph: SignatureTextGlyph? = null,
)

/** 按字素簇切分（emoji/组合字不劈开），逐字排版与取轮廓 */
private fun signatureUnits(text: String): List<String> {
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val units = mutableListOf<String>()
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        units += text.substring(start, end)
        start = end
        end = iterator.next()
    }
    return units.ifEmpty { listOf(text) }
}

/**
 * 从当前字体提取 [text] 每个字的轮廓路径并排成签名版式：
 * 字间收紧（全角字步进 0.82 字宽、半角 0.96，像一笔带过去的连写）、
 * 基线上下错落、整字合成倾斜（textSkewX，任何字体都带手写斜势）
 * + 逐字微旋转；首两字间连笔曲线相连，下划线贯穿全宽左起右挑收尾。
 * 自然宽超过 [maxWidthDp] 时整体等比缩放（字号/步进/笔宽一起缩，
 * 基线锚定画布底部），长昵称不溢出。坐标系即签名 Canvas
 * （widthDp × [SIGNATURE_HEIGHT_DP]dp）。
 *
 * 笔顺在此定死：逐字推进，字内轮廓按「离当前笔尖最近」链式排序、
 * 从离笔尖最近的采样点起笔绕轮廓一圈，连笔插在首字与次字之间，
 * 下划线最后——笔尖全程走最短衔接，不瞬移、不回跳。
 */
private fun buildSignatureGeometry(
    text: String,
    typeface: Typeface,
    density: Float,
    maxWidthDp: Float,
): SignatureGeometry {
    fun dp(value: Float): Float = value * density

    val units = signatureUnits(text)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        textSize = dp(30f)
        textSkewX = -0.16f
    }
    val widths = units.map { paint.measureText(it) }
    // 步进：全角收紧重叠约两成，半角只微收（字母挨太近会糊成一团）
    fun advance(index: Int): Float =
        if (index == units.lastIndex) {
            widths[index]
        } else {
            widths[index] * if (widths[index] > dp(21f)) 0.82f else 0.96f
        }
    val naturalWidthDp = 9f + units.indices.sumOf { advance(it).toDouble() }
        .toFloat() / density
    val scale = minOf(1f, maxWidthDp / naturalWidthDp)
    val widthDp = naturalWidthDp * scale
    paint.textSize = dp(30f * scale)

    // 逐字落位：基线锚底（缩小时签名仍贴着印章/字标的基线），奇偶错落
    val rotations = floatArrayOf(-6f, -4f, -5f, -3f)
    val xs = FloatArray(units.size)
    val baselines = FloatArray(units.size)
    val scaledWidths = FloatArray(units.size)
    var cursor = dp(5f * scale)
    for (index in units.indices) {
        xs[index] = cursor
        baselines[index] = dp(
            SIGNATURE_HEIGHT_DP - 13f * scale + (index % 2) * 3f * scale,
        )
        scaledWidths[index] = widths[index] * scale
        cursor += advance(index) * scale
    }

    val fills = mutableListOf<AndroidPath>()
    val glyphContours = mutableListOf<List<Pair<FloatArray, Float>>?>()
    val textGlyphs = mutableListOf<SignatureTextGlyph?>()
    val bounds = RectF()
    var rightEdge = 0f
    for (index in units.indices) {
        val unit = units[index]
        if (unit.isBlank()) {
            glyphContours += null
            textGlyphs += null
            continue
        }
        val path = AndroidPath()
        paint.getTextPath(unit, 0, unit.length, xs[index], baselines[index], path)
        val rotate = Matrix().apply {
            setRotate(
                rotations[index % rotations.size],
                xs[index] + scaledWidths[index] / 2f,
                baselines[index] - paint.textSize * 0.35f,
            )
        }
        path.transform(rotate)
        path.computeBounds(bounds, true)
        if (bounds.width() <= 0f || bounds.height() <= 0f) {
            // 彩色 emoji 等无轮廓字形：留文字兜底，笔程按字宽计
            glyphContours += null
            textGlyphs += SignatureTextGlyph(
                text = unit,
                x = xs[index],
                baseline = baselines[index],
                textSizePx = paint.textSize,
                typeface = typeface,
            )
            rightEdge = maxOf(rightEdge, xs[index] + scaledWidths[index])
            continue
        }
        fills += path
        rightEdge = maxOf(rightEdge, bounds.right)
        glyphContours += extractSignatureContours(path, dp(1.3f))
        textGlyphs += null
    }

    // 个别书法字体字形偏宽：超出画布就整体等比收进来，版式不裁切
    val maxRight = dp(widthDp - 2f)
    var fit = 1f
    if (rightEdge > maxRight && rightEdge > 0f) {
        fit = maxRight / rightEdge
        val pivotY = dp(SIGNATURE_HEIGHT_DP - 8f)
        val fitMatrix = Matrix().apply { setScale(fit, fit, 0f, pivotY) }
        fills.forEach { it.transform(fitMatrix) }
        for (index in units.indices) {
            xs[index] *= fit
            scaledWidths[index] *= fit
            baselines[index] = pivotY + (baselines[index] - pivotY) * fit
            textGlyphs[index]?.let { glyph ->
                glyph.x *= fit
                glyph.baseline = pivotY + (glyph.baseline - pivotY) * fit
                glyph.textSizePx *= fit
            }
            glyphContours[index] = glyphContours[index]?.map { (points, length) ->
                val scaled = FloatArray(points.size)
                for (i in points.indices step 2) {
                    scaled[i] = points[i] * fit
                    scaled[i + 1] = pivotY + (points[i + 1] - pivotY) * fit
                }
                scaled to length * fit
            }
        }
    }

    // 连笔：从首字右下出锋，弧线扫进次字左中，把开头两字连成一笔
    val connector: SignatureRawStroke? =
        if (units.size >= 2 && units[0].isNotBlank() && units[1].isNotBlank()) {
            val path = AndroidPath().apply {
                moveTo(xs[0] + scaledWidths[0] * 0.70f, baselines[0] - dp(1f * scale))
                cubicTo(
                    xs[0] + scaledWidths[0] * 0.98f, baselines[0] + dp(4.5f * scale),
                    xs[1] - dp(3f * scale), baselines[1] - dp(13f * scale),
                    xs[1] + dp(4f * scale), baselines[1] - dp(9f * scale),
                )
            }
            sampleOpenStroke(path, dp(1.4f), accent = true, 0.8f, 2.6f)
        } else {
            null
        }
    // 签名下划线：左起、尾端上挑的一划，贯穿整个签名宽
    val underlinePath = AndroidPath().apply {
        moveTo(dp(3f * scale), dp(SIGNATURE_HEIGHT_DP - 5f * scale))
        // android.graphics.Path 的二次贝塞尔叫 quadTo（quadraticTo 是 Compose Path 的）
        quadTo(
            dp(widthDp / 2f), dp(SIGNATURE_HEIGHT_DP - 9.5f * scale),
            dp(widthDp - 5f * scale), dp(SIGNATURE_HEIGHT_DP - 13f * scale),
        )
    }
    val underline = sampleOpenStroke(underlinePath, dp(1.4f), accent = true, 0.7f, 3f)

    // 组笔顺：逐字、字内最近衔接；连笔在首字后、下划线收尾
    val rawStrokes = mutableListOf<SignatureRawStroke>()
    var penX = 0f
    var penY = dp(SIGNATURE_HEIGHT_DP - 43f * scale)
    for (index in units.indices) {
        if (index == 1 && connector != null) {
            rawStrokes += connector
            penX = connector.points[connector.points.size - 2]
            penY = connector.points[connector.points.size - 1]
        }
        val textGlyph = textGlyphs[index]
        if (textGlyph != null) {
            rawStrokes += SignatureRawStroke(
                points = FloatArray(0),
                length = maxOf(scaledWidths[index] * 1.6f, dp(10f)),
                closed = false,
                accent = false,
                minWidthDp = 0f,
                maxWidthDp = 0f,
                textGlyph = textGlyph,
            )
            penX = xs[index] + scaledWidths[index]
            penY = baselines[index]
            continue
        }
        val remaining = glyphContours[index]?.toMutableList() ?: continue
        while (remaining.isNotEmpty()) {
            // 选离笔尖最近的轮廓及其最近采样点起笔：衔接距离最短，
            // 不再按包围盒排序让笔尖在字内来回瞬移
            var bestContour = 0
            var bestPoint = 0
            var bestDistance = Float.MAX_VALUE
            for (c in remaining.indices) {
                val points = remaining[c].first
                for (i in points.indices step 2) {
                    val dx = points[i] - penX
                    val dy = points[i + 1] - penY
                    val distance = dx * dx + dy * dy
                    if (distance < bestDistance) {
                        bestDistance = distance
                        bestContour = c
                        bestPoint = i / 2
                    }
                }
            }
            val (points, length) = remaining.removeAt(bestContour)
            val rotated = rotateSignaturePoints(points, bestPoint)
            rawStrokes += SignatureRawStroke(
                points = rotated,
                length = length,
                closed = true,
                accent = false,
                minWidthDp = 1.0f,
                maxWidthDp = 3.1f,
            )
            // 闭合轮廓绕一圈回到起笔点，下一笔从这里接着找最近
            penX = rotated[0]
            penY = rotated[1]
        }
    }
    rawStrokes += underline

    // 切固定小段：段数封顶（长昵称段略长），每帧绘制量有界
    val totalLength = rawStrokes.sumOf { it.length.toDouble() }.toFloat()
    val chunkTarget = maxOf(dp(4.5f), totalLength / 120f)
    val widthScale = scale.coerceIn(0.55f, 1f) * fit.coerceIn(0.7f, 1f)
    var startArc = 0f
    val strokes = rawStrokes.map { raw ->
        val stroke = SignaturePenStroke(
            chunks = chunkSignatureStroke(raw, chunkTarget, widthScale, density),
            length = raw.length,
            accent = raw.accent,
            textGlyph = raw.textGlyph,
            startArc = startArc,
        )
        startArc += raw.length
        stroke
    }
    return SignatureGeometry(
        widthDp = widthDp,
        fills = fills,
        strokes = strokes,
        totalLength = totalLength,
    )
}

/**
 * 把字形拆成一条条闭合轮廓并采样成点列（步长约 1.3dp，曲线足够顺）。
 * 采样只在构建期做一次；动画帧不再跑 PathMeasure。
 */
private fun extractSignatureContours(
    glyph: AndroidPath,
    stepPx: Float,
): List<Pair<FloatArray, Float>> {
    val measure = PathMeasure(glyph, true)
    val contours = mutableListOf<Pair<FloatArray, Float>>()
    do {
        val length = measure.length
        if (length > 0f) {
            val count = ceil(length / stepPx).toInt().coerceIn(8, 240)
            val points = FloatArray(count * 2)
            val pos = FloatArray(2)
            val tan = FloatArray(2)
            for (i in 0 until count) {
                measure.getPosTan(length * i / count, pos, tan)
                points[i * 2] = pos[0]
                points[i * 2 + 1] = pos[1]
            }
            contours += points to length
        }
    } while (measure.nextContour())
    return contours
}

/** 开放曲线（连笔/下划线）采样成一笔，含终点 */
private fun sampleOpenStroke(
    path: AndroidPath,
    stepPx: Float,
    accent: Boolean,
    minWidthDp: Float,
    maxWidthDp: Float,
): SignatureRawStroke {
    val measure = PathMeasure(path, false)
    val length = measure.length
    val segments = ceil(length / stepPx).toInt().coerceIn(4, 160)
    val points = FloatArray((segments + 1) * 2)
    val pos = FloatArray(2)
    val tan = FloatArray(2)
    for (i in 0..segments) {
        measure.getPosTan(length * i / segments, pos, tan)
        points[i * 2] = pos[0]
        points[i * 2 + 1] = pos[1]
    }
    return SignatureRawStroke(
        points = points,
        length = length,
        closed = false,
        accent = accent,
        minWidthDp = minWidthDp,
        maxWidthDp = maxWidthDp,
    )
}

/** 闭合轮廓点列旋转到从第 [startPoint] 个点起笔（绕一圈回原点） */
private fun rotateSignaturePoints(points: FloatArray, startPoint: Int): FloatArray {
    if (startPoint == 0) return points
    val count = points.size / 2
    val rotated = FloatArray(points.size)
    for (i in 0 until count) {
        val source = (startPoint + i) % count
        rotated[i * 2] = points[source * 2]
        rotated[i * 2 + 1] = points[source * 2 + 1]
    }
    return rotated
}

/**
 * 把一笔切成固定弧长小段，段宽按正弦笔压曲线（起笔细 → 行笔粗 →
 * 收笔细；闭合轮廓接缝处最细，接缝不可见）。切分只在构建期做：
 * 动画中已揭示的段每帧原样重画，笔尖段内插值推进——
 * 不存在旧版「划完的轮廓换统一笔宽、未划完的按已划长重切 20 段」
 * 的逐段跳变。
 */
private fun chunkSignatureStroke(
    raw: SignatureRawStroke,
    chunkTargetPx: Float,
    widthScale: Float,
    density: Float,
): List<SignatureChunk> {
    if (raw.textGlyph != null || raw.length <= 0f || raw.points.size < 4) {
        return emptyList()
    }
    // 展开点列并累计弧长；闭合轮廓补回起笔点收尾
    val pointCount = raw.points.size / 2
    val expandedCount = if (raw.closed) pointCount + 1 else pointCount
    val arcs = FloatArray(expandedCount)
    for (i in 1 until expandedCount) {
        val prev = (i - 1) % pointCount
        val current = i % pointCount
        val dx = raw.points[current * 2] - raw.points[prev * 2]
        val dy = raw.points[current * 2 + 1] - raw.points[prev * 2 + 1]
        arcs[i] = arcs[i - 1] + kotlin.math.sqrt(dx * dx + dy * dy)
    }
    val polylineLength = arcs[expandedCount - 1]
    if (polylineLength <= 0f) return emptyList()

    fun pointAt(arc: Float): Pair<Float, Float> {
        val target = arc.coerceIn(0f, polylineLength)
        var i = 1
        while (i < expandedCount - 1 && arcs[i] < target) i++
        val span = arcs[i] - arcs[i - 1]
        val fraction = if (span > 0f) (target - arcs[i - 1]) / span else 0f
        val prev = (i - 1) % pointCount
        val current = i % pointCount
        return raw.points[prev * 2] +
            (raw.points[current * 2] - raw.points[prev * 2]) * fraction to
            raw.points[prev * 2 + 1] +
            (raw.points[current * 2 + 1] - raw.points[prev * 2 + 1]) * fraction
    }

    val chunks = mutableListOf<SignatureChunk>()
    var chunkStart = 0f
    while (chunkStart < polylineLength) {
        val chunkEnd = minOf(polylineLength, chunkStart + chunkTargetPx)
        // 段内点：段首插值点 + 采样点 + 段尾插值点
        val chunkPoints = mutableListOf<Float>()
        val chunkArcs = mutableListOf<Float>()
        fun addPoint(arc: Float) {
            val (x, y) = pointAt(arc)
            chunkPoints += x
            chunkPoints += y
            chunkArcs += arc - chunkStart
        }
        addPoint(chunkStart)
        for (i in 0 until expandedCount) {
            if (arcs[i] > chunkStart && arcs[i] < chunkEnd) addPoint(arcs[i])
        }
        addPoint(chunkEnd)
        val path = AndroidPath().apply {
            moveTo(chunkPoints[0], chunkPoints[1])
            for (i in 2 until chunkPoints.size step 2) {
                lineTo(chunkPoints[i], chunkPoints[i + 1])
            }
        }
        val t = ((chunkStart + chunkEnd) / 2f / polylineLength).coerceIn(0f, 1f)
        val pressure = sin(PI.toFloat() * t).pow(0.7f)
        val widthDp = (raw.minWidthDp +
            (raw.maxWidthDp - raw.minWidthDp) * pressure) * widthScale
        chunks += SignatureChunk(
            path = path,
            widthPx = maxOf(widthDp, 0.6f) * density,
            start = chunkStart,
            end = chunkEnd,
            points = chunkPoints.toSignatureFloatArray(),
            pointArcs = chunkArcs.toSignatureFloatArray(),
        )
        chunkStart = chunkEnd
    }
    return chunks
}

private fun List<Float>.toSignatureFloatArray(): FloatArray {
    val result = FloatArray(size)
    for (i in indices) result[i] = this[i]
    return result
}

/**
 * 画签名一帧。[progress] 是唯一时钟的线性时间，各图层在此映射：
 * 笔尖按弧长划（[signaturePenArcFraction]），划完后描边与实心
 * 交叉淡化落定，连笔/下划线（强调色）划完即留、与落定形态同一画法，
 * p=1 切到落定形态时无任何跳变。[SignatureEntranceMode.FADE] 时
 * 整幅落定签名按进度淡入（省电降级）。
 * 每帧只画已揭示的固定小段（总数约百余段封顶）+ 笔尖一段插值，
 * 零分配、零 PathMeasure、零重组。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSignature(
    geometry: SignatureGeometry,
    paints: SignaturePaints,
    progress: Float,
    mode: SignatureEntranceMode,
    inkArgb: Int,
    accentArgb: Int,
    shadowArgb: Int,
    density: Float,
) {
    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        val p = progress.coerceIn(0f, 1f)
        if (mode == SignatureEntranceMode.FADE || p >= 1f) {
            val alpha = if (mode == SignatureEntranceMode.FADE) p else 1f
            drawSettledSignature(
                native, geometry, paints, alpha, inkArgb, accentArgb, shadowArgb, density,
            )
            return@drawIntoCanvas
        }

        val drawn = signaturePenArcFraction(p) * geometry.totalLength
        val crossfade = signatureSmoothstep(
            (p - SIGNATURE_PEN_END) / (SIGNATURE_FILL_END - SIGNATURE_PEN_END),
        )

        // 墨色描边：落定时与实心交叉淡化（不是实心盖在描边上硬切）
        val strokeAlpha = ((1f - crossfade) * 255f).toInt().coerceIn(0, 255)
        if (strokeAlpha > 0) {
            paints.stroke.color = inkArgb
            paints.stroke.alpha = strokeAlpha
            for (stroke in geometry.strokes) {
                if (!stroke.accent && stroke.textGlyph == null) {
                    drawSignatureStroke(native, stroke, drawn - stroke.startArc, paints)
                }
            }
        }
        // 实心落定（含无轮廓字形：笔程淡入与落定淡入取大，不闪退）
        if (crossfade > 0f) {
            drawSignatureFills(
                native, geometry, paints, crossfade, inkArgb, shadowArgb, density,
            )
        }
        for (stroke in geometry.strokes) {
            val glyph = stroke.textGlyph ?: continue
            val penAlpha = if (stroke.length > 0f) {
                ((drawn - stroke.startArc) / stroke.length).coerceIn(0f, 1f)
            } else {
                0f
            }
            val alpha = maxOf(penAlpha, crossfade)
            if (alpha > 0f) {
                drawSignatureTextGlyph(native, glyph, paints, inkArgb, alpha)
            }
        }
        // 连笔与下划线：强调色，划到哪留到哪，落定形态同画法
        paints.stroke.color = accentArgb
        paints.stroke.alpha = 255
        for (stroke in geometry.strokes) {
            if (stroke.accent) {
                drawSignatureStroke(native, stroke, drawn - stroke.startArc, paints)
            }
        }
        paints.stroke.alpha = 255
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
    density: Float,
) {
    drawSignatureFills(native, geometry, paints, alpha, inkArgb, shadowArgb, density)
    for (stroke in geometry.strokes) {
        stroke.textGlyph?.let { glyph ->
            drawSignatureTextGlyph(native, glyph, paints, inkArgb, alpha)
        }
    }
    paints.stroke.color = accentArgb
    paints.stroke.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
    for (stroke in geometry.strokes) {
        if (stroke.accent) {
            drawSignatureStroke(native, stroke, stroke.length, paints)
        }
    }
    paints.stroke.alpha = 255
    paints.fill.alpha = 255
}

private fun drawSignatureFills(
    native: android.graphics.Canvas,
    geometry: SignatureGeometry,
    paints: SignaturePaints,
    alpha: Float,
    inkArgb: Int,
    shadowArgb: Int,
    density: Float,
) {
    paints.fill.color = inkArgb
    paints.fill.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
    // 阴影随落定一起淡入：alpha 按同一份额缩放，不先于字形出现
    val shadowAlpha = ((shadowArgb ushr 24) and 0xFF) * alpha
    paints.fill.setShadowLayer(
        2f * density, 0f, 1f * density,
        (shadowAlpha.toInt() shl 24) or (shadowArgb and 0x00FFFFFF),
    )
    for (fill in geometry.fills) {
        native.drawPath(fill, paints.fill)
    }
    paints.fill.clearShadowLayer()
}

private fun drawSignatureTextGlyph(
    native: android.graphics.Canvas,
    glyph: SignatureTextGlyph,
    paints: SignaturePaints,
    inkArgb: Int,
    alpha: Float,
) {
    paints.text.typeface = glyph.typeface
    paints.text.textSize = glyph.textSizePx
    paints.text.color = inkArgb
    paints.text.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
    native.drawText(glyph.text, glyph.x, glyph.baseline, paints.text)
}

/**
 * 画一笔已揭示的部分：整段已揭示的固定小段原样画（每帧恒定），
 * 笔尖所在段按弧长插值画到笔尖为止，其后的段不画。
 */
private fun drawSignatureStroke(
    native: android.graphics.Canvas,
    stroke: SignaturePenStroke,
    localDrawn: Float,
    paints: SignaturePaints,
) {
    if (localDrawn <= 0f) return
    for (chunk in stroke.chunks) {
        when {
            chunk.end <= localDrawn -> {
                paints.stroke.strokeWidth = chunk.widthPx
                native.drawPath(chunk.path, paints.stroke)
            }
            chunk.start < localDrawn -> {
                val target = localDrawn - chunk.start
                val path = paints.segment
                path.reset()
                path.moveTo(chunk.points[0], chunk.points[1])
                var prevArc = 0f
                var prevX = chunk.points[0]
                var prevY = chunk.points[1]
                var tipX = prevX
                var tipY = prevY
                for (i in 1 until chunk.pointArcs.size) {
                    val arc = chunk.pointArcs[i]
                    val x = chunk.points[i * 2]
                    val y = chunk.points[i * 2 + 1]
                    if (arc <= target) {
                        path.lineTo(x, y)
                        tipX = x
                        tipY = y
                    } else {
                        val span = arc - prevArc
                        val fraction = if (span > 0f) (target - prevArc) / span else 0f
                        tipX = prevX + (x - prevX) * fraction
                        tipY = prevY + (y - prevY) * fraction
                        path.lineTo(tipX, tipY)
                        break
                    }
                    prevArc = arc
                    prevX = x
                    prevY = y
                }
                paints.stroke.strokeWidth = chunk.widthPx
                native.drawPath(path, paints.stroke)
                return
            }
            else -> return
        }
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
            "按时段、星期、饭点和你最近常听的歌换一句问候，并从你的收藏/歌单里推荐一首可点播的歌（只用本地统计，不联网）；关掉只显示简洁标题，签名（跟随昵称，留空显示「夜雨」）保留",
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
            "打开 App 时签名（你的昵称，留空显示「夜雨」）以手写笔迹一笔一划写出来，约三秒（只播一次，完整播放）；" +
                "省电模式下自动降级为淡入。关掉直接显示签名",
            "The signature draws itself stroke by stroke over about three seconds, once, in full; " +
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
                    "最多 ${HomeGreeting.MAX_NICKNAME_LENGTH} 个字，问候与首页签名都会用它（留空签名显示「夜雨」）；只存本机，随备份导出",
                    "Up to ${HomeGreeting.MAX_NICKNAME_LENGTH} characters; greetings and " +
                        "the home signature use it (empty shows the default). " +
                        "Stored on-device, included in backups.",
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
