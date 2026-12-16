package com.yieyu.feature.player

import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.yieyu.core.domain.model.CommentResult
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongComment
import com.yieyu.core.domain.repository.CommentRepository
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
) : ViewModel() {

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
        _state.value = CommentSheetState(song, CommentSheetState.Status.Loading)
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
    val tokens = LocalYieYuTokens.current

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
                            onLoadMore = viewModel::loadMore,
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
                Text(
                    text = "只读评论，发表需在${song.source.label} App 内",
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onGlassVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                )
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
    onLoadMore: () -> Unit,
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
            items(comments, key = { "$prefix-${it.id}" }) { CommentRow(it) }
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
private fun CommentRow(comment: SongComment) {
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
            Spacer(Modifier.height(3.dp))
            // 纯文本渲染：不解析 HTML/链接，平台内容只当文字
            Text(
                text = comment.content,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.onGlass,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Filled.ThumbUp,
                contentDescription = "点赞数",
                tint = tokens.onGlassVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = formatCount(comment.likeCount),
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onGlassVariant,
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
