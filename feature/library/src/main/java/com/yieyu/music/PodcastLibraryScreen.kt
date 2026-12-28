package com.yieyu.music

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.PodcastEntry
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.data.PodcastStore
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.rememberRetainedLazyListState
import com.yieyu.core.ui.formatDuration
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.player.LocalSong
import com.yieyu.core.player.LocalMusicViewModel

/** 已下载完成、可当播客听的一集 */
data class DownloadedEpisode(
    val song: Song,
    val documentUri: String,
)

data class PodcastLibraryState(
    val entries: List<PodcastEntry> = emptyList(),
    val downloaded: List<DownloadedEpisode> = emptyList(),
    val message: String? = null,
)

/** 播客 / 有声书资料库页的 VM：继续听列表（PodcastStore）+已下载内容入口。点任意一集：先开播客模式再播放，
 * 进度续播由播放器按记录自动 seek。 */
@HiltViewModel
class PodcastLibraryViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val podcastStore: PodcastStore,
    private val downloads: DownloadRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(PodcastLibraryState())
    val state: StateFlow<PodcastLibraryState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            podcastStore.entries.collect { entries ->
                _state.update {
                    it.copy(entries = entries.sortedByDescending { e -> e.updatedAtMs })
                }
            }
        }
        refreshDownloaded()
    }

    fun refreshDownloaded() {
        viewModelScope.launch(Dispatchers.IO) {
            val doneTasks = downloads.tasks.value
                .filter { it.state == DownloadState.DONE }
            val filesByTask = downloads.downloadedFiles()
                .filter { it.exists && it.documentUri != null }
                .associateBy { it.taskId }
            val episodes = doneTasks.mapNotNull { task ->
                val uri = filesByTask[task.id]?.documentUri ?: return@mapNotNull null
                DownloadedEpisode(task.song, uri)
            }
            _state.update { it.copy(downloaded = episodes) }
        }
    }

    /** 继续听一集（条目里的本地文件） */
    fun continueEntry(entry: PodcastEntry) {
        ensurePodcastMode()
        player.play(
            Song(
                id = entry.songId,
                title = entry.title,
                artist = entry.artist,
                durationMs = entry.durationMs,
            ),
        )
    }

    /** 播已下载的一集（用下载文件当本地源，进度/书签/章节都可用） */
    fun playDownloaded(episode: DownloadedEpisode) {
        ensurePodcastMode()
        player.play(
            episode.song.copy(
                id = LOCAL_SONG_ID_PREFIX + episode.documentUri,
            ),
        )
    }

    /** 播本地列表里的一集（队列带上整个本地列表，可连播下一集） */
    fun playLocal(songs: List<LocalSong>, index: Int) {
        val target = songs.getOrNull(index) ?: return
        ensurePodcastMode()
        player.play(target.toSong(), songs.map { it.toSong() })
    }

    fun removeEntry(entry: PodcastEntry) {
        podcastStore.removeEntry(entry.songId)
        _state.update { it.copy(message = "已删除「${entry.title}」的收听记录") }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    private fun ensurePodcastMode() {
        player.state.value.podcastMode.takeUnless { it }?.let {
            player.setPodcastMode(enabled = true, skipSilence = true)
        }
    }
}

/** 播客 / 有声书页（资料库工具）：继续听 / 已下载 / 本地文件三小节。本地文件列表与本地音乐共用同一份扫描结果，
 * 不另扫一遍。 */
