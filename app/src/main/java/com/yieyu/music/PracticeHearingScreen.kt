package com.yieyu.music

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.util.HearingCare
import com.yieyu.core.domain.util.LiveMode
import com.yieyu.core.domain.util.SingingScorer
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.CapsuleSlider
import com.yieyu.core.ui.LocalYieYuTokens
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** 「练歌与听力」大板块子页：内部分小板块——练歌模式 / 当前和弦 /现场模式 / 听力保护 / 听力测试个人 EQ，
 * 每块只放自己的控件。没有的功能不摆假开关；判不了/没权限/没结果都如实说。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PracticeHearingPage(
    viewModel: PracticeHearingViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    var micDenied by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micDenied = !granted
        if (granted) viewModel.toggleRecording()
    }

    LaunchedEffect(state.message) {
        if (state.message != null) {
            delay(4_000)
            viewModel.consumeMessage()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.refreshSystemVolume()
        viewModel.refreshStemEntry()
    }

    state.message?.let { text ->
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.accent,
        )
    }

    // ---------------------------------------------------------- 一键 K歌
    SettingsSectionTitle("一键 K歌")
    SettingsNote(
        "一键组合：伴奏（消人声）+ 大字歌词 + 录音打分。退出恢复进入前的人声设置；" +
            "伴奏是中置软掩蔽而非 AI 分离，残留人声属正常。建议戴耳机唱。",
    )
    if (!state.karaokeOn) {
        Button(onClick = { viewModel.enterKaraoke() }) {
            Text("进入 K歌模式")
        }
    } else {
        KaraokeBigLyric(viewModel)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = { viewModel.exitKaraoke() }) {
                Text("退出 K歌（恢复原设置）")
            }
            if (state.isRecording) {
                SettingsNote("录音打分中 ${state.recordElapsedSeconds.roundToInt()}s")
            }
        }
    }

    // ---------------------------------------------------------- AI 分轨
    SettingsSectionTitle("AI 分轨（插件式）")
    StemSeparationSection(viewModel, state)

    // ---------------------------------------------------------- 练歌模式
    SettingsSectionTitle("练歌模式")
    SettingsNote(
        "伴奏 = 现有人声消除（中置软掩蔽，非 AI 分离，残留人声属正常）；" +
            "录音只存本机缓存、只留最近一次。建议戴耳机练，外放会被麦克风收进去影响打分。" +
            "分数口径：音准（偏离最近半音）+ 稳定度，不是与原唱旋律对比。",
    )
    SettingsInfoRow(
        "当前歌曲",
        state.songTitle?.let { title ->
            title + (state.songArtist?.takeIf { it.isNotBlank() }
                ?.let { " · $it" } ?: "") +
                if (state.isPlaying) "（播放中）" else "（未播放）"
        } ?: "未选歌，先去播一首再回来练",
    )
    SettingsToggleRow(
        title = "伴奏（消人声）",
        hint = "打开后原唱压低，关掉恢复之前的人声设置",
        checked = state.accompanimentOn,
        onChange = { viewModel.setAccompaniment(it) },
    )
    // 强度滑块恒显：伴奏关时置灰
    Text(
        text = "消人声强度 ${(state.vocalStrength * 100).roundToInt()}%",
        style = MaterialTheme.typography.labelMedium,
        color = tokens.onBackgroundVariant,
    )
    CapsuleSlider(
        value = state.vocalStrength,
        onValueChange = { viewModel.setVocalStrength(it) },
        valueRange = 0f..1f,
        enabled = state.accompanimentOn,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(onClick = {
            when {
                state.isRecording -> viewModel.toggleRecording()
                viewModel.hasMicPermission() -> viewModel.toggleRecording()
                else -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }) {
            Text(if (state.isRecording) "停止并打分" else "开始练歌（录音）")
        }
        if (state.hasRecording && !state.isRecording) {
            OutlinedButton(onClick = { viewModel.toggleRecordingPlayback() }) {
                Text(if (state.isPlayingRecording) "停止回放" else "回放录音")
            }
        }
    }
    if (micDenied && !viewModel.hasMicPermission()) {
        SettingsNote("麦克风权限被拒绝，录音打分用不了；伴奏开关不受影响。")
        TextButton(onClick = {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null),
                    ),
                )
            }
        }) { Text("去系统设置授权") }
    }
    if (state.isRecording || state.scoreResult != null) {
        val result = state.scoreResult
        SettingsInfoRow(
            if (state.isRecording) "录音中" else "本次成绩",
            buildString {
                append("${state.recordElapsedSeconds.roundToInt()}s")
                val score = result?.totalScore ?: state.liveScore
                append(
                    if (score != null) " · 总分 $score" else " · 分数累积中（唱满约 1 秒出分）",
                )
                result?.intonationScore?.let { append(" · 音准 $it") }
                result?.stabilityScore?.let { append(" · 稳定 $it") }
                result?.meanCentsOff?.let {
                    append(
                        " · 整体${if (it >= 0) "偏高" else "偏低"}" +
                            "${kotlin.math.abs(it).roundToInt()} 音分",
                    )
                }
                result?.let {
                    append(" · 发声占比 ${(it.voicedRatio * 100).roundToInt()}%")
                }
            },
        )
        if (state.isRecording) {
            Text(
                text = state.currentNote?.let { note ->
                    val cents = state.currentCentsOff?.roundToInt() ?: 0
                    "当前音高 $note（${if (cents >= 0) "+" else ""}$cents 音分）"
                } ?: "当前音高 —（没测到明确音高）",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = tokens.onBackground,
            )
        }
        if (state.curve.size >= 2) {
            PitchCurve(state.curve)
            SettingsNote("音高曲线（纵轴音高、横轴时间；断开处是换气/无声段）")
        }
        if (result != null && result.totalScore == null) {
            SettingsNote("发声太少，没给分——多唱几句再停，分数才有意义。")
        }
    }

    // ---------------------------------------------------------- 当前和弦
    SettingsSectionTitle("当前和弦")
    SettingsNote(
        "本地实时估计：播放音频的短时色度与和弦模板匹配（2Hz 更新），" +
            "静音/前奏/和声不明显时如实显示未识别，不编和弦。" +
            "转位与复杂延伸音可能判成近亲和弦，看置信度。",
    )
    Text(
        text = state.chordSummary ?: "未识别",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Medium,
        color = tokens.onBackground,
    )

    // ---------------------------------------------------------- 现场模式
    SettingsSectionTitle("现场模式")
    SettingsNote(
        "演唱会氛围：复用卷积混响 IR + 声场环绕。打开前会快照你原来的" +
            "混响/环绕设置，关闭时原样恢复。",
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CapsuleChip(
            selected = state.liveVenue == null,
            onClick = { viewModel.setLiveVenue(null) },
        ) { Text("关") }
        LiveMode.Venue.entries.forEach { venue ->
            CapsuleChip(
                selected = state.liveVenue == venue,
                onClick = { viewModel.setLiveVenue(venue) },
            ) { Text(venue.label) }
        }
    }
    state.liveVenue?.let { venue -> SettingsNote(venue.hint) }
    Text(
        text = "氛围强度 ${(state.liveIntensity * 100).roundToInt()}%",
        style = MaterialTheme.typography.labelMedium,
        color = tokens.onBackgroundVariant,
    )
    CapsuleSlider(
        value = state.liveIntensity,
        onValueChange = { viewModel.setLiveIntensity(it, commit = false) },
        onValueChangeFinished = {
            viewModel.setLiveIntensity(state.liveIntensity, commit = true)
        },
        valueRange = 0f..1f,
        enabled = state.liveVenue != null,
    )

    // ---------------------------------------------------------- 听力保护
    SettingsSectionTitle("听力保护")
    SettingsNote(
        "输出上限在播放增益链强制封顶（主增益/响度均衡都绕不过），" +
            "重启恢复。这是相对满幅电平上限，不是校准声压级；" +
            "系统音量仍归你管，下面会提醒过高音量。",
    )
    SettingsToggleRow(
        title = "输出音量上限",
        hint = "当前上限 ${state.hearingCapDb.roundToInt()} dB（相对满幅）",
        checked = state.hearingCapEnabled,
        onChange = { viewModel.setHearingCap(it, state.hearingCapDb) },
    )
    var capDraft by remember(state.hearingCapDb) {
        mutableStateOf(state.hearingCapDb)
    }
    Text(
        text = "上限 ${capDraft.roundToInt()} dB" +
            "（越低越保守，-6dB 约为满幅一半电平）",
        style = MaterialTheme.typography.labelMedium,
        color = tokens.onBackgroundVariant,
    )
    CapsuleSlider(
        value = capDraft,
        onValueChange = { capDraft = it },
        onValueChangeFinished = {
            viewModel.setHearingCap(state.hearingCapEnabled, capDraft)
        },
        valueRange = HearingCare.CAP_MIN_DB..HearingCare.CAP_MAX_DB,
        enabled = state.hearingCapEnabled,
    )
    SettingsInfoRow(
        "系统媒体音量",
        "${(state.systemVolumeRatio * 100).roundToInt()}%" +
            if (state.systemVolumeRatio > HearingCare.SYSTEM_VOLUME_WARN_RATIO) {
                " · 偏高，长时间大音量伤耳，建议调低"
            } else {
                ""
            },
    )

    // ---------------------------------------------------------- 听力测试
    SettingsSectionTitle("听力测试 · 个人 EQ")
    SettingsNote(
        "戴耳机、安静环境下测：250Hz–8kHz 六个频点纯音从小声逐步加大，" +
            "刚好听见就点「听到了」。纯音有硬电平上限，不会突然大声。" +
            "结果是相对阈值（非临床听力图），据此生成个人 EQ 补偿不敏感频段。",
    )
    when (state.hearingPhase) {
        PracticeHearingViewModel.HearingPhase.IDLE -> {
            Button(onClick = { viewModel.startHearingTest() }) {
                Text(
                    if (state.thresholdsSummary == null) {
                        "开始听力测试"
                    } else {
                        "重新测试"
                    },
                )
            }
        }
        PracticeHearingViewModel.HearingPhase.PLAYING_TONE,
        PracticeHearingViewModel.HearingPhase.AWAITING_ANSWER,
        -> {
            SettingsInfoRow(
                "测试进度",
                "${state.hearingProgressDone + 1} / ${state.hearingProgressTotal}" +
                    " · ${state.hearingFrequencyHz ?: "—"}Hz" +
                    " · 电平 ${state.hearingLevelDb.roundToInt()}dB",
            )
            Text(
                text = if (state.hearingPhase ==
                    PracticeHearingViewModel.HearingPhase.PLAYING_TONE
                ) {
                    "正在播放纯音…"
                } else {
                    "刚才的纯音听到了吗？"
                },
                style = MaterialTheme.typography.titleMedium,
                color = tokens.onBackground,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = { viewModel.answerHearing(true) },
                    enabled = state.hearingPhase ==
                        PracticeHearingViewModel.HearingPhase.AWAITING_ANSWER,
                ) { Text("听到了") }
                OutlinedButton(
                    onClick = { viewModel.answerHearing(false) },
                    enabled = state.hearingPhase ==
                        PracticeHearingViewModel.HearingPhase.AWAITING_ANSWER,
                ) { Text("没听到，加大") }
                TextButton(onClick = { viewModel.cancelHearingTest() }) {
                    Text("取消")
                }
            }
        }
        PracticeHearingViewModel.HearingPhase.DONE -> {
            Button(onClick = { viewModel.startHearingTest() }) {
                Text("重新测试")
            }
        }
    }
    state.thresholdsSummary?.let { summary ->
        SettingsInfoRow("阈值结果", summary)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.personalEqApplied) {
                Button(onClick = { viewModel.applyPersonalEq() }) {
                    Text("应用个人 EQ")
                }
            } else {
                OutlinedButton(onClick = { viewModel.restorePreviousEq() }) {
                    Text("恢复之前的 EQ")
                }
                SettingsNote("个人 EQ 已应用（播放页 31 段 EQ 可微调）")
            }
        }
    }
    Spacer(Modifier.height(16.dp))
}

