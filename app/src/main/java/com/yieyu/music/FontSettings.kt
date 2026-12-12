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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.FontStore
import com.yieyu.core.ui.HighlightContainer
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.toComposeFontFamily
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * 字体选择：全 App 字体 + 歌词字体单独选（歌词在 APP 内歌词页选，默认跟随全局）。
 *
 * 全部完整字库不子集化：包内不带字体，五款首次选中时从官方源
 * 下载完整文件（带进度、SHA-256 校验、失败提示），下载后离线可用、
 * 可删除释放空间。预览用字体本身渲染（未下载的显示系统字体 + 大小标注）。
 * 均为 SIL OFL 1.1 开源可商用，许可证在 assets/licenses。
 */
@HiltViewModel
class FontSettingsViewModel @Inject constructor(
    private val repository: ThemeSettingsRepository,
) : ViewModel() {
    val settings = repository.settings

    fun setAppFont(font: AppFont) {
        repository.update { it.copy(appFont = font) }
    }
}

@Composable
fun FontSettingsSection(
    viewModel: FontSettingsViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 下载进度/错误按字体记；可用性每次重组现查文件，下载完立刻刷新
    val progress = remember { mutableStateMapOf<AppFont, Float>() }
    val errors = remember { mutableStateMapOf<AppFont, String>() }
    var refreshTick = remember { androidx.compose.runtime.mutableIntStateOf(0) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "完整字库，不子集化：包内不带字体，点选时下载完整字体" +
                "（官方源、校验完整性），下载后离线可用。歌词字体可在" +
                "「APP 内歌词」里单独选，默认跟随这里。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
        )
        AppFont.entries.forEach { font ->
            val available = refreshTick.intValue.let {
                FontStore.isAvailable(context, font)
            }
            val downloading = progress[font]
            val selected = settings.appFont == font
            HighlightContainer(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    when {
                        available -> viewModel.setAppFont(font)
                        downloading == null -> {
                            errors.remove(font)
                            progress[font] = 0f
                            scope.launch {
                                val result = FontStore.download(context, font) { p ->
                                    progress[font] = p
                                }
                                progress.remove(font)
                                refreshTick.intValue++
                                when (result) {
                                    is FontStore.DownloadResult.Success ->
                                        viewModel.setAppFont(font)
                                    is FontStore.DownloadResult.Failure ->
                                        errors[font] = result.message
                                }
                            }
                        }
                    }
                },
            ) { active ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = font.label + when {
                                    font.downloadable && !available ->
                                        "（需下载 ${(font.sizeBytes / 1024 / 1024)} MB）"
                                    font.downloadable -> "（已下载）"
                                    else -> ""
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.onBackground,
                            )
                            // 预览用字体本身渲染；未下载时是系统字体占位
                            Text(
                                text = "一程山路连着海 · YieYu Music 123",
                                fontFamily = font.toComposeFontFamily(context),
                                style = MaterialTheme.typography.titleMedium,
                                color = if (active || selected) {
                                    tokens.accent
                                } else {
                                    tokens.onBackground
                                },
                            )
                        }
                        Text(
                            text = when {
                                selected -> "使用中"
                                downloading != null ->
                                    "下载中 ${(downloading * 100).toInt()}%"
                                available -> "点选使用"
                                else -> "点选下载"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) tokens.accent else tokens.onBackgroundVariant,
                        )
                        // 全局或歌词字体任一在用都不给删：只看全局会把
                        // 歌词正在用的字体删掉、歌词静默回退系统字体
                        val inUse = selected ||
                            settings.lyricFontFamily.appFont == font
                        if (font.downloadable && available && !inUse) {
                            TextButton(
                                onClick = {
                                    FontStore.delete(context, font)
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
                    errors[font]?.let { error ->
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
        Text(
            text = "字体均为 SIL OFL 1.1 开源可商用（霞鹜文楷 / 思源宋体 / " +
                "马善政 / 志莽行书 / 龙藏），许可证随包附带。",
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onBackgroundVariant,
        )
    }
}