@Composable
fun PodcastLibraryPage(
    viewModel: PodcastLibraryViewModel = hiltViewModel(),
    localMusicViewModel: LocalMusicViewModel = hiltViewModel(),
    onMessage: (String) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val localState by localMusicViewModel.state.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    var deleteCandidate by remember { mutableStateOf<PodcastEntry?>(null) }

    LaunchedEffect(Unit) { viewModel.refreshDownloaded() }
    LaunchedEffect(state.message) {
        state.message?.let {
            onMessage(it)
            viewModel.consumeMessage()
        }
    }

    LazyColumn(
        state = rememberRetainedLazyListState("library:podcast"),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            Text(
                text = "播客模式：跳过静音、倍速保清晰、每集记住听到哪。" +
                    "书签与章节在播放页「更多 > 播放」里加。" +
                    "只对本地文件与已下载内容记进度。",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
        }

        item { SectionTitle("继续听") }
        state.entries.isEmpty().takeIf { it }?.let {
            item {
                HintText("还没有收听记录。从下面选一集开始听，进度会自动记。")
            }
        }
        items(state.entries, key = { it.songId }) { entry ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.continueEntry(entry) }
                    .padding(vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = entry.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            // 副标题段落表：空段落不入表，拼出来与逐段 append 一致
                            text = listOfNotNull(
                                entry.artist.takeIf { it.isNotBlank() }
                                    ?.let { "$it · " },
                                when {
                                    entry.finished -> "已听完，点按重听"
                                    entry.progressMs > 0L ->
                                        "听到 " + formatDuration(entry.progressMs) +
                                            entry.durationMs.takeIf { it > 0L }
                                                ?.let { " / " + formatDuration(it) }
                                                .orEmpty()
                                    else -> "还没开始"
                                },
                                " · ${entry.bookmarks.size} 个书签"
                                    .takeIf { entry.bookmarks.isNotEmpty() },
                                " · ${entry.chapters.size} 个手动章节"
                                    .takeIf { entry.chapters.isNotEmpty() },
                            ).joinToString(""),
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onBackgroundVariant,
                        )
                    }
                    TextButton(onClick = { deleteCandidate = entry }) {
                        Text("删记录")
                    }
                }
                (entry.durationMs > 0L && !entry.finished)
                    .takeIf { it }?.let {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(
                                tokens.onBackgroundVariant.copy(alpha = 0.18f),
                            ),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(entry.progressFraction)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(tokens.accent),
                        )
                    }
                }
            }
        }

        item { SectionTitle("已下载") }
        state.downloaded.isEmpty().takeIf { it }?.let {
            item {
                HintText("没有已下载完成的内容。下载好的歌/节目会出现在这里。")
            }
        }
        items(state.downloaded, key = { it.documentUri }) { episode ->
            EpisodeRow(
                title = episode.song.title,
                subtitle = episode.song.artist +
                    episode.song.durationMs.takeIf { it > 0L }
                        ?.let { " · " + formatDuration(it) }.orEmpty(),
                onClick = { viewModel.playDownloaded(episode) },
            )
        }

        item { SectionTitle("本地文件") }
        localState.songs.isEmpty().takeIf { it }?.let {
            item {
                HintText(
                    "本地列表是空的。去「设置 > 本地音乐」选目录扫描，" +
                        "或用文件管理器打开音频文件后会出现在这里。",
                )
            }
        }
        items(
            localState.songs,
            key = { it.uri },
        ) { localSong ->
            val index = localState.songs.indexOf(localSong)
            EpisodeRow(
                title = localSong.title,
                subtitle = localSong.artist +
                    localSong.durationMs.takeIf { it > 0L }
                        ?.let { " · " + formatDuration(it) }.orEmpty(),
                onClick = { viewModel.playLocal(localState.songs, index) },
            )
        }
    }

    deleteCandidate?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("删除收听记录") },
            text = {
                Text(
                    "删除「${entry.title}」的进度、书签与手动章节？" +
                        "文件本身不动。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.removeEntry(entry)
                    deleteCandidate = null
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = LocalYieYuTokens.current.onBackgroundVariant,
        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
    )
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = LocalYieYuTokens.current.onBackgroundVariant,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

@Composable
private fun EpisodeRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
        subtitle.takeIf { it.isNotBlank() }?.let { shown ->
            Text(
                text = shown,
                style = MaterialTheme.typography.bodySmall,
                color = LocalYieYuTokens.current.onBackgroundVariant,
            )
        }
    }
}
