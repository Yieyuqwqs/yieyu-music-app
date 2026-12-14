package com.yieyu.music

// ALLOW_MEDIASTORE：仅把用户主动保存的登录二维码图片写入相册（insert），不查询/不扫描本地媒体库
// ALLOW_LOGIN_WEBVIEW：仅用于打开各平台官方登录页（域名白名单），密码只进官方页面；
// 不是 JS 引擎、不执行任何自带脚本，preflight 认这个标记，其它文件出现 WebView 仍然报错。

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.yieyu.core.domain.model.OnlinePlaylist
import com.yieyu.core.domain.repository.CredentialUse
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccount
import com.yieyu.core.domain.repository.PlatformAccountRepository
import com.yieyu.core.domain.repository.PlatformAccountState
import com.yieyu.core.domain.repository.PlatformLoginException
import com.yieyu.core.domain.repository.PlatformLoginMethod
import com.yieyu.core.domain.repository.PlaylistImportRepository
import com.yieyu.core.domain.repository.QrLoginSession
import com.yieyu.core.domain.repository.QrPollResult
import com.yieyu.core.domain.repository.loginCapability
import com.yieyu.core.domain.repository.resolveCredentialApplicable
import com.yieyu.core.ui.LocalYieYuTokens
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 支持登录后同步个人歌单的平台（其余平台不给假入口） */
private val MY_PLAYLIST_PLATFORMS = setOf(
    MusicPlatform.NETEASE,
    MusicPlatform.QQ,
    MusicPlatform.KUGOU,
    MusicPlatform.KUWO,
    MusicPlatform.BILIBILI,
)

data class PlatformAccountsUiState(
    val message: String? = null,
    val busyPlatform: MusicPlatform? = null,
    val qrPlatform: MusicPlatform? = null,
    val qrBitmap: Bitmap? = null,
    val qrStatus: String = "",
    val webPlatform: MusicPlatform? = null,
    /** 已拉到的个人歌单及其平台（一次只展示一个平台的） */
    val myPlaylists: List<OnlinePlaylist>? = null,
    val myPlaylistsPlatform: MusicPlatform? = null,
    val loadingPlaylists: Boolean = false,
    val importingPlaylistId: String? = null,
)

