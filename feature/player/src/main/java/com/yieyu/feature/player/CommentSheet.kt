package com.yieyu.feature.player

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Comment
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import com.yieyu.core.domain.model.CommentImage
import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.CommentWriteResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongComment
import com.yieyu.core.domain.repository.COMMENT_IMAGE_PLATFORMS
import com.yieyu.core.domain.repository.COMMENT_LIKE_PLATFORMS
import com.yieyu.core.domain.repository.COMMENT_POST_PLATFORMS
import com.yieyu.core.domain.repository.CommentRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.PlatformAccountRepository
import com.yieyu.core.ui.GlassSurface
import com.yieyu.core.ui.LocalYieYuTokens
import com.yieyu.core.ui.YieYuLayout
import com.yieyu.core.ui.YieYuShapes
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 评论面板状态：歌曲 + 状态是单一数据源，状态用密封类穷尽， UI 不靠多个布尔量拼「加载中/空/失败/暂无
 * 」。 */
data class CommentSheetState(
    val song: Song? = null,
    val status: Status = Status.Loading,
    /** 评论草稿与待发图片（选了图未点发送不上传） */
    val draft: String = "",
    val pendingImageName: String? = null,
    val sending: Boolean = false,
    /** 发送/点赞结果人话（成功也报，不吞） */
    val writeMessage: String? = null,
) {
    val songKey: String? get() = song?.let { "${it.source.name}|${it.id}" }

    sealed interface Status {
        data object Loading : Status

        data class Content(
            val hot: List<SongComment>,
            val comments: List<SongComment>,
            val total: Long,
            val hasMore: Boolean,
            val note: String? = null,
            val loadingMore: Boolean = false,
            val loadMoreError: String? = null,
        ) : Status

        data class Empty(val total: Long) : Status

        data class Unsupported(val reason: String) : Status

        data class Failed(val message: String) : Status
    }
}

