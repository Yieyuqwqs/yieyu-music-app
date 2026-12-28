package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.DeadSongRepair
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.LyricFragment
import com.yieyu.core.domain.model.PacePlaylist
import com.yieyu.core.domain.model.PacePlaylistResult
import com.yieyu.core.domain.model.SmartPlaylists
import com.yieyu.core.domain.model.SmartRadioResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongAudioFeatures
import com.yieyu.core.domain.model.SongHealth
import com.yieyu.core.domain.model.TimeCapsule
import com.yieyu.core.domain.model.TimeCapsules
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.domain.repository.isLocalFile
import com.yieyu.core.domain.usecase.CrossSourceFinder
import com.yieyu.core.domain.usecase.LyricSearchFinder
import com.yieyu.core.domain.util.AudioFingerprint
import com.yieyu.core.domain.util.CrossSourceCandidate
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlayUrlProvider
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.sqrt
import com.yieyu.core.player.LocalSong

/** 歌词搜歌界面状态 */
data class LyricSearchUiState(
    val searching: Boolean = false,
    val result: LyricSearchFinder.Result? = null,
    val error: String? = null,
)

/** 一首失效检测条目 */
data class DeadSongItem(
    val song: Song,
    val health: SongHealth,
    /** 解析失败原因（人话）；可解析/跳过时为 null */
    val reason: String? = null,
    /** 换源候选；null = 还没找过 */
    val candidates: List<CrossSourceCandidate>? = null,
    val candidatesLoading: Boolean = false,
    /** 已按用户确认替换成的新歌 */
    val replacedBy: Song? = null,
)

data class DeadScanUiState(
    val scanning: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val items: List<DeadSongItem> = emptyList(),
    val scopeLabel: String = "",
    val message: String? = null,
)

/** 听歌识曲界面状态 */
sealed interface RecognitionUiState {
    data object Idle : RecognitionUiState
    data class Recording(val level: Float) : RecognitionUiState
    data class Matching(val done: Int, val total: Int) : RecognitionUiState
    data class Done(val outcome: RecognitionOutcome) : RecognitionUiState
    data class Failed(val message: String) : RecognitionUiState
}

/** C 线「发现与歌单智能」ViewModel：歌词搜歌 / 失效检测替换 /BPM 配速 / 时间胶囊 / 本
 * 地识曲 / 智能续播。 */
