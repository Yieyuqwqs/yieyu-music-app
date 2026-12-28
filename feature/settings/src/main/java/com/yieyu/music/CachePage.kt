package com.yieyu.music

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.yieyu.core.ui.LocalYieYuTokens
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.AppPrefs


@Composable
internal fun CachePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onClearCacheRequest: () -> Unit,
    onDeleteDownloadsRequest: () -> Unit,
    externalPages: SettingsExternalPages = SettingsExternalPages(),
) {
    val usage = state.cacheUsage
    val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
    val limitOptions = listOf(0, 100, 300, 500, 1024)
    SettingRows(
        listOf(
            // 占用还没统计出来时整段不渲染，不留一个孤标题
            SettingRow.Title(
                id = "cache.usage.title",
                text = "缓存占用",
                visible = usage != null,
            ),
            SettingRow.Custom(id = "cache.usage.custom", visible = usage != null) {
                usage?.let { current ->
                    SettingRows(
                        listOf(
                            SettingRow.Info(
                                id = "cache.playback.info",
                                label = "播放缓存",
                                value = "${formatSettingsBytes(current.playbackBytes)}" +
                                    "（流式播放无磁盘缓存）",
                            ),
                            SettingRow.Custom(id = "cache.urlcache.custom") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "播放链接缓存",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = LocalYieYuTokens.current.onBackground,
                                        )
                                        SettingsNote(
                                            "内存中现有 ${state.cachedUrls} 条" +
                                                "（直链寿命按分钟算，超时自动重新解析）",
                                        )
                                    }
                                    TextButton(onClick = viewModel::clearUrlCache) {
                                        Text("清空")
                                    }
                                }
                            },
                            SettingRow.Message(
                                id = "cache.urlcache.message",
                                state = state,
                                anchor = SettingsMessageAnchor.URL_CACHE,
                            ),
                            SettingRow.Info(
                                id = "cache.smart.info",
                                label = "智能离线缓存",
                                value = "${formatSettingsBytes(current.smartBytes)}" +
                                    "（在下载页「智能缓存」板块管理）",
                            ),
                            SettingRow.Info(
                                id = "cache.cover.info",
                                label = "封面缓存",
                                value = formatSettingsBytes(current.coverBytes),
                            ),
                            SettingRow.Info(
                                id = "cache.download.info",
                                label = "下载文件",
                                value = "${formatSettingsBytes(current.downloadBytes)} · " +
                                    "${current.downloadFileCount} 个文件",
                            ),
                            SettingRow.Info(
                                id = "cache.other.info",
                                label = "其他缓存",
                                value = formatSettingsBytes(current.otherBytes),
                            ),
                            SettingRow.Info(
                                id = "cache.total.info",
                                label = "可清理缓存合计",
                                value = formatSettingsBytes(current.totalCacheBytes),
                            ),
                            SettingRow.Note(
                                id = "cache.active.note",
                                text = "${current.activeDownloadCount} 个下载排队/进行中/暂停中，" +
                                    "清理不会碰它们的文件",
                                visible = current.activeDownloadCount > 0,
                            ),
                        ),
                    )
                }
            },
            SettingRow.Title(id = "cache.clean.title", text = "缓存清理"),
            SettingRow.Actions(
                id = "cache.clean.actions",
                actions = listOf(
                    SettingAction(
                        label = "清理缓存",
                        onClick = onClearCacheRequest,
                        enabled = !state.clearingCache,
                        busy = state.clearingCache,
                        busyLabel = "清理中…",
                        style = SettingActionStyle.BUTTON,
                        tertiary = true,
                    ),
                    SettingAction(
                        label = "删除已完成下载",
                        onClick = onDeleteDownloadsRequest,
                        enabled = !state.deletingDownloads &&
                            (state.cacheUsage?.finishedDownloadCount ?: 0) > 0,
                        busy = state.deletingDownloads,
                        busyLabel = "删除中…",
                    ),
                ),
            ),
            SettingRow.Note(
                id = "cache.clean.note",
                text = "清理缓存 = 链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史，" +
                    "不删下载文件；删下载文件单独确认，只删已完成的",
            ),
            SettingRow.Message(
                id = "cache.clean.message",
                state = state,
                anchor = SettingsMessageAnchor.CACHE,
            ),
            SettingRow.Title(id = "cache.limit.title", text = "缓存上限"),
            SettingRow.Segmented(
                id = "cache.limit.segmented",
                options = listOf("不限", "100MB", "300MB", "500MB", "1GB"),
                selectedIndex = limitOptions.indexOf(appPrefs.cacheLimitMb)
                    .coerceAtLeast(0),
                onSelect = { index -> viewModel.onCacheLimitMb(limitOptions[index]) },
            ),
            SettingRow.Note(
                id = "cache.limit.note",
                text = "上限只管可清理缓存（封面/图片/其他），不含下载文件。" +
                    "改完立即执行淘汰，之后每次启动也会自动执行一次：" +
                    "先删最旧的其他缓存，还超就整清图片/封面缓存（保留当前曲封面）。" +
                    "播放是流式无磁盘缓存，不占这份上限。",
            ),
            SettingRow.Info(
                id = "cache.limit.info",
                label = "当前 / 上限",
                value = "${formatSettingsBytes(usage?.totalCacheBytes ?: 0L)} / " +
                    "${appPrefs.cacheLimitMb}MB",
                visible = appPrefs.cacheLimitMb > 0 && usage != null,
            ),
            // 字体/视频壁纸/主题残留/崩溃日志的占用与清理（filesDir，与缓存分开管）
            SettingRow.Custom(id = "cache.storage.custom") { StorageCleanupSection() },
            SettingRow.Title(id = "cache.web.title", text = "网页数据"),
            SettingRow.Note(
                id = "cache.web.note",
                text = "网页数据：平台登录的 Cookie 加密存在本机，清缓存不会清登录态；" +
                    "要清某个平台的登录数据，在「平台账号登录」里退出登录即彻底删除。",
            ),
        ),
    )
}
