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
import com.yieyu.core.domain.repository.ShareImportRepository
import com.yieyu.core.domain.util.PlaylistImportLink
import com.yieyu.core.domain.util.PlaylistShareCodec
import com.yieyu.core.domain.util.PlaylistImportLinkParser
import com.yieyu.core.domain.util.ShareImportLink
import com.yieyu.core.domain.util.ShareImportLinkParser
import com.yieyu.core.network.backup.LxImportData
import com.yieyu.core.network.backup.LxPlaylistImport
import com.yieyu.core.network.backup.LxPlaylistImportException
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

/** LX 文件导入的界面状态：选文件/粘贴 JSON → 预览确认 → 同步合并 */
sealed interface LxImportUiState {
    data object Idle : LxImportUiState
    data class Preview(val data: LxImportData) : LxImportUiState
    data class Failed(val reason: String) : LxImportUiState
}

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
    private val shareImport: ShareImportRepository,
    diaryStore: ListeningDiaryStore,
) : ViewModel() {

    /** 听歌日记条目（心情日历数据源，只存本机） */
    val diaryEntries: StateFlow<List<com.yieyu.core.domain.model.DiaryEntry>> =
        diaryStore.entries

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
     * 解析粘贴/分享内容并拉取预览：番茄分享单曲走分享导入，
     * 其余走歌单导入。[bareIdPlatform] 是用户为纯数字 id 选的平台。
     * 短链先跟一次跳转再解析。失败原因如实进 [PlaylistImportUiState.Failed]。
     */
    fun fetchImport(text: String, bareIdPlatform: MusicPlatform) {
        importJob?.cancel()
        importJob = viewModelScope.launch {
            _importState.value = PlaylistImportUiState.Loading
            try {
                // 本 App 的歌单分享码优先：本地解码不联网，歌曲引用跨平台保留，
                // 原平台播不了时播放层自动换源并标注实际来源
                if (PlaylistShareCodec.containsCode(text)) {
                    val decoded = PlaylistShareCodec.decode(text)
                        ?: throw PlaylistImportException(
                            "分享码校验不过，可能复制时少了一截，重新复制完整分享码再试",
                        )
                    _importState.value = PlaylistImportUiState.Preview(
                        ImportedPlaylist(
                            platform = decoded.songs.first().source,
                            playlistId = "share-code",
                            name = decoded.name,
                            declaredTrackCount = decoded.songs.size + decoded.skippedCount,
                            songs = decoded.songs,
                            note = "夜雨音乐分享码导入：歌曲保留各自平台引用，" +
                                "原平台播不了时自动匹配其他平台同曲，实际来源会标注。" +
                                if (decoded.skippedCount > 0) {
                                    "有 ${decoded.skippedCount} 首没认出来已跳过。"
                                } else {
                                    ""
                                },
                        ),
                    )
                    return@launch
                }
                // LX 导出的 JSON 粘贴进来也认（单歌单/全部数据备份），
                // 本地解析不联网，预览确认后同步合并
                if (LxPlaylistImport.looksLikeLxJson(text)) {
                    previewLxImport(text.toByteArray(Charsets.UTF_8))
                    return@launch
                }
                // 分享单曲优先：番茄链接在歌单解析器里只会得到「认不出"
                val share = ShareImportLinkParser.parse(text)
                if (share is ShareImportLink.FanqieSong) {
                    val imported = shareImport.fetchFanqieSong(
                        url = share.url,
                        textTitle = share.textTitle,
                        textArtist = share.textArtist,
                    )
                    _importState.value = PlaylistImportUiState.Preview(imported)
                    return@launch
                }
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
            if (imported.isSingleSong) {
                append("。播放时自动匹配其他平台同曲音源")
            }
        }
    }

    /** 预览态直接播放（分享单曲：播放走跨平台换源，实际来源界面标注） */
    fun playPreview() {
        val imported = (_importState.value as? PlaylistImportUiState.Preview)?.imported
            ?: return
        val first = imported.songs.firstOrNull() ?: return
        player.play(first, imported.songs)
    }

    /** 预览态收藏单曲（分享单曲不必先建歌单）；返回提示文案 */
    fun favoritePreview(): String? {
        val imported = (_importState.value as? PlaylistImportUiState.Preview)?.imported
            ?: return null
        val song = imported.songs.firstOrNull() ?: return null
        val wasFavorite = library.snapshot.value.favorites.any {
            it.source == song.source && it.id == song.id
        }
        if (!wasFavorite) library.toggleFavorite(song)
        _importState.value = PlaylistImportUiState.Idle
        return if (wasFavorite) {
            "「${song.title}」已在收藏里了"
        } else {
            "已收藏「${song.title}」，播放时自动匹配其他平台同曲音源"
        }
    }

    fun resetImport() {
        importJob?.cancel()
        _importState.value = PlaylistImportUiState.Idle
    }

    // ---------------------------------------------------------- LX 文件导入

    private val _lxImportState =
        MutableStateFlow<LxImportUiState>(LxImportUiState.Idle)
    val lxImportState: StateFlow<LxImportUiState> = _lxImportState.asStateFlow()

    /**
     * 解析 LX 导出文件（.json/.lxmc 单歌单或全部数据备份）进预览态。
     * 解析是纯本地计算，大文件请在 IO 线程调用（界面层已如此）。
     */
    fun previewLxImport(bytes: ByteArray, fallbackName: String = "LX 导入歌单") {
        _lxImportState.value = try {
            LxImportUiState.Preview(LxPlaylistImport.parse(bytes, fallbackName))
        } catch (e: LxPlaylistImportException) {
            LxImportUiState.Failed(e.message ?: "LX 文件导入失败")
        }
    }

    /**
     * 确认同步合并：收藏取并集、同名歌单合并曲目、新歌单才新建，
     * 不覆盖/删除本机已有内容。返回提示文案；不在预览态返回 null。
     */
    fun confirmLxImport(): String? {
        val data = (_lxImportState.value as? LxImportUiState.Preview)?.data
            ?: return null
        val outcome = LxPlaylistImport.mergeInto(library.snapshot.value, data)
        library.replaceSnapshot(outcome.snapshot)
        _lxImportState.value = LxImportUiState.Idle
        return buildString {
            append("LX 同步完成")
            if (outcome.createdPlaylists > 0) {
                append(" · 新建歌单 ${outcome.createdPlaylists} 个")
            }
            if (outcome.mergedPlaylists > 0) {
                append(" · 合并同名歌单 ${outcome.mergedPlaylists} 个")
            }
            append(" · 新增歌曲 ${outcome.addedSongs} 首")
            if (outcome.addedFavorites > 0) {
                append(" · 新增收藏 ${outcome.addedFavorites} 首")
            }
            if (outcome.skippedPlaylists > 0) {
                append("（${outcome.skippedPlaylists} 个歌单因数量上限没建）")
            }
            if (data.unsupportedCount > 0) {
                append("（${data.unsupportedCount} 首咪咕/本地来源已跳过）")
            }
            if (data.skippedCount > 0) {
                append("（${data.skippedCount} 首字段残缺已跳过）")
            }
        }
    }

    fun resetLxImport() {
        _lxImportState.value = LxImportUiState.Idle
    }
}
