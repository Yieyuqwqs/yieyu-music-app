package com.yieyu.music

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AccentMode
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import com.yieyu.core.ui.FontStore
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.domain.util.asBit
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsInfoRow
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.settingsErrorMessage

/** 一款已下载字体的真实占用 */
data class FontStorageItem(
    val font: AppFont,
    val sizeBytes: Long,
    /** 正在被全局/歌词字体使用：删了会立刻回退系统字体，入口禁用并说明 */
    val inUse: Boolean,
)

/** 字体/壁纸/日志的真实占用快照（全部现查文件，不估算） */
data class StorageUsage(
    val fonts: List<FontStorageItem> = emptyList(),
    /** 字体下载残留的 .part 半截文件 */
    val fontPartBytes: Long = 0L,
    val backgroundImageBytes: Long = 0L,
    val videoWallpaperBytes: Long = 0L,
    val videoPosterBytes: Long = 0L,
    /** 主题目录里没被当前主题引用的旧背景/海报/导入残留 */
    val orphanThemeBytes: Long = 0L,
    val orphanThemeCount: Int = 0,
    val crashLogBytes: Long = 0L,
    val crashLogCount: Int = 0,
) {
    val fontBytes: Long get() = fonts.sumOf { it.sizeBytes } + fontPartBytes
    val wallpaperBytes: Long
        get() = backgroundImageBytes + videoWallpaperBytes + videoPosterBytes
}

