package com.yieyu.music

import com.yieyu.core.domain.util.FingerprintCache

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.util.AudioFingerprint
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.player.LocalSong

/** 重复歌曲检测：本地扫描列表 + 已完成下载，逐首解码取样 16 秒算本地音频指纹（[AudioFingerprint]，
 * 不联网），同源分组展示。 */
data class DuplicateItem(
    /** 唯一键：本地为 uri，下载为任务 id 前缀区分 */
    val key: String,
    val title: String,
    val artist: String,
    /** 来源标注，如「本地扫描」「下载 · FLAC」 */
    val sourceLabel: String,
    val durationMs: Long,
    /** 文件字节数；-1 = 未知 */
    val sizeBytes: Long,
    val uri: String,
    /** 非空 = 下载任务（删除走删文件）；空 = 本地歌曲（只移出列表） */
    val downloadTaskId: String?,
)

data class DuplicateSongsState(
    val scanning: Boolean = false,
    val progressDone: Int = 0,
    val progressTotal: Int = 0,
    /** null = 还没扫过；空列表 = 扫过且没发现重复 */
    val groups: List<List<DuplicateItem>>? = null,
    /** 每组保留哪一份的 key 集合 */
    val keepKeys: Set<String> = emptySet(),
    val scannedCount: Int = 0,
    val failedCount: Int = 0,
    val message: String? = null,
)

