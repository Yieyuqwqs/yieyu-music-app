package com.yieyu.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.BackupException
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.DownloadRulesSettings
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.FavoriteRepository
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.RemoteApiSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.network.config.RemoteConfigRepository
import com.yieyu.core.network.source.NeteaseApi
import com.yieyu.core.domain.util.asBit
import com.yieyu.core.network.source.ResolveClient
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yieyu.core.ui.formatSettingsBytes
import com.yieyu.core.ui.settingsErrorMessage
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.domain.util.catching

/** 反馈消息的就近锚点：消息显示在触发它的那张卡片里，不只堆在页顶 */
enum class SettingsMessageAnchor {
    API, PLAYBACK, EFFECTS, DOWNLOAD, URL_CACHE, REMOTE, CACHE,
}

data class SettingsUiState(
    val baseUrl: String = "",
    val apiKey: String = "",
    /** 夜雨解析卡密（用户自填，加密存本机；只在本页密码框里回显，不进备份/日志） */
    val gatewayCardKey: String = "",
    val keyHeader: String = "X-API-KEY",
    val keyInQuery: Boolean = false,
    /** 是否允许明文 http（默认关；打开才放行自建无证书网关） */
    val allowCleartext: Boolean = false,
    /** 是否允许脚本访问局域网（默认关；本地网关玩法手动开） */
    val allowScriptPrivateNetwork: Boolean = false,
    val customized: Boolean = false,
    val builtInGateway: Boolean = true,
    val platform: String = "",
    /** 当前平台能力说明（可搜索/可播放等，与真实接入程度对齐） */
    val platformNote: String = "",
    /** 热更新（远程配置）状态 */
    val remoteVersion: Int = 0,
    val remoteNote: String? = null,
    val remoteChecked: String = "从未",
    val remoteUrl: String = "",
    /** 远程配置下发的解析地址（原始值，仅展示；夜雨解析只认用户填的地址，没填走内嵌）。 */
    val remoteOverrideBaseUrl: String? = null,
    /** 远程配置是否下发了 API_KEY（只报有无，不把密钥本身进 UI 状态；生效规则同上） */
    val remoteOverrideApiKey: Boolean = false,
    val favorites: Int = 0,
    /** 播放设置：失败自动跳过 / 音频焦点 / 启动自动播放 */
    val autoSkipOnError: Boolean = true,
    /** 失败三步策略（换服务/降质/跳歌顺序与开关，解析子页小节编辑） */
    val failurePolicy: FailurePolicy = FailurePolicy.DEFAULT,
    val audioFocusBehavior: AudioFocusBehavior = AudioFocusBehavior.PAUSE,
    /** DUCK 档压低到的音量百分比（0..100，常显滑块、非 DUCK 灰掉） */
    val duckVolumePercent: Int = 20,
    val pauseOnNoisy: Boolean = true,
    val autoPlayOnStart: Boolean = false,
    val gaplessEnabled: Boolean = true,
    val loudnessEnabled: Boolean = false,
    val loudnessTargetDb: Float = -16f,
    val silenceTrimEnabled: Boolean = false,
    /** 蓝牙 / 车载歌词策略 */
    val carLyricMode: CarLyricMode = CarLyricMode.OFF,
    /** 省流量开关 / 计费网络音质上限 / 当前网络是否计费 / 是否正在封顶 */
    val dataSaverEnabled: Boolean = false,
    val dataSaverQuality: AudioQuality = AudioQuality.STANDARD,
    val meteredNetwork: Boolean = false,
    val dataSaverActive: Boolean = false,
    /** 播放链接缓存条数 */
    val cachedUrls: Int = 0,
    /** 下载音质偏好（与播放音质解耦，默认 320k） */
    val downloadQuality: AudioQuality = AudioQuality.HIGH,
    /** 下载规则：命名模板 / 并发 / 仅 WiFi（与下载引擎同一份） */
    val downloadRules: DownloadRulesSettings = DownloadRulesSettings(),
    /** 播放音质（播放器当前档位，与下载音质独立） */
    val playbackQuality: AudioQuality = AudioQuality.HIGH,
    /** 播放顺序（播放器当前模式） */
    val playMode: com.yieyu.core.player.PlayMode = com.yieyu.core.player.PlayMode.LIST_LOOP,
    /** 下载目录标签；null = 还没选 */
    val downloadDirLabel: String? = null,
    /** 缓存占用分类统计；null = 还没统计完 */
    val cacheUsage: CacheUsage? = null,
    /** 音效当前状态摘要（重启恢复的那一份，调音在播放页） */
    val effectSummary: String = "",
    /** 主增益百分比（100 = 原样） */
    val masterGainPercent: Int = 100,
    /** HRTF 上次开着、重启未自动恢复，需要手动打开 */
    val hrtfPendingRestore: Boolean = false,
    /** 异步动作进行中：对应按钮禁用防连点 */
    val testingConnection: Boolean = false,
    val refreshingRemote: Boolean = false,
    val clearingCache: Boolean = false,
    val deletingDownloads: Boolean = false,
    val message: String? = null,
    /** 消息就近显示在哪张卡片；null = 页顶（通用消息） */
    val messageAnchor: SettingsMessageAnchor? = null,
    /** 消息序号：同文案连发两次也能重置消失计时 */
    val messageSeq: Long = 0L,
    /** 进行中的提示（连接测试/拉取）不自动消失，等结果消息来替换 */
    val messageAutoDismiss: Boolean = true,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val remoteApi: RemoteApiSettings,
    private val sourceSettings: MusicSourceSettings,
    private val favorites: FavoriteRepository,
    private val history: SearchHistoryRepository,
    private val resolver: ResolveClient,
    private val urlResolver: com.yieyu.core.player.playback.UrlResolver,
    private val playbackSettings: PlaybackSettings,
    private val audioEffectSettings: AudioEffectSettings,
    private val downloads: DownloadRepository,
    private val cacheManager: CacheManager,
    private val player: com.yieyu.core.player.MusicPlayer,
    // 只为实例化：车载歌词行由它推送，用户来设置页开开关时推送链必须已经活着，
    // 不能等他先打开播放页才开始有歌词行
    @Suppress("unused") private val lyricStore: com.yieyu.core.player.NowPlayingLyricStore,
    private val netease: NeteaseApi,
    private val remoteConfig: RemoteConfigRepository,
    private val backup: BackupRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(load())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private fun load() = SettingsUiState(
        baseUrl = remoteApi.customBaseUrl(),
        apiKey = remoteApi.customApiKey(),
        gatewayCardKey = remoteApi.gatewayCardKey(),
        keyHeader = remoteApi.keyHeader(),
        keyInQuery = remoteApi.keyInQuery(),
        allowCleartext = remoteApi.allowCleartext(),
        allowScriptPrivateNetwork = remoteApi.allowScriptPrivateNetwork(),
        customized = remoteApi.isCustomized(),
        builtInGateway = remoteApi.usesBuiltInGateway(),
        platform = sourceSettings.platform().label,
        platformNote = sourceSettings.platform().capabilityNote,
        remoteVersion = remoteConfig.config.value.version,
        remoteNote = remoteConfig.config.value.note,
        remoteChecked = formatCheckedAt(remoteConfig.lastCheckedAt),
        remoteUrl = remoteConfig.url,
        remoteOverrideBaseUrl = remoteConfig.baseUrlOverride(),
        remoteOverrideApiKey = remoteConfig.apiKeyOverride() != null,
        favorites = favorites.favorites().size,
        autoSkipOnError = playbackSettings.options().autoSkipOnError,
        failurePolicy = playbackSettings.options().failurePolicy,
        audioFocusBehavior = playbackSettings.options().audioFocus,
        duckVolumePercent = playbackSettings.options().duckVolumePercent,
        pauseOnNoisy = playbackSettings.options().pauseOnNoisy,
        autoPlayOnStart = playbackSettings.options().autoPlayOnStart,
        gaplessEnabled = playbackSettings.options().gaplessEnabled,
        loudnessEnabled = playbackSettings.options().loudnessEnabled,
        loudnessTargetDb = playbackSettings.options().loudnessTargetDb,
        silenceTrimEnabled = playbackSettings.options().silenceTrimEnabled,
        carLyricMode = playbackSettings.options().carLyricMode,
        dataSaverEnabled = playbackSettings.options().dataSaverEnabled,
        dataSaverQuality = playbackSettings.options().dataSaverQuality,
        meteredNetwork = player.state.value.meteredNetwork,
        dataSaverActive = player.state.value.dataSaverActive,
        cachedUrls = catching { urlResolver.size() }.getOrDefault(0),
        downloadQuality = downloads.downloadQuality.value,
        downloadRules = downloads.downloadRules.value,
        playbackQuality = player.state.value.quality,
        playMode = player.state.value.playMode,
        downloadDirLabel = downloads.targetDirLabel.value,
        effectSummary = effectSummary(),
        masterGainPercent = ((audioEffectSettings.options().masterGain ?: 1f) * 100).toInt(),
        hrtfPendingRestore = player.state.value.hrtfPendingRestore,
    )

    /** 音效摘要一行话：只报开着的，没开的明说全关，不让用户猜恢复了什么 */
    private fun effectSummary(): String {
        val options = audioEffectSettings.options()
        val parts = listOfNotNull(
            options.eqEnabled.takeIf { it }?.let {
                "EQ " + (options.eqCustomName ?: options.eqPresetName ?: "自定义曲线")
            },
            options.reverbPreset.takeIf { it != 0 }?.let { preset ->
                val room = com.yieyu.core.player.ReverbIr.room(preset)?.label
                    ?: "房间 $preset"
                "混响·$room"
            },
            options.surroundMode.takeIf { it != 0 }?.let { mode ->
                "环绕·" + listOf("关", "声场", "沉浸", "旋转")
                    .getOrElse(mode) { "模式 $mode" }
            },
            options.vinylEnabled.takeIf { it }
                ?.let { "Vinyl ${(options.vinylAmount * 100).toInt()}%" },
            options.hiresTarget.takeIf { it != 0 }
                ?.let { "Hi-Res ${it / 1000}k" },
            player.state.value.hrtfEnabled.takeIf { it }?.let { "HRTF" },
        )
        return parts.ifEmpty { listOf("全部关闭") }.joinToString(" · ")
    }

    /** 只刷新只读字段，保留用户正在编辑、还没保存的输入。以前任何操作都整表 load()，
     * 改了 API URL/API_KEY/卡密没点应用，拨一下播放开关或拉一次远程配置，输入就被持久层的值抹掉了。 */
    private fun refreshReadOnly(
        message: String? = null,
        autoDismiss: Boolean = true,
        anchor: SettingsMessageAnchor? = null,
    ) {
        val fresh = load()
        _state.update { current ->
            fresh.copy(
                baseUrl = current.baseUrl,
                apiKey = current.apiKey,
                gatewayCardKey = current.gatewayCardKey,
                keyHeader = current.keyHeader,
                keyInQuery = current.keyInQuery,
                // busy 态不被只读刷新抹掉，否则按钮会提前解禁
                testingConnection = current.testingConnection,
                refreshingRemote = current.refreshingRemote,
                clearingCache = current.clearingCache,
                deletingDownloads = current.deletingDownloads,
                // 缓存占用是异步统计的，load() 里没有，别被只读刷新抹回 null
                cacheUsage = current.cacheUsage,
                message = message ?: current.message,
                // 表驱动：有新消息用新锚点（可为 null），无消息保留旧锚点
                messageAnchor = listOf(current.messageAnchor, anchor)[
                    (message != null).asBit()
                ],
                messageSeq = current.messageSeq + (message?.let { 1 } ?: 0),
                messageAutoDismiss = message?.let { autoDismiss }
                    ?: current.messageAutoDismiss,
            )
        }
    }

    private fun showMessage(
        text: String,
        autoDismiss: Boolean = true,
        anchor: SettingsMessageAnchor? = null,
    ) {
        _state.update {
            it.copy(
                message = text,
                messageAnchor = anchor,
                messageSeq = it.messageSeq + 1,
                messageAutoDismiss = autoDismiss,
            )
        }
    }

    /** 进页面时调用：平台/收藏数/远程配置等只读字段跟上最新值，不动未保存输入 */
    fun refresh() {
        refreshReadOnly()
        refreshCacheUsage()
    }

    /** 缓存占用异步统计（遍历目录 + SAF 查询），不堵进页面首帧 */
    fun refreshCacheUsage() {
        viewModelScope.launch {
            val usage = withContext(Dispatchers.IO) {
                catching { cacheManager.usage() }.getOrNull()
            }
            usage?.let { usage ->
                _state.update { it.copy(cacheUsage = usage, cachedUrls = usage.cachedUrlCount) }
            }
        }
    }

    /** 下载音质：点了立刻落盘，只影响之后入队的下载，不动播放音质 */
    fun onDownloadQuality(quality: AudioQuality) {
        downloads.setDownloadQuality(quality)
        refreshReadOnly(
            message = "下载音质已设为 ${quality.label}（之后入队的下载按此档）",
            anchor = SettingsMessageAnchor.DOWNLOAD,
        )
    }

    /** 下载规则：点了立刻落盘并通知引擎（放宽后排队任务立即开跑） */
    fun onDownloadRules(rules: DownloadRulesSettings) {
        downloads.setDownloadRules(rules)
        refreshReadOnly(
            message = "下载规则已更新（命名只影响之后开始的下载，已下载文件不改名）",
            anchor = SettingsMessageAnchor.DOWNLOAD,
        )
    }

    // ------------------------------------------------------------ 播放设置

    /** 三个开关都是**点了就生效**，不需要「应用」按钮：改开关本来就是要立刻感觉到 */
    fun onAutoSkipOnError(value: Boolean) {
        // 与失败三步的跳歌步同一开关：两处入口写同一份策略
        onFailurePolicy(
            playbackSettings.options().failurePolicy.withEnabled(
                com.yieyu.core.domain.repository.FailureStep.SKIP_SONG, value,
            ),
        )
    }

    /** 失败三步排序/开关：点了立刻落盘，下一首解析按新策略走 */
    fun onFailurePolicy(policy: FailurePolicy) {
        savePlaybackOptions(
            playbackSettings.options().copy(failurePolicy = policy.normalized()),
        )
    }

    /** 声音打断策略走播放器 setter：持久化 + 立即生效（正在播也当场切换） */
    fun onAudioFocusBehavior(behavior: AudioFocusBehavior) {
        val options = playbackSettings.options()
        player.setAudioFocusBehavior(
            behavior, options.pauseOnNoisy, options.duckVolumePercent,
        )
        refreshReadOnly(
            message = when (behavior) {
                AudioFocusBehavior.PAUSE -> "其他应用出声时暂停，临时打断结束后自动续播"
                AudioFocusBehavior.DUCK -> "导航等提示音时压低音量继续播，来电仍暂停"
                AudioFocusBehavior.NONE -> "共同播放：不抢音频焦点，和别的 App 一起响"
            },
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    fun onPauseOnNoisy(value: Boolean) {
        val options = playbackSettings.options()
        player.setAudioFocusBehavior(
            options.audioFocus, value, options.duckVolumePercent,
        )
        refreshReadOnly(
            message = "耳机拔出 / 蓝牙断开时自动暂停，重新插上不自动出声"
                .takeIf { value } ?: "耳机拔出不暂停，声音会切到外放继续播",
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    /** DUCK 压低百分比：拖动中逐值下发（持久化 + 压低中即时 animate 到新系数），状态先行更新让滑块跟手，
     * 不发消息刷屏。 */
    fun onDuckVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        _state.update { it.copy(duckVolumePercent = clamped) }
        val options = playbackSettings.options()
        player.setAudioFocusBehavior(
            options.audioFocus, options.pauseOnNoisy, clamped,
        )
    }

    fun onAutoPlayOnStart(value: Boolean) {
        savePlaybackOptions(playbackSettings.options().copy(autoPlayOnStart = value))
    }

    /** 无缝/响度走播放器 setter：立即生效 + 同一份统一偏好持久化 */
    fun onGaplessEnabled(value: Boolean) {
        player.setGaplessEnabled(value)
        refreshReadOnly(message = "播放设置已更新", anchor = SettingsMessageAnchor.PLAYBACK)
    }

    /** 车载歌词策略：走播放器 setter，立即改写会话 metadata 并持久化 */
    fun onCarLyricMode(mode: CarLyricMode) {
        player.setCarLyricMode(mode)
        refreshReadOnly(
            message = when (mode) {
                CarLyricMode.OFF -> "车载歌词已关"
                CarLyricMode.TITLE -> "车载歌词：歌词行作标题（车机是否显示取决于其协议）"
                CarLyricMode.SUBTITLE -> "车载歌词：歌词行作副标题，保留歌名（车机是否显示取决于其协议）"
            },
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    /** 省流量开关/档位：走播放器 setter，计费网络上之后解析的歌封顶，当前曲不打断 */
    fun onDataSaverEnabled(value: Boolean) {
        player.setDataSaver(value, playbackSettings.options().dataSaverQuality)
        refreshReadOnly(
            message = "省流量已开：计费网络上音质封顶，当前这首不打断、下一首生效"
                .takeIf { value }
                ?: "省流量已关：恢复用户音质档位（下一首生效）",
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    fun onDataSaverQuality(quality: AudioQuality) {
        player.setDataSaver(playbackSettings.options().dataSaverEnabled, quality)
        refreshReadOnly(
            message = "省流量音质上限已设为 ${quality.label}",
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    fun onLoudnessEnabled(value: Boolean) {
        player.setLoudness(value, playbackSettings.options().loudnessTargetDb)
        refreshReadOnly(message = "音效设置已更新", anchor = SettingsMessageAnchor.EFFECTS)
    }

    fun onLoudnessTarget(db: Float) {
        player.setLoudness(playbackSettings.options().loudnessEnabled, db)
        refreshReadOnly(message = "目标响度已设为 ${db.toInt()} LUFS", anchor = SettingsMessageAnchor.EFFECTS)
    }

    fun onSilenceTrimEnabled(value: Boolean) {
        player.setSilenceTrim(value)
        refreshReadOnly(
            message = "首尾静音裁剪已开".takeIf { value } ?: "首尾静音裁剪已关",
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    private fun savePlaybackOptions(options: PlaybackOptions) {
        playbackSettings.update(options)
        refreshReadOnly(message = "播放设置已更新", anchor = SettingsMessageAnchor.PLAYBACK)
    }

    /** 清空播放链接缓存：直链本来就不该长期留着（协议要求不超过 5 分钟） */
    fun clearUrlCache() {
        catching { urlResolver.clearAll() }
            .onSuccess {
                refreshReadOnly(message = "已清空播放链接缓存", anchor = SettingsMessageAnchor.URL_CACHE)
                refreshCacheUsage()
            }
            .onFailure {
                showMessage(
                    settingsErrorMessage("播放链接缓存没清空，稍后再试一次", it),
                    anchor = SettingsMessageAnchor.URL_CACHE,
                )
            }
    }

    // 输入长度上限：粘贴 MB 级文本不该把状态拖垮
    fun onBaseUrl(value: String) {
        _state.update { it.copy(baseUrl = value.take(MAX_FIELD_LENGTH)) }
    }

    fun onApiKey(value: String) {
        _state.update { it.copy(apiKey = value.take(MAX_FIELD_LENGTH)) }
    }

    fun onGatewayCardKey(value: String) {
        _state.update { it.copy(gatewayCardKey = value.take(MAX_FIELD_LENGTH)) }
    }

    fun onKeyHeader(value: String) {
        _state.update { it.copy(keyHeader = value.take(MAX_HEADER_LENGTH)) }
    }

    fun onKeyInQuery(value: Boolean) { _state.update { it.copy(keyInQuery = value) } }

    /** 明文 http 开关：改完立刻生效（OkHttp 每次请求都读一次设置） */
    fun onAllowCleartext(value: Boolean) {
        remoteApi.updateAllowCleartext(value)
        _state.update { it.copy(allowCleartext = value) }
    }

    /** 脚本局域网开关：改完立刻生效（沙箱每次请求都读一次设置） */
    fun onAllowScriptPrivateNetwork(value: Boolean) {
        remoteApi.updateAllowScriptPrivateNetwork(value)
        _state.update { it.copy(allowScriptPrivateNetwork = value) }
    }

    /** 解析页输入统一落盘（保存/连接测试共用，免得两处漏字段）。卡密先写：加密存储不可用时整单报错，不出现「其他都存了、
     * 卡密没存上却报已保存」的半截状态。 */
    private fun persistResolverInputs(snapshot: SettingsUiState) {
        remoteApi.updateGatewayCardKey(snapshot.gatewayCardKey)
        remoteApi.update(snapshot.baseUrl, snapshot.apiKey, snapshot.keyHeader, snapshot.keyInQuery)
    }

    fun save() {
        val snapshot = _state.value
        catching {
            persistResolverInputs(snapshot)
        }.onSuccess {
            // 保存后整表重读是安全的：输入已落盘，显示规范化后的值
            _state.value = load().copy(
                message = "已保存并生效",
                messageAnchor = SettingsMessageAnchor.API,
                messageSeq = snapshot.messageSeq + 1,
                testingConnection = snapshot.testingConnection,
                refreshingRemote = snapshot.refreshingRemote,
                clearingCache = snapshot.clearingCache,
                deletingDownloads = snapshot.deletingDownloads,
                cacheUsage = snapshot.cacheUsage,
            )
        }.onFailure {
            showMessage(
                settingsErrorMessage("没保存上：检查填的内容再点应用", it),
                anchor = SettingsMessageAnchor.API,
            )
        }
    }

    fun resetApi() {
        // reset() 同时清除夜雨解析卡密（见 RemoteApiSettingsImpl），重读后卡密框为空
        catching { remoteApi.reset() }
            .onSuccess {
                val seq = _state.value.messageSeq
                _state.value = load().copy(
                    message = "已恢复内置夜雨解析",
                    messageAnchor = SettingsMessageAnchor.API,
                    messageSeq = seq + 1,
                    testingConnection = _state.value.testingConnection,
                    refreshingRemote = _state.value.refreshingRemote,
                    clearingCache = _state.value.clearingCache,
                    deletingDownloads = _state.value.deletingDownloads,
                    cacheUsage = _state.value.cacheUsage,
                )
            }
            .onFailure {
                showMessage(
                    settingsErrorMessage("没恢复成内置夜雨解析，稍后再试一次", it),
                    anchor = SettingsMessageAnchor.API,
                )
            }
    }

    /** 三层连接测试，逐层定位「放不了歌」断在哪：搜索：客户端直接打网易云公开接口（跟解析服务无关）取链：
     * 解析服务按 id 给直链直链可播：真去拉 1KB，确认那台 CDN 对本机可达且没防盗链。 */
    fun testConnection() {
        _state.value.testingConnection.takeIf { it }?.let { _ -> return }
        // 先把输入框里的值落盘，这样「测试」测的就是屏幕上看到的东西
        val snapshot = _state.value
        catching {
            persistResolverInputs(snapshot)
        }.onFailure {
            showMessage(
                settingsErrorMessage("输入没保存上，连接测试没开始：检查填的内容再试", it),
                anchor = SettingsMessageAnchor.API,
            )
            return
        }
        _state.update { it.copy(testingConnection = true) }
        refreshReadOnly(
            message = "正在测试连接（搜索 / 取链 / 直链）…",
            autoDismiss = false,
            anchor = SettingsMessageAnchor.API,
        )
        viewModelScope.launch {
            try {
                // 1) 搜索
                val searched = catching { netease.search("夜航星", 1, 1).songs.firstOrNull() }
                val sample = searched.getOrNull()
                val searchText = sample?.let { "✓ 搜索（拿到样本 id=${it.id}）" }
                    ?: settingsErrorMessage(
                        "✗ 搜索：没搜到样本，检查网络再试",
                        searched.exceptionOrNull(),
                    )

                // 2) 取链 + 3) 直链可播
                val chainText = sample?.let { found ->
                    catching {
                        val resolved = resolver.resolve(
                            MusicPlatform.NETEASE,
                            found.id,
                            AudioQuality.HIGH,
                            found.name,
                            found.artist,
                            found.durationMs / 1000L,
                        )
                        val head = "✓ 取链（${resolved.quality.apiValue}" +
                            "·加密".takeIf { resolved.encrypted }.orEmpty() + "）"
                        "$head · ${resolver.probeStream(resolved.url)}"
                    }.getOrElse { error ->
                        settingsErrorMessage(
                            "✗ 取链：没取到播放地址，检查夜雨解析/自定义网关和网络再试",
                            error,
                        )
                    }
                } ?: "— 取链/直链：缺样本，跳过"

                showMessage("$searchText · $chainText", anchor = SettingsMessageAnchor.API)
            } finally {
                _state.update { it.copy(testingConnection = false) }
            }
        }
    }

    /** 手动拉一次远程配置（热更新） */
    fun refreshRemoteConfig() {
        _state.value.refreshingRemote.takeIf { it }?.let { _ -> return }
        _state.update { it.copy(refreshingRemote = true) }
        viewModelScope.launch {
            try {
                showMessage(
                    "正在拉取远程配置…",
                    autoDismiss = false,
                    anchor = SettingsMessageAnchor.REMOTE,
                )
                val result = catching { remoteConfig.refresh() }
                    .getOrElse { error -> Result.failure(error) }
                result
                    .onSuccess { config ->
                        refreshReadOnly(
                            message = "✓ 远程配置已更新（v${config.version}）",
                            anchor = SettingsMessageAnchor.REMOTE,
                        )
                    }
                    .onFailure { error ->
                        refreshReadOnly(
                            message = settingsErrorMessage(
                                "✗ 远程配置没拉下来，检查网络再试",
                                error,
                            ),
                            anchor = SettingsMessageAnchor.REMOTE,
                        )
                    }
            } finally {
                _state.update { it.copy(refreshingRemote = false) }
            }
        }
    }

    private fun formatCheckedAt(at: Long): String {
        (at <= 0L).takeIf { it }?.let { _ -> return "从未" }
        val minutes = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0L)
        return when {
            minutes < 1 -> "刚刚"
            minutes < 60 -> "${minutes} 分钟前"
            else -> "${minutes / 60} 小时前"
        }
    }

    /** 统一清缓存：播放链接缓存 + 封面/图片缓存 + 其他缓存 + 搜索历史。 */
    fun clearCache() {
        _state.value.clearingCache.takeIf { it }?.let { _ -> return }
        _state.update { it.copy(clearingCache = true) }
        viewModelScope.launch {
            try {
                val result = catching {
                    withContext(Dispatchers.IO) { cacheManager.clearCache() }
                    history.clear()
                }
                showMessage(
                    result.fold(
                        onSuccess = { "已清理缓存与搜索历史（下载文件未动）" },
                        onFailure = {
                            settingsErrorMessage("缓存没清理干净，稍后再试一次", it)
                        },
                    ),
                    anchor = SettingsMessageAnchor.CACHE,
                )
                refreshCacheUsage()
            } finally {
                _state.update { it.copy(clearingCache = false) }
            }
        }
    }

    /** 设置缓存上限并立即执行淘汰；之后每次启动也会自动执行一次 */
    fun onCacheLimitMb(limitMb: Int) {
        AppPrefs.update { it.copy(cacheLimitMb = limitMb) }
        viewModelScope.launch {
            val after = withContext(Dispatchers.IO) {
                catching { cacheManager.enforceLimit(limitMb) }.getOrNull()
            }
            refreshCacheUsage()
            after?.takeIf { limitMb > 0 }?.let { bytes ->
                showMessage(
                    "缓存上限 ${limitMb}MB 已生效，当前可清理缓存 " +
                        formatSettingsBytes(bytes),
                    anchor = SettingsMessageAnchor.CACHE,
                )
            }
        }
    }

    /** 删除已完成下载文件（界面已单独确认）；进行中/暂停的任务文件不动 */
    fun deleteFinishedDownloads() {
        _state.value.deletingDownloads.takeIf { it }?.let { _ -> return }
        _state.update { it.copy(deletingDownloads = true) }
        viewModelScope.launch {
            try {
                val result = catching {
                    withContext(Dispatchers.IO) { cacheManager.deleteFinishedDownloads() }
                }
                showMessage(
                    result.fold(
                        onSuccess = { count ->
                            "已删除 $count 个已完成下载文件".takeIf { count > 0 }
                                ?: "没有已完成的下载可删"
                        },
                        onFailure = {
                            settingsErrorMessage("已完成下载没删掉，稍后再试一次", it)
                        },
                    ),
                    anchor = SettingsMessageAnchor.CACHE,
                )
                refreshCacheUsage()
            } finally {
                _state.update { it.copy(deletingDownloads = false) }
            }
        }
    }

    /** 只清掉序号对应的那条消息，旧计时器不会把新消息提前清掉 */
    /** 播放音质：与播放页同一入口，当前曲按新档位重新取链 */
    fun onPlaybackQuality(quality: AudioQuality) {
        player.setQuality(quality)
        refreshReadOnly(
            message = "播放音质已设为 ${quality.label}",
            anchor = SettingsMessageAnchor.PLAYBACK,
        )
    }

    /** 播放顺序：与播放页循环按钮同一状态 */
    fun onPlayMode(mode: com.yieyu.core.player.PlayMode) {
        player.setPlayMode(mode)
        refreshReadOnly(anchor = SettingsMessageAnchor.PLAYBACK)
    }

    /** 下载目录（SAF 授权由界面层拿，label 只是给人看的目录名） */
    fun onDownloadDir(treeUri: String?, label: String?) {
        downloads.setTargetDir(treeUri, label)
        refreshReadOnly(
            message = label?.let { "下载目录已设为「$it」" } ?: "已清除下载目录",
            anchor = SettingsMessageAnchor.DOWNLOAD,
        )
    }

    // ------------------------------------------------------------ 备份与恢复
    // 与资料库页同一 BackupRepository，设置页只是另一个入口，数据同一份

    fun exportBackupText(): String = backup.exportText()

    fun previewBackup(text: String): Result<BackupPreview> = try {
        Result.success(backup.previewImport(text))
    } catch (e: BackupException) {
        Result.failure(e)
    }

    fun applyBackup(strategy: BackupImportStrategy): Result<Unit> = try {
        backup.applyImport(strategy)
        refreshReadOnly()
        Result.success(Unit)
    } catch (e: BackupException) {
        Result.failure(e)
    }

    fun discardBackup() = backup.discardImport()

    fun consumeMessage(seq: Long) {
        _state.update { state ->
            state.takeIf { it.messageSeq == seq }
                ?.copy(message = null, messageAnchor = null) ?: state
        }
    }

    private companion object {
        const val MAX_FIELD_LENGTH = 512
        const val MAX_HEADER_LENGTH = 64
    }
}