/** 存储清理：字体、视频壁纸/背景图、主题残留、崩溃日志的占用与删除。 */
@HiltViewModel
class StorageCleanupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val themeRepository: ThemeSettingsRepository,
) : ViewModel() {

    private val _usage = MutableStateFlow<StorageUsage?>(null)
    val usage: StateFlow<StorageUsage?> = _usage.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun refresh() {
        viewModelScope.launch {
            _usage.value = withContext(Dispatchers.IO) { scan() }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun deleteFont(font: AppFont) = act("已删除字体「${font.label}」，需要时可重新下载") {
        FontStore.delete(context, font)
    }

    fun deleteFontParts() = act("已清理字体下载残留") {
        FontStore.dir(context).listFiles()
            ?.filter { it.name.endsWith(".part") }
            ?.forEach { it.delete() }
        true
    }

    /** 清除视频壁纸：先摘主题引用再删文件，渲染层不会读到半截路径 */
    fun clearVideoWallpaper() = act("已清除视频壁纸") {
        val old = themeRepository.settings.value
        themeRepository.update {
            it.copy(
                backgroundVideoPath = null,
                backgroundVideoPosterPath = null,
                backgroundLuminance = null,
                backgroundLuminanceLow = null,
                backgroundLuminanceHigh = null,
            )
        }
        deleteThemeFile(old.backgroundVideoPath)
        deleteThemeFile(old.backgroundVideoPosterPath)
        true
    }

    fun clearBackgroundImage() = act("已清除背景图") {
        val old = themeRepository.settings.value
        themeRepository.update {
            it.copy(
                backgroundImagePath = null,
                backgroundLuminance = null,
                backgroundLuminanceLow = null,
                backgroundLuminanceHigh = null,
                backgroundAccentArgb = null,
                // 背景强调色回退表：下标 = 原模式是 BACKGROUND asBit
                accentMode = listOf(it.accentMode, AccentMode.MANUAL)[
                    (it.accentMode == AccentMode.BACKGROUND).asBit()
                ],
                accentArgb = listOf(it.accentArgb, it.manualAccentArgb)[
                    (it.accentMode == AccentMode.BACKGROUND).asBit()
                ],
            )
        }
        deleteThemeFile(old.backgroundImagePath)
        true
    }

    fun cleanOrphanThemeFiles() = act("已清理主题残留文件") {
        orphanThemeFiles().forEach { it.delete() }
        true
    }

    fun clearCrashLogs() = act("已清空崩溃日志") {
        CrashLogs.clearAll(context)
        true
    }

    private fun act(successMessage: String, block: () -> Boolean) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { block() } }
            _message.value = successMessage.takeIf { result.getOrDefault(false) }
                ?: settingsErrorMessage(
                    "没能完成：文件可能正被占用，稍后再试一次",
                    result.exceptionOrNull(),
                    detail = successMessage,
                )
            refresh()
        }
    }

    private fun scan(): StorageUsage {
        val theme = themeRepository.settings.value
        val inUseFonts = setOfNotNull(theme.appFont, theme.lyricFontFamily.appFont)
        val fonts = AppFont.entries
            .filter { it.downloadable }
            .mapNotNull { font ->
                FontStore.fileFor(context, font)?.takeIf { it.isFile }
                    ?.let { FontStorageItem(font, it.length(), font in inUseFonts) }
            }
        val partBytes = FontStore.dir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".part") }
            ?.sumOf { it.length() } ?: 0L
        val orphans = orphanThemeFiles()
        val crashLogs = CrashLogs.list(context)
        return StorageUsage(
            fonts = fonts,
            fontPartBytes = partBytes,
            backgroundImageBytes = fileSize(theme.backgroundImagePath),
            videoWallpaperBytes = fileSize(theme.backgroundVideoPath),
            videoPosterBytes = fileSize(theme.backgroundVideoPosterPath),
            orphanThemeBytes = orphans.sumOf { it.length() },
            orphanThemeCount = orphans.size,
            crashLogBytes = crashLogs.sumOf { it.sizeBytes },
            crashLogCount = crashLogs.size,
        )
    }

    /** 主题目录里不被当前主题引用的文件。10 分钟内动过的不算残留：导入进行中文件还没写进主题，
     * 误删会让这次导入白做。 */
    private fun orphanThemeFiles(): List<File> {
        val theme = themeRepository.settings.value
        val referenced = setOfNotNull(
            theme.backgroundImagePath,
            theme.backgroundVideoPath,
            theme.backgroundVideoPosterPath,
        ).map { File(it).absolutePath }.toSet()
        val dir = File(context.filesDir, "theme")
        val freshBefore = System.currentTimeMillis() - ORPHAN_FRESH_MS
        return dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.absolutePath !in referenced &&
                    file.lastModified() < freshBefore
            }
            ?: emptyList()
    }

    private fun fileSize(path: String?): Long =
        path?.let { File(it) }?.takeIf { it.isFile }?.length() ?: 0L

    /** 只删主题目录自己的文件，防路径被改过时误删别处 */
    private fun deleteThemeFile(path: String?) {
        val themeDir = File(context.filesDir, "theme").absolutePath
        path?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?.takeIf { it.parentFile?.absolutePath == themeDir }
            ?.let { file -> runCatching { file.delete() } }
    }

    private companion object {
        const val ORPHAN_FRESH_MS = 10 * 60 * 1000L
    }
}

private data class PendingCleanup(
    val title: String,
    val body: String,
    val action: () -> Unit,
)