@HiltViewModel
class PlatformAccountsViewModel @Inject constructor(
    private val accountsRepo: PlatformAccountRepository,
    private val playlistImport: PlaylistImportRepository,
    private val library: LibraryRepository,
) : ViewModel() {

    val accounts: StateFlow<Map<MusicPlatform, PlatformAccount>> = accountsRepo.accounts

    val credentialUses: StateFlow<Map<MusicPlatform, CredentialUse>> =
        accountsRepo.credentialUses

    /** 凭据用途开关：立刻落盘，之后请求按新用途走（默认双开=现状） */
    fun setCredentialUse(platform: MusicPlatform, use: CredentialUse) {
        accountsRepo.setCredentialUse(platform, use)
    }

    private val _state = MutableStateFlow(PlatformAccountsUiState())
    val state: StateFlow<PlatformAccountsUiState> = _state.asStateFlow()

    private var qrJob: Job? = null
    private var qrSession: QrLoginSession? = null

    /** 进设置页探活已登录平台（昵称回填/过期标记），网络失败不误判 */
    fun refreshAll() {
        viewModelScope.launch {
            accounts.value.values
                .filter { it.state != PlatformAccountState.LOGGED_OUT }
                .forEach { runCatching { accountsRepo.refreshAccount(it.platform) } }
        }
    }

    fun webLoginUrl(platform: MusicPlatform): String? = accountsRepo.webLoginUrl(platform)

    fun webLoginDomains(platform: MusicPlatform): List<String> =
        accountsRepo.webLoginDomains(platform)

    fun hasLoginCookie(platform: MusicPlatform, cookie: String): Boolean =
        accountsRepo.hasLoginCookie(platform, cookie)

    fun startWebLogin(platform: MusicPlatform) {
        _state.update { it.copy(webPlatform = platform, message = null) }
    }

    fun dismissWebLogin() {
        _state.update { it.copy(webPlatform = null) }
    }

    fun completeWebLogin(platform: MusicPlatform, cookieHeader: String) {
        if (_state.value.busyPlatform != null) return
        _state.update { it.copy(busyPlatform = platform) }
        viewModelScope.launch {
            try {
                val account = accountsRepo.completeWebLogin(platform, cookieHeader)
                _state.update {
                    it.copy(
                        busyPlatform = null,
                        webPlatform = null,
                        message = "${platform.label}登录成功" +
                            (account.nickname?.let { name -> "（$name）" } ?: ""),
                    )
                }
            } catch (e: PlatformLoginException) {
                _state.update {
                    it.copy(busyPlatform = null, message = e.message)
                }
            }
        }
    }

    fun startQrLogin(platform: MusicPlatform) {
        dismissQrLogin()
        _state.update {
            it.copy(qrPlatform = platform, qrBitmap = null, qrStatus = "正在生成二维码…", message = null)
        }
        qrJob = viewModelScope.launch {
            val session = try {
                accountsRepo.startQrLogin(platform)
            } catch (e: PlatformLoginException) {
                _state.update { it.copy(qrStatus = e.message ?: "二维码生成失败") }
                return@launch
            }
            qrSession = session
            val bitmap = session.qrPng?.let {
                BitmapFactory.decodeByteArray(it, 0, it.size)
            } ?: session.qrContent?.let { encodeQr(it) }
            if (bitmap == null) {
                _state.update { it.copy(qrStatus = "二维码图片生成失败，请重试") }
                return@launch
            }
            _state.update {
                it.copy(
                    qrBitmap = bitmap,
                    qrStatus = "请用${platform.label} App 扫码（同机可保存图片后扫）",
                )
            }
            while (true) {
                delay(2_000)
                when (val result = accountsRepo.pollQrLogin(session)) {
                    QrPollResult.Waiting -> Unit
                    QrPollResult.Scanned ->
                        _state.update { it.copy(qrStatus = "已扫码，请在手机上确认登录") }
                    QrPollResult.Expired -> {
                        _state.update { it.copy(qrStatus = "二维码已过期，点刷新重新生成") }
                        return@launch
                    }
                    is QrPollResult.Success -> {
                        _state.update {
                            it.copy(
                                qrPlatform = null,
                                qrBitmap = null,
                                message = "${platform.label}登录成功" +
                                    (result.account.nickname?.let { name -> "（$name）" } ?: ""),
                            )
                        }
                        return@launch
                    }
                    is QrPollResult.Failed -> {
                        _state.update { it.copy(qrStatus = result.message) }
                        return@launch
                    }
                }
            }
        }
    }

    fun dismissQrLogin() {
        qrJob?.cancel()
        qrJob = null
        qrSession = null
        _state.update { it.copy(qrPlatform = null, qrBitmap = null, qrStatus = "") }
    }

    fun logout(platform: MusicPlatform) {
        viewModelScope.launch {
            accountsRepo.logout(platform)
            // WebView cookie 全清：其它平台的已存登录态不受影响，
            // 下次跳转登录重新走官方页即可
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            _state.update {
                it.copy(
                    message = "已退出${platform.label}，本机登录状态已删除",
                    myPlaylists = if (platform == it.myPlaylistsPlatform) {
                        null
                    } else {
                        it.myPlaylists
                    },
                    myPlaylistsPlatform = if (platform == it.myPlaylistsPlatform) {
                        null
                    } else {
                        it.myPlaylistsPlatform
                    },
                )
            }
        }
    }

    fun loadMyPlaylists(platform: MusicPlatform) {
        if (_state.value.loadingPlaylists) return
        _state.update { it.copy(loadingPlaylists = true, message = null) }
        viewModelScope.launch {
            try {
                val playlists = accountsRepo.myPlaylists(platform)
                _state.update {
                    it.copy(
                        loadingPlaylists = false,
                        myPlaylists = playlists,
                        myPlaylistsPlatform = platform,
                        message = if (playlists.isEmpty()) {
                            "${platform.label}账号下没有歌单"
                        } else {
                            "拉到 ${playlists.size} 个${platform.label}歌单，点一个导入到本机"
                        },
                    )
                }
            } catch (e: PlatformLoginException) {
                _state.update { it.copy(loadingPlaylists = false, message = e.message) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(loadingPlaylists = false, message = "${platform.label}歌单拉取失败，请稍后重试")
                }
            }
        }
    }

    /** 点歌单 = 导入到本机资料库（走既有歌单导入链路拉曲目） */
    fun importMyPlaylist(platform: MusicPlatform, playlist: OnlinePlaylist) {
        if (_state.value.importingPlaylistId != null) return
        _state.update { it.copy(importingPlaylistId = playlist.id) }
        viewModelScope.launch {
            try {
                val imported = playlistImport.fetch(platform, playlist.id)
                val existingNames = library.playlists.map { it.name }.toSet()
                var name = imported.name
                var suffix = 2
                while (name in existingNames) {
                    name = "${imported.name} (${suffix++})"
                }
                val created = library.createPlaylist(name)
                    ?: throw PlatformLoginException("本机歌单创建失败")
                val added = library.addAllToPlaylist(created.id, imported.songs)
                _state.update {
                    it.copy(
                        importingPlaylistId = null,
                        message = "已导入「$name」$added 首" +
                            if (imported.missingCount > 0) {
                                "（${imported.missingCount} 首下架/超上限没拿到）"
                            } else {
                                ""
                            },
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        importingPlaylistId = null,
                        message = e.message ?: "导入失败",
                    )
                }
            }
        }
    }

    fun setMessage(message: String) {
        _state.update { it.copy(message = message) }
    }

    private fun encodeQr(content: String): Bitmap? = runCatching {
        val size = 640
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
        Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
            for (x in 0 until size) {
                for (y in 0 until size) {
                    setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                }
            }
        }
    }.getOrNull()
}

