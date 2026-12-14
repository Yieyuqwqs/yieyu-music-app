package com.yieyu.music

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes

/** 关于页（MPDL 结构）：大图标+名+版本 / 账号 / 更新与公告 / 社区反馈 /
 * 许可协议 / 软件开发（只留夜雨）/ 鸣谢精简；公告与协议走大圆角底部弹层。 */

private enum class AboutSheet(val title: String) {
    ANNOUNCEMENT("公告"),
    AGREEMENT("用户协议"),
}

private data class AboutRow(
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AboutSettingsPage(
    state: SettingsUiState,
    onNavigate: (SettingsPage) -> Unit,
) {
    val context = LocalContext.current
    val tokens = LocalYieYuTokens.current
    var sheet by remember { mutableStateOf<AboutSheet?>(null) }
    val version = remember(context) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = when {
                android.os.Build.VERSION.SDK_INT >=
                    android.os.Build.VERSION_CODES.P -> info.longVersionCode
                else -> @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            "${info.versionName ?: "未知"}（$code）"
        }.getOrDefault("未知")
    }
    val icon = remember(context) {
        runCatching {
            val drawable = context.packageManager
                .getApplicationIcon(context.packageName)
            val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 192, 192)
            drawable.draw(Canvas(bitmap))
            bitmap.asImageBitmap()
        }.getOrNull()
    }
    val note = state.remoteNote?.takeIf { it.isNotBlank() }

    fun openUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(context, "打不开浏览器", Toast.LENGTH_LONG).show()
        }
    }

    val sections: List<Pair<String, List<AboutRow>>> = listOf(
        "账号信息" to listOf(
            AboutRow(
                "平台账号",
                "网易云 / QQ / 酷狗 / 酷我 等 8 平台 · 登录同步歌单",
            ) { onNavigate(SettingsPage.ACCOUNTS) },
            AboutRow(
                "当前音源平台",
                "${state.platform} · API 来源" +
                    when (state.customized) {
                        true -> "自定义（设置页）"
                        false -> "打包默认"
                    } + " · 已收藏 ${state.favorites} 首",
            ) { onNavigate(SettingsPage.RESOLVER) },
        ),
        "更新与公告" to listOf(
            AboutRow("查看公告", note ?: "暂无新公告，点开看使用协议") {
                sheet = AboutSheet.ANNOUNCEMENT
            },
            AboutRow("远程配置", "检查解析服务远程配置与公告下发") {
                onNavigate(SettingsPage.RESOLVER)
            },
        ),
        "社区与反馈" to listOf(
            AboutRow(
                "GitHub 仓库",
                "github.com/Yieyuqwqs/yieyu-music-app",
            ) { openUrl("https://github.com/Yieyuqwqs/yieyu-music-app") },
            AboutRow("问题反馈", "GitHub Issues：报 bug、提建议") {
                openUrl("https://github.com/Yieyuqwqs/yieyu-music-app/issues")
            },
            AboutRow("版本发布", "GitHub Releases：下载新版安装包") {
                openUrl(UpdateChecker.RELEASES_PAGE)
            },
        ),
        "许可与协议" to listOf(
            AboutRow(
                "用户协议",
                "您已签署本软件的许可协议，可再次查看",
            ) { sheet = AboutSheet.AGREEMENT },
        ),
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 大图标 + 应用名 + 版本
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            icon?.let { bitmap ->
                Image(
                    bitmap = bitmap,
                    contentDescription = "夜雨音乐图标",
                    modifier = Modifier.size(96.dp).clip(YieYuShapes.large),
                )
            }
            Text(
                "夜雨音乐",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = tokens.onBackground,
            )
            Text(
                "yieyu-music-app · $version",
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onBackgroundVariant,
            )
            Text(
                context.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
        }

        sections.forEach { (title, rows) ->
            SettingsSectionTitle(title)
            rows.forEach { row -> AboutEntryRow(row) }
            // 检查更新动作紧跟「更新与公告」小节（原 UpdateCheckSection 不动）
            when (title) {
                "更新与公告" -> UpdateCheckSection(
                    currentVersionName = version.substringBefore("（"),
                )
                else -> Unit
            }
        }

        SettingsSectionTitle("形式化验证")
        SettingsNote("出包前必过门禁：TLA+、Kani、CBMC 三条证明全绿才出包。")
        AboutEntryRow(
            AboutRow("形式化验证报告", "离线可看，不联网") {
                onNavigate(SettingsPage.FORMAL_REPORT)
            },
        )

        // 隐私/开源许可/崩溃日志（LegalSettings.kt 真实内容，不删入口）
        PrivacyPolicySection()
        OpenSourceLicensesSection()
        CrashLogSection()

        SettingsSectionTitle("软件开发")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape)
                    .background(tokens.accent.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "夜",
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.onBackground,
                )
            }
            Column {
                Text(
                    "夜雨",
                    style = MaterialTheme.typography.bodyLarge,
                    color = tokens.onBackground,
                )
                Text(
                    "设计与开发 · Yieyuqwqs",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onBackgroundVariant,
                )
            }
        }

        SettingsSectionTitle("特别鸣谢")
        SettingsNote(
            "开源社区（AndroidX · Compose · Media3）· " +
                "自定义音源作者们 · 每一位听歌的人",
        )
        Spacer(Modifier.height(8.dp))
    }

    sheet?.let { current ->
        ModalBottomSheet(
            onDismissRequest = { sheet = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = YieYuShapes.sheet,
            containerColor = tokens.glassTint.copy(
                alpha = maxOf(tokens.glassAlpha, 0.78f),
            ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    current.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = tokens.onBackground,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                Column(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 公告弹层先显远程公告（有才显），协议正文恒在下方
                    note?.takeIf { current == AboutSheet.ANNOUNCEMENT }
                        ?.let { text ->
                            Text(
                                text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.accent,
                            )
                        }
                    AGREEMENT_PARAGRAPHS.forEach { paragraph ->
                        Text(
                            paragraph,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onBackground,
                        )
                    }
                }
                Button(
                    onClick = { sheet = null },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = YieYuShapes.pill,
                ) { Text("我知道了") }
            }
        }
    }
}

