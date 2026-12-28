package com.yieyu.music

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yieyu.core.ui.LocalYieYuTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.SettingsSectionTitle
import com.yieyu.core.ui.SettingsNote
import com.yieyu.core.ui.SettingsInfoRow
import com.yieyu.core.ui.formatSettingsBytes

/** 关于页的隐私政策 / 开源许可 / 崩溃日志三小节。文案与实现逐条对齐（仓库 PRIVACY.md 为权威副本，
 * 规则 41 钉权限表）：写「不出设备」的，代码里就真的没有出设备的路径。 */

@Composable
fun PrivacyPolicySection() {
    SettingsSectionTitle("隐私政策")
    SettingsNote(
        "没有自有账号体系、没有埋点、没有统计 SDK、不上传听歌行为。" +
            "你的设置、歌单、收藏、下载记录只存在这台手机上，卸载即清除，" +
            "我们这边没有副本可删。",
    )
    PrivacyRow(
        "平台账号登录",
        "在各平台官方页面完成，密码不经过本 App；登录 Cookie 加密保存在本机" +
            "（EncryptedSharedPreferences），只发往对应平台自有域名（https），" +
            "不上传、不进备份、不写日志；退出登录即删除。",
    )
    PrivacyRow(
        "联网发给谁",
        "搜索/取流/下载时，关键词与歌曲 ID 发给当前配置的解析通道：" +
            "平台官方接口直连、你配置的解析服务、或你导入的 JS 自定义源脚本" +
            "（沙箱运行，只能联网，不能读文件与账号 Cookie）。" +
            "改成自建/他人服务后，数据按该服务自己的隐私政策处理。",
    )
    PrivacyRow(
        "字体与更新",
        "选中下载款字体时从官方源（GitHub/Google Fonts）下载完整字体文件；" +
            "检查更新时向 GitHub 查询最新版本。两者都不带账号信息。",
    )
    PrivacyRow(
        "本地文件",
        "不申请存储/媒体权限、不扫媒体库；本地音乐、下载目录、背景图/视频壁纸" +
            "都只碰你亲手授权或导入的文件。",
    )
    PrivacyRow(
        "崩溃日志",
        "只存在本机，绝不自动上传；分享前自动脱敏（cookie/token/签名抹除），" +
            "发不发、发给谁由你在系统分享面板决定。见下方「崩溃日志」。",
    )
    PrivacyRow(
        "备份文件",
        "导出由你主动触发；备份不含解析服务密钥、平台 Cookie、背景图/视频文件" +
            "与本机路径。备份文件本身请妥善保管，它包含你的歌单与设置。",
    )
    PrivacyRow(
        "明文流量",
        "默认拦截 http 明文请求；只有你在解析服务设置里显式打开 ALLOW_HTTP" +
            "（自建免证书网关）才放行。",
    )
}

@Composable
private fun PrivacyRow(title: String, body: String) {
    val tokens = LocalYieYuTokens.current
    Column(Modifier.padding(vertical = 3.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.onBackground,
        )
        SettingsNote(body)
    }
}

// ---------------------------------------------------------------- 开源许可

private data class LicenseEntry(
    val name: String,
    val license: String,
    /** assets/licenses 下的全文/署名文件 */
    val assetFile: String,
    val note: String,
)

private val LICENSE_ENTRIES = listOf(
    LicenseEntry(
        "AndroidX / Jetpack Compose / Media3 / Hilt / DataStore",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "界面、播放内核、依赖注入与本地存储",
    ),
    LicenseEntry(
        "Kotlin / kotlinx.coroutines / kotlinx.serialization",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "语言与协程/序列化运行时",
    ),
    LicenseEntry(
        "OkHttp",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "网络请求",
    ),
    LicenseEntry(
        "Coil",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "封面/背景图片加载",
    ),
    LicenseEntry(
        "ZXing",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "扫码登录二维码本地编码",
    ),
    LicenseEntry(
        "quickjs-kt",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "JS 自定义源的沙箱引擎绑定",
    ),
    LicenseEntry(
        "Lyricon（词幕）Provider 协议",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "桌面歌词推送协议，官方实现 vendoring 随包",
    ),
    LicenseEntry(
        "ONNX Runtime（Microsoft）",
        "Apache License 2.0",
        "Apache-2.0.txt",
        "AI 分轨推理运行时，随包内置",
    ),
    LicenseEntry(
        "sherpa-onnx / Spleeter 模型",
        "Apache License 2.0 / MIT License",
        "Apache-2.0.txt",
        "AI 分轨模型与推理封装",
    ),
    LicenseEntry(
        "Steam Audio（Valve Corporation）",
        "Apache License 2.0",
        "NOTICE-steamaudio.txt",
        "空间音频与头相关传输函数",
    ),
    LicenseEntry(
        "OpenAIR 脉冲响应数据集",
        "CC BY 3.0",
        "NOTICE-ir.txt",
        "混响卷积素材，未修改音频内容；署名与出处见文件",
    ),
    LicenseEntry(
        "AutoEq 耳机校正数据（Jaakko Pasanen）",
        "MIT License",
        "NOTICE-autoeq.txt",
        "耳机校正曲线，测量者署名见文件",
    ),
    LicenseEntry(
        "Unicode Unihan 拼音数据",
        "Unicode License v3",
        "NOTICE-unihan.txt",
        "汉字拼音注音表（常用字读音），本地生成随包",
    ),
    LicenseEntry(
        "霞鹜文楷",
        "SIL OFL 1.1",
        "LXGWWenKai-OFL.txt",
        "可选下载字体，完整字库",
    ),
    LicenseEntry(
        "思源宋体（Noto Serif CJK）",
        "SIL OFL 1.1",
        "NotoSerifCJK-OFL.txt",
        "可选下载字体，完整字库",
    ),
    LicenseEntry(
        "马善政毛笔",
        "SIL OFL 1.1",
        "MaShanZheng-OFL.txt",
        "可选下载字体，完整字库",
    ),
    LicenseEntry(
        "志莽行书",
        "SIL OFL 1.1",
        "ZhiMangXing-OFL.txt",
        "可选下载字体，完整字库",
    ),
    LicenseEntry(
        "龙藏体",
        "SIL OFL 1.1",
        "LongCang-OFL.txt",
        "可选下载字体，完整字库",
    ),
)

