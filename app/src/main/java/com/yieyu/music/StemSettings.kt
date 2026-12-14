package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import com.yieyu.core.ui.HighlightContainer
import com.yieyu.core.ui.LocalYieYuTokens
import kotlinx.coroutines.launch

/**
 * AI 分轨（插件式）：模型外置下载、不进安装包；只分离本地/已下载歌曲，
 * 结果双轨缓存。推理引擎已随包内置（onnxruntime-mobile），
 * 分离入口接本地歌曲列表前不摆能点的假分离按钮。
 */
@Composable
internal fun StemSeparationSection() {
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress = remember { mutableStateMapOf<StemModelTier, Float>() }
    val errors = remember { mutableStateMapOf<StemModelTier, String>() }
    val refreshTick = remember { mutableIntStateOf(0) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "把本地/已下载歌曲离线分离成人声与伴奏双轨并缓存，练歌伴奏不再靠中置软掩蔽。" +
                "模型不随包分发，点选后下载（官方源、哈希校验）；在线歌曲不分离。" +
                "推理引擎已随包内置，模型下载后即可分离（入口接入本地歌曲后开放）。",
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
                    if (tier.available && !ready && downloading == null) {
                        errors.remove(tier)
                        progress[tier] = 0f
                        scope.launch {
                            val result = StemModelStore.downloadModel(context, tier) { p ->
                                progress[tier] = p
                            }
                            progress.remove(tier)
                            refreshTick.intValue++
                            if (result is StemModelStore.DownloadResult.Failure) {
                                errors[tier] = result.message
                            }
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
                        if (ready && downloading == null) {
                            TextButton(
                                onClick = {
                                    StemModelStore.deleteModel(context, tier)
                                    refreshTick.intValue++
                                },
                            ) { Text("删除") }
                        }
                    }
                    if (downloading != null) {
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
        val cacheMb = refreshTick.intValue.let {
            StemModelStore.cacheBytes(context) / 1024 / 1024
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "双轨缓存已用 $cacheMb MB（每首约 15 MB，超限自动淘汰最久未用）",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
                modifier = Modifier.weight(1f),
            )
            if (cacheMb > 0) {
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
