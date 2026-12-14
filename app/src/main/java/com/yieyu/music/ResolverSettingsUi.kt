package com.yieyu.music

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yieyu.core.domain.repository.CredentialUse
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccountState
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.ResolverDescriptor
import com.yieyu.core.domain.repository.ResolverDescriptors
import com.yieyu.core.domain.repository.SettingDef
import com.yieyu.core.domain.repository.SettingType
import com.yieyu.core.domain.repository.missingRequired
import com.yieyu.core.domain.repository.resolveCredentialApplicable
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuShapes

/**
 * 解析器声明式渲染：卡片与详情都由 [ResolverDescriptor] 驱动——
 * 平台面/音质面/设置字段/必填警告全部来自声明，设置页不再手写
 * 字段清单与平台列表。值读写仍走原有存储口径（网关走
 * SettingsViewModel、账号用途走 PlatformAccountsViewModel），
 * 渲染层换声明式不丢数据。
 *
 * 层级：大分区「账号与音源」→ 子页「第三方解析服务」（解析器
 * 卡片列表）→ 解析器详情 → 小节（连接设置/平台与音质/账号）。
 */

/** 网关字段有效值：卡密留空时 authst 回退 API_KEY，缺必填判定用有效值不误报 */
internal fun gatewayEffectiveValues(state: SettingsUiState): Map<String, String?> = mapOf(
    "baseUrl" to state.baseUrl,
    "allowCleartext" to state.allowCleartext.toString(),
    "apiKey" to state.apiKey,
    "gatewayCardKey" to state.gatewayCardKey.ifBlank { state.apiKey },
    "keyHeader" to state.keyHeader,
    "keyInQuery" to state.keyInQuery.toString(),
)

/**
 * 缺必填徽标文案（纯派生）：对描述符平台面逐个判 [missingRequired]，
 * 汇总缺失字段与受影响平台。网关卡密缺失时即
 * 「缺网关卡密 · QQ/酷狗取链可能 403」；无缺失返回 null 不显示。
 */
internal fun missingRequiredBadge(
    descriptor: ResolverDescriptor,
    values: Map<String, String?>,
): String? {
    val affected = descriptor.platforms
        .flatMap { platform ->
            missingRequired(descriptor, values, platform).map { it to platform }
        }
        .groupBy({ it.first }, { it.second })
    if (affected.isEmpty()) return null
    return affected.entries.joinToString("；") { (setting, platforms) ->
        val names = platforms.joinToString("/") { it.label.removeSuffix("音乐") }
        "缺${setting.label.substringBefore("（")} · ${names}取链可能 403"
    }
}

/** 音质面标注：来自描述符 qualities，如「音质 128k–Master」 */
internal fun resolverQualityText(descriptor: ResolverDescriptor): String =
    when (descriptor.qualities.size) {
        0 -> "音质 —"
        1 -> "音质 ${descriptor.qualities.first().label}"
        else -> "音质 ${descriptor.qualities.first().label}–${descriptor.qualities.last().label}"
    }