@HiltViewModel
class CommentViewModel @Inject constructor(
    private val repository: CommentRepository,
    accountsRepo: PlatformAccountRepository,
) : ViewModel() {

    /** 各平台登录态：决定评论框是输入框还是「登录后可评论」引导 */
    val accounts = accountsRepo.accounts

    private val _state = MutableStateFlow(CommentSheetState())
    val state: StateFlow<CommentSheetState> = _state.asStateFlow()

    private var job: Job? = null
    private var nextPage: Int = 0

    /** 打开/跟随歌曲：同一首且已有内容（或正在加载）就保留，切歌则取消旧请求、
     * 整表换成新歌的加载态——旧歌评论不会串到新歌面板。 */
    fun open(song: Song) {
        val current = _state.value
        val sameSong = current.songKey == songKeyOf(song)
        val settled = current.status is CommentSheetState.Status.Content ||
            current.status is CommentSheetState.Status.Loading
        (sameSong && settled).takeIf { it }?.let { return }
        loadFirstPage(song)
    }

    fun retry() {
        _state.value.song?.let { loadFirstPage(it) }
    }

    private var pendingImage: CommentImage? = null

    fun setDraft(text: String) {
        _state.update { it.copy(draft = text.take(MAX_DRAFT_CHARS)) }
    }

    fun setPendingImage(image: CommentImage?) {
        pendingImage = image
        _state.update { it.copy(pendingImageName = image?.fileName) }
    }

    fun showWriteMessage(message: String) {
        _state.update { it.copy(writeMessage = message) }
    }

    /** 点发送才真发（带图时此刻才上传）；成功清草稿并刷新列表，失败人话留框里 */
    fun send() {
        val current = _state.value
        val song = current.song ?: return
        current.takeIf { it.sending }?.let { return }
        val text = current.draft.trim()
        val image = pendingImage
        (text.isEmpty() && image == null).takeIf { it }?.let {
            showWriteMessage("先写点什么或选张图再发送")
            return
        }
        _state.update { it.copy(sending = true, writeMessage = null) }
        viewModelScope.launch {
            val result = repository.postComment(song, text, image)
            _state.update { it.copy(sending = false) }
            when (result) {
                CommentWriteResult.Success -> {
                    pendingImage = null
                    _state.update {
                        it.copy(draft = "", pendingImageName = null,
                            writeMessage = "评论已发送")
                    }
                    loadFirstPage(song)
                }
                is CommentWriteResult.NotLoggedIn -> showWriteMessage(
                    "还没登录${result.platform.label}，去设置→平台账号登录后可评论",
                )
                is CommentWriteResult.Unsupported ->
                    showWriteMessage(result.reason)
                is CommentWriteResult.Failure -> showWriteMessage(result.message)
            }
        }
    }

    /** 点赞乐观更新：先翻状态与计数，服务端失败回滚并人话提示 */
    fun toggleLike(comment: SongComment) {
        val current = _state.value
        val song = current.song ?: return
        val content = current.status as? CommentSheetState.Status.Content ?: return
        val target = !comment.liked
        fun flip(list: List<SongComment>): List<SongComment> = list.map {
            listOf(
                it.copy(
                    liked = target,
                    likeCount = (it.likeCount + listOf(-1L, 1L)[target.compareTo(false)])
                        .coerceAtLeast(0L),
                ).takeIf { c -> c.id == comment.id },
                it,
            ).filterNotNull().first()
        }
        _state.value = current.copy(
            status = content.copy(
                hot = flip(content.hot),
                comments = flip(content.comments),
            ),
        )
        viewModelScope.launch {
            val result = repository.likeComment(song, comment.id, target)
            (result is CommentWriteResult.Success).takeUnless { it }?.let {
                val now = _state.value
                val latest = now.status as? CommentSheetState.Status.Content
                latest?.let {
                    fun revert(list: List<SongComment>): List<SongComment> =
                        list.map { c ->
                            listOf(
                                c.copy(
                                    liked = comment.liked,
                                    likeCount = comment.likeCount,
                                ).takeIf { x -> x.id == comment.id },
                                c,
                            ).filterNotNull().first()
                        }
                    _state.value = now.copy(
                        status = it.copy(
                            hot = revert(it.hot),
                            comments = revert(it.comments),
                        ),
                    )
                }
                showWriteMessage(
                    when (result) {
                        is CommentWriteResult.NotLoggedIn ->
                            "还没登录${result.platform.label}，登录后可点赞"
                        is CommentWriteResult.Unsupported -> result.reason
                        is CommentWriteResult.Failure -> result.message
                        CommentWriteResult.Success -> ""
                    },
                )
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        val song = current.song ?: return
        val content = current.status as? CommentSheetState.Status.Content ?: return
        content.takeIf { !it.hasMore || it.loadingMore }?.let { return }
        val key = current.songKey
        _state.value = current.copy(
            status = content.copy(loadingMore = true, loadMoreError = null),
        )
        job?.cancel()
        job = viewModelScope.launch {
            val result = repository.comments(song, nextPage, PAGE_SIZE)
            // 竞态校验：请求期间切了歌，这页直接丢弃
            val state = _state.value
            state.songKey.takeIf { it != key }?.let { return@launch }
            val latest = state.status as? CommentSheetState.Status.Content
                ?: return@launch
            nextPage += (result is CommentResult.Page).compareTo(false)
            _state.value = state.copy(
                status = when (result) {
                    is CommentResult.Page -> latest.copy(
                        comments = (latest.comments + result.page.comments)
                            .distinctBy { it.id },
                        total = result.page.total,
                        hasMore = result.page.hasMore,
                        note = result.page.note ?: latest.note,
                        loadingMore = false,
                        loadMoreError = null,
                    )
                    is CommentResult.Empty -> latest.copy(
                        hasMore = false,
                        loadingMore = false,
                        loadMoreError = null,
                    )
                    is CommentResult.Unsupported -> latest.copy(
                        hasMore = false,
                        loadingMore = false,
                        loadMoreError = result.reason,
                    )
                    is CommentResult.Failure -> latest.copy(
                        loadingMore = false,
                        loadMoreError = result.message,
                    )
                },
            )
        }
    }

    private fun loadFirstPage(song: Song) {
        job?.cancel()
        nextPage = 0
        // 同一首刷新保留草稿/待发图/写结果文案，切歌才清
        val keep = _state.value.takeIf { it.songKey == songKeyOf(song) }
        _state.value = CommentSheetState(
            song = song,
            status = CommentSheetState.Status.Loading,
            draft = keep?.draft.orEmpty(),
            pendingImageName = keep?.pendingImageName,
            writeMessage = keep?.writeMessage,
        )
        keep ?: run { pendingImage = null }
        val key = songKeyOf(song)
        job = viewModelScope.launch {
            val result = repository.comments(song, page = 0, pageSize = PAGE_SIZE)
            _state.value.songKey.takeIf { it != key }?.let { return@launch }
            nextPage = 1
            _state.update { state ->
                state.copy(
                    status = when (result) {
                        is CommentResult.Page -> CommentSheetState.Status.Content(
                            hot = result.page.hot.distinctBy { it.id },
                            comments = result.page.comments.distinctBy { it.id },
                            total = result.page.total,
                            hasMore = result.page.hasMore,
                            note = result.page.note,
                        )
                        is CommentResult.Empty ->
                            CommentSheetState.Status.Empty(result.total)
                        is CommentResult.Unsupported ->
                            CommentSheetState.Status.Unsupported(result.reason)
                        is CommentResult.Failure ->
                            CommentSheetState.Status.Failed(result.message)
                    },
                )
            }
        }
    }

    private fun songKeyOf(song: Song): String = "${song.source.name}|${song.id}"

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_DRAFT_CHARS = 500
    }
}

/** 评论底部面板（约 85% 高，玻璃底与播放页一致）。切歌时面板若开着，
 * [LaunchedEffect] 按 songKey 跟随新歌重载；关闭面板不取消请求，重开同一首直接看已加载内容。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommentSheet(
    song: Song,
    onDismiss: () -> Unit,
    viewModel: CommentViewModel = hiltViewModel(),
) {
    LaunchedEffect(song.source, song.id) { viewModel.open(song) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val tokens = LocalYieYuTokens.current
    var previewImage by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color.Transparent,
        dragHandle = null,
    ) {
        GlassSurface(
            modifier = Modifier
                .fillMaxWidth()
                // 面板统一 0.618 软锚点：上方露出背景，评论在面板内滚动
                .fillMaxHeight(YieYuLayout.SHEET_FRACTION),
            shape = YieYuShapes.sheet,
            backdrop = false,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp),
            ) {
                CommentHeader(
                    song = song,
                    status = state.status,
                    onRefresh = viewModel::retry,
                    onClose = onDismiss,
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (val status = state.status) {
                        CommentSheetState.Status.Loading -> CenteredNote(
                            text = "评论加载中…",
                            showProgress = true,
                        )
                        is CommentSheetState.Status.Content -> CommentList(
                            content = status,
                            likeEnabled = song.source in COMMENT_LIKE_PLATFORMS,
                            onLoadMore = viewModel::loadMore,
                            onLike = viewModel::toggleLike,
                            onImageClick = { previewImage = it },
                        )
                        is CommentSheetState.Status.Empty -> CenteredNote(
                            text = listOf(
                                "这首歌还没有评论", "暂无可展示的评论",
                            )[(status.total > 0).compareTo(false)],
                        )
                        is CommentSheetState.Status.Unsupported -> CenteredNote(
                            text = "该平台暂无评论",
                            subText = status.reason,
                        )
                        is CommentSheetState.Status.Failed -> CenteredNote(
                            text = "评论加载失败",
                            subText = status.message,
                            retryLabel = "重试",
                            onRetry = viewModel::retry,
                        )
                    }
                }
                CommentComposer(
                    song = song,
                    state = state,
                    loggedIn = accounts[song.source]?.isLoggedIn == true,
                    onDraft = viewModel::setDraft,
                    onImage = viewModel::setPendingImage,
                    onSend = viewModel::send,
                    onMessage = viewModel::showWriteMessage,
                )
            }
        }
    }
    previewImage?.let { url ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { previewImage = null },
            confirmButton = {
                TextButton(onClick = { previewImage = null }) { Text("关闭") }
            },
            text = {
                AsyncImage(
                    model = url,
                    contentDescription = "评论图片大图",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }
}

/** 评论输入区：可写平台+已登录给输入框（哔哩可带图）；未登录引导去设置登录；
 * 不支持写的平台如实说明，不给假入口。 */
@Composable
private fun CommentComposer(
    song: Song,
    state: CommentSheetState,
    loggedIn: Boolean,
    onDraft: (String) -> Unit,
    onImage: (CommentImage?) -> Unit,
    onSend: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val context = LocalContext.current
    fun readImage(uri: Uri) {
        val image = runCatching {
            val mime = context.contentResolver.getType(uri) ?: "image/jpeg"
            val bytes = context.contentResolver.openInputStream(uri)
                ?.use { it.readBytes() }
            val ext = mime.substringAfter('/', "jpg")
            bytes?.takeIf { it.isNotEmpty() && it.size <= 10 * 1024 * 1024 }
                ?.let { CommentImage(it, "comment.$ext", mime) }
        }.getOrNull()
        image?.let(onImage) ?: onMessage("图片读不出来或超过 10MB，换一张试试")
    }
    val getContentPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> uri?.let(::readImage) }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let(::readImage) ?: runCatching {
            getContentPicker.launch("image/*")
        }.onFailure { onMessage("这台设备没有可用的选图方式") }
    }
    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        uri?.let(::readImage) ?: runCatching {
            filePicker.launch(arrayOf("image/*"))
        }.onFailure { onMessage("文件选择器打不开") }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        state.writeMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.accent,
            )
        }
        when {
            song.source !in COMMENT_POST_PLATFORMS -> Text(
                text = when (song.source in COMMENT_LIKE_PLATFORMS) {
                    true -> "${song.source.label}评论暂只能看和点赞，发评论接口未接入"
                    false -> "${song.source.label}评论暂只能看，发评论/点赞接口未接入"
                },
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onGlassVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            !loggedIn -> Text(
                text = "登录${song.source.label}后可评论和点赞" +
                    "（设置→平台账号，扫码登录后回来）",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onGlassVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            )
            else -> {
                state.pendingImageName?.let { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Image,
                            contentDescription = null,
                            tint = tokens.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "已选图片，点发送时上传",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onGlass,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { onImage(null) }) { Text("移除") }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (song.source in COMMENT_IMAGE_PLATFORMS).takeIf { it }?.let {
                        IconButton(
                            onClick = {
                                runCatching {
                                    photoPicker.launch(
                                        PickVisualMediaRequest(
                                            ActivityResultContracts
                                                .PickVisualMedia.ImageOnly,
                                        ),
                                    )
                                }.onFailure {
                                    runCatching {
                                        filePicker.launch(arrayOf("image/*"))
                                    }.onFailure {
                                        onMessage("这台设备没有可用的选图方式")
                                    }
                                }
                            },
                            enabled = !state.sending,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Image,
                                contentDescription = "选图片",
                                tint = tokens.onGlassVariant,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = state.draft,
                        onValueChange = onDraft,
                        placeholder = { Text("说点什么…") },
                        enabled = !state.sending,
                        maxLines = 3,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = onSend,
                        enabled = !state.sending &&
                            (state.draft.isNotBlank() ||
                                state.pendingImageName != null),
                    ) {
                        Text(listOf("发送", "发送中…")[state.sending.compareTo(false)])
                    }
                }
                (song.source !in COMMENT_IMAGE_PLATFORMS).takeIf { it }?.let {
                    Text(
                        text = "${song.source.label}暂只能发文字评论",
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onGlassVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CommentHeader(
    song: Song,
    status: CommentSheetState.Status,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val total = when (status) {
        is CommentSheetState.Status.Content -> status.total
        is CommentSheetState.Status.Empty -> status.total
        else -> null
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = total?.takeIf { it > 0 }
                    ?.let { "评论 · ${formatCount(it)}" } ?: "评论",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = tokens.onGlass,
            )
            Text(
                text = listOf(song.title, song.artist)
                    .filter { it.isNotBlank() }
                    .joinToString(" - "),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onGlassVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onRefresh, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = "刷新评论",
                tint = tokens.onGlassVariant,
            )
        }
        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "关闭评论",
                tint = tokens.onGlassVariant,
            )
        }
    }
}

@Composable
private fun CommentList(
    content: CommentSheetState.Status.Content,
    likeEnabled: Boolean,
    onLoadMore: () -> Unit,
    onLike: (SongComment) -> Unit,
    onImageClick: (String) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    val listState = rememberLazyListState()
    // 滚到尾部附近自动下一页；防重复/防竞态在 ViewModel 的状态守卫里
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: -1) to info.totalItemsCount
        }.collect { (lastVisible, totalItems) ->
            totalItems.takeIf { it > 0 && lastVisible >= it - 3 }
                ?.let { onLoadMore() }
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 评论分区表：空分区不入列，标题与条目 key 前缀随分区走
        listOf(
            Triple("hot", "热门评论", content.hot),
            Triple("latest", "最新评论", content.comments),
        ).filter { it.third.isNotEmpty() }.forEach { (prefix, title, comments) ->
            item(key = "$prefix-header") { SectionTitle(title) }
            items(comments, key = { "$prefix-${it.id}" }) {
                CommentRow(it, likeEnabled, onLike, onImageClick)
            }
        }
        item(key = "footer") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when {
                    content.loadingMore -> CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.dp,
                        color = tokens.accent,
                    )
                    content.loadMoreError != null -> {
                        Text(
                            text = "加载更多失败：${content.loadMoreError}",
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onGlassVariant,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = onLoadMore) {
                            Text("重试", color = tokens.accent)
                        }
                    }
                    content.note != null -> Text(
                        text = content.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onGlassVariant,
                        textAlign = TextAlign.Center,
                    )
                    !content.hasMore -> Text(
                        text = "没有更多了",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onGlassVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    val tokens = LocalYieYuTokens.current
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = tokens.onGlass,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp),
    )
}

