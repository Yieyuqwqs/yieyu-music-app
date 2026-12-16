package com.yieyu.core.customsource.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.yieyu.core.customsource.CustomSource
import com.yieyu.core.customsource.CustomSourceException
import com.yieyu.core.customsource.CustomSourceResolver
import com.yieyu.core.customsource.CustomSourceStore
import com.yieyu.core.customsource.MAX_ENABLED_SOURCES
import com.yieyu.core.customsource.ScriptHealth
import com.yieyu.core.customsource.ScriptHealthProber
import com.yieyu.core.customsource.sanitizeHealthDetail
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicRepository
import com.yieyu.core.customsource.SandboxLimits
import com.yieyu.core.customsource.ScriptHeader
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 自定义源设置子页（自包含，主线挂载只需调 [CustomSourceSettingsPage]）。导入三条路：
 * 粘贴 / 链接 / 文件。 */

/** 落雪码 → 探活样本平台（与 LxProtocol.codeOf 互逆） */
private val PROBE_PLATFORMS = mapOf(
    "wy" to MusicPlatform.NETEASE,
    "tx" to MusicPlatform.QQ,
    "kg" to MusicPlatform.KUGOU,
    "kw" to MusicPlatform.KUWO,
)

data class CustomSourceUiState(
    val busy: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class CustomSourceViewModel @Inject constructor(
    private val store: CustomSourceStore,
    private val resolver: CustomSourceResolver,
    private val healthProber: ScriptHealthProber,
    private val musicRepository: MusicRepository,
) : ViewModel() {

    val sources: StateFlow<List<CustomSource>> = store.sources

    private val _state = MutableStateFlow(CustomSourceUiState())
    val state: StateFlow<CustomSourceUiState> = _state.asStateFlow()

    /** 导入/更新的互斥门。 */
    private val taskGate = AtomicBoolean(false)

    fun importText(text: String, fallbackName: String = "") = runTask {
        importedMessage(store.importScript(text, fallbackName = fallbackName))
    }

    fun importUrl(url: String) = runTask {
        importedMessage(store.importFromUrl(url), from = "链接")
    }

    /** 文件导入：读 SAF Uri → 解码 → 与粘贴相同的探活。 */
    fun importFile(context: Context, uri: Uri) = runTask {
        // 协程可能跑几秒探活，只持有 applicationContext，不拖住 Activity
        val appContext = context.applicationContext
        val (text, displayName) = withContext(Dispatchers.IO) {
            readScriptFile(appContext, uri)
        }
        val fallback = displayName.substringBeforeLast('.').ifBlank { "文件音源" }
        importedMessage(
            store.importScript(text, fallbackName = fallback),
            from = "文件「$displayName」",
        )
    }

    fun update(id: String) = runTask {
        val updated = store.updateFromOrigin(id)
        "已更新「${updated.meta.name}」到链接里的最新版"
    }

    // 开关/排序/删除是轻量操作，不进导入的互斥门：探活要跑几秒，这期间把开关也堵住只会让用户点什么都弹「稍等一下再导入」，
    // 还顺手清掉没看完的导入错误。
    fun setEnabled(id: String, enabled: Boolean) = runLightweight {
        store.setEnabled(id, enabled)
        null
    }

    fun moveUp(id: String) = runLightweight { store.moveUp(id); null }

    fun moveDown(id: String) = runLightweight { store.moveDown(id); null }

    fun delete(id: String) = runLightweight { store.delete(id); "已删除" }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** 手动探活（诊断路径，串行占互斥门，不进播放热路径）：按脚本声明的第一个平台搜样本歌 → 只让这个脚本解析 →
     * 对直链 Range 读头评分 → 落盘展示。评分只展示，不改脚本顺序、不自动启用/禁用。 */
    fun probeHealth(source: CustomSource) = runTask {
        val platform = source.musicUrlCodes.firstNotNullOfOrNull { code ->
            PROBE_PLATFORMS[code]
        } ?: throw CustomSourceException(
            "「${source.meta.name}」没有声明可探活的平台（wy/tx/kg/kw）",
        )
        val sample = musicRepository.search("夜航星", page = 1, pageSize = 1, platform = platform)
            .firstOrNull()
            ?: throw CustomSourceException("${platform.label}没搜到探活样本歌，稍后再试")
        val quality = AudioQuality.HIGH
        val health = try {
            val resolved = resolver.resolveSingleSource(source.id, sample, quality)
            healthProber.probe(resolved.url, resolved.fallbackUrl, sample, quality)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ScriptHealth(
                score = 0,
                grade = "不可用",
                detail = sanitizeHealthDetail(
                    "样本歌解析失败：${e.message ?: e.javaClass.simpleName}",
                ),
                checkedAtMs = System.currentTimeMillis(),
                qualityLabel = quality.label,
            )
        }
        store.recordHealth(source.id, health)
        "「${source.meta.name}」探活 ${health.score} 分（${health.grade}）：${health.detail}"
    }

    /** 成功文案带脚本名与声明平台：用户能确认装上的是哪一份、能解析哪家 */
    private fun importedMessage(source: CustomSource, from: String? = null): String {
        val codes = source.musicUrlCodes.sorted().joinToString("/")
        val verb = when (source.enabled) {
            true -> "导入并启用"
            false -> "导入（同时启用已满 $MAX_ENABLED_SOURCES 个，先禁用落盘）"
        }
        val head = from?.let { "已从${it}$verb" } ?: "已$verb"
        return "$head「${source.meta.name}」" +
            codes.takeIf { it.isNotBlank() }?.let { "（支持 $it）" }.orEmpty()
    }

    /** 限长读入 + 编码识别。原始字节上限给脚本上限的两倍：UTF-16 存的脚本字节数翻倍，
     * 解码后的正文上限由 normalizeImported 再判一次。 */
    private fun readScriptFile(context: Context, uri: Uri): Pair<String, String> {
        val displayName = queryDisplayName(context, uri)
        val input = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw CustomSourceException(
                "文件导入失败（读取「$displayName」）：没有读取权限，文件可能已被移动或授权已失效，请重新选择",
            )
        } catch (e: Exception) {
            throw CustomSourceException(
                "文件导入失败（读取「$displayName」）：${e.message ?: e.javaClass.simpleName}",
            )
        } ?: throw CustomSourceException(
            "文件导入失败（读取「$displayName」）：打不开这个文件，请重新选择",
        )
        val bytes = input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            val out = java.io.ByteArrayOutputStream()
            generateSequence {
                try {
                    stream.read(buffer)
                } catch (e: Exception) {
                    throw CustomSourceException(
                        "文件导入失败（读取「$displayName」）：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }.takeWhile { it >= 0 }.forEach { read ->
                out.write(buffer, 0, read)
                out.size().takeIf { it > SandboxLimits.MAX_IMPORTED_BYTES }
                    ?.let {
                        throw CustomSourceException(
                            "文件导入失败：「$displayName」太大" +
                                "（超过 ${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB 脚本上限）",
                        )
                    }
            }
            out.toByteArray()
        }
        bytes.takeIf { it.isEmpty() }?.let {
            throw CustomSourceException("文件导入失败：「$displayName」是空文件")
        }
        // 解码失败的文案已点名编码；补上文件名方便用户对号
        val text = try {
            ScriptHeader.decodeImportedBytes(bytes)
        } catch (e: CustomSourceException) {
            throw CustomSourceException("文件导入失败（「$displayName」）：${e.message}")
        }
        return text to displayName
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
            )?.use { cursor ->
                cursor.moveToFirst().takeIf { it }?.let { cursor.getString(0) }
            }
        }.getOrNull()
        return name?.takeIf { it.isNotBlank() } ?: "所选文件"
    }

    /** 导入/更新：互斥且占 busy，同一时间只跑一个 */
    private fun runTask(block: suspend () -> String?) {
        taskGate.compareAndSet(false, true).takeUnless { it }?.let {
            // 不静默丢弃：用户点了导入却毫无反应是最难查的那种失败
            _state.update { it.copy(message = "正在处理上一个导入，稍等一下再试") }
            return
        }
        _state.update { it.copy(busy = true, message = null) }
        val job = viewModelScope.launch { execute(block) }
        // 协程被取消在启动前时 execute 的 finally 不会跑，门与 busy
        // 靠完成回调兜底释放，免得页面永久卡在「验证中」
        job.invokeOnCompletion {
            taskGate.set(false)
            _state.update { it.copy(busy = false) }
        }
    }

    /** 开关/排序/删除：不占 busy，失败照样把原因显示出来 */
    private fun runLightweight(block: suspend () -> String?) {
        viewModelScope.launch { execute(block) }
    }

    private suspend fun execute(block: suspend () -> String?) {
        try {
            block()?.let { successMessage ->
                _state.update { it.copy(message = successMessage) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CustomSourceException) {
            _state.update { it.copy(message = e.message) }
        } catch (e: LinkageError) {
            // 脚本引擎 native 库加载失败（ABI/R8 keep 等）是 Error 不是 Exception，不接住会直接崩；
            // 降级成提示，其余解析通道不受影响。
            _state.update {
                it.copy(
                    message = "脚本引擎加载失败（${e.javaClass.simpleName}）：" +
                        (e.message ?: "native 库未能加载"),
                )
            }
        } catch (e: Throwable) {
            _state.update {
                it.copy(
                    message = "操作失败（${e.javaClass.simpleName}）：" +
                        (e.message ?: "未知错误"),
                )
            }
        }
    }
}

@Composable
fun CustomSourceSettingsPage(
    modifier: Modifier = Modifier,
    viewModel: CustomSourceViewModel = hiltViewModel(),
) {
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showPasteDialog by remember { mutableStateOf(false) }
    var showLinkDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<CustomSource?>(null) }

    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        uri?.let { viewModel.importFile(context, it) }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "自定义源脚本（兼容 LX Music）· 已启用 " +
                    "${sources.count { it.enabled }}/$MAX_ENABLED_SOURCES",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "导入不限、最多同时启用 $MAX_ENABLED_SOURCES 个；多脚本按下方" +
                    "列表优先级串行逐个试，成功即停、不并发。脚本在沙箱里运行，" +
                    "只能发网络请求，碰不到你的账号、文件和设置；但它能访问你" +
                    "所在的网络（包括局域网），只导入你信任的来源。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 导入三行入口（文件/在线/粘贴，导入键恒在不藏）
            listOf(
                Triple("从文件导入", "选择 .js 脚本文件") {
                    fileLauncher.launch(arrayOf("*/*"))
                },
                Triple("在线导入", "粘贴脚本文件的 https 链接") {
                    showLinkDialog = true
                },
                Triple("粘贴导入", "粘贴落雪音源脚本全文") {
                    showPasteDialog = true
                },
            ).forEach { (title, hint, action) ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = action,
                    enabled = !state.busy,
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = 14.dp, vertical = 12.dp,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                            )
                        }
                        Text("›", style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
            if (state.busy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator()
                    Text("正在沙箱里验证脚本…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            state.message?.let { message ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            message,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.dismissMessage() }) {
                            Text("知道了")
                        }
                    }
                }
            }
            sources.takeIf { it.isEmpty() }?.let {
                Text(
                    "还没有自定义源。导入后，播放取链会按「解析通道排序」尝试脚本，" +
                        "失败自动回落到解析服务。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        sources.forEachIndexed { index, source ->
            key(source.id) {
                CustomSourceCard(
                    source = source,
                    busy = state.busy,
                    priority = index + 1,
                    canMoveUp = index > 0,
                    canMoveDown = index < sources.lastIndex,
                    onEnabledChange = { viewModel.setEnabled(source.id, it) },
                    onMoveUp = { viewModel.moveUp(source.id) },
                    onMoveDown = { viewModel.moveDown(source.id) },
                    onProbe = { viewModel.probeHealth(source) },
                    onUpdate = { viewModel.update(source.id) },
                    onDelete = { deleteTarget = source },
                )
            }
        }
    }

    if (showPasteDialog) {
        ImportTextDialog(
            title = "粘贴脚本导入",
            hint = "把落雪音源脚本全文粘贴到这里",
            multiline = true,
            onDismiss = { showPasteDialog = false },
            onConfirm = { text ->
                showPasteDialog = false
                viewModel.importText(text)
            },
        )
    }
    if (showLinkDialog) {
        ImportTextDialog(
            title = "链接导入",
            hint = "脚本文件的 https 链接",
            multiline = false,
            onDismiss = { showLinkDialog = false },
            onConfirm = { url ->
                showLinkDialog = false
                viewModel.importUrl(url)
            },
        )
    }
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除自定义源") },
            text = { Text("确定删除「${target.meta.name}」？脚本文件会一并删掉。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    viewModel.delete(target.id)
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun CustomSourceCard(
    source: CustomSource,
    busy: Boolean,
    priority: Int,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onProbe: () -> Unit,
    onUpdate: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "$priority. ${source.meta.name}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    val metaLine = listOf(source.meta.version, source.meta.author)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    metaLine.takeIf { it.isNotBlank() }?.let { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // 开关/排序/删除不被导入探活堵住（store 锁保证一致性）；
                // 只有「更新」与导入互斥
                Switch(
                    checked = source.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }
            source.meta.description.takeIf { it.isNotBlank() }?.let { description ->
                Text(description, style = MaterialTheme.typography.bodySmall)
            }
            val capability = source.declaredSources
                .filter { it.supportsMusicUrl }
                .joinToString("；") { declared ->
                    val qualitys = declared.qualitys.joinToString("/")
                    declared.code + qualitys.takeIf { it.isNotBlank() }
                        ?.let { "（$it）" }.orEmpty()
                }
            capability.takeIf { it.isNotBlank() }?.let { supported ->
                Text(
                    "支持：$supported",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            source.updateAlert?.let { alert ->
                // 只展示脚本自报的更新信息，绝不自动下载执行新代码；
                // log 与地址都给出来，用户自己决定要不要去更新
                listOf(alert.log, alert.updateUrl)
                    .filter { it.isNotBlank() }.joinToString("\n")
                    .takeIf { it.isNotBlank() }?.let { detail ->
                        Text(
                            "脚本提示有更新（未自动下载）：$detail",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
            }
            source.health?.let { health ->
                Text(
                    "探活 ${health.score} 分 · ${health.grade}（${health.qualityLabel}）：" +
                        health.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            source.lastError?.let { error ->
                Text(
                    "最近失败：$error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onMoveUp, enabled = canMoveUp) { Text("上移") }
                TextButton(onClick = onMoveDown, enabled = canMoveDown) {
                    Text("下移")
                }
                TextButton(onClick = onProbe, enabled = !busy) { Text("探活") }
                source.originUrl.takeIf { it.isNotBlank() }?.let {
                    TextButton(onClick = onUpdate, enabled = !busy) { Text("更新") }
                }
                TextButton(onClick = onDelete) { Text("删除") }
            }
        }
    }
}

@Composable
private fun ImportTextDialog(
    title: String,
    hint: String,
    multiline: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(hint) },
                singleLine = !multiline,
                minLines = listOf(1, 6)[multiline.compareTo(false)],
                maxLines = listOf(1, 12)[multiline.compareTo(false)],
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank(),
            ) { Text("导入") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