/**
 * 设置页「平台账号」分组：每平台一行，状态 + 跳转/扫码登录 + 退出。
 * 登录收益：QQ 全量搜索与直连播放、汽水完整版、五平台个人歌单同步。
 */
@Composable
fun PlatformAccountsSection(
    viewModel: PlatformAccountsViewModel = hiltViewModel(),
) {
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val credentialUses by viewModel.credentialUses.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(viewModel) { viewModel.refreshAll() }

    val tokens = LocalYieYuTokens.current
    // 透明底直接叠自定义背景
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
            Text(
                text = "登录解锁：QQ 全量搜索与直连播放、汽水完整版、" +
                    "网易云/QQ/酷狗/酷我/哔哩个人歌单同步。未登录也能搜、" +
                    "酷狗免费曲目与哔哩可匿名直连播放",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
            state.message?.let { msg ->
                Text(
                    text = "» $msg",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.accent,
                )
            }
            MusicPlatform.entries.forEach { platform ->
                PlatformAccountRow(
                    platform = platform,
                    account = accounts[platform] ?: PlatformAccount(platform),
                    busy = state.busyPlatform == platform,
                    onWebLogin = { viewModel.startWebLogin(platform) },
                    onQrLogin = { viewModel.startQrLogin(platform) },
                    onLogout = { viewModel.logout(platform) },
                    onMyPlaylists = if (platform in MY_PLAYLIST_PLATFORMS) {
                        { viewModel.loadMyPlaylists(platform) }
                    } else {
                        null
                    },
                    loadingPlaylists = state.loadingPlaylists,
                    credentialUse = credentialUses[platform] ?: CredentialUse(),
                    onCredentialUse = { use ->
                        viewModel.setCredentialUse(platform, use)
                    },
                )
            }
            state.myPlaylists?.let { playlists ->
                if (playlists.isNotEmpty()) {
                    Text(
                        text = "${state.myPlaylistsPlatform?.label.orEmpty()}我的歌单（点按导入到本机）",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    playlists.forEach { playlist ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(playlist.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "${playlist.trackCount} 首" +
                                        (playlist.creator?.let { " · $it" } ?: ""),
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tokens.onBackgroundVariant,
                                )
                            }
                            if (state.importingPlaylistId == playlist.id) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                TextButton(
                                    onClick = {
                                        state.myPlaylistsPlatform?.let { platform ->
                                            viewModel.importMyPlaylist(platform, playlist)
                                        }
                                    },
                                ) { Text("导入") }
                            }
                        }
                    }
                }
            }
            Text(
                text = "登录在各平台官方页面完成，本 App 不接触、不保存你的密码。" +
                    "登录状态（Cookie）只加密保存在本机，不上传、不进备份、不写日志；" +
                    "退出登录即彻底删除。登录用途由每平台「仅同步歌单/用于解析」开关决定，默认双开。",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onBackgroundVariant,
            )
    }

    state.webPlatform?.let { platform ->
        WebLoginDialog(
            platform = platform,
            loginUrl = viewModel.webLoginUrl(platform),
            domains = viewModel.webLoginDomains(platform),
            hasLoginCookie = { cookie -> viewModel.hasLoginCookie(platform, cookie) },
            busy = state.busyPlatform == platform,
            onDismiss = viewModel::dismissWebLogin,
            onComplete = { cookie -> viewModel.completeWebLogin(platform, cookie) },
        )
    }

    state.qrPlatform?.let { platform ->
        AlertDialog(
            onDismissRequest = viewModel::dismissQrLogin,
            title = { Text("${platform.label}扫码登录") },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val bitmap = state.qrBitmap
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "登录二维码",
                            modifier = Modifier.size(220.dp),
                        )
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(32.dp))
                    }
                    Text(
                        text = state.qrStatus,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                Row {
                    TextButton(
                        onClick = {
                            val bitmap = state.qrBitmap
                            if (bitmap != null) {
                                viewModel.setMessage(saveQrImage(context, bitmap, platform))
                            }
                        },
                        enabled = state.qrBitmap != null,
                    ) { Text("保存图片") }
                    TextButton(onClick = { viewModel.startQrLogin(platform) }) {
                        Text("刷新")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissQrLogin) { Text("取消") }
            },
        )
    }
}