/** 音高曲线：MIDI 纵轴自适应，时间横轴；相邻点时间差大则断线 */
@Composable
private fun PitchCurve(points: List<SingingScorer.CurvePoint>) {
    val tokens = LocalYieYuTokens.current
    val accent = tokens.accent
    val grid = tokens.onBackgroundVariant.copy(alpha = 0.25f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .padding(vertical = 8.dp),
    ) {
        if (points.size < 2) return@Canvas
        val minMidi = points.minOf { it.midi } - 1f
        val maxMidi = points.maxOf { it.midi } + 1f
        val midiSpan = (maxMidi - minMidi).coerceAtLeast(4f)
        val maxTime = points.maxOf { it.atSeconds }.coerceAtLeast(1f)
        // 半音网格线
        var semitone = kotlin.math.ceil(minMidi).toInt()
        while (semitone <= maxMidi) {
            val y = size.height -
                (semitone - minMidi) / midiSpan * size.height
            drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f)
            semitone++
        }
        val path = Path()
        var penDown = false
        var lastTime = -1f
        for (point in points) {
            val x = point.atSeconds / maxTime * size.width
            val y = size.height -
                (point.midi - minMidi) / midiSpan * size.height
            if (!penDown || point.atSeconds - lastTime > 0.4f) {
                path.moveTo(x, y)
                penDown = true
            } else {
                path.lineTo(x, y)
            }
            lastTime = point.atSeconds
        }
        drawPath(path, accent, style = Stroke(width = 3f))
    }
}

