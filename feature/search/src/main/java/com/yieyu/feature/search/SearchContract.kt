package com.yieyu.feature.search

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.CatalogEntry
import com.yieyu.core.domain.model.SearchKind
import com.yieyu.core.domain.model.Song
import com.yieyu.core.domain.model.SongPart
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.mvi.MviEffect
import com.yieyu.core.mvi.MviIntent
import com.yieyu.core.mvi.UiState

/** 单一 UiState：搜索页所有渲染信息都从这里来 */
data class SearchUiState(
    val keyword: String = "",
    /** [songs] 这份结果对应的关键词（已 trim）。改词后旧结果保留置灰（[isStale]），
     * 此时它与 [keyword] 不同；新结果回来才更新成新词。清空关键词时一并清空。 */
    val searchedKeyword: String = "",
    /** 结果已过期：输入已改/新搜索在途，[songs] 还是上一份结果。UI 置灰展示，不清屏；
     * 新结果到达（或改回原词）后恢复。 */
    val isStale: Boolean = false,
    /** 搜索代次：每次新搜索/失效（改词、换平台）都 +1。结果回来时带上发起时的代次，对不上就丢弃，
     * 慢的旧请求盖不了新结果。 */
    val requestId: Long = 0L,
    val isSearching: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasSearched: Boolean = false,
    val songs: List<Song> = emptyList(),
    val page: Int = 0,
    val canLoadMore: Boolean = false,
    /** 加载更多失败过：停掉自动加载，页脚改成手动重试按钮，避免失败无限重试打接口 */
    val loadMoreFailed: Boolean = false,
    val error: String? = null,
    val history: List<String> = emptyList(),
    val nowPlaying: Song? = null,
    val isPlaying: Boolean = false,
    /** 用户意图想播：缓冲时 isPlaying=false 但它为 true，高亮以 (isPlaying || playWhenReady) 为准不闪退 */
    val playWhenReady: Boolean = false,
    /** 当前曲缓冲中：行内显示 spinner */
    val isBuffering: Boolean = false,
    /** 已收藏歌曲的「平台:id」复合键集合，供歌曲操作菜单显示收藏态 */
    val favoriteKeys: Set<String> = emptySet(),
    val platform: MusicPlatform = MusicPlatform.NETEASE,
    /** 当前搜索类型；平台不支持的类型不展示、不发请求 */
    val kind: SearchKind = SearchKind.SONG,
    /** 当前平台声明支持的搜索类型（数据层能力声明，UI 只渲染这些） */
    val supportedKinds: Set<SearchKind> = setOf(SearchKind.SONG),
    /** 目录类（歌手/专辑/歌单）结果；与 [songs] 按 [kind] 二选一展示 */
    val catalogEntries: List<CatalogEntry> = emptyList(),
    val showPlatformDialog: Boolean = false,
    /** 搜索联想 */
    val suggestions: List<String> = emptyList(),
    /** 网易云热搜词（真实来源，界面标注）；拿不到为空，不编造 */
    val hotKeywords: List<String> = emptyList(),
) : UiState {

    /** 当前 kind 的结果是否为空（另一类的残留不算当前类有结果） */
    val currentKindEmpty: Boolean
        get() = when (kind) {
            SearchKind.SONG -> songs.isEmpty()
            else -> catalogEntries.isEmpty()
        }
    val showHistory: Boolean
        get() = history.isNotEmpty() && currentKindEmpty
    val showHotKeywords: Boolean
        get() = hotKeywords.isNotEmpty() && currentKindEmpty
    val showEmpty: Boolean
        get() = hasSearched && currentKindEmpty &&
            !isSearching && error == null

    /** 首页问候头只在没输入、没搜过、没结果时占屏：一打字或一出结果就收起，
     * 结果区拿回整段高度，不再被固定头挤到只剩一两行看不见歌名。清空关键词
     * 时 reducer 已把 hasSearched/结果一并清掉，问候头自然回来。 */
    val showHomeHeader: Boolean
        get() = keyword.isBlank() && currentKindEmpty && !hasSearched
}

sealed interface SearchIntent : MviIntent {
    data class KeywordChanged(val value: String) : SearchIntent
    data object Submit : SearchIntent
    data object LoadMore : SearchIntent

    /** 加载更多失败后的手动重试（与自动触发的 [LoadMore] 分开，失败态下只有它能再发请求） */
    data object LoadMoreRetry : SearchIntent
    data object Retry : SearchIntent
    data class SongClicked(val song: Song, val index: Int) : SearchIntent
    data class ResultArrived(
        val songs: List<Song>,
        val page: Int,
        val hasMore: Boolean,
        /** 发起请求时的代次/关键词/平台，Reducer 据此丢弃过期结果 */
        val requestId: Long,
        val keyword: String,
        val platform: MusicPlatform,
    ) : SearchIntent
    data class Failed(
        val message: String,
        val requestId: Long,
        val page: Int,
    ) : SearchIntent
    data class HistoryLoaded(val items: List<String>) : SearchIntent
    data class HistoryClicked(val keyword: String) : SearchIntent
    data object ClearHistory : SearchIntent
    data object LoadHistory : SearchIntent
    data object LoadHotKeywords : SearchIntent
    data class HotKeywordsLoaded(val items: List<String>) : SearchIntent
    data object LoadPlatform : SearchIntent
    data object OpenPlatformDialog : SearchIntent
    data object DismissPlatformDialog : SearchIntent
    data class PlatformLoaded(
        val platform: MusicPlatform,
        val supportedKinds: Set<SearchKind> = setOf(SearchKind.SONG),
    ) : SearchIntent
    data class PlatformChanged(val platform: MusicPlatform) : SearchIntent
    data object ApplyPlatform : SearchIntent

    /** [keyword] 是发起联想时的词，与当前输入对不上说明是旧联想，直接丢弃 */
    data class SuggestionsLoaded(val items: List<String>, val keyword: String) : SearchIntent

    /** 切换搜索类型（歌曲/歌手/专辑/歌单）；有关键词时立即按新类型重搜 */
    data class KindChanged(val kind: SearchKind) : SearchIntent

    data class CatalogResultArrived(
        val entries: List<CatalogEntry>,
        val page: Int,
        val hasMore: Boolean,
        val requestId: Long,
        val keyword: String,
        val platform: MusicPlatform,
        val kind: SearchKind,
    ) : SearchIntent

    // ---- 歌曲操作菜单（长按 / ⋯）----
    data class PlayNext(val song: Song) : SearchIntent
    data class Enqueue(val song: Song) : SearchIntent
    data class ToggleFavorite(val song: Song) : SearchIntent
    data class DownloadSong(val song: Song, val quality: AudioQuality) : SearchIntent

    /** 菜单里选定一P（哔哩多P）：以全部分P为队列从该P连播 */
    data class PlayPart(val part: SongPart, val parts: List<SongPart>) : SearchIntent

    /** 菜单「换源」选定其他平台同曲版本：当前曲原地替换，否则以该版本播放 */
    data class PlayCrossSource(
        val original: Song,
        val candidate: com.yieyu.core.domain.util.CrossSourceCandidate,
    ) : SearchIntent

    /** 打开操作菜单前刷新收藏态（别处改过收藏，这里不能拿旧的） */
    data object RefreshFavorites : SearchIntent
    data class FavoritesLoaded(val keys: Set<String>) : SearchIntent
}

sealed interface SearchEffect : MviEffect {
    data class ShowMessage(val text: String) : SearchEffect
}