@Composable
private fun PlatformAccountRow(
    platform: MusicPlatform,
    account: PlatformAccount,
    busy: Boolean,
    onWebLogin: () -> Unit,
    onQrLogin: () -> Unit,
    onLogout: () -> Unit,
    onMyPlaylists: (() -> Unit)?,
    loadingPlaylists: Boolean,
    credentialUse: CredentialUse,
    onCredentialUse: (CredentialUse) -> Unit,
) {
    val capability = platform.loginCapability()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(platform.label, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = when (account.state) {
                        PlatformAccountState.LOGGED_IN ->
                            "已登录" + (account.nickname?.let { " · $it" } ?: "")
                        PlatformAccountState.EXPIRED -> "已过期，请重新登录"
                        PlatformAccountState.LOGGED_OUT -> "未登录"
                    } + (capability.note?.let { " · $it" } ?: ""),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = when (account.state) {
                        PlatformAccountState.LOGGED_IN -> MaterialTheme.colorScheme.primary
                        PlatformAccountState.EXPIRED -> MaterialTheme.colorScheme.tertiary
                        PlatformAccountState.LOGGED_OUT ->
                            MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (account.isLoggedIn) {
                if (onMyPlaylists != null) {
                    TextButton(onClick = onMyPlaylists, enabled = !loadingPlaylists) {
                        Text(if (loadingPlaylists) "拉取中…" else "我的歌单")
                    }
                }
                TextButton(onClick = onLogout) { Text("退出") }
            } else {
                if (PlatformLoginMethod.WEB in capability.methods) {
                    TextButton(onClick = onWebLogin, enabled = !busy) { Text("跳转登录") }
                }
                if (PlatformLoginMethod.QR in capability.methods) {
                    TextButton(onClick = onQrLogin, enabled = !busy) { Text("扫码登录") }
                }
            }
        }
        // 凭据用途分离（骨架，视觉待预览）：登录后才有意义，未登录不展示假开关
        if (account.isLoggedIn) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = {
                        onCredentialUse(
                            credentialUse.copy(
                                allowSyncPlaylists = !credentialUse.allowSyncPlaylists,
                            ),
                        )
                    },
                ) {
                    Text(
                        "仅同步歌单：" +
                            if (credentialUse.allowSyncPlaylists) "开" else "关",
                    )
                }
                // 无直连解析的平台（网易云/酷我）「用于解析」没有
                // 消费方：不给可拨的假开关，明确标注不适用
                if (platform.resolveCredentialApplicable) {
                    TextButton(
                        onClick = {
                            onCredentialUse(
                                credentialUse.copy(
                                    allowResolve = !credentialUse.allowResolve,
                                ),
                            )
                        },
                    ) {
                        Text(
                            "用于解析：" +
                                if (credentialUse.allowResolve) "开" else "关",
                        )
                    }
                } else {
                    Text(
                        text = "用于解析：不适用（无直连解析）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = "关掉「用于解析」后直连按匿名取链（无直连的平台不适用）；" +
                    "关掉「仅同步歌单」后个人歌单与搜索完整度不再用登录态。" +
                    "默认双开，与此前行为一致。",
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 跳转登录：App 内打开官方页面（域名白名单），登完提取 cookie。
 * Custom Tab 拿不到 cookie，所以必须用内嵌页面；密码只进官方页。
 */
@Composable
private fun WebLoginDialog(
    platform: MusicPlatform,
    loginUrl: String?,
    domains: List<String>,
    hasLoginCookie: (String) -> Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onComplete: (String) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    var completed by remember(platform) { mutableStateOf(false) }

    fun extractCookie(): String {
        val manager = CookieManager.getInstance()
        val merged = LinkedHashMap<String, String>()
        // 白名单后缀逐个查：父域 cookie 在子域 URL 下也能取到
        val hosts = domains.flatMap { listOf(it, "www.$it") }
        for (host in hosts) {
            manager.getCookie("https://$host")?.split(';')?.forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    merged[part.substring(0, eq).trim()] =
                        part.substring(eq + 1).trim()
                }
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${platform.label}官方登录",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Button(
                        onClick = { if (!completed) { completed = true; onComplete(extractCookie()) } },
                        enabled = !busy,
                    ) { Text(if (busy) "确认中…" else "我已登录完成") }
                }
                Text(
                    text = "在官方页面完成登录后会自动返回；没自动返回就点「我已登录完成」",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            val manager = CookieManager.getInstance()
                            manager.setAcceptCookie(true)
                            manager.setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): Boolean {
                                    val host = request.url.host?.lowercase() ?: return true
                                    val allowed = domains.any {
                                        host == it || host.endsWith(".$it")
                                    }
                                    // 白名单外不跳：登录页不该把用户带去别处
                                    return !allowed
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    if (completed) return
                                    val cookie = extractCookie()
                                    if (cookie.isNotBlank() &&
                                        hasLoginCookie(cookie)
                                    ) {
                                        completed = true
                                        onComplete(cookie)
                                    }
                                }
                            }
                            loginUrl?.let { loadUrl(it) }
                        }
                    },
                    onRelease = { webView ->
                        webView.stopLoading()
                        webView.destroy()
                    },
                )
            }
        }
    }
}


/** 保存二维码到相册（同机扫码用）；API 29 以下落 App 外部目录并如实提示 */
private fun saveQrImage(
    context: android.content.Context,
    bitmap: Bitmap,
    platform: MusicPlatform,
): String {
    val name = "yieyu-login-${platform.apiValue}-${System.currentTimeMillis()}.png"
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/YieYuMusic",
                )
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: return "保存失败：相册写入被拒绝"
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return "保存失败：相册写入被拒绝"
            "二维码已保存到相册 Pictures/YieYuMusic"
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                ?: return "保存失败：外部目录不可用"
            FileOutputStream(File(dir, name)).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            "二维码已保存到 ${dir.absolutePath}/$name（旧系统不能直接写相册）"
        }
    } catch (e: Exception) {
        "保存失败：${e.message ?: "未知错误"}"
    }
}