@Composable
private fun CommentRow(
    comment: SongComment,
    likeEnabled: Boolean,
    onLike: (SongComment) -> Unit,
    onImageClick: (String) -> Unit,
) {
    val tokens = LocalYieYuTokens.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
    ) {
        CommentAvatar(comment)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = comment.nickname,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = tokens.onGlass,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatCommentTime(comment.timeMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onGlassVariant,
                )
            }
            comment.content.takeIf { it.isNotEmpty() }?.let { text ->
                Spacer(Modifier.height(3.dp))
                // 纯文本渲染：不解析 HTML/链接，平台内容只当文字
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.onGlass,
                )
            }
            comment.imageUrls.take(3).forEach { url ->
                Spacer(Modifier.height(6.dp))
                AsyncImage(
                    model = url,
                    contentDescription = "评论图片，点按看大图",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier
                        .fillMaxWidth(0.72f)
                        .clip(YieYuShapes.card)
                        .clickable { onImageClick(url) },
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(enabled = likeEnabled) { onLike(comment) }
                .padding(6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.ThumbUp,
                contentDescription = listOf("点赞", "取消点赞")[comment.liked.compareTo(false)],
                tint = listOf(tokens.onGlassVariant, tokens.accent)[
                    comment.liked.compareTo(false)
                ],
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = formatCount(comment.likeCount),
                style = MaterialTheme.typography.labelSmall,
                color = listOf(tokens.onGlassVariant, tokens.accent)[
                    comment.liked.compareTo(false)
                ],
            )
        }
    }
}

