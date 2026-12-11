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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.yieyu.core.customsource.CustomSourceStore
import com.yieyu.core.customsource.SandboxLimits
import com.yieyu.core.customsource.ScriptHeader
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 自定义源设置子页（自包含，主线挂载只需调 [CustomSourceSettingsPage]）。
 *
 * 导入三条路：粘贴 / 链接 / 文件。导入即在沙箱里探活，跑不通不落盘、
 * 错误原样显示。脚本能发网络请求（包括局域网），所以警告写在最前面，
 * 不藏在二级页面里。
 *
 * 本页是嵌进设置子页滚动容器（LazyColumn 的单个 item）里的一个小节，
 * 自己绝不能再是可滚动组件：嵌套 LazyColumn 会以无限高度测量，
 * 一进页面就抛 IllegalStateException 崩溃（真机已复现）。滚动交给宿主。
 */

data class CustomSourceUiState(
    val busy: Boolean = false,
    val message: String? = null,
)

@HiltViewModel
class CustomSourceViewModel @Inject constructor(
    private val store: CustomSourceStore,
) : ViewModel() {

    val sources: StateFlow<List<CustomSource>> = store.sources

    private val _state = MutableStateFlow(CustomSourceUiState())
    val state: StateFlow<CustomSourceUiState> = _state.asStateFlow()

    fun importText(text: String, fallbackName: String = "") = runTask {
        importedMessage(store.importScript(text, fallbackName = fallbackName))
    }

    fun importUrl(url: String) = runTask {
        importedMessage(store.importFromUrl(url), from = "链接")
    }

    /**
     * 文件导入：读 SAF Uri → 解码 → 与粘贴相同的探活。读文件这一步
     * 必须在 runTask 里（busy 占位 + 错误原样显示）：以前它在 runTask
     * 外面 runCatching.getOrNull()，权限失效/文件过大/读失败全被吞成
     * 空文本，最后只显示「脚本内容是空的」，与真实原因毫不相干；
     * 读完时若正好有别的导入在忙，importText 还会静默丢弃这次导入。
     */
    fun importFile(context: Context, uri: Uri) = runTask {
        val (text, displayName) = withContext(Dispatchers.IO) {
            readScriptFile(context, uri)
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

    fun setEnabled(id: String, enabled: Boolean) = runTask {
        store.setEnabled(id, enabled)
        null
    }

    fun moveUp(id: String) = runTask { store.moveUp(id); null }

    fun delete(id: String) = runTask { store.delete(id); "已删除" }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** 成功文案带脚本名与声明平台：用户能确认装上的是哪一份、能解析哪家 */
    private fun importedMessage(source: CustomSource, from: String? = null): String {
        val codes = source.musicUrlCodes.sorted().joinToString("/")
        val head = if (from == null) "已导入并启用" else "已从$from导入并启用"
        return "$head「${source.meta.name}」" +
            if (codes.isBlank()) "" else "（支持 $codes）"
    }

    /**
     * 限长读入 + 编码识别。原始字节上限给脚本上限的两倍：UTF-16 存的
     * 脚本字节数翻倍，解码后的正文上限由 normalizeImported 再判一次。
     * 每种失败都抛带阶段的 [CustomSourceException]，绝不吞成空文本。
     */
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
            while (true) {
                val read = try {
                    stream.read(buffer)
                } catch (e: Exception) {
                    throw CustomSourceException(
                        "文件导入失败（读取「$displayName」）：${e.message ?: e.javaClass.simpleName}",
                    )
                }
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > SandboxLimits.MAX_SCRIPT_BYTES * 2) {
                    throw CustomSourceException(
                        "文件导入失败：「$displayName」太大" +
                            "（超过 ${SandboxLimits.MAX_SCRIPT_BYTES / 1024}KB 脚本上限）",
                    )
                }
            }
            out.toByteArray()
        }
        if (bytes.isEmpty()) {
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
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return name?.takeIf { it.isNotBlank() } ?: "所选文件"
    }

    private fun runTask(block: suspend () -> String?) {
        if (_state.value.busy) {
            // 不静默丢弃：用户点了导入却毫无反应是最难查的那种失败
            _state.update { it.copy(message = "正在处理上一个操作，稍等一下再导入") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null) }
            try {
                val successMessage = block()
                _state.update { it.copy(busy = false, message = successMessage) }
            } catch (e: CancellationException) {
                _state.update { it.copy(busy = false) }
                throw e
            } catch (e: CustomSourceException) {
                _state.update { it.copy(busy = false, message = e.message) }
            } catch (e: LinkageError) {
                // 脚本引擎 native 库加载失败（ABI/R8 keep 等）是 Error 不是 Exception，
                // 不接住会直接崩；降级成提示，其余解析通道不受影响。
                // 类名一起显示：UnsatisfiedLinkError 的 message 有时为空，
                // 只写「未知错误」等于没说。
                _state.update {
                    it.copy(
                        busy = false,
                        message = "脚本引擎加载失败（${e.javaClass.simpleName}）：" +
                            (e.message ?: "native 库未能加载"),
                    )
                }
            } catch (e: Throwable) {
                _state.update {
                    it.copy(
                        busy = false,
                        message = "操作失败（${e.javaClass.simpleName}）：" +
                            (e.message ?: "未知错误"),
                    )
                }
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
        if (uri == null) return@rememberLauncherForActivityResult
        viewModel.importFile(context, uri)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("自定义源（落雪脚本）", style = MaterialTheme.typography.titleMedium)
            Text(
                "脚本在沙箱里运行，只能发网络请求，碰不到你的账号、文件和设置。" +
                    "但它能访问你所在的网络（包括局域网），只导入你信任的来源。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { showPasteDialog = true },
                    enabled = !state.busy,
                ) { Text("粘贴导入") }
                OutlinedButton(
                    onClick = { showLinkDialog = true },
                    enabled = !state.busy,
                ) { Text("链接导入") }
                OutlinedButton(
                    onClick = { fileLauncher.launch(arrayOf("*/*")) },
                    enabled = !state.busy,
                ) { Text("文件导入") }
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
            if (sources.isEmpty()) {
                Text(
                    "还没有自定义源。导入后，播放取链会按「解析通道排序」尝试脚本，" +
                        "失败自动回落到解析服务。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        sources.forEach { source ->
            key(source.id) {
                CustomSourceCard(
                    source = source,
                    busy = state.busy,
                    onEnabledChange = { viewModel.setEnabled(source.id, it) },
                    onMoveUp = { viewModel.moveUp(source.id) },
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
    onEnabledChange: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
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
                    Text(source.meta.name, style = MaterialTheme.typography.titleSmall)
                    val metaLine = listOf(source.meta.version, source.meta.author)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    if (metaLine.isNotBlank()) {
                        Text(
                            metaLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(
                    checked = source.enabled,
                    onCheckedChange = onEnabledChange,
                    enabled = !busy,
                )
            }
            if (source.meta.description.isNotBlank()) {
                Text(source.meta.description, style = MaterialTheme.typography.bodySmall)
            }
            val capability = source.declaredSources
                .filter { it.supportsMusicUrl }
                .joinToString("；") { declared ->
                    val qualitys = declared.qualitys.joinToString("/")
                    if (qualitys.isBlank()) declared.code else "${declared.code}（$qualitys）"
                }
            if (capability.isNotBlank()) {
                Text(
                    "支持：$capability",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            source.updateAlert?.let { alert ->
                if (alert.log.isNotBlank() || alert.updateUrl.isNotBlank()) {
                    Text(
                        "脚本提示有更新：${alert.log.ifBlank { alert.updateUrl }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            source.lastError?.let { error ->
                Text(
                    "最近失败：$error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onMoveUp, enabled = !busy) { Text("上移") }
                if (source.originUrl.isNotBlank()) {
                    TextButton(onClick = onUpdate, enabled = !busy) { Text("更新") }
                }
                TextButton(onClick = onDelete, enabled = !busy) { Text("删除") }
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
                minLines = if (multiline) 6 else 1,
                maxLines = if (multiline) 12 else 1,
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