@Composable
private fun AboutEntryRow(row: AboutRow) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(YieYuShapes.medium)
            .background(tokens.glassTint.copy(alpha = tokens.glassAlpha))
            .clickable(onClick = row.onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                row.title,
                style = MaterialTheme.typography.bodyLarge,
                color = tokens.onBackground,
            )
            Text(
                row.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBackgroundVariant,
            )
        }
        Text(
            "›",
            style = MaterialTheme.typography.titleLarge,
            color = tokens.onBackgroundVariant,
        )
    }
}

/** 自写协议正文（结构借免费公益/数据来源/隐私本地/版权/禁商用/免责，文字原创）。 */
private val AGREEMENT_PARAGRAPHS = listOf(
    "夜雨音乐使用协议与免责声明",
    "使用夜雨音乐（yieyu-music-app）之前，请先读完本协议。继续安装或使用，" +
        "即表示你理解并同意以下内容；不同意的话，请停止使用并卸载。",
    "一、免费与公益　本软件由个人开发、免费提供，不收取任何费用，" +
        "也不以营利为目的，仅供个人学习与日常听歌使用。若有人向你收费兜售" +
        "本软件，请勿付款，并通过 GitHub 仓库反馈。",
    "二、数据来源与隐私　歌曲、歌词、封面等内容来自各音乐平台的公开接口，" +
        "软件本身不存储、不分发音乐文件。你的平台账号凭据、歌单、缓存与" +
        "设置只保存在本机，不会上传到开发者的服务器；登录第三方平台时，" +
        "请自行评估账号风险。",
    "三、版权　音乐作品的权利归原作者与各平台所有，本软件不主张对任何" +
        "第三方内容的所有权，请支持正版。如你认为某项内容侵犯了你的权益，" +
        "请通过 GitHub Issues 联系，核实后会及时处理。",
    "四、禁止商用　不得将本软件或通过它获得的内容用于销售、付费分发、" +
        "广告引流等商业用途，也不得冒充官方渠道传播改版安装包。",
    "五、免责　软件按现状提供，不保证在所有设备与网络环境下都能稳定工作。" +
        "因使用或无法使用本软件造成的账号、数据或其他损失，开发者不承担" +
        "赔偿责任；请在遵守所在地法律法规的前提下使用。",
    "六、协议变更　协议内容可能随版本更新调整，更新后会在软件内公告；" +
        "继续使用即视为接受新版协议。某一条款无效，不影响其余条款的效力。",
    "夜雨音乐 · 为热爱音乐的人而作",
)
