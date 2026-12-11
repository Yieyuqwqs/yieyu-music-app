package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import com.yieyu.core.domain.repository.HomeGreetingSettings
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.util.GreetingHabits
import com.yieyu.core.domain.util.GreetingPrefs
import com.yieyu.core.domain.util.HomeGreeting
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.LocalAppLanguage
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.tr
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn

/**
 * 首页/发现页问候区。性能约定：文案只在「时段/饭点边界、设置、语言、
 * 习惯数据从无到有」时算一次并缓存（remember），不每帧重组、不轮询——
 * 边界唤醒靠单个 delay 睡到下一个切换时刻。习惯派生走本地统计快照，
 * distinctUntilChanged 后才进界面，播放中的 30 秒结算不会抖问候区。
 */
@HiltViewModel
class HomeGreetingViewModel @Inject constructor(
    private val greetingSettings: HomeGreetingSettings,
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
    val english = LocalAppLanguage.current == AppLanguage.EN

    // 只在下一个时段/饭点边界醒一次；平时零定时器、零轮询
    var boundaryTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(boundaryTick) {
        delay(millisUntilNextBoundary() + 1_000L)
        boundaryTick++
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
            .height(76.dp)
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
            "按时段、星期、饭点和你最近常听的歌换一句问候（只用本地统计，不联网）；关掉只显示简洁标题",
            "A greeting that follows the time of day, weekday, mealtimes and " +
                "what you've been playing lately (local stats only, no network). " +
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