@Composable
fun OpenSourceLicensesSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalYieYuTokens.current
    var expanded by remember { mutableStateOf<LicenseEntry?>(null) }
    var licenseText by remember { mutableStateOf<String?>(null) }

    SettingsSectionTitle("开源许可")
    SettingsNote("点任意一项查看随包附带的许可证全文/署名文件（离线可读）。")
    LICENSE_ENTRIES.forEach { entry ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onBackground,
                )
                SettingsNote("${entry.license} · ${entry.note}")
            }
            TextButton(onClick = {
                expanded = entry
                licenseText = null
                scope.launch {
                    licenseText = withContext(Dispatchers.IO) {
                        runCatching {
                            context.assets.open("licenses/${entry.assetFile}")
                                .bufferedReader().use { it.readText() }
                        }.getOrDefault("许可文件读取失败（${entry.assetFile}）")
                    }
                }
            }) { Text("查看") }
        }
    }

    expanded?.let { entry ->
        AlertDialog(
            onDismissRequest = { expanded = null },
            title = { Text(entry.name) },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = licenseText ?: "正在读取…",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = tokens.onBackground,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { expanded = null }) { Text("关闭") }
            },
        )
    }
}

// ---------------------------------------------------------------- 崩溃日志

@Composable
fun CrashLogSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalYieYuTokens.current
    var logs by remember { mutableStateOf<List<CrashLogFile>?>(null) }
    var viewing by remember { mutableStateOf<CrashLogFile?>(null) }
    var viewText by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            logs = withContext(Dispatchers.IO) { CrashLogs.list(context) }
        }
    }
    LaunchedEffect(Unit) { refresh() }

    SettingsSectionTitle("崩溃日志")
    val current = logs
    when {
        current == null -> SettingsNote("正在读取…")
        current.isEmpty() -> SettingsNote("没有崩溃日志，挺好。")
        else -> {
            SettingsInfoRow(
                "共 ${current.size} 份",
                formatSettingsBytes(current.sumOf { it.sizeBytes }),
            )
            current.take(5).forEach { log ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                                .format(Date(log.modifiedMs)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                        )
                    }
                    TextButton(onClick = {
                        viewing = log
                        viewText = null
                        scope.launch {
                            viewText = withContext(Dispatchers.IO) {
                                CrashLogs.readRedacted(log.file)
                            }
                        }
                    }) { Text("查看") }
                    TextButton(onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                CrashLogs.share(context, log)
                            }
                            ok.takeUnless { it }?.let { _ -> message = "没能打开分享（日志可能已被清理）" }
                        }
                    }) { Text("分享") }
                }
            }
            (current.size > 5).takeIf { it }?.let { _ ->
                SettingsNote("只列最近 5 份，旧的会自动轮替删除（每处保留 10 份）。")
            }
            TextButton(onClick = { confirmClear = true }) {
                Text("清空全部崩溃日志", color = MaterialTheme.colorScheme.error)
            }
        }
    }
    message?.let { text ->
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }

    viewing?.let {
        AlertDialog(
            onDismissRequest = { viewing = null },
            title = { Text("崩溃日志（已脱敏）") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = viewText ?: "正在读取…",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = tokens.onBackground,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewing = null }) { Text("关闭") }
            },
        )
    }

    confirmClear.takeIf { it }?.let { _ ->
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空崩溃日志？") },
            text = { Text("删除本机全部崩溃日志，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { CrashLogs.clearAll(context) }
                        refresh()
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}
