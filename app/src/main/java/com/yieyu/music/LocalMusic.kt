package com.yieyu.music

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.LOCAL_SONG_ID_PREFIX
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.audio.DsdFormat
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 本地歌曲一条：[uri] 是 SAF 授权过的 content Uri，重启后靠持久授权继续可播 */
data class LocalSong(
    val uri: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long,
    val sizeBytes: Long,
    val coverPath: String? = null,
    /** 内嵌年份标签（时光机用）；文件没写为 null，不猜 */
    val releaseYear: Int? = null,
) {
    fun toSong(): Song = Song(
        id = LOCAL_SONG_ID_PREFIX + uri,
        title = title,
        artist = artist,
        album = album,
        coverUrl = coverPath?.let { Uri.fromFile(File(it)).toString() },
        durationMs = durationMs,
        releaseYear = releaseYear,
    )
}

data class LocalMusicState(
    val songs: List<LocalSong> = emptyList(),
    /** 已授权扫描的目录标签；null = 还没选目录 */
    val dirLabel: String? = null,
    val scanning: Boolean = false,
    val message: String? = null,
)

/**
 * 本地音乐：只扫用户用系统目录选择器亲手授权的那一个目录（SAF 持久授权），
 * 不申请存储权限、不扫全盘媒体库、不碰授权目录之外的任何文件。
 * 扫描结果（标题/歌手/专辑/时长/内嵌封面）缓存落盘，重启不用重扫；
 * 过滤（最短时长/仅无损）在展示与播放队列上生效，改过滤不重扫。
 * 单文件打开（文件管理器点音频 / 设置页选文件）与扫描列表合并成同一份。
 */
