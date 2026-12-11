package com.yieyu.music

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
            // 固定高度：标题+副标题+推荐行三行恒定，有没有推荐/开没开问候都不抖
            .height(108.dp)
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = text.title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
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
            "按时段、星期、饭点和你最近常听的歌换一句问候，并从你的收藏/歌单里推荐一首可点播的歌（只用本地统计，不联网）；关掉只显示简洁标题",
            "A greeting that follows the time of day, weekday, mealtimes and " +
                "what you've been playing lately, plus a tappable song picked " +
                "from your own library (local stats only, no network). " +
                "Off shows a plain title.",
        ),
        checked = prefs.enabled,
        onChange = viewModel::setEnabled,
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