@Composable
private fun CommentAvatar(comment: SongComment) {
    val tokens = LocalYieYuTokens.current
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(tokens.glassTint.copy(alpha = 0.35f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = comment.nickname.firstOrNull()?.toString() ?: "?",
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.onGlassVariant,
        )
        // 数据层已保证 https，这里再守一道：非 https 不进图片加载器
        val avatar = comment.avatarUrl?.takeIf { it.startsWith("https://") }
        avatar?.let { avatarUrl ->
            AsyncImage(
                model = avatarUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(CircleShape),
            )
        }
    }
}

@Composable
private fun CenteredNote(
    text: String,
    subText: String? = null,
    showProgress: Boolean = false,
    retryLabel: String? = null,
    onRetry: (() -> Unit)? = null,
) {
    val tokens = LocalYieYuTokens.current
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        showProgress.takeIf { it }?.let {
            CircularProgressIndicator(color = tokens.accent)
        } ?: run {
            Icon(
                imageVector = Icons.Filled.Comment,
                contentDescription = null,
                tint = tokens.onGlassVariant,
                modifier = Modifier.size(36.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = tokens.onGlass,
            textAlign = TextAlign.Center,
        )
        subText?.let { sub ->
            Spacer(Modifier.height(6.dp))
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onGlassVariant,
                textAlign = TextAlign.Center,
            )
        }
        retryLabel?.let { label ->
            onRetry?.let { retry ->
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = retry) {
                    Text(label, color = tokens.accent)
                }
            }
        }
    }
}

/** 相对时间：刚刚 / x分钟前 / x小时前 / x天前 / 日期 */
internal fun formatCommentTime(
    timeMs: Long,
    nowMs: Long = System.currentTimeMillis(),
): String {
    timeMs.takeIf { it <= 0L }?.let { return "" }
    val diffMs = nowMs - timeMs
    val minuteMs = 60_000L
    val hourMs = 60 * minuteMs
    val dayMs = 24 * hourMs
    return when {
        diffMs in -minuteMs until minuteMs -> "刚刚"
        diffMs < hourMs -> "${diffMs / minuteMs}分钟前"
        diffMs < dayMs -> "${diffMs / hourMs}小时前"
        diffMs < 30 * dayMs -> "${diffMs / dayMs}天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(timeMs))
    }
}

/** 点赞/总数：万以下原样，以上 1.2万 */
internal fun formatCount(count: Long): String = when {
    count < 10_000L -> count.coerceAtLeast(0L).toString()
    else -> String.format(Locale.US, "%.1f万", count / 10_000.0)
        .replace(".0万", "万")
}