@Composable
internal fun MissingRequiredBadge(text: String) {
    val tokens = LocalYieYuTokens.current
    Text(
        text = "⚠ $text",
        style = MaterialTheme.typography.labelSmall,
        color = tokens.accent,
        modifier = Modifier
            .background(tokens.glassTint.copy(alpha = 0.35f), YieYuShapes.pill)
            .border(1.dp, tokens.accent.copy(alpha = 0.6f), YieYuShapes.pill)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ResolverChips(labels: List<String>) {
    val tokens = LocalYieYuTokens.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        labels.forEach { label ->
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
                modifier = Modifier
                    .background(tokens.glassTint.copy(alpha = 0.35f), YieYuShapes.pill)
                    .border(1.dp, tokens.glassBorder, YieYuShapes.pill)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

/**
 * 通用字段渲染器：按 [SettingDef] 类型选控件——
 * TEXT/URI/SECRET 文本框（SECRET 打码+眼睛）、BOOLEAN 胶囊开关行。
 * 网关详情与账号详情共用这一处；[fieldNotes] 是调用方的动态说明
 * （远程覆盖等），[disabledReasons] 是字段不可用原因（置灰+明示，
 * 不藏不假装能拨）。每个字段带搜索锚点 resolver.<描述符id>.<key>。
 */
@Composable
internal fun ResolverSettingsFields(
    descriptor: ResolverDescriptor,
    values: Map<String, String?>,
    onValueChange: (key: String, value: String) -> Unit,
    placeholders: Map<String, String> = emptyMap(),
    fieldNotes: Map<String, String> = emptyMap(),
    disabledReasons: Map<String, String> = emptyMap(),
) {
    descriptor.settings.forEachIndexed { index, setting ->
        SettingsAnchor("resolver.${descriptor.id}.${setting.key}") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ResolverSettingField(
                    setting = setting,
                    value = values[setting.key].orEmpty(),
                    placeholder = placeholders[setting.key].orEmpty(),
                    note = fieldNotes[setting.key]
                        ?: setting.warning?.takeIf { values[setting.key].isNullOrBlank() },
                    disabledReason = disabledReasons[setting.key],
                    isLast = index == descriptor.settings.lastIndex,
                    onValueChange = { onValueChange(setting.key, it) },
                )
            }
        }
    }
}

@Composable
private fun ResolverSettingField(
    setting: SettingDef,
    value: String,
    placeholder: String,
    note: String?,
    disabledReason: String?,
    isLast: Boolean,
    onValueChange: (String) -> Unit,
) {
    when (setting.type) {
        SettingType.BOOLEAN -> SettingsToggleRow(
            title = setting.label,
            hint = disabledReason ?: note.orEmpty(),
            checked = value == "true",
            onChange = { onValueChange(it.toString()) },
            enabled = disabledReason == null,
        )
        SettingType.TEXT, SettingType.SECRET, SettingType.URI -> {
            SettingsTechField(
                label = setting.label,
                value = value,
                placeholder = placeholder,
                onChange = onValueChange,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = when (setting.type) {
                        SettingType.URI -> KeyboardType.Uri
                        SettingType.SECRET -> KeyboardType.Password
                        else -> KeyboardType.Ascii
                    },
                    imeAction = if (isLast) ImeAction.Done else ImeAction.Next,
                ),
                isPassword = setting.type == SettingType.SECRET,
            )
            note?.let { SettingsNote(it) }
        }
    }
}

/** 解析器详情骨架：返回 + 标题/说明 + 平台与音质小节，正文由各详情填 */
@Composable
internal fun ResolverDetailScaffold(
    descriptor: ResolverDescriptor,
    badge: String?,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回解析器列表",
                tint = tokens.onBackground,
            )
        }
        Text(
            text = descriptor.label,
            style = MaterialTheme.typography.titleMedium,
            color = tokens.onBackground,
        )
    }
    SettingsNote(descriptor.description)
    badge?.let { MissingRequiredBadge(it) }
    SettingsSectionTitle("平台与音质")
    ResolverChips(descriptor.platforms.map { it.label } + resolverQualityText(descriptor))
    content()
}

/** 网关详情：字段声明式渲染，值读写走 SettingsViewModel 原口径 */
@Composable
internal fun GatewayResolverDetail(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val descriptor = ResolverDescriptors.gateway
    val values = mapOf(
        "baseUrl" to state.baseUrl,
        "allowCleartext" to state.allowCleartext.toString(),
        "apiKey" to state.apiKey,
        "gatewayCardKey" to state.gatewayCardKey,
        "keyHeader" to state.keyHeader,
        "keyInQuery" to state.keyInQuery.toString(),
    )
    // key → 原 setter 映射：声明式渲染不改存储口径，应用/恢复默认语义不变
    val setters: Map<String, (String) -> Unit> = mapOf(
        "baseUrl" to viewModel::onBaseUrl,
        "allowCleartext" to { viewModel.onAllowCleartext(it == "true") },
        "apiKey" to viewModel::onApiKey,
        "gatewayCardKey" to viewModel::onGatewayCardKey,
        "keyHeader" to viewModel::onKeyHeader,
        "keyInQuery" to { viewModel.onKeyInQuery(it == "true") },
    )
    ResolverDetailScaffold(
        descriptor = descriptor,
        badge = missingRequiredBadge(descriptor, gatewayEffectiveValues(state)),
        onBack = onBack,
    ) {
        SettingsSectionTitle("连接设置")
        ResolverSettingsFields(
            descriptor = descriptor,
            values = values,
            onValueChange = { key, value -> setters[key]?.invoke(value) },
            placeholders = mapOf(
                "baseUrl" to "c.wwwweb.top 或 http://127.0.0.1:1101（不用填结尾斜杠）",
                "apiKey" to "没配密钥可留空",
                "gatewayCardKey" to "自己填，应用不内置；没卡密可留空",
                "keyHeader" to RemoteApiSettings.DEFAULT_KEY_HEADER,
            ),
            fieldNotes = gatewayFieldNotes(state),
        )
        SettingsNote("当前平台「${state.platform}」：${state.platformNote}")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::save, enabled = !state.testingConnection) {
                Text("应用")
            }
            TextButton(
                onClick = viewModel::testConnection,
                enabled = !state.testingConnection,
            ) {
                if (state.testingConnection) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp), strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("测试中…")
                } else {
                    Text("连接测试")
                }
            }
            TextButton(
                onClick = viewModel::resetApi,
                enabled = !state.testingConnection,
            ) { Text("恢复默认") }
        }
        SettingsInlineMessage(state, SettingsMessageAnchor.API)
    }
}

