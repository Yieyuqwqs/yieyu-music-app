package com.yieyu.music

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AnnualReport
import com.yieyu.core.domain.model.AnnualReportLogic
import com.yieyu.core.domain.model.DownloadState
import com.yieyu.core.domain.model.ListeningStatsSnapshot
import com.yieyu.core.domain.model.Lyric
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.ListeningStatsRepository
import com.yieyu.core.domain.usecase.GetLyricUseCase
import com.yieyu.core.domain.util.AudioFileNames
import com.yieyu.core.domain.util.AudioTagCodec
import com.yieyu.core.domain.util.AudioTags
import com.yieyu.core.domain.util.ClipPlan
import com.yieyu.core.domain.util.TagInspection
import com.yieyu.core.domain.util.TranscodeTarget
import com.yieyu.core.player.MusicPlayer
import com.yieyu.core.player.PlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Calendar
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 已选的源文件（铃声/标签/转码共用） */
data class CreativeSourceFile(
    val uri: Uri,
    val displayName: String,
    /** 来自已下载列表（写回标签走下载目录的写授权）；false = 文件选择器选的 */
    val fromDownloads: Boolean,
    val info: AudioTranscoder.SourceInfo?,
)

/** 待导出的成品文件（转码/剪辑/标签副本）：UI 拿它拉 CreateDocument */
data class PendingExport(
    val file: File,
    val suggestedName: String,
    val mimeType: String,
)

data class CreativeToolsState(
    /** 正在执行的长任务文案；null = 空闲 */
    val busyLabel: String? = null,
    /** 长任务进度 0..1；null = 不确定进度 */
    val progress: Float? = null,
    val message: String? = null,
    val pendingExport: PendingExport? = null,
    /** 已入库但还没设为默认的铃声（等 WRITE_SETTINGS 授权后重试） */
    val installedRingtoneUri: Uri? = null,
)

/** 标签编辑会话：原文件 + 解析结果 + 头部字节（保留未知帧/块要用） */
class TagSession(
    val source: CreativeSourceFile,
    val inspection: TagInspection,
    val headerBytes: ByteArray,
    val fileSize: Long,
)

/**
 * 创作工具（年度报告 / 铃声剪辑 / 标签编辑 / 歌词壁纸 / 转码）的 ViewModel。
 *
 * 所有长任务走 IO 线程 + 可取消 Job；结果一律经 [state] 回报，
 * 失败文案如实（不把失败说成成功、不把未知说成 0）。
 * 成品文件先落 cacheDir/creative，导出/安装成功后清理，
 * 不在用户目录里留半成品。
 */