/** K歌大字歌词：当前行大字、下一行预告、上一行淡显。数据源与播放页共用 NowPlayingLyricStore；
 * 没歌词如实显示，不编造。只收集 positionMs 叶子流，逐 tick 不重组整页。 */
@Composable
private fun KaraokeBigLyric(viewModel: PracticeHearingViewModel) {
    val tokens = LocalYieYuTokens.current
    val snapshot by viewModel.lyricSnapshot.collectAsStateWithLifecycle()
    val positionMs by viewModel.positionMs.collectAsStateWithLifecycle()
    val lines = snapshot.lyric.lines
    if (lines.isEmpty()) {
        SettingsNote(
            when {
                snapshot.loading -> "歌词加载中…"
                snapshot.failed -> "这首歌歌词拉取失败，大字歌词暂不可用（伴奏与录音不受影响）"
                else -> "这首歌没有歌词，大字歌词暂不可用（伴奏与录音不受影响）"
            },
        )
        return
    }
    val currentIndex = lines.indexOfLast { it.timeMs <= positionMs }
    val previous = lines.getOrNull(currentIndex - 1)
    val current = lines.getOrNull(currentIndex)
    val next = lines.getOrNull(currentIndex + 1)
    previous?.let { line ->
        Text(
            text = line.text,
            style = MaterialTheme.typography.bodyLarge,
            color = tokens.onBackgroundVariant,
        )
    }
    Text(
        text = current?.text ?: "♪ 前奏 ♪",
        style = MaterialTheme.typography.displaySmall,
        fontWeight = FontWeight.Medium,
        color = tokens.onBackground,
    )
    next?.let { line ->
        Text(
            text = line.text,
            style = MaterialTheme.typography.titleLarge,
            color = tokens.onBackgroundVariant,
        )
    }
}