/** 网关字段的动态说明：远程覆盖/明文开关/卡密与密钥送法，文案与旧页一致 */
private fun gatewayFieldNotes(state: SettingsUiState): Map<String, String> {
    val notes = mutableMapOf(
        "baseUrl" to "用自己电脑/手机上跑的本地网关：直接填 http://127.0.0.1:1101" +
            "（局域网网关填电脑的内网地址，如 http://192.168.1.10:1101），" +
            "点下面「应用」保存后就走它，不会被远程配置覆盖，也不用开下面的开关。",
        "allowCleartext" to if (state.allowCleartext) {
            "已打开：公网 http 地址和明文直链也能连。注意公网 http 不加密，" +
                "直链可能被中间人替换；只用本地/局域网网关的话可以关掉，不影响本地网关。"
        } else {
            "这个开关只管公网 http。本地/局域网网关（127.0.0.1、localhost、" +
                "192.168.x.x 等）不用开，自动放行；只有公网地址没有 https、" +
                "只有 http 时才需要打开（明文直链可能被替换，所以默认关）。"
        },
        "gatewayCardKey" to "网关卡密加密保存在本机，不进备份、不进日志，只发给上面配置的解析网关。" +
            "留空时继续用上面的 API_KEY；点「应用」保存，「恢复默认」会清除卡密。",
        "keyInQuery" to "上面两项只对 LX-Source 网关有用，是密钥的两种送法、二选一：" +
            "默认把 API_KEY 放请求头里（头名一般填 X-Request-Key）；" +
            "网关要求把密钥放网址里时打开 KEY_IN_QUERY，改走 ?key=，两种不会同时发。" +
            "探测和取链都按这个形态带密钥。IKUN 系不用管这两项，密钥走请求体。",
    )
    state.remoteOverrideBaseUrl?.let { remote ->
        notes["baseUrl"] = notes.getValue("baseUrl") + "\n" + if (state.customized) {
            "远程配置下发了地址 $remote，但你已保存的自定义地址优先，实际使用上面填的地址"
        } else {
            "已被远程配置覆盖：实际使用 $remote，这里填的地址当前不生效；" +
                "填入自己的地址并点「应用」后，你的地址优先"
        }
    }
    if (state.remoteOverrideApiKey) {
        notes["apiKey"] = if (state.customized) {
            "远程配置下发了 API_KEY，但你用的是自定义解析地址，实际使用上面填的密钥，" +
                "远程密钥不会发给你的网关"
        } else {
            "已被远程配置覆盖：实际使用远程下发的 API_KEY，这里填的密钥当前不生效；" +
                "保存自定义解析地址后改用你填的密钥"
        }
    }
    return notes
}

/**
 * 直连详情：聚合描述符 + 各平台账号解析器列表，点进账号详情
 * 与网关共用同一渲染器（凭据用途双开关就是它的 SettingDef）。
 */
@Composable
internal fun DirectResolverDetail(
    onBack: () -> Unit,
    viewModel: PlatformAccountsViewModel = hiltViewModel(),
) {
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val credentialUses by viewModel.credentialUses.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refreshAll() }
    var accountPlatform by remember { mutableStateOf<MusicPlatform?>(null) }
    val platform = accountPlatform
    if (platform != null) {
        AccountResolverDetail(
            platform = platform,
            loggedIn = accounts[platform]?.isLoggedIn == true,
            credentialUse = credentialUses[platform] ?: CredentialUse(),
            onCredentialUse = { viewModel.setCredentialUse(platform, it) },
            onBack = { accountPlatform = null },
        )
        return
    }
    val tokens = LocalYieYuTokens.current
    ResolverDetailScaffold(
        descriptor = ResolverDescriptors.direct,
        badge = null,
        onBack = onBack,
    ) {
        SettingsSectionTitle("账号解析器")
        SettingsNote(
            "登录在「平台账号登录」里完成；这里管每个账号的凭据用途，" +
                "默认双开。未登录的平台按匿名直连（能匿名取链的才行）。",
        )
        MusicPlatform.entries.forEach { entry ->
            val account = accounts[entry]
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable { accountPlatform = entry }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = ResolverDescriptors.account(entry).label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onBackground,
                    )
                    SettingsNote(
                        when (account?.state) {
                            PlatformAccountState.LOGGED_IN ->
                                "已登录" + (account.nickname?.let { " · $it" } ?: "")
                            PlatformAccountState.EXPIRED -> "已过期，请重新登录"
                            else -> "未登录 · 匿名优先"
                        },
                    )
                }
                ResolverChips(listOf(resolverQualityText(ResolverDescriptors.account(entry))))
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = tokens.onBackgroundVariant,
                )
            }
        }
    }
}

