package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yieyu.core.domain.model.StemModelTier
import com.yieyu.core.domain.model.StemPlaybackChoice
import com.yieyu.core.domain.model.StemSeparation
import com.yieyu.core.domain.model.StemSourceKind
import com.yieyu.core.ui.CapsuleChip
import com.yieyu.core.ui.HighlightContainer
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.launch

/**
 * AI 分轨（插件式）：模型外置下载、不进安装包；只分离本地/已下载歌曲，
 * 结果双轨缓存。推理引擎已随包内置（onnxruntime-mobile），
 * 当前歌曲分离入口/进度/取消与原曲·人声·伴奏切换都在本小节。
 */
@Composable
internal fun StemSeparationSection(
    viewModel: PracticeHearingViewModel,
    state: PracticeHearingViewModel.UiState,
) {
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress = remember { mutableStateMapOf<StemModelTier, Float>() }
    val errors = remember { mutableStateMapOf<StemModelTier, String>() }
    val refreshTick = remember { mutableIntStateOf(0) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "把本地/已下载歌曲离线分离成人声与伴奏双轨并缓存，练歌伴奏不再靠中置软掩蔽。" +
                "模型不随包分发，点选后下载（官方源、哈希校验）；" +
                "在线歌曲先下载到本机再分离。整曲分离上限 5 分钟。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
        )
        StemModelTier.entries.forEach { tier ->
            val ready = refreshTick.intValue.let {
                StemModelStore.isModelReady(context, tier)
            }
            val downloading = progress[tier]
            HighlightContainer(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    (tier.available && !ready && downloading == null)
                        .takeIf { it }?.let { _ ->
                        errors.remove(tier)
                        progress[tier] = 0f
                        scope.launch {
                            val result = StemModelStore.downloadModel(context, tier) { p ->
                                progress[tier] = p
                            }
                            progress.remove(tier)
                            refreshTick.intValue++
                            viewModel.refreshStemEntry()
                            (result as?
                                StemModelStore.DownloadResult.Failure)
                                ?.let { errors[tier] = it.message }
                        }
                    }
                },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = tier.label + when {
                                !tier.available -> "（筹备中）"
                                ready -> "（已下载）"
                                else -> "（需下载 ${tier.downloadBytes / 1024 / 1024} MB）"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = when {
                                !tier.available -> "未发布"
                                downloading != null ->
                                    "下载中 ${(downloading * 100).toInt()}%"
                                ready -> "已就绪"
                                else -> "点选下载"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onBackgroundVariant,
                        )
                        (ready && downloading == null)
                            .takeIf { it }?.let { _ ->
                            TextButton(
                                onClick = {
                                    StemModelStore.deleteModel(context, tier)
                                    refreshTick.intValue++
                                    viewModel.refreshStemEntry()
                                },
                            ) { Text("删除") }
                        }
                    }
                    downloading?.let { downloading ->
                        LinearProgressIndicator(
                            progress = { downloading },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    }
                    errors[tier]?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        StemCurrentSongBlock(viewModel, state)
        val cacheMb = refreshTick.intValue.let {
            StemModelStore.cacheBytes(context) / 1024 / 1024
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "双轨缓存已用 $cacheMb MB（每首约 15 MB，上限 " +
                    "${StemSeparation.CACHE_BUDGET_BYTES / 1024 / 1024} MB，" +
                    "超限自动淘汰最久未用）",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.weight(1f),
            )
            (cacheMb > 0).takeIf { it }?.let { _ ->
                TextButton(
                    onClick = {
                        StemModelStore.clearCache(context)
                        refreshTick.intValue++
                    },
                ) { Text("清空缓存") }
            }
        }
        Text(
            text = "快速档权重为 Deezer Spleeter（MIT），ONNX 转换来自 sherpa-onnx（Apache-2.0）。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
        )
    }
}

/** 当前歌曲分轨入口：来源判定/分离按钮/进度取消/双轨切换，状态全来自 ViewModel。 */
@Composable
private fun StemCurrentSongBlock(
    viewModel: PracticeHearingViewModel,
    state: PracticeHearingViewModel.UiState,
) {
    val tokens = LocalYieYuTokens.current
    val busyPhase = state.stemBusyPhase
    SettingsInfoRow(
        "当前歌曲分轨",
        when {
            state.songTitle == null -> "未选歌，先去播一首本地/已下载歌曲"
            state.stemChecking -> "正在确认这首歌的本机文件…"
            state.stemKind == StemSourceKind.LOCAL_FILE ->
                "本地文件，可分离"
            state.stemKind == StemSourceKind.DOWNLOADED_FILE ->
                "已下载文件，可分离"
            state.stemKind == StemSourceKind.ONLINE_STREAM ->
                "在线歌曲，先下载到本机再回来分离"
            else -> "暂不可分离"
        },
    )
    when {
        busyPhase != null -> {
            Text(
                text = "${busyPhase.label}中 ${(state.stemProgress * 100).toInt()}%" +
                    "（整首分离约需一到几分钟，请留在本页，可取消）",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
            LinearProgressIndicator(
                progress = { state.stemProgress },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            )
            OutlinedButton(onClick = { viewModel.cancelStemSeparation() }) {
                Text("取消分离")
            }
        }
        state.stemReady -> {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StemPlaybackChoice.entries.forEach { choice ->
                    CapsuleChip(
                        selected = state.stemChoice == choice,
                        onClick = { viewModel.playStemChoice(choice) },
                    ) { Text(choice.label) }
                }
            }
            SettingsNote("双轨已就绪，切换保进度；切到人声/伴奏会自动关掉中置消人声，避免叠加处理。")
        }
        state.stemKind != null &&
            StemSeparation.eligible(state.stemKind) -> {
            Button(
                onClick = { viewModel.startStemSeparation() },
                enabled = state.stemModelReady,
            ) {
                Text(
                    "分离当前歌曲（人声/伴奏）"
                        .takeIf { state.stemModelReady }
                        ?: "先下载上方模型再分离",
                )
            }
        }
        else -> Unit
    }
    state.stemError?.let { error ->
        Text(
            text = error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