@HiltViewModel
class LocalMusicViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val player: MusicPlayer,
) : ViewModel() {

    private val prefs = context.getSharedPreferences("local_music", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        LocalMusicState(
            songs = loadSongs(),
            dirLabel = prefs.getString(KEY_DIR_LABEL, null),
        ),
    )
    val state: StateFlow<LocalMusicState> = _state.asStateFlow()

    /** 过滤后的列表（展示与播放队列共用同一份，所见即所播） */
    fun visibleSongs(prefsState: AppPrefsState): List<LocalSong> =
        _state.value.songs.filter { song ->
            song.durationMs >= prefsState.localMinDurationSec * 1000L &&
                (!prefsState.localLosslessOnly || isLossless(song.uri))
        }

    fun scanDirectory(treeUri: Uri) {
        if (_state.value.scanning) return
        // 持久授权：重启后仍可读这个目录，不用每次重选
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }.isSuccess
        val label = treeUri.lastPathSegment?.substringAfterLast(':') ?: "已选择目录"
        prefs.edit()
            .putString(KEY_DIR_URI, treeUri.toString())
            .putString(KEY_DIR_LABEL, label)
            .apply()
        _state.update {
            it.copy(
                dirLabel = label,
                scanning = true,
                message = if (taken) null else
                    "系统没有授予长期读取权限，重启 App 后可能需要重选目录",
            )
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { scanTree(treeUri) }
            }
            result.onSuccess { scanned ->
                // 扫描结果为准：本目录下没再扫到的歌就是已消失，重扫即移除；
                // 目录外的（单文件打开/别的目录）保留。扫描歌的 uri 形如
                // <treeUri>/document/<docId>，据此前缀区分来源。
                // 扫满上限是截断不是全量，分不清消失与没扫到，此时不清理。
                val treePrefix = treeUri.toString().trimEnd('/') + "/document/"
                val scannedUris = scanned.map { it.uri }.toSet()
                val truncated = scanned.size >= MAX_SONGS
                val kept = _state.value.songs.filter { song ->
                    song.uri !in scannedUris &&
                        (truncated || !song.uri.startsWith(treePrefix))
                }
                val removed = _state.value.songs.count { song ->
                    !truncated && song.uri.startsWith(treePrefix) &&
                        song.uri !in scannedUris
                }
                val merged = (scanned + kept)
                    .sortedBy { it.title.lowercase() }
                saveSongs(merged)
                _state.update {
                    it.copy(
                        songs = merged,
                        scanning = false,
                        message = "扫描完成：目录里找到 ${scanned.size} 首音频" +
                            removed.takeIf { count -> count > 0 }
                                ?.let { count -> "，已移除目录里消失的 $count 首" }
                                .orEmpty(),
                    )
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                _state.update {
                    it.copy(
                        scanning = false,
                        message = "扫描失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun rescan() {
        val uri = prefs.getString(KEY_DIR_URI, null)?.let(Uri::parse)
        if (uri == null) {
            _state.update { it.copy(message = "还没有选择扫描目录") }
            return
        }
        scanDirectory(uri)
    }

    fun clearDirectory() {
        val uri = prefs.getString(KEY_DIR_URI, null)?.let(Uri::parse)
        if (uri != null) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        prefs.edit().remove(KEY_DIR_URI).remove(KEY_DIR_LABEL).apply()
        _state.update { it.copy(dirLabel = null, message = "已取消目录授权（列表保留，可手动清空）") }
    }

    /** 打开单个音频文件：读元数据、并入列表、立即播放 */
    fun openFile(uri: Uri, playNow: Boolean = true) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        viewModelScope.launch {
            val song = withContext(Dispatchers.IO) {
                runCatching { readMetadata(uri, LocalSongReader.displayName(context, uri), -1L) }.getOrNull()
            }
            if (song == null) {
                _state.update { it.copy(message = "这个文件读不出来（可能不是音频或已损坏）") }
                return@launch
            }
            val merged = (listOf(song) + _state.value.songs.filter { it.uri != song.uri })
            saveSongs(merged)
            _state.update { it.copy(songs = merged, message = "已加入本地列表：${song.title}") }
            if (playNow) player.play(song.toSong(), merged.map { it.toSong() })
        }
    }

    fun playAt(visible: List<LocalSong>, index: Int) {
        val target = visible.getOrNull(index) ?: return
        player.play(target.toSong(), visible.map { it.toSong() })
    }

    fun remove(song: LocalSong) {
        val next = _state.value.songs.filter { it.uri != song.uri }
        saveSongs(next)
        _state.update { it.copy(songs = next) }
    }

    fun clearList() {
        saveSongs(emptyList())
        _state.update { it.copy(songs = emptyList(), message = "本地列表已清空（文件本身未动）") }
    }

    fun consumeMessage() = _state.update { it.copy(message = null) }

    // ---------------------------------------------------------------- 扫描

    private fun scanTree(treeUri: Uri): List<LocalSong> {
        val found = mutableListOf<LocalSong>()
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        walk(treeUri, rootDocId, depth = 0, found)
        return found
    }

    private fun walk(
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        out: MutableList<LocalSong>,
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_SONGS) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            parentDocId,
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)
            ?.use { cursor ->
                while (cursor.moveToNext() && out.size < MAX_SONGS) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2).orEmpty()
                    val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                    when {
                        mime == DocumentsContract.Document.MIME_TYPE_DIR ->
                            walk(treeUri, docId, depth + 1, out)
                        isAudio(name, mime) -> {
                            val uri = DocumentsContract
                                .buildDocumentUriUsingTree(treeUri, docId)
                            readMetadata(uri, name, size)?.let { out += it }
                        }
                    }
                }
            }
    }

    private fun readMetadata(uri: Uri, fallbackName: String, sizeBytes: Long): LocalSong? =
        LocalSongReader.read(context, uri, fallbackName, sizeBytes)

    // ---------------------------------------------------------------- 持久化

    private fun loadSongs(): List<LocalSong> {
        val raw = prefs.getString(KEY_SONGS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            // 逐条容错：一条坏数据只丢那一条，不能整份本地列表变空
            (0 until array.length()).mapNotNull { i ->
                runCatching {
                    val o = array.getJSONObject(i)
                    LocalSong(
                        uri = o.getString("uri"),
                        title = o.getString("title"),
                        artist = o.optString("artist", "未知歌手"),
                        album = o.optString("album").takeIf { it.isNotEmpty() },
                        durationMs = o.optLong("durationMs"),
                        sizeBytes = o.optLong("sizeBytes", -1L),
                        coverPath = o.optString("coverPath")
                            .takeIf { it.isNotEmpty() },
                        releaseYear = o.optInt("releaseYear", 0)
                            .takeIf { it in 1900..2100 },
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun saveSongs(songs: List<LocalSong>) {
        pruneOrphanCovers(songs)
        val array = JSONArray()
        songs.forEach { song ->
            array.put(
                JSONObject()
                    .put("uri", song.uri)
                    .put("title", song.title)
                    .put("artist", song.artist)
                    .put("album", song.album ?: "")
                    .put("durationMs", song.durationMs)
                    .put("sizeBytes", song.sizeBytes)
                    .put("coverPath", song.coverPath ?: "")
                    .put("releaseYear", song.releaseYear ?: 0),
            )
        }
        prefs.edit().putString(KEY_SONGS, array.toString()).apply()
    }

    /**
     * 删掉不再被列表引用的内嵌封面文件：移除/清空/重扫后旧封面
     * 以前永远留在 filesDir/local_covers 无人清理（存储清理页也不管它）。
     * 只删本目录文件；10 分钟内动过的不删，防并发扫描刚写的新封面
     * 还没进列表就被误删（与主题残留清理同口径）。
     */
    private fun pruneOrphanCovers(songs: List<LocalSong>) {
        val referenced = songs.mapNotNull { it.coverPath }
            .map { File(it).absolutePath }.toSet()
        val dir = File(context.filesDir, "local_covers")
        val freshBefore = System.currentTimeMillis() - ORPHAN_COVER_FRESH_MS
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                dir.listFiles()
                    ?.filter { file ->
                        file.isFile && file.absolutePath !in referenced &&
                            file.lastModified() < freshBefore
                    }
                    ?.forEach { it.delete() }
            }
        }
    }

    private companion object {
        const val ORPHAN_COVER_FRESH_MS = 10 * 60 * 1000L
        const val KEY_DIR_URI = "dir_uri"
        const val KEY_DIR_LABEL = "dir_label"
        const val KEY_SONGS = "songs"
        const val MAX_DEPTH = 8
        const val MAX_SONGS = 2000
        const val MAX_COVER_BYTES = 4 * 1024 * 1024

        val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus",
            "ape", "alac", "dsf", "dff", "wma", "aiff", "amr",
        )
        val LOSSLESS_EXTENSIONS = setOf("flac", "wav", "ape", "alac", "dsf", "dff", "aiff")

        fun extensionOf(uriOrName: String): String =
            Uri.decode(uriOrName).substringAfterLast('.', "")
                .substringBefore('?').lowercase()

        fun isAudio(name: String, mime: String): Boolean =
            mime.startsWith("audio/") || extensionOf(name) in AUDIO_EXTENSIONS

        fun isLossless(uri: String): Boolean =
            extensionOf(uri) in LOSSLESS_EXTENSIONS
    }
}

/** 单文件元数据读取（设置页打开文件与文件管理器 VIEW 共用同一份） */
object LocalSongReader {

    fun read(context: Context, uri: Uri, fallbackName: String, sizeBytes: Long): LocalSong? {
        // DSD（DSF/DFF）系统 MediaMetadataRetriever 读不了，走自研容器解析：
        // 时长/声道/采样率 + ID3/DIIN 标签尽力读取。损坏文件返回 null 不崩。
        if (DsdFormat.isDsdExtension(fallbackName)) {
            return readDsd(context, uri, fallbackName, sizeBytes)
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val title = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: fallbackName.substringBeforeLast('.')
            val artist = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() } ?: "未知歌手"
            val album = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.takeIf { it.isNotBlank() }
            val duration = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val year = com.yieyu.core.domain.model.TimeMachine.parseYearTag(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR),
            )
            LocalSong(
                uri = uri.toString(),
                title = title,
                artist = artist,
                album = album,
                durationMs = duration,
                sizeBytes = sizeBytes,
                coverPath = saveEmbeddedCover(context, retriever, uri),
                releaseYear = year,
            )
        } catch (_: Exception) {
            // 改了扩展名的 DSD：retriever 读不出时再按容器魔数试一次
            readDsd(context, uri, fallbackName, sizeBytes)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** DSD 元数据：只读头与标签区（随机访问），不把音频数据读进内存 */
    private fun readDsd(
        context: Context,
        uri: Uri,
        fallbackName: String,
        sizeBytes: Long,
    ): LocalSong? = runCatching {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: return null
        descriptor.use { pfd ->
            FileInputStream(pfd.fileDescriptor).channel.use { channel ->
                val (info, tags) = DsdFormat.probe(channel)
                LocalSong(
                    uri = uri.toString(),
                    title = tags.title.takeIf { it.isNotBlank() }
                        ?: fallbackName.substringBeforeLast('.'),
                    artist = tags.artist.takeIf { it.isNotBlank() } ?: "未知歌手",
                    album = tags.album.takeIf { it.isNotBlank() },
                    durationMs = info.durationMs,
                    sizeBytes = if (sizeBytes >= 0L) {
                        sizeBytes
                    } else {
                        runCatching { channel.size() }.getOrDefault(-1L)
                    },
                    coverPath = tags.coverBytes?.let { bytes ->
                        saveCoverBytes(context, uri, bytes)
                    },
                    releaseYear = tags.year.take(4).toIntOrNull()
                        ?.takeIf { it in 1900..2100 },
                )
            }
        }
    }.getOrNull()

    fun displayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried ?: uri.lastPathSegment?.substringAfterLast('/') ?: "本地音频"
    }

    private fun saveEmbeddedCover(
        context: Context,
        retriever: MediaMetadataRetriever,
        uri: Uri,
    ): String? {
        val bytes = runCatching { retriever.embeddedPicture }.getOrNull()
            ?: return null
        return saveCoverBytes(context, uri, bytes)
    }

    private fun saveCoverBytes(context: Context, uri: Uri, bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return null
        val dir = File(context.filesDir, "local_covers").apply { mkdirs() }
        val file = File(dir, "${uri.toString().hashCode().toString(16)}.img")
        if (!file.isFile) {
            runCatching { file.writeBytes(bytes) }.getOrNull() ?: return null
        }
        return file.absolutePath
    }
}