@HiltViewModel
class CreativeToolsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val stats: ListeningStatsRepository,
    private val downloads: DownloadRepository,
    private val player: MusicPlayer,
    private val getLyric: GetLyricUseCase,
) : ViewModel() {

    val statsSnapshot: StateFlow<ListeningStatsSnapshot> = stats.snapshot
    val playbackState: StateFlow<PlaybackState> = player.state

    private val _state = MutableStateFlow(CreativeToolsState())
    val state: StateFlow<CreativeToolsState> = _state.asStateFlow()

    private var job: Job? = null

    fun consumeMessage() = _state.update { it.copy(message = null) }

    fun cancelBusy() {
        job?.cancel()
        job = null
        _state.update { it.copy(busyLabel = null, progress = null) }
    }

    private fun showMessage(message: String) =
        _state.update { it.copy(message = message) }

    // ---------------------------------------------------------- 年度报告

    /** 有逐日记录的年份（降序）；当前年永远可选（没数据就如实空态） */
    fun reportYears(): List<Int> {
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)
        val years = AnnualReportLogic.availableYears(stats.snapshot.value) { dayStart ->
            Calendar.getInstance().apply { timeInMillis = dayStart }
                .get(Calendar.YEAR)
        }
        return (listOf(currentYear) + years).distinct().sortedDescending()
    }

    fun annualReport(year: Int): AnnualReport {
        val calendar = Calendar.getInstance()
        fun startOf(yearValue: Int, month: Int, day: Int): Long {
            calendar.clear()
            calendar.set(yearValue, month, day)
            return calendar.timeInMillis
        }
        val monthStarts = (0..11).map { startOf(year, it, 1) }
        val yearStart = monthStarts.first()
        val yearEnd = startOf(year + 1, 0, 1)
        val dayStarts = mutableListOf<Long>()
        calendar.clear()
        calendar.set(year, 0, 1)
        while (calendar.timeInMillis < yearEnd) {
            dayStarts += calendar.timeInMillis
            calendar.add(Calendar.DAY_OF_YEAR, 1)
        }
        return AnnualReportLogic.build(
            snapshot = stats.snapshot.value,
            year = year,
            yearStartMs = yearStart,
            yearEndMs = yearEnd,
            monthStartsMs = monthStarts,
            yearDayStartsMs = dayStarts,
        )
    }

    suspend fun renderReportBitmap(report: AnnualReport, accentArgb: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                CreativeImageRenderer.renderAnnualReport(context, report, accentArgb)
            }.getOrNull()
        }

    // ---------------------------------------------------------- 歌词壁纸

    suspend fun fetchLyric(song: Song): Result<Lyric> = getLyric(song)

    suspend fun renderWallpaperBitmap(
        song: Song,
        lines: List<String>,
        accentArgb: Int,
    ): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val wallpaperManager = WallpaperManager.getInstance(context)
            CreativeImageRenderer.renderLyricWallpaper(
                context = context,
                song = song,
                lines = lines,
                accentArgb = accentArgb,
                desiredWidthPx = wallpaperManager.desiredMinimumWidth,
                desiredHeightPx = wallpaperManager.desiredMinimumHeight,
            )
        }.getOrNull()
    }

    /** 设为壁纸：[which] 用 WallpaperManager.FLAG_SYSTEM / FLAG_LOCK */
    fun setWallpaper(bitmap: Bitmap, which: Int) {
        runBusy("正在设置壁纸…") {
            val wallpaperManager = WallpaperManager.getInstance(context)
            withContext(Dispatchers.IO) {
                wallpaperManager.setBitmap(bitmap, null, true, which)
            }
            val target = when (which) {
                WallpaperManager.FLAG_LOCK -> "锁屏壁纸"
                WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK ->
                    "桌面+锁屏壁纸"
                else -> "桌面壁纸"
            }
            showMessage("已设为$target")
        }
    }

    fun saveImage(bitmap: Bitmap, baseName: String) {
        runBusy("正在保存图片…") {
            val result = withContext(Dispatchers.IO) {
                CreativeImageRenderer.saveToGallery(context, bitmap, baseName)
            }
            showMessage(result)
        }
    }

    fun shareImage(bitmap: Bitmap, baseName: String) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                CreativeImageRenderer.shareImage(context, bitmap, baseName)
            }
            if (!ok) showMessage("拉起分享失败，请改用保存到相册")
        }
    }

    // ---------------------------------------------------------- 源文件

    /** 已下载完成且文件还在的文件（供铃声/标签/转码选源） */
    suspend fun downloadedSources(): List<CreativeSourceFile> =
        withContext(Dispatchers.IO) {
            val infos = runCatching { downloads.downloadedFiles() }
                .getOrDefault(emptyList())
                .associateBy { it.taskId }
            downloads.tasks.value
                .filter { it.state == DownloadState.DONE }
                .mapNotNull { task ->
                    val info = infos[task.id] ?: return@mapNotNull null
                    val uri = info.documentUri?.let(Uri::parse)
                        ?: return@mapNotNull null
                    if (!info.exists) return@mapNotNull null
                    CreativeSourceFile(
                        uri = uri,
                        displayName = info.fileName
                            ?: "${task.song.title} - ${task.song.artist}",
                        fromDownloads = true,
                        info = null,
                    )
                }
        }

    /** 探测源文件信息（时长/采样率/声道），失败返回带 null info 的源 */
    suspend fun probeSource(source: CreativeSourceFile): CreativeSourceFile =
        withContext(Dispatchers.IO) {
            source.copy(info = AudioTranscoder.probe(context, source.uri))
        }

    // ---------------------------------------------------------- 铃声 / 转码

    /**
     * 剪辑或转码到缓存成品，完成后挂 [CreativeToolsState.pendingExport]
     * 等 UI 拉系统保存对话框；[thenInstallRingtone] 为 true 时
     * 直接走铃声安装（系统路径），不挂导出。
     */
    fun processAudio(
        source: CreativeSourceFile,
        target: TranscodeTarget,
        aacBitrateBps: Int,
        clip: ClipPlan?,
        thenInstallRingtone: Boolean,
    ) {
        if (job?.isActive == true) {
            showMessage("已有任务在处理，先等它完成或取消")
            return
        }
        val label = if (clip != null) "正在剪辑铃声…" else "正在转码…"
        job = viewModelScope.launch {
            _state.update { it.copy(busyLabel = label, progress = 0f) }
            val outDir = File(context.cacheDir, "creative").apply { mkdirs() }
            val baseName = AudioFileNames.stripExtension(source.displayName)
            val suffix = if (clip != null) "（铃声）" else "（转码）"
            val suggestedName = AudioFileNames.sanitize(
                baseName + suffix, target.extension,
            )
            val outFile = File(
                outDir, "out-${System.currentTimeMillis()}.${target.extension}",
            )
            try {
                val outcome = withContext(Dispatchers.IO) {
                    AudioTranscoder.transcode(
                        context = context,
                        input = source.uri,
                        output = outFile,
                        target = target,
                        aacBitrateBps = aacBitrateBps,
                        clip = clip,
                        onProgress = { progress ->
                            _state.update { it.copy(progress = progress) }
                        },
                    )
                }
                val notes = buildList {
                    if (outcome.resampled) {
                        add("采样率已重采样到 ${outcome.sampleRate}Hz")
                    }
                    if (outcome.droppedChannels) {
                        add("多声道只保留了左右声道")
                    }
                }
                if (thenInstallRingtone) {
                    installRingtone(outFile, baseName)
                } else {
                    _state.update {
                        it.copy(
                            pendingExport = PendingExport(
                                file = outFile,
                                suggestedName = suggestedName,
                                mimeType = target.mimeType,
                            ),
                        )
                    }
                    showMessage(
                        "处理完成（${formatBytes(outcome.bytes)}）" +
                            notes.joinToString("；", prefix = if (notes.isEmpty()) "" else "，") +
                            "，请选择保存位置",
                    )
                }
            } catch (e: CancellationException) {
                outFile.delete()
                showMessage("已取消，半成品已删除")
                throw e
            } catch (e: Exception) {
                outFile.delete()
                showMessage(e.message ?: "处理失败")
            } finally {
                _state.update { it.copy(busyLabel = null, progress = null) }
            }
        }
    }

    private suspend fun installRingtone(file: File, title: String) {
        try {
            withContext(Dispatchers.IO) {
                AudioTranscoder.installAsRingtone(context, file, title)
            }
            _state.update { it.copy(installedRingtoneUri = null) }
            showMessage("已设为系统默认铃声")
            file.delete()
        } catch (e: AudioTranscoder.RingtoneInstallException) {
            // 已入库未设默认：保留 Uri 供授权后重试，缓存文件可删
            _state.update { it.copy(installedRingtoneUri = e.installedUri) }
            showMessage(e.message ?: "铃声已入库，待授权后设为默认")
            file.delete()
        } catch (e: Exception) {
            // 安装失败：成品还在，挂导出让用户至少能保存文件手动设置
            _state.update {
                it.copy(
                    pendingExport = PendingExport(
                        file = file,
                        suggestedName = AudioFileNames.sanitize(
                            "$title（铃声）", TranscodeTarget.M4A_AAC.extension,
                        ),
                        mimeType = TranscodeTarget.M4A_AAC.mimeType,
                    ),
                )
            }
            showMessage(
                "${e.message ?: "设置铃声失败"}。剪好的文件还在，可先保存再手动设置",
            )
        }
    }

    /** 授权 WRITE_SETTINGS 后重试把已入库铃声设为默认 */
    fun retrySetDefaultRingtone() {
        val uri = _state.value.installedRingtoneUri ?: return
        runBusy("正在设置默认铃声…") {
            withContext(Dispatchers.IO) {
                AudioTranscoder.setDefaultRingtone(context, uri)
            }
            _state.update { it.copy(installedRingtoneUri = null) }
            showMessage("已设为系统默认铃声")
        }
    }

    fun canSetDefaultRingtone(): Boolean =
        AudioTranscoder.canSetDefaultRingtone(context)

    // ---------------------------------------------------------- 标签编辑

    /** 读取并解析标签；失败抛异常带人话原因（UI 展示） */
    suspend fun loadTagSession(source: CreativeSourceFile): TagSession =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val fileSize = runCatching {
                resolver.openFileDescriptor(source.uri, "r")?.use { it.statSize }
            }.getOrNull() ?: -1L
            val header = readTagHeader(source.uri, fileSize)
            TagSession(
                source = source,
                inspection = AudioTagCodec.inspect(header, fileSize),
                headerBytes = header,
                fileSize = fileSize,
            )
        }

    /**
     * 保存标签：先把「新头部 + 原音频」流式写到缓存临时文件并重新解析校验，
     * 校验通过才动原文件（写回）或挂导出（副本）。
     * 写回失败如实报错且保留临时文件挂导出——不让用户白编辑一遍，
     * 更不把原文件写成半截还假装成功。
     */
    fun saveTags(
        session: TagSession,
        tags: AudioTags,
        cover: AudioTagCodec.CoverAction,
        writeBack: Boolean,
    ) {
        if (job?.isActive == true) {
            showMessage("已有任务在处理，先等它完成或取消")
            return
        }
        job = viewModelScope.launch {
            _state.update { it.copy(busyLabel = "正在写入标签…", progress = null) }
            val outDir = File(context.cacheDir, "creative").apply { mkdirs() }
            val extension = session.source.displayName
                .substringAfterLast('.', "")
                .lowercase()
                .takeIf { it.length in 2..5 } ?: "mp3"
            val tempFile = File(
                outDir, "tagged-${System.currentTimeMillis()}.$extension",
            )
            try {
                val newHeader = AudioTagCodec.buildHeader(
                    inspection = session.inspection,
                    originalHeader = session.headerBytes,
                    newTags = tags,
                    cover = cover,
                )
                withContext(Dispatchers.IO) {
                    writeTaggedFile(session, newHeader, tempFile)
                    verifyTaggedFile(tempFile, tags.cleaned())
                }
                if (!writeBack) {
                    _state.update {
                        it.copy(
                            pendingExport = PendingExport(
                                file = tempFile,
                                suggestedName = AudioFileNames.sanitize(
                                    AudioFileNames.stripExtension(
                                        session.source.displayName,
                                    ) + "（已编辑）",
                                    extension,
                                ),
                                mimeType = "audio/*",
                            ),
                        )
                    }
                    showMessage("标签已写入副本，请选择保存位置（原文件未动）")
                    return@launch
                }
                // 写回原文件：SAF "wt" 截断重写。临时文件已校验完整，
                // 这一步失败时原文件可能已截断——必须如实说，并给出副本补救。
                try {
                    withContext(Dispatchers.IO) {
                        val resolver = context.contentResolver
                        resolver.openOutputStream(session.source.uri, "wt")?.use { out ->
                            tempFile.inputStream().use { it.copyTo(out) }
                        } ?: throw IllegalStateException("打不开原文件的写入通道")
                    }
                    tempFile.delete()
                    showMessage("标签已写回原文件")
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            pendingExport = PendingExport(
                                file = tempFile,
                                suggestedName = AudioFileNames.sanitize(
                                    AudioFileNames.stripExtension(
                                        session.source.displayName,
                                    ) + "（已编辑）",
                                    extension,
                                ),
                                mimeType = "audio/*",
                            ),
                        )
                    }
                    showMessage(
                        "写回原文件失败：${e.message ?: e.javaClass.simpleName}。" +
                            "原文件可能已被截断，请把编辑好的副本保存下来替换它",
                    )
                }
            } catch (e: CancellationException) {
                tempFile.delete()
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                showMessage(e.message ?: "写入标签失败")
            } finally {
                _state.update { it.copy(busyLabel = null, progress = null) }
            }
        }
    }

    /**
     * 按需读标签头：先读 256KB 试解析，标签头比这大（大封面）才继续
     * 扩读到上限。不预分配 16MB——绝大多数文件 256KB 内就够。
     */
    private fun readTagHeader(uri: Uri, fileSize: Long): ByteArray {
        val resolver = context.contentResolver
        val input = resolver.openInputStream(uri)
            ?: throw IllegalStateException("打不开这个文件（授权可能已失效）")
        return input.use { stream ->
            var buffer = ByteArray(256 * 1024)
            var read = 0
            while (true) {
                while (read < buffer.size) {
                    val count = stream.read(buffer, read, buffer.size - read)
                    if (count < 0) return@use buffer.copyOf(read)
                    read += count
                }
                val inspection = AudioTagCodec.inspect(
                    buffer.copyOf(read), fileSize,
                )
                val needsMore = when {
                    inspection.writable ->
                        inspection.audioOffset > read
                    // FLAC 块读不完整可能只是没读够；其余不支持是定性结论
                    buffer.copyOfRange(0, 4)
                        .contentEquals("fLaC".toByteArray(Charsets.US_ASCII)) -> true
                    // ID3 声明的标签头比已读的多：扩读（上限内）
                    buffer.copyOfRange(0, 3)
                        .contentEquals("ID3".toByteArray(Charsets.US_ASCII)) -> {
                        var tagSize = 0L
                        for (i in 6..9) {
                            tagSize = (tagSize shl 7) or
                                (buffer[i].toLong() and 0x7F)
                        }
                        val declared = 10L + tagSize
                        declared > read &&
                            declared <= AudioTagCodec.MAX_HEADER_BYTES
                    }
                    else -> false
                }
                if (!needsMore || buffer.size >= AudioTagCodec.MAX_HEADER_BYTES) {
                    return@use buffer.copyOf(read)
                }
                buffer = buffer.copyOf(
                    minOf(buffer.size * 4, AudioTagCodec.MAX_HEADER_BYTES),
                )
            }
            @Suppress("UNREACHABLE_CODE")
            buffer.copyOf(read)
        }
    }

    private fun writeTaggedFile(
        session: TagSession,
        newHeader: ByteArray,
        tempFile: File,
    ) {
        val resolver = context.contentResolver
        tempFile.outputStream().buffered().use { out ->
            out.write(newHeader)
            val input = resolver.openInputStream(session.source.uri)
                ?: throw IllegalStateException("打不开原文件（授权可能已失效）")
            input.use { stream ->
                var remainingSkip = session.inspection.audioOffset
                val skipBuffer = ByteArray(64 * 1024)
                while (remainingSkip > 0L) {
                    val toRead = minOf(remainingSkip, skipBuffer.size.toLong()).toInt()
                    val count = stream.read(skipBuffer, 0, toRead)
                    if (count < 0) {
                        throw IllegalStateException(
                            "原文件比标签头声明的还短，文件可能已损坏，未做任何修改",
                        )
                    }
                    remainingSkip -= count
                }
                stream.copyTo(out)
            }
        }
    }

    /** 写完重新解析一遍：标题对不上就判失败，绝不把坏文件交出去 */
    private fun verifyTaggedFile(tempFile: File, expected: AudioTags) {
        val header = tempFile.inputStream().use { input ->
            val buffer = ByteArray(
                minOf(
                    tempFile.length(),
                    AudioTagCodec.MAX_HEADER_BYTES.toLong(),
                ).toInt().coerceAtLeast(1),
            )
            var read = 0
            while (read < buffer.size) {
                val count = input.read(buffer, read, buffer.size - read)
                if (count < 0) break
                read += count
            }
            buffer.copyOf(read)
        }
        val inspection = AudioTagCodec.inspect(header, tempFile.length())
        if (!inspection.writable || inspection.tags.title != expected.title) {
            throw IllegalStateException("写入后校验未通过，已中止（原文件未动）")
        }
    }

    // ---------------------------------------------------------- 导出收尾

    /** UI 的 CreateDocument 拿到目标 Uri 后把成品拷过去 */
    fun exportPendingTo(targetUri: Uri) {
        val pending = _state.value.pendingExport ?: return
        runBusy("正在保存文件…") {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                    pending.file.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("打不开保存位置的写入通道")
            }
            pending.file.delete()
            _state.update { it.copy(pendingExport = null) }
            showMessage("已保存：${pending.suggestedName}")
        }
    }

    fun discardPendingExport() {
        _state.value.pendingExport?.file?.delete()
        _state.update { it.copy(pendingExport = null) }
    }

    private fun runBusy(label: String, block: suspend () -> Unit) {
        if (job?.isActive == true) {
            showMessage("已有任务在处理，先等它完成或取消")
            return
        }
        job = viewModelScope.launch {
            _state.update { it.copy(busyLabel = label) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(e.message ?: "操作失败")
            } finally {
                _state.update { it.copy(busyLabel = null, progress = null) }
            }
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(
            java.util.Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0,
        )
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}
