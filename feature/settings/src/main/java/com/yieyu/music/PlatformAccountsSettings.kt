package com.yieyu.music

// ALLOW_MEDIASTORE：仅把用户主动保存的登录二维码图片写入相册（insert），
// 不查询/不扫描本地媒体库 ALLOW_LOGIN_WEBVIEW：仅用于打开各平台官方登录页（域名白名单）；ALLOW_LOGIN_WEBVIEW：仅用于打开各平台官方登录页（域名白名单），密码只进官方页面。

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import androidx.compose.material3.Switch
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
import com.yieyu.core.domain.model.Song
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
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.yieyu.core.ui.AppPrefs

/** 支持登录后同步个人歌单的平台（其余平台不给假入口） */
private val MY_PLAYLIST_PLATFORMS = setOf(
    MusicPlatform.NETEASE,
    MusicPlatform.QQ,
    MusicPlatform.KUGOU,
    MusicPlatform.KUWO,
    MusicPlatform.BILIBILI,
)

/** 扫码确认直达：二维码内容本身就是官方确认链接时，点一下拉起官方 App 确认，免存图片再扫。
 * 只认 https 链接形态（QQ 是图片码、酷狗可能只是令牌串，都不给假按钮，保存图片扫码兜底照旧）。 */
data class QrConfirmTarget(val url: String, val packageName: String)

fun qrConfirmTarget(
    platform: MusicPlatform,
    qrContent: String?,
): QrConfirmTarget? {
    val url = qrContent?.trim()?.takeIf { it.startsWith("https://") } ?: return null
    val packageName = when (platform) {
        MusicPlatform.NETEASE -> "com.netease.cloudmusic"
        MusicPlatform.BILIBILI -> "tv.danmaku.bili"
        MusicPlatform.KUGOU -> "com.kugou.android"
        MusicPlatform.QISHUI -> "com.luna.music"
        else -> return null
    }
    return QrConfirmTarget(url = url, packageName = packageName)
}

/** 进页自动补同步名单：支持个人歌单、已登录、同步开关开、本次进程没自动跑过 */
fun autoSyncPending(
    accounts: Map<MusicPlatform, PlatformAccount>,
    credentialUses: Map<MusicPlatform, CredentialUse>,
    alreadyAutoSynced: Set<MusicPlatform>,
): List<MusicPlatform> = MY_PLAYLIST_PLATFORMS.filter { platform ->
    platform !in alreadyAutoSynced &&
        accounts[platform]?.state == PlatformAccountState.LOGGED_IN &&
        (credentialUses[platform] ?: CredentialUse()).allowSyncPlaylists
}

/** 一次整批同步的实数账：成功几个、共多少首、新增多少、没拿到多少、失败哪几个 */
data class PlaylistSyncSummary(
    val syncedPlaylists: Int = 0,
    val totalSongs: Int = 0,
    val addedSongs: Int = 0,
    val missingSongs: Int = 0,
    val failedNames: List<String> = emptyList(),
) {
    operator fun plus(other: PlaylistSyncSummary): PlaylistSyncSummary =
        PlaylistSyncSummary(
            syncedPlaylists = syncedPlaylists + other.syncedPlaylists,
            totalSongs = totalSongs + other.totalSongs,
            addedSongs = addedSongs + other.addedSongs,
            missingSongs = missingSongs + other.missingSongs,
            failedNames = failedNames + other.failedNames,
        )
}

/** 同步写入计划：同名复用已有歌单只加新歌，不加后缀堆副本；空白名给兜底名 */
data class PlaylistSyncWritePlan(val name: String, val reuseExisting: Boolean)

fun playlistSyncWritePlan(
    importedName: String,
    existingNames: Set<String>,
): PlaylistSyncWritePlan {
    val name = importedName.trim().takeIf { it.isNotEmpty() } ?: "未命名歌单"
    return PlaylistSyncWritePlan(name = name, reuseExisting = name in existingNames)
}