@HiltViewModel
class DiscoverySmartViewModel @Inject constructor(
    private val player: MusicPlayer,
    private val library: LibraryRepository,
    private val musicRepository: MusicRepository,
    private val playUrlProvider: PlayUrlProvider,
    private val capsuleStore: TimeCapsuleStore,
    private val smartRadio: SmartRadioController,
    private val recognition: LocalRecognition,
) : ViewModel() {

    val playbackState: StateFlow<PlaybackState> = player.state
    val librarySnapshot: StateFlow<LibrarySnapshot> = library.snapshot
    val capsules: StateFlow<List<TimeCapsule>> = capsuleStore.capsules
    val radioEnabled: StateFlow<Boolean> = smartRadio.enabled
    val radioLastExtension: StateFlow<SmartRadioExtension?> =
        smartRadio.lastExtension

    fun playFrom(list: List<Song>, song: Song) = player.play(song, list)

    fun playAll(list: List<Song>) {
        list.firstOrNull()?.let { player.play(it, list) }
    }

    fun toggleFavorite(song: Song) = library.toggleFavorite(song)

    /** 资料库并集（配速/续播/胶囊选歌共用） */
    fun pool(): List<Song> = SmartPlaylists.pool(library.snapshot.value)

    /** 把一批歌存成新歌单，返回提示文案 */
    fun saveAsPlaylist(name: String, songs: List<Song>): String {
        songs.isEmpty().takeIf { it }?.let { _ -> return "没有可保存的歌曲" }
        val existing = library.playlists.map { it.name }.toSet()
        val baseName = name.trim().ifBlank { "智能歌单" }
        // 重名序号序列：原名、(2)、(3)… 取第一个没被占的
        val finalName = (sequenceOf(baseName) +
            generateSequence(2) { it + 1 }.map { "$baseName ($it)" })
            .first { it !in existing }
        val created = library.createPlaylist(finalName)
            ?: return "创建歌单失败：歌单数量可能已达上限"
        val added = library.addAllToPlaylist(created.id, songs)
        return "已保存为歌单「$finalName」· $added 首"
    }

    // ---------------------------------------------------------- 歌词搜歌

    private val lyricFinder = LyricSearchFinder(
        searchByLyric = { platform, fragment ->
            musicRepository.searchByLyric(fragment, pageSize = 20, platform = platform)
        },
        lyricOf = { song ->
            runCatching { musicRepository.getLyric(song) }.getOrNull()
        },
    )

    private val _lyricState = MutableStateFlow(LyricSearchUiState())
    val lyricState: StateFlow<LyricSearchUiState> = _lyricState.asStateFlow()
    private var lyricJob: Job? = null

    fun searchByLyric(fragment: String) {
        val query = fragment.trim()
        LyricFragment.isSearchable(query).takeUnless { it }?.let { _ ->
            _lyricState.value = LyricSearchUiState(
                error = "歌词片段太短或太长：输入 ${LyricFragment.MIN_LENGTH}–" +
                    "${LyricFragment.MAX_LENGTH} 个字的片段（比如一整句副歌）",
            )
            return
        }
        lyricJob?.cancel()
        lyricJob = viewModelScope.launch {
            _lyricState.value = LyricSearchUiState(searching = true)
            try {
                val result = lyricFinder.find(query)
                _lyricState.value = LyricSearchUiState(result = result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _lyricState.value = LyricSearchUiState(
                    error = "搜索失败：${e.message ?: "网络错误"}",
                )
            }
        }
    }

    // ---------------------------------------------------------- 失效检测替换

    private val crossSourceFinder = CrossSourceFinder { platform, keyword ->
        musicRepository.search(keyword, page = 1, pageSize = 20, platform = platform)
    }

    private val _deadState = MutableStateFlow(DeadScanUiState())
    val deadState: StateFlow<DeadScanUiState> = _deadState.asStateFlow()
    private var deadJob: Job? = null

    /** 批量探活：逐首走完整解析链（直连/网关/自定义源按用户顺序，与真播放同一条链）取直链，成功=可解析，
     * 失败=疑似失效。 */
    fun scanDead(scopeLabel: String, songs: List<Song>) {
        deadJob?.cancel()
        val scoped = songs
            .filter { it.id.isNotBlank() }
            .distinctBy { it.source.name to it.id }
            .take(DEAD_MAX_SONGS)
        deadJob = viewModelScope.launch {
            _deadState.value = DeadScanUiState(
                scanning = true,
                total = scoped.size,
                scopeLabel = scopeLabel,
                message = "共 ${songs.size} 首，本次先检测前 $DEAD_MAX_SONGS 首"
                    .takeIf { songs.size > DEAD_MAX_SONGS },
            )
            val quality = player.state.value.quality
            val semaphore = Semaphore(DEAD_CONCURRENCY)
            val items = coroutineScope {
                scoped.map { song ->
                    async {
                        val item = semaphore.withPermit { probe(song, quality) }
                        _deadState.update { it.copy(done = it.done + 1) }
                        item
                    }
                }.awaitAll()
            }
            val deadCount = items.count { it.health == SongHealth.UNRESOLVABLE }
            _deadState.update {
                it.copy(
                    scanning = false,
                    items = items.sortedBy { item ->
                        when (item.health) {
                            SongHealth.UNRESOLVABLE -> 0
                            SongHealth.PLAYABLE -> 1
                            else -> 2
                        }
                    },
                    message = buildString {
                        append("检测了 ${items.size} 首：")
                        append("可解析 ${items.count { i -> i.health == SongHealth.PLAYABLE }} 首，")
                        append("疑似失效 $deadCount 首")
                        val skipped = items.size - deadCount -
                            items.count { i -> i.health == SongHealth.PLAYABLE }
                        append(
                            "，跳过 $skipped 首（本地/无直连）"
                                .takeIf { skipped > 0 }.orEmpty(),
                        )
                        append(
                            "。解析失败也可能是付费/登录/网络原因，替换前请逐首确认"
                                .takeIf { deadCount > 0 }.orEmpty(),
                        )
                    },
                )
            }
        }
    }

    private suspend fun probe(
        song: Song,
        quality: com.yieyu.core.domain.model.AudioQuality,
    ): DeadSongItem {
        DeadSongRepair.precheck(song, song.isLocalFile())?.let { health ->
            return DeadSongItem(song, health)
        }
        return try {
            playUrlProvider.resolve(song, quality)
            DeadSongItem(song, SongHealth.PLAYABLE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DeadSongItem(
                song = song,
                health = SongHealth.UNRESOLVABLE,
                reason = e.message?.take(160) ?: "解析失败",
            )
        }
    }

    fun cancelDeadScan() {
        deadJob?.cancel()
        _deadState.update {
            it.copy(scanning = false, message = "已取消检测（已完成的进度作废）")
        }
    }

    /** 给一首疑似失效曲找同曲换源候选（SongMatcher 严格判定） */
    fun findReplacement(item: DeadSongItem) {
        _deadState.update { state ->
            state.copy(items = state.items.map { entry ->
                entry.takeIf { it.song == item.song }
                    ?.copy(candidatesLoading = true) ?: entry
            })
        }
        viewModelScope.launch {
            val candidates = try {
                crossSourceFinder.find(item.song).candidates
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            _deadState.update { state ->
                state.copy(items = state.items.map { entry ->
                    entry.takeIf { it.song == item.song }
                        ?.copy(candidates = candidates, candidatesLoading = false)
                        ?: entry
                })
            }
        }
    }

    /** 用户确认后替换：收藏与全部歌单里的原曲原地换成候选版本。返回提示文案；不静默改——调用方必须先弹确认框。 */
    fun confirmReplace(item: DeadSongItem, candidate: CrossSourceCandidate): String {
        val (snapshot, replaced) = DeadSongRepair.replaceEverywhere(
            library.snapshot.value, item.song, candidate.song,
        )
        (replaced == 0).takeIf { it }?.let { _ -> return "没找到可替换的位置（可能已被移除）" }
        library.replaceSnapshot(snapshot)
        _deadState.update { state ->
            state.copy(items = state.items.map { entry ->
                entry.takeIf { it.song == item.song }
                    ?.copy(replacedBy = candidate.song) ?: entry
            })
        }
        return "已把「${item.song.title}」替换为 ${candidate.song.source.label} 版本" +
            "（共 $replaced 处）"
    }

    // ---------------------------------------------------------- BPM 配速

    private val _features = MutableStateFlow<Map<String, SongAudioFeatures>?>(null)
    val features: StateFlow<Map<String, SongAudioFeatures>?> = _features.asStateFlow()

    fun refreshFeatures() {
        viewModelScope.launch {
            _features.value = player.audioFeaturesSnapshot()
        }
    }

    fun pacePlaylist(targetCadence: Int, tolerance: Int): PacePlaylistResult? {
        val table = _features.value ?: return null
        return PacePlaylist.build(
            targetCadence = targetCadence,
            tolerance = tolerance,
            pool = pool(),
            featuresByKey = table,
        )
    }

    // ---------------------------------------------------------- 时间胶囊

    fun createCapsule(
        name: String,
        note: String,
        songs: List<Song>,
        unlockAtMs: Long,
    ): String {
        val capsule = TimeCapsules.create(
            id = TimeCapsuleStore.newId(),
            name = name,
            note = note,
            songs = songs,
            unlockAtMs = unlockAtMs,
            nowMs = System.currentTimeMillis(),
        ) ?: return "封存失败：名字不能为空、要有歌曲、解锁日期要在未来"
        return "已封存「${capsule.name}」· ${capsule.songs.size} 首，到期前不可见"
            .takeIf { capsuleStore.add(capsule) }
            ?: "封存失败：胶囊数量已达上限（${TimeCapsules.MAX_CAPSULES} 只）"
    }

    fun removeCapsule(capsule: TimeCapsule) = capsuleStore.remove(capsule.id)

    /** 播放已解锁胶囊；未解锁直接拒绝（界面纪律之外再守一层） */
    fun playCapsule(capsule: TimeCapsule): String? {
        (!capsule.isUnlocked(System.currentTimeMillis())).takeIf { it }?.let { _ ->
            return "还没到解锁时间，胶囊里的歌不可见也不可播"
        }
        playAll(capsule.songs)
        return null
    }

    fun markCapsulesNotified() = capsuleStore.markNotifiedDue()

    // ---------------------------------------------------------- 本地识曲

    private val _recognitionState =
        MutableStateFlow<RecognitionUiState>(RecognitionUiState.Idle)
    val recognitionState: StateFlow<RecognitionUiState> =
        _recognitionState.asStateFlow()
    private var recognitionJob: Job? = null

    /** 本地库条目数（界面展示识别范围；同步查下载目录，调用方放后台） */
    fun recognitionLibraryCount(localSongs: List<LocalSong>): Int =
        recognition.libraryEntries(localSongs).size

    /** 录音识别全流程：录 [LocalRecognition.RECORD_SECONDS] 秒 →算指纹 → 与
     * 本地库整曲指纹匹配。调用方必须已拿到麦克风权限。 */
    fun startRecognition(localSongs: List<LocalSong>) {
        recognitionJob?.cancel()
        recognitionJob = viewModelScope.launch {
            try {
                _recognitionState.value = RecognitionUiState.Recording(0f)
                val recorded = recognition.record(
                    LocalRecognition.RECORD_SECONDS,
                ) { level ->
                    _recognitionState.value = RecognitionUiState.Recording(level)
                }
                val recordedPair = recorded ?: run {
                    _recognitionState.value = RecognitionUiState.Failed(
                        "录音失败：麦克风可能被占用，或录得太短。再试一次",
                    )
                    return@launch
                }
                val (pcm, sampleRate) = recordedPair
                val rms = sqrt(pcm.sumOf { (it * it).toDouble() } / pcm.size)
                (rms < SILENCE_RMS).takeIf { it }?.let { _ ->
                    _recognitionState.value = RecognitionUiState.Failed(
                        "几乎没录到声音：把手机靠近音源、在安静处再试",
                    )
                    return@launch
                }
                val fingerprint = AudioFingerprint.compute(pcm, sampleRate)
                (fingerprint.size < AudioFingerprint.MIN_SNIPPET_FRAMES).takeIf { it }?.let { _ ->
                    _recognitionState.value = RecognitionUiState.Failed(
                        "录音片段太短，没法识别",
                    )
                    return@launch
                }
                val entries = recognition.libraryEntries(localSongs)
                entries.isEmpty().takeIf { it }?.let { _ ->
                    _recognitionState.value = RecognitionUiState.Failed(
                        "本地库是空的：先扫描本地目录或下载几首歌，识曲只认本地库",
                    )
                    return@launch
                }
                _recognitionState.value = RecognitionUiState.Matching(0, entries.size)
                val outcome = recognition.match(fingerprint, entries) { done, total ->
                    _recognitionState.value = RecognitionUiState.Matching(done, total)
                }
                _recognitionState.value = RecognitionUiState.Done(outcome)
            } catch (e: CancellationException) {
                _recognitionState.value = RecognitionUiState.Idle
                throw e
            } catch (e: Exception) {
                _recognitionState.value = RecognitionUiState.Failed(
                    "识别失败：${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
    }

    fun cancelRecognition() {
        recognitionJob?.cancel()
        _recognitionState.value = RecognitionUiState.Idle
    }

    // ---------------------------------------------------------- 智能续播

    fun setRadioEnabled(enabled: Boolean) = smartRadio.setEnabled(enabled)

    private val _radioPreview = MutableStateFlow<SmartRadioResult?>(null)
    val radioPreview: StateFlow<SmartRadioResult?> = _radioPreview.asStateFlow()

    fun refreshRadioPreview() {
        viewModelScope.launch {
            _radioPreview.value = smartRadio.preview()
        }
    }

    fun extendRadioNow(onMessage: (String) -> Unit) {
        viewModelScope.launch {
            val result = smartRadio.extendNow()
            onMessage(
                when {
                    result == null -> "当前没有在播的歌，先播一首再续"
                    result.tracks.isEmpty() ->
                        "没有找到有依据的相似曲（同歌手/BPM/调性/能量都对不上），不硬续"
                    else -> "已按「${result.seed.title}」的风格续播 " +
                        "${result.tracks.size} 首到队尾"
                },
            )
            _radioPreview.value = smartRadio.preview()
        }
    }

    private companion object {
        const val DEAD_CONCURRENCY = 2
        const val DEAD_MAX_SONGS = 200
        const val SILENCE_RMS = 0.002
    }
}
