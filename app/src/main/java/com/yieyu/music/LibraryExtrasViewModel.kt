package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.BackupException
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.ImportedPlaylist
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlaylistImportException
import com.yieyu.core.domain.repository.PlaylistImportRepository
import com.yieyu.core.domain.util.PlaylistImportLink
import com.yieyu.core.domain.util.PlaylistImportLinkParser
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 歌单导入的界面状态：粘贴 → 拉取中 → 预览确认 → 完成/失败 */
sealed interface PlaylistImportUiState {
    data object Idle : PlaylistImportUiState
    data object Loading : PlaylistImportUiState
    data class Preview(val imported: ImportedPlaylist) : PlaylistImportUiState
    data class Failed(val reason: String) : PlaylistImportUiState
}

/**
 * 资料库扩展（听歌统计 / 智能歌单 / 备份恢复 / 歌单导入）的 ViewModel。
 *
 * 入口都在资料库页，不进设置页（设置页有别的工作在并行改）。
 */
@HiltViewModel
class LibraryExtrasViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val stats: ListeningStatsRepository,
    private val backup: BackupRepository,
    private val playlistImport: PlaylistImportRepository,
) : ViewModel() {

    val playbackState: StateFlow<PlaybackState> = player.state
    val librarySnapshot: StateFlow<LibrarySnapshot> = library.snapshot
    val statsSnapshot: StateFlow<ListeningStatsSnapshot> = stats.snapshot

    fun playFrom(list: List<Song>, song: Song) = player.play(song, list)

    /** 播放全部：从第一首开始，队列就是这份列表 */
    fun playAll(list: List<Song>) {
        list.firstOrNull()?.let { player.play(it, list) }
    }

    fun toggleFavorite(song: Song) = library.toggleFavorite(song)

    fun clearStats() = stats.clear()

    // ---------------------------------------------------------- 智能歌单

    fun recentlyMostPlayed(): List<Song> = SmartPlaylists.recentlyMostPlayed(
        stats = stats.snapshot.value,
        snapshot = library.snapshot.value,
        nowMs = System.currentTimeMillis(),
    )

    fun randomRoam(): List<Song> = SmartPlaylists.randomRoam(library.snapshot.value)

    fun byPlatform(platform: MusicPlatform): List<Song> =
        SmartPlaylists.byPlatform(library.snapshot.value, platform)

    fun platformCounts(): Map<MusicPlatform, Int> =
        SmartPlaylists.platformCounts(library.snapshot.value)

    // ---------------------------------------------------------- 备份恢复

    /** 备份全文；文件写入（SAF）由界面层拿 Uri 后完成 */
    fun exportBackupText(): String = backup.exportText()

    /** 解析校验并返回预览；失败返回人话原因（不抛给界面） */
    fun previewBackup(text: String): Result<BackupPreview> = try {
        Result.success(backup.previewImport(text))
    } catch (e: BackupException) {
        Result.failure(e)
    }

    fun applyBackup(strategy: BackupImportStrategy): Result<Unit> = try {
        backup.applyImport(strategy)
        Result.success(Unit)
    } catch (e: BackupException) {
        Result.failure(e)
    }

    fun discardBackup() = backup.discardImport()

    // ---------------------------------------------------------- 歌单导入

    private val _importState =
        MutableStateFlow<PlaylistImportUiState>(PlaylistImportUiState.Idle)
    val importState: StateFlow<PlaylistImportUiState> = _importState.asStateFlow()

    private var importJob: Job? = null

    /**
     * 解析粘贴内容并拉取歌单预览。[bareIdPlatform] 是用户为纯数字 id 选的平台。
     * 短链先跟一次跳转再解析。失败原因如实进 [PlaylistImportUiState.Failed]。
     */
    fun fetchImport(text: String, bareIdPlatform: MusicPlatform) {
        importJob?.cancel()
        importJob = viewModelScope.launch {
            _importState.value = PlaylistImportUiState.Loading
            try {
                val target = when (val parsed = PlaylistImportLinkParser.parse(text)) {
                    is PlaylistImportLink.Parsed -> parsed.platform to parsed.playlistId
                    is PlaylistImportLink.BareId -> bareIdPlatform to parsed.playlistId
                    is PlaylistImportLink.ShortLink -> {
                        val finalUrl = playlistImport.resolveShortLink(parsed.url)
                        when (val reparsed = PlaylistImportLinkParser.parseUrl(finalUrl)) {
                            is PlaylistImportLink.Parsed ->
                                reparsed.platform to reparsed.playlistId
                            else -> throw PlaylistImportException(
                                "短链跳转后不是歌单页，换完整链接再试",
                            )
                        }
                    }
                    is PlaylistImportLink.Invalid ->
                        throw PlaylistImportException(parsed.reason)
                }
                val imported = playlistImport.fetch(target.first, target.second)
                if (imported.songs.isEmpty()) {
                    throw PlaylistImportException(
                        "歌单「${imported.name}」里没有能导入的歌曲" +
                            if (imported.declaredTrackCount > 0) {
                                "（平台报 ${imported.declaredTrackCount} 首，可能已下架或需登录）"
                            } else {
                                ""
                            },
                    )
                }
                _importState.value = PlaylistImportUiState.Preview(imported)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PlaylistImportException) {
                _importState.value = PlaylistImportUiState.Failed(
                    e.message ?: "导入失败",
                )
            } catch (e: Exception) {
                _importState.value = PlaylistImportUiState.Failed(
                    "导入失败：${e.message ?: "网络错误"}",
                )
            }
        }
    }

    /**
     * 确认导入：建本地歌单并批量加入。重名自动加序号后缀，不覆盖已有歌单。
     * 返回提示文案；不在预览态返回 null。
     */
    fun confirmImport(): String? {
        val imported = (_importState.value as? PlaylistImportUiState.Preview)?.imported
            ?: return null
        val existingNames = library.playlists.map { it.name }.toSet()
        var name = imported.name.trim().ifBlank { "导入的歌单" }
        if (name in existingNames) {
            var suffix = 2
            while ("$name ($suffix)" in existingNames) suffix++
            name = "$name ($suffix)"
        }
        val created = library.createPlaylist(name)
        if (created == null) {
            _importState.value = PlaylistImportUiState.Failed(
                "创建本地歌单失败：歌单数量可能已达上限",
            )
            return null
        }
        val added = library.addAllToPlaylist(created.id, imported.songs)
        _importState.value = PlaylistImportUiState.Idle
        return buildString {
            append("已导入「$name」· $added 首")
            if (imported.missingCount > 0) {
                append("（${imported.missingCount} 首没拿到，可能已下架或超过上限）")
            }
            if (imported.platform == MusicPlatform.QQ) {
                append("。QQ 歌曲当前解析被拒，暂时播不了")
            }
        }
    }

    fun resetImport() {
        importJob?.cancel()
        _importState.value = PlaylistImportUiState.Idle
    }
}