/**
 * 凭据用途门控表（账号详情与平台账号页共用一处口径）：
 * 未登录双开关都置灰；已登录但平台无直连解析时只有「用于解析」
 * 置灰明示不适用，不给可拨的假开关。
 */
internal fun credentialDisabledReasons(
    platform: MusicPlatform,
    loggedIn: Boolean,
): Map<String, String> = listOf(
    Triple("allowSyncPlaylists", !loggedIn, "未登录，先去「平台账号登录」登录"),
    Triple("allowResolve", !loggedIn, "未登录，先去「平台账号登录」登录"),
    Triple(
        "allowResolve",
        loggedIn && !platform.resolveCredentialApplicable,
        "不适用（${platform.label}无直连解析）",
    ),
).filter { it.second }.associate { it.first to it.third }

/** 凭据用途双开关：声明式渲染，值走凭据用途原存储，两处入口共用 */
@Composable
internal fun CredentialUseFields(
    platform: MusicPlatform,
    loggedIn: Boolean,
    credentialUse: CredentialUse,
    onCredentialUse: (CredentialUse) -> Unit,
) {
    ResolverSettingsFields(
        descriptor = ResolverDescriptors.account(platform),
        values = mapOf(
            "allowSyncPlaylists" to credentialUse.allowSyncPlaylists.toString(),
            "allowResolve" to credentialUse.allowResolve.toString(),
        ),
        onValueChange = { key, value ->
            onCredentialUse(
                when (key) {
                    "allowSyncPlaylists" ->
                        credentialUse.copy(allowSyncPlaylists = value == "true")
                    else -> credentialUse.copy(allowResolve = value == "true")
                },
            )
        },
        fieldNotes = mapOf(
            "allowSyncPlaylists" to "关掉后个人歌单与搜索完整度不再用登录态",
            "allowResolve" to "关掉后直连按匿名取链（无直连的平台不适用）；" +
                "凭据只发平台自有域名",
        ),
        disabledReasons = credentialDisabledReasons(platform, loggedIn),
    )
}

/** 账号详情：与网关共用 ResolverSettingsFields，值走凭据用途原存储 */
@Composable
internal fun AccountResolverDetail(
    platform: MusicPlatform,
    loggedIn: Boolean,
    credentialUse: CredentialUse,
    onCredentialUse: (CredentialUse) -> Unit,
    onBack: () -> Unit,
) {
    val descriptor = ResolverDescriptors.account(platform)
    ResolverDetailScaffold(descriptor = descriptor, badge = null, onBack = onBack) {
        SettingsSectionTitle("凭据用途")
        CredentialUseFields(
            platform = platform,
            loggedIn = loggedIn,
            credentialUse = credentialUse,
            onCredentialUse = onCredentialUse,
        )
        SettingsNote("默认双开，与此前行为一致；登录/退出在「平台账号登录」里。")
    }
}

/** 脚本详情：聚合描述符 + 自定义源导入区（原小节整体搬入，不改其逻辑） */
@Composable
internal fun ScriptResolverDetail(
    onBack: () -> Unit,
    customSourceContent: @Composable () -> Unit,
) {
    ResolverDetailScaffold(
        descriptor = ResolverDescriptors.script,
        badge = null,
        onBack = onBack,
    ) {
        SettingsAnchor("resolver.customSource") {
            Column {
                SettingsSectionTitle("JS 自定义音源")
                customSourceContent()
            }
        }
    }
}

/** QQ/酷狗卡密徽标的平台口径锚点：与描述符 requiredForPlatforms 同源校验 */
internal val gatewayCardKeyPlatforms: Set<MusicPlatform> =
    ResolverDescriptors.gateway.settings
        .first { it.key == "gatewayCardKey" }.requiredForPlatforms
        .also { check(MusicPlatform.QQ in it && MusicPlatform.KUGOU in it) }