/** 缓存设置页下半：字体/壁纸/残留/日志的占用与清理（大板块内小节） */
@Composable
fun StorageCleanupSection(
    viewModel: StorageCleanupViewModel = hiltViewModel(),
) {
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    var pending by remember { mutableStateOf<PendingCleanup?>(null) }

    LaunchedEffect(viewModel) { viewModel.refresh() }

    val current = usage
    current?.let { current ->
        SettingsSectionTitle("字体占用")
        (current.fonts.isEmpty() && current.fontPartBytes == 0L).takeIf { it }?.let { _ ->
            SettingsNote("还没有下载字体（默认系统字体不占空间）")
        }
        current.fonts.forEach { item ->
            StorageRow(
                title = item.font.label,
                detail = formatSettingsBytes(item.sizeBytes) +
                    (" · 使用中，先在字体设置里切走才能删".takeIf { item.inUse } ?: ""),
                actionLabel = "删除",
                enabled = !item.inUse,
                onAction = {
                    pending = PendingCleanup(
                        "删除字体「${item.font.label}」？",
                        "释放 ${formatSettingsBytes(item.sizeBytes)}，之后需要时可重新下载完整字体。",
                    ) { viewModel.deleteFont(item.font) }
                },
            )
        }
        (current.fontPartBytes > 0).takeIf { it }?.let { _ ->
            StorageRow(
                title = "字体下载残留",
                detail = "${formatSettingsBytes(current.fontPartBytes)} · 未下完的半截文件",
                actionLabel = "清理",
                onAction = {
                    pending = PendingCleanup(
                        "清理字体下载残留？",
                        "删除未下完的半截字体文件，不影响已下载好的字体。",
                    ) { viewModel.deleteFontParts() }
                },
            )
        }
        SettingsInfoRow("字体合计", formatSettingsBytes(current.fontBytes))

        (current.wallpaperBytes > 0 || current.orphanThemeCount > 0)
            .takeIf { it }?.let { _ ->
                SettingsSectionTitle("背景与视频壁纸占用")
            }
        (current.backgroundImageBytes > 0).takeIf { it }?.let { _ ->
            StorageRow(
                title = "背景图",
                detail = formatSettingsBytes(current.backgroundImageBytes),
                actionLabel = "清除背景图",
                onAction = {
                    pending = PendingCleanup(
                        "清除背景图？",
                        "背景回到强调色渐变，主题参数保留。",
                    ) { viewModel.clearBackgroundImage() }
                },
            )
        }
        (current.videoWallpaperBytes > 0 || current.videoPosterBytes > 0).takeIf { it }?.let { _ ->
            StorageRow(
                title = "视频壁纸",
                detail = "视频 ${formatSettingsBytes(current.videoWallpaperBytes)}" +
                    " · 首帧海报 ${formatSettingsBytes(current.videoPosterBytes)}",
                actionLabel = "清除视频壁纸",
                onAction = {
                    pending = PendingCleanup(
                        "清除视频壁纸？",
                        "删除视频与首帧海报，背景回到强调色渐变。",
                    ) { viewModel.clearVideoWallpaper() }
                },
            )
        }
        (current.orphanThemeCount > 0).takeIf { it }?.let { _ ->
            StorageRow(
                title = "主题残留文件",
                detail = "${current.orphanThemeCount} 个 · " +
                    "${formatSettingsBytes(current.orphanThemeBytes)}（旧背景/导入残留）",
                actionLabel = "清理",
                onAction = {
                    pending = PendingCleanup(
                        "清理主题残留？",
                        "只删当前主题没在用的旧文件，正在用的背景/壁纸不动。",
                    ) { viewModel.cleanOrphanThemeFiles() }
                },
            )
        }

        (current.crashLogCount > 0).takeIf { it }?.let { _ ->
            SettingsSectionTitle("崩溃日志占用")
            StorageRow(
                title = "崩溃日志",
                detail = "${current.crashLogCount} 份 · " +
                    formatSettingsBytes(current.crashLogBytes),
                actionLabel = "清空",
                onAction = {
                    pending = PendingCleanup(
                        "清空崩溃日志？",
                        "删除全部崩溃日志；分享/查看在「关于 → 崩溃日志」。",
                    ) { viewModel.clearCrashLogs() }
                },
            )
        }
    } ?: SettingsNote("正在统计…")

    message?.let { text ->
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.accent,
            modifier = Modifier.padding(vertical = 6.dp),
        )
        LaunchedEffect(text) {
            kotlinx.coroutines.delay(4_000)
            viewModel.consumeMessage()
        }
    }

    pending?.let { item ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(item.title) },
            text = { Text(item.body) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    item.action()
                }) { Text("确认", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun StorageRow(
    title: String,
    detail: String,
    actionLabel: String,
    enabled: Boolean = true,
    onAction: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackground,
            )
        }
        TextButton(onClick = onAction, enabled = enabled) { Text(actionLabel) }
    }
}