@HiltViewModel
class DuplicateSongsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: DownloadRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(DuplicateSongsState())
    val state: StateFlow<DuplicateSongsState> = _state.asStateFlow()

    private val fingerprintCache = FingerprintCache(
        File(context.filesDir, "fingerprint_cache.bin"), MAX_CACHE_ENTRIES, MAX_FINGERPRINT_FRAMES,
    )

    fun scan(localSongs: List<LocalSong>) {
        _state.value.scanning.takeIf { it }?.let { _ -> return }
        _state.update {
            it.copy(scanning = true, progressDone = 0, progressTotal = 0, message = null)
        }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { scanBlocking(localSongs) }
                _state.update {
                    it.copy(
                        scanning = false,
                        groups = result.groups,
                        keepKeys = result.groups.map { group ->
                            group.maxByOrNull { item -> item.sizeBytes }?.key
                                ?: group.first().key
                        }.toSet(),
                        scannedCount = result.scanned,
                        failedCount = result.failed,
                        message = when {
                            result.scanned == 0 ->
                                "没有可检测的歌曲：先扫描本地目录或下载几首歌再来"
                            result.groups.isEmpty() ->
                                "检测了 ${result.scanned} 首，没有发现重复" +
                                    failedSuffix(result.failed)
                            else ->
                                "检测了 ${result.scanned} 首，发现 ${result.groups.size} 组重复" +
                                    failedSuffix(result.failed)
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        scanning = false,
                        message = "检测失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    private fun failedSuffix(failed: Int): String =
        "（$failed 首解码失败/太短，没能检测）".takeIf { failed > 0 }.orEmpty()

    private class ScanResult(
        val groups: List<List<DuplicateItem>>,
        val scanned: Int,
        val failed: Int,
    )

    private fun scanBlocking(localSongs: List<LocalSong>): ScanResult {
        val items = mutableListOf<DuplicateItem>()
        localSongs.forEach { song ->
            items += DuplicateItem(
                key = "local:" + song.uri,
                title = song.title,
                artist = song.artist,
                sourceLabel = "本地扫描",
                durationMs = song.durationMs,
                sizeBytes = song.sizeBytes,
                uri = song.uri,
                downloadTaskId = null,
            )
        }
        val fileInfo = downloads.downloadedFiles().associateBy { it.taskId }
        downloads.tasks.value
            .filter { it.state == DownloadState.DONE }
            .forEach { task ->
                fileInfo[task.id]?.takeIf { it.exists }?.let { info ->
                    info.documentUri?.let { uri ->
                        items += DuplicateItem(
                        key = "download:" + task.id,
                        title = task.song.title,
                        artist = task.song.artist,
                        sourceLabel = "下载 · " +
                            (task.actualQuality ?: task.quality).label,
                        durationMs = task.song.durationMs,
                        sizeBytes = info.sizeBytes ?: -1L,
                            uri = uri,
                            downloadTaskId = task.id,
                        )
                    }
                }
            }
        _state.update { it.copy(progressTotal = items.size) }
        val fingerprints = fingerprintCache.load()
        val byKey = items.associateBy { it.key }
        val decoded = items.mapIndexed { index, item ->
            val cacheKey = item.uri + "|" + item.sizeBytes + "|" + item.durationMs
            var fingerprint = fingerprints[cacheKey]
            fingerprint ?: run {
                fingerprint = decodeFingerprint(Uri.parse(item.uri))
                fingerprint?.let { fingerprint ->
                    fingerprints[cacheKey] = fingerprint
                }
            }
            _state.update { it.copy(progressDone = index + 1) }
            item to fingerprint
        }
        fingerprintCache.save(fingerprints)
        val entries = decoded.mapNotNull { (item, fingerprint) ->
            fingerprint?.takeIf { it.isNotEmpty() }
                ?.let { AudioFingerprint.Entry(item.key, item.durationMs, it) }
        }
        val failed = decoded.size - entries.size
        val groups = AudioFingerprint.groupDuplicates(entries)
            .map { group -> group.mapNotNull { byKey[it.id] } }
            .filter { it.size >= 2 }
        return ScanResult(groups, items.size, failed)
    }

    fun keep(item: DuplicateItem) {
        _state.update { state ->
            val group = state.groups?.firstOrNull { g -> g.any { it.key == item.key } }
                ?: return@update state
            state.copy(
                keepKeys = state.keepKeys - group.map { it.key }.toSet() + item.key,
            )
        }
    }

    /** 删除每组未保留的份。本地歌曲经 [onRemoveLocal] 只移出列表；
     * 下载歌曲删文件+任务。调用前 UI 必须已二次确认。 */
    fun deleteUnkept(onRemoveLocal: (DuplicateItem) -> Unit) {
        val state = _state.value
        val groups = state.groups ?: return
        val unkept = groups.flatten().filter { it.key !in state.keepKeys }
        unkept.isEmpty().takeIf { it }?.let { _ -> return }
        val downloadIds = unkept.mapNotNull { it.downloadTaskId }
        val localItems = unkept.filter { it.downloadTaskId == null }
        viewModelScope.launch {
            // 逐份删：批量接口只回总数，说不清哪份失败；失败的必须
            // 留在组里等重试，不能跟着成功的份一起从界面消失
            val deletedDownloadKeys = withContext(Dispatchers.IO) {
                unkept.mapNotNull { item ->
                    val taskId = item.downloadTaskId ?: return@mapNotNull null
                    item.key.takeIf {
                        runCatching { downloads.deleteDownloadFiles(listOf(taskId)) }
                            .getOrDefault(0) > 0
                    }
                }.toSet()
            }
            val deletedDownloads = deletedDownloadKeys.size
            localItems.forEach(onRemoveLocal)
            val removedKeys = localItems.map { it.key }.toSet() + deletedDownloadKeys
            _state.update { current ->
                current.copy(
                    groups = current.groups
                        ?.map { group -> group.filter { it.key !in removedKeys } }
                        ?.filter { it.size >= 2 },
                    keepKeys = current.keepKeys - removedKeys,
                    message = buildString {
                        append("已处理 ${removedKeys.size} 份重复：")
                        append(
                            listOfNotNull(
                                downloadIds.takeIf { it.isNotEmpty() }?.let {
                                    "删除下载文件 $deletedDownloads 份" +
                                        (it.size - deletedDownloads).takeIf { n -> n > 0 }
                                            ?.let { n -> "（$n 份没删掉，可能文件已被移动）" }
                                            .orEmpty()
                                },
                                localItems.takeIf { it.isNotEmpty() }
                                    ?.let { "本地歌曲移出列表 ${it.size} 份（文件保留）" },
                            ).joinToString("，"),
                        )
                    },
                )
            }
        }
    }

    // ---------------------------------------------------------------- 解码取样

    /** 解码取样窗口算指纹：从约 1/4 处（上限 45 秒）取[AudioFingerprint.WINDOW_
     * SECONDS] 秒，避开前奏静音与尾奏淡出。失败返回 null（调用方计数如实报告）。 */
    private fun decodeFingerprint(uri: Uri): IntArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val (trackIndex, format) = (0 until extractor.trackCount)
                .asSequence()
                .map { it to extractor.getTrackFormat(it) }
                .firstOrNull { (_, format) ->
                    format.getString(MediaFormat.KEY_MIME).orEmpty()
                        .startsWith("audio/")
                } ?: return null
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(trackIndex)
            val durationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }
                .getOrDefault(0L)
            val windowUs = AudioFingerprint.WINDOW_SECONDS * 1_000_000L
            durationUs.takeIf { it > windowUs }?.let {
                val startUs = minOf(it / 4, 45_000_000L).coerceAtMost(it - windowUs)
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            var sampleRate = runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
                .getOrDefault(0)
            var channels = runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                .getOrDefault(1).coerceAtLeast(1)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val collected = ArrayList<Float>(AudioFingerprint.WINDOW_SECONDS * 48_000)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var iterations = 0
            while (!outputDone && iterations++ < MAX_CODEC_ITERATIONS) {
                inputDone.takeUnless { it }?.let { _ ->
                    val inputIndex = decoder.dequeueInputBuffer(10_000)
                    (inputIndex >= 0).takeIf { it }?.let { _ ->
                        val buffer = decoder.getInputBuffer(inputIndex)
                        val size = buffer?.let { extractor.readSampleData(it, 0) } ?: -1
                        (size < 0).takeIf { it }?.let { _ ->
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } ?: run {
                            decoder.queueInputBuffer(
                                inputIndex, 0, size, extractor.sampleTime, 0,
                            )
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        sampleRate = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }.getOrDefault(sampleRate)
                        channels = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }.getOrDefault(channels).coerceAtLeast(1)
                        pcmEncoding = runCatching {
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }.getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                    }
                    outputIndex >= 0 -> {
                        decoder.getOutputBuffer(outputIndex)
                            ?.takeIf { info.size > 0 }
                            ?.let { readMono(it, info, channels, pcmEncoding, collected) }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        outputDone = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
                if (sampleRate > 0 &&
                    collected.size >= AudioFingerprint.WINDOW_SECONDS * sampleRate
                ) {
                    break
                }
            }
            (sampleRate <= 0 || collected.isEmpty()).takeIf { it }?.let { _ -> return null }
            val pcm = FloatArray(collected.size) { collected[it] }
            return AudioFingerprint.compute(pcm, sampleRate)
                .takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            (e as? CancellationException)?.let { throw it }
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 把一块解码输出下混为单声道浮点追加到 [collected] */
    private fun readMono(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        pcmEncoding: Int,
        collected: MutableList<Float>,
    ) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = buffer.asFloatBuffer()
                val frames = floats.remaining() / channels
                for (frame in 0 until frames) {
                    var sum = 0f
                    for (ch in 0 until channels) sum += floats.get(frame * channels + ch)
                    collected += sum / channels
                }
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val shorts = buffer.asShortBuffer()
                val frames = shorts.remaining() / channels
                for (frame in 0 until frames) {
                    var sum = 0f
                    for (ch in 0 until channels) {
                        sum += shorts.get(frame * channels + ch) / 32768f
                    }
                    collected += sum / channels
                }
            }
            else -> Unit // 其它编码（24bit 等）判不了，如实失败不猜
        }
    }

    private companion object {
        const val MAX_CACHE_ENTRIES = 4_000
        const val MAX_FINGERPRINT_FRAMES = 4_000
        const val MAX_CODEC_ITERATIONS = 100_000
    }
}

/** 重复歌曲小节（设置 > 本地音乐）：检测按钮 + 分组列表 + 保留选择 +二次确认删除。删除后果在确认框里列明，
 * 不静默删任何东西。 */
@Composable
fun DuplicateSongsSection(
    localSongs: List<LocalSong>,
    onRemoveLocal: (LocalSong) -> Unit,
) {
    val viewModel: DuplicateSongsViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf(false) }
    val groups = state.groups
    val unkeptCount = groups?.flatten()?.count { it.key !in state.keepKeys } ?: 0

    SettingsSectionTitle("重复歌曲")
    SettingsNote(
        "对本地扫描列表与已完成下载逐首解码取样、本地算音频指纹比对" +
            "（不联网），同源不同码率也能认出。只列分组不自动删：" +
            "每组默认保留文件最大的一份，可改，删除前二次确认。",
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(
            onClick = { viewModel.scan(localSongs) },
            enabled = !state.scanning,
        ) {
            Text("检测中…".takeIf { state.scanning } ?: "检测重复歌曲")
        }
        state.scanning.takeIf { it }?.let { _ ->
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                text = "${state.progressDone} / ${state.progressTotal}"
                    .takeIf { state.progressTotal > 0 } ?: "准备中…",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    state.message?.let { message ->
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalYieYuTokens.current.accent,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
    groups?.forEachIndexed { groupIndex, group ->
        Text(
            text = "重复组 ${groupIndex + 1}（${group.size} 份）",
            style = MaterialTheme.typography.bodyMedium,
            color = LocalYieYuTokens.current.onBackground,
            modifier = Modifier.padding(top = 12.dp),
        )
        group.forEach { item ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable { viewModel.keep(item) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = item.key in state.keepKeys,
                    onClick = { viewModel.keep(item) },
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalYieYuTokens.current.onBackground,
                    )
                    SettingsNote(
                        buildString {
                            append(item.artist)
                            append(" · ")
                            append(item.sourceLabel)
                            (item.sizeBytes > 0).takeIf { it }?.let { _ ->
                                append(" · %.1f MB".format(item.sizeBytes / 1_000_000.0))
                            }
                            (item.durationMs > 0).takeIf { it }?.let { _ ->
                                val sec = item.durationMs / 1000
                                append(" · %d:%02d".format(sec / 60, sec % 60))
                            }
                            append(
                                " · 保留这份".takeIf { item.key in state.keepKeys }
                                    ?: " · 将删除",
                            )
                        },
                    )
                }
            }
        }
    }
    (!groups.isNullOrEmpty() && unkeptCount > 0).takeIf { it }?.let { _ ->
        Button(
            onClick = { confirmDelete = true },
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Text("删除未保留的 $unkeptCount 份")
        }
    }
    confirmDelete.takeIf { it }?.let { _ ->
        val unkept = groups?.flatten()?.filter { it.key !in state.keepKeys }.orEmpty()
        val downloadCount = unkept.count { it.downloadTaskId != null }
        val localCount = unkept.size - downloadCount
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除 $unkeptCount 份重复？") },
            text = {
                Text(
                    buildString {
                        (downloadCount > 0).takeIf { it }?.let { _ ->
                            append("下载歌曲 $downloadCount 份：删除文件与下载任务，不可恢复。\n")
                        }
                        (localCount > 0).takeIf { it }?.let { _ ->
                            append("本地歌曲 $localCount 份：只从本地列表移除，文件本身保留。\n")
                        }
                        append("每组保留的那份不动。指纹只比对取样窗口，" +
                            "窗口外不同的版本也可能被判重复——拿不准就取消，逐组核对。")
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.deleteUnkept { item ->
                            localSongs.firstOrNull { it.uri == item.uri }
                                ?.let(onRemoveLocal)
                        }
                    },
                ) { Text("确认删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            },
        )
    }
}