/** 同步完成的人话实数：几个歌单、共多少首、新增多少，失败与没拿到的都点名 */
fun playlistSyncSummaryMessage(
    platformLabel: String,
    summary: PlaylistSyncSummary,
): String = when {
    summary.syncedPlaylists == 0 && summary.failedNames.isEmpty() ->
        "${platformLabel}账号下没有歌单，没什么可同步的"
    summary.syncedPlaylists == 0 ->
        "${platformLabel}歌单同步失败 ${summary.failedNames.size} 个" +
            "（${summary.failedNames.joinToString("、")}），稍后点「同步全部歌单」重试"
    else -> "已同步 ${summary.syncedPlaylists} 个${platformLabel}歌单" +
        "，共 ${summary.totalSongs} 首，新增 ${summary.addedSongs} 首" +
        ("，${summary.missingSongs} 首下架/超上限没拿到"
            .takeIf { summary.missingSongs > 0 } ?: "") +
        ("，失败 ${summary.failedNames.size} 个" +
            "（${summary.failedNames.joinToString("、")}）"
            .takeIf { summary.failedNames.isNotEmpty() } ?: "")
}

data class PlatformAccountsUiState(
    val message: String? = null,
    val busyPlatform: MusicPlatform? = null,
    val qrPlatform: MusicPlatform? = null,
    val qrBitmap: Bitmap? = null,
    val qrStatus: String = "",
    /** 点一下跳官方 App 确认的目标（链接形态不成立时为 null，不给假按钮） */
    val qrConfirmTarget: QrConfirmTarget? = null,
    val webPlatform: MusicPlatform? = null,
    /** 已拉到的个人歌单及其平台（一次只展示一个平台的） */
    val myPlaylists: List<OnlinePlaylist>? = null,
    val myPlaylistsPlatform: MusicPlatform? = null,
    val loadingPlaylists: Boolean = false,
    val importingPlaylistId: String? = null,
    /** 正在整批同步歌单的平台（防重复触发，进度走 message） */
    val syncingPlatform: MusicPlatform? = null,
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
    private var syncJob: Job? = null

    /** 进平台账号页：探活已登录平台，再给已登录平台补一次自动同步。
     * 只挂登录成功回调时，覆盖更新的已登录用户永不触发、歌单进不来；
     * 同平台本次进程只自动跑一次，防反复进页刷爆，手动按钮仍可再跑。 */
    fun refreshAll() {
        viewModelScope.launch {
            accounts.value.values
                .filter { it.state != PlatformAccountState.LOGGED_OUT }
                .forEach { runCatching { accountsRepo.refreshAccount(it.platform) } }
            autoSyncLoggedInOnce()
        }
    }

    private suspend fun autoSyncLoggedInOnce() {
        val pending = autoSyncPending(
            accounts = accounts.value,
            credentialUses = credentialUses.value,
            alreadyAutoSynced = autoSyncedPlatforms,
        )
        pending.forEach { platform ->
            autoSyncedPlatforms += platform
            // 整批同步一次只跑一个平台，等上一批收尾再接下一个
            while (_state.value.syncingPlatform != null) delay(500)
            syncAllPlaylists(platform)
            syncJob?.join()
        }
    }

    private companion object {
        /** 本次进程已自动补同步过的平台（进程级，页面重建不重跑） */
        val autoSyncedPlatforms: MutableSet<MusicPlatform> = ConcurrentHashMap.newKeySet()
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
        _state.value.busyPlatform?.let { _ -> return }
        _state.update { it.copy(busyPlatform = platform) }
        viewModelScope.launch {
            try {
                val account = accountsRepo.completeWebLogin(platform, cookieHeader)
                _state.update { it.copy(busyPlatform = null, webPlatform = null) }
                onLoginSuccess(platform, account.nickname)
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
            it.copy(
                qrPlatform = platform,
                qrBitmap = null,
                qrStatus = "正在生成二维码…",
                qrConfirmTarget = null,
                message = null,
            )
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
                ?: run {
                    _state.update { it.copy(qrStatus = "二维码图片生成失败，请重试") }
                    return@launch
                }
            val confirmTarget = qrConfirmTarget(platform, session.qrContent)
            _state.update {
                it.copy(
                    qrBitmap = bitmap,
                    qrConfirmTarget = confirmTarget,
                    qrStatus = confirmTarget?.let { _ ->
                        "点下面按钮打开${platform.label} App 确认就行，不行再保存图片扫码"
                    } ?: "请用${platform.label} App 扫码（同机可保存图片后扫）",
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
                            it.copy(qrPlatform = null, qrBitmap = null, qrConfirmTarget = null)
                        }
                        onLoginSuccess(platform, result.account.nickname)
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
        _state.update {
            it.copy(qrPlatform = null, qrBitmap = null, qrStatus = "", qrConfirmTarget = null)
        }
    }

    /** 跳官方 App 确认后的状态文案（轮询不停，切回来照常等确认结果） */
    fun noteQrStatus(text: String) {
        _state.update { it.copy(qrStatus = text) }
    }

    fun logout(platform: MusicPlatform) {
        (platform == _state.value.syncingPlatform).takeIf { it }?.let { _ ->
            syncJob?.cancel()
        }
        viewModelScope.launch {
            accountsRepo.logout(platform)
            // WebView cookie 全清：其它平台的已存登录态不受影响，
            // 下次跳转登录重新走官方页即可
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            _state.update { state ->
                state.copy(
                    message = "已退出${platform.label}，本机登录状态已删除",
                    myPlaylists = state.myPlaylists
                        .takeUnless { platform == state.myPlaylistsPlatform },
                    myPlaylistsPlatform = state.myPlaylistsPlatform
                        .takeUnless { platform == it },
                    syncingPlatform = state.syncingPlatform
                        .takeUnless { platform == it },
                )
            }
        }
    }

    fun loadMyPlaylists(platform: MusicPlatform) {
        _state.value.takeIf {
            !it.loadingPlaylists && it.syncingPlatform == null
        } ?: return
        _state.update { it.copy(loadingPlaylists = true, message = null) }
        viewModelScope.launch {
            try {
                val playlists = accountsRepo.myPlaylists(platform)
                _state.update {
                    it.copy(
                        loadingPlaylists = false,
                        myPlaylists = playlists,
                        myPlaylistsPlatform = platform,
                        message = "${platform.label}账号下没有歌单"
                            .takeIf { playlists.isEmpty() }
                            ?: "拉到 ${playlists.size} 个${platform.label}歌单，点一个导入到本机",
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

    /** 登录成功即同步：支持个人歌单的平台直接整批同步，其余只报登录成功 */
    private fun onLoginSuccess(platform: MusicPlatform, nickname: String?) {
        val note = "${platform.label}登录成功" +
            (nickname?.let { name -> "（$name）" } ?: "")
        platform.takeIf { it in MY_PLAYLIST_PLATFORMS }
            ?.let { syncAllPlaylists(it, note) }
            ?: _state.update { it.copy(message = note) }
    }

    /** 整批同步该平台全部个人歌单到本机；登录后自动走这里，已登录也可一键补同步 */
    fun syncAllPlaylists(platform: MusicPlatform, loginNote: String? = null) {
        _state.value.takeIf {
            it.syncingPlatform == null && it.importingPlaylistId == null
        } ?: return
        val allowSync = (credentialUses.value[platform] ?: CredentialUse())
            .allowSyncPlaylists
        allowSync.takeIf { it }?.let { _ ->
            _state.update {
                it.copy(
                    syncingPlatform = platform,
                    message = listOfNotNull(
                        loginNote, "正在同步${platform.label}歌单…",
                    ).joinToString("。"),
                )
            }
            syncJob = viewModelScope.launch {
                try {
                    val summary = syncPlaylists(platform, loginNote)
                    _state.update {
                        it.copy(
                            syncingPlatform = null,
                            message = listOfNotNull(
                                loginNote,
                                playlistSyncSummaryMessage(platform.label, summary),
                            ).joinToString("。"),
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            syncingPlatform = null,
                            message = listOfNotNull(
                                loginNote,
                                syncFailureMessage(platform, e),
                            ).joinToString("。"),
                        )
                    }
                }
            }
        } ?: _state.update {
            it.copy(
                message = listOfNotNull(
                    loginNote,
                    "「仅同步歌单」开关关着，没同步歌单；" +
                        "在本平台行打开「仅同步歌单」后点「同步全部歌单」",
                ).joinToString("。"),
            )
        }
    }

    /** 逐个同步：单个失败记名字继续下一个，整批拉取失败直接抛给上层如实报 */
    private suspend fun syncPlaylists(
        platform: MusicPlatform,
        loginNote: String?,
    ): PlaylistSyncSummary {
        val playlists = accountsRepo.myPlaylists(platform)
        _state.update {
            it.copy(myPlaylists = playlists, myPlaylistsPlatform = platform)
        }
        return playlists.foldIndexed(PlaylistSyncSummary()) { index, acc, playlist ->
            _state.update {
                it.copy(
                    message = listOfNotNull(
                        loginNote,
                        "正在同步${platform.label}歌单" +
                            "（第 ${index + 1}/${playlists.size} 个「${playlist.name}」）…",
                    ).joinToString("。"),
                )
            }
            acc + syncOnePlaylist(platform, playlist)
        }
    }

    private suspend fun syncOnePlaylist(
        platform: MusicPlatform,
        playlist: OnlinePlaylist,
    ): PlaylistSyncSummary = runCatching {
        val imported = playlistImport.fetch(platform, playlist.id)
        PlaylistSyncSummary(
            syncedPlaylists = 1,
            totalSongs = imported.songs.size,
            addedSongs = writeToLibrary(imported.name, imported.songs),
            missingSongs = imported.missingCount,
        )
    }.getOrElse { e ->
        when (e) {
            // 退出登录取消同步时不许把取消吞成单个失败继续跑
            is kotlinx.coroutines.CancellationException -> throw e
            else -> PlaylistSyncSummary(failedNames = listOf(playlist.name))
        }
    }

    /** 同名歌单往里加（addAll 按歌曲键去重只加新歌），没有才新建，不堆副本 */
    private fun writeToLibrary(name: String, songs: List<Song>): Int {
        val plan = playlistSyncWritePlan(name, library.playlists.map { it.name }.toSet())
        val target = library.playlists.firstOrNull { it.name == plan.name }
            ?: library.createPlaylist(plan.name)
            ?: throw PlatformLoginException("本机歌单创建失败")
        return library.addAllToPlaylist(target.id, songs)
    }

    private fun syncFailureMessage(platform: MusicPlatform, e: Throwable): String =
        when (e) {
            is PlatformLoginException -> e.message ?: "${platform.label}歌单同步失败"
            else -> "${platform.label}歌单同步失败，请稍后重试；还不行就重新登录后再同步"
        }

    /** 点歌单 = 同步这一个到本机资料库（与整批同步同口径：同名只加新歌） */
    fun importMyPlaylist(platform: MusicPlatform, playlist: OnlinePlaylist) {
        _state.value.takeIf {
            it.importingPlaylistId == null && it.syncingPlatform == null
        } ?: return
        _state.update { it.copy(importingPlaylistId = playlist.id) }
        viewModelScope.launch {
            try {
                val imported = playlistImport.fetch(platform, playlist.id)
                val plan = playlistSyncWritePlan(
                    imported.name, library.playlists.map { it.name }.toSet(),
                )
                val added = writeToLibrary(imported.name, imported.songs)
                _state.update {
                    it.copy(
                        importingPlaylistId = null,
                        message = "已同步「${plan.name}」新增 $added 首" +
                            "（共 ${imported.songs.size} 首）" +
                            ("，${imported.missingCount} 首下架/超上限没拿到"
                                .takeIf { imported.missingCount > 0 } ?: ""),
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        importingPlaylistId = null,
                        message = syncFailureMessage(platform, e),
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
                    setPixel(x, y, 0xFF000000.toInt().takeIf { matrix[x, y] } ?: 0xFFFFFFFF.toInt())
                }
            }
        }
    }.getOrNull()
}

/** 设置页「平台账号」分组：每平台一行，状态 + 跳转/扫码登录 + 退出。登录收益：QQ 全量搜索与直连播放、汽水完整版、
 * 五平台个人歌单同步。 */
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
                    onMyPlaylists = platform
                        .takeIf { it in MY_PLAYLIST_PLATFORMS }
                        ?.let { { viewModel.loadMyPlaylists(platform) } },
                    onSyncAll = platform
                        .takeIf { it in MY_PLAYLIST_PLATFORMS }
                        ?.let { { viewModel.syncAllPlaylists(platform) } },
                    syncing = state.syncingPlatform == platform,
                    loadingPlaylists = state.loadingPlaylists,
                    credentialUse = credentialUses[platform] ?: CredentialUse(),
                    onCredentialUse = { use ->
                        viewModel.setCredentialUse(platform, use)
                    },
                )
            }
            // QQ「我在听歌」状态同步开关：播 QQ 歌时上报，QQ 状态显示在听什么歌
            val appPrefs by AppPrefs.state.collectAsStateWithLifecycle()
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("同步QQ听歌状态", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "登录QQ后播QQ的歌，QQ上「我在听歌」状态同步显示",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onBackgroundVariant,
                    )
                }
                Switch(
                    checked = appPrefs.qqListeningSyncEnabled,
                    onCheckedChange = { value ->
                        AppPrefs.update { it.copy(qqListeningSyncEnabled = value) }
                    },
                )
            }
            state.myPlaylists?.let { playlists ->
                playlists.isNotEmpty().takeIf { it }?.let { _ ->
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
                            (state.importingPlaylistId == playlist.id)
                                .takeIf { it }?.let { _ ->
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            } ?: TextButton(
                                    enabled = state.syncingPlatform == null,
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
                    state.qrBitmap?.let { bitmap ->
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "登录二维码",
                            modifier = Modifier.size(220.dp),
                        )
                    } ?: CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                    )
                    Text(
                        text = state.qrStatus,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    state.qrConfirmTarget?.let { target ->
                        Button(
                            onClick = {
                                viewModel.noteQrStatus(
                                    openQrConfirmApp(context, platform, target),
                                )
                            },
                        ) { Text("打开${platform.label} App 确认") }
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(
                        onClick = {
                            val bitmap = state.qrBitmap
                            bitmap?.let { bitmap ->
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
    onSyncAll: (() -> Unit)?,
    syncing: Boolean,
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
            busy.takeIf { it }?.let { _ ->
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            account.isLoggedIn.takeIf { it }?.let { _ ->
                onMyPlaylists?.let { onMyPlaylists ->
                    TextButton(onClick = onMyPlaylists, enabled = !loadingPlaylists) {
                        Text("拉取中…".takeIf { loadingPlaylists } ?: "我的歌单")
                    }
                }
                onSyncAll?.let { onSyncAll ->
                    TextButton(onClick = onSyncAll, enabled = !syncing) {
                        Text("同步中…".takeIf { syncing } ?: "同步全部歌单")
                    }
                }
                TextButton(onClick = onLogout) { Text("退出") }
            } ?: run {
                (PlatformLoginMethod.WEB in capability.methods).takeIf { it }?.let { _ ->
                    TextButton(onClick = onWebLogin, enabled = !busy) { Text("跳转登录") }
                }
                (PlatformLoginMethod.QR in capability.methods).takeIf { it }?.let { _ ->
                    TextButton(onClick = onQrLogin, enabled = !busy) { Text("扫码登录") }
                }
            }
        }
        // 凭据用途分离（骨架，视觉待预览）：登录后才有意义，未登录不展示假开关
        account.isLoggedIn.takeIf { it }?.let { _ ->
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
                            ("开".takeIf { credentialUse.allowSyncPlaylists } ?: "关"),
                    )
                }
                // 无直连解析的平台（网易云/酷我）「用于解析」没有
                // 消费方：不给可拨的假开关，明确标注不适用
                platform.resolveCredentialApplicable
                    .takeIf { it }?.let { _ ->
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
                                ("开".takeIf { credentialUse.allowResolve } ?: "关"),
                        )
                    }
                } ?: Text(
                    text = "用于解析：不适用（无直连解析）",
                        style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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

/** 跳转登录：App 内打开官方页面（域名白名单），登完提取 cookie。Custom Tab 拿不到 cookie，
 * 所以必须用内嵌页面；密码只进官方页。 */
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
                (eq > 0).takeIf { it }?.let { _ ->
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
                        onClick = {
                            completed.takeUnless { it }?.let { _ ->
                                completed = true
                                onComplete(extractCookie())
                            }
                        },
                        enabled = !busy,
                    ) { Text("确认中…".takeIf { busy } ?: "我已登录完成")}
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
                                    completed.takeIf { it }?.let { _ -> return }
                                    val cookie = extractCookie()
                                    (cookie.isNotBlank() &&
                                        hasLoginCookie(cookie)).takeIf { it }?.let { _ ->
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


/** 拉起官方 App 打开确认链接：指定包名优先，拉不起退通用打开（浏览器/系统选择），
 * 再不行如实提示没装或用保存图片扫码；轮询在后台照常跑，确认完切回来自动接着同步。 */
private fun openQrConfirmApp(
    context: Context,
    platform: MusicPlatform,
    target: QrConfirmTarget,
): String {
    val uri = Uri.parse(target.url)
    val opened = runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(target.packageName))
    }.isSuccess
    val fallbackOpened = opened || runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }.isSuccess
    return when {
        opened ->
            "已打开${platform.label} App，在那边确认登录后切回来就行，这边会自动接着同步"
        fallbackOpened ->
            "没能直接拉起${platform.label} App，已打开确认链接；在那边确认后切回来，" +
                "不行就保存图片扫码"
        else ->
            "打不开${platform.label} App，可能还没装；装了再试，或保存图片后扫码"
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
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q).takeIf { it }?.let { _ ->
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
        } ?: run {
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
