package com.yieyu.core.network.backup

import com.yieyu.core.domain.repository.AudioEffectSettings
import com.yieyu.core.domain.repository.BackupException
import com.yieyu.core.domain.repository.BackupImportStrategy
import com.yieyu.core.domain.repository.BackupPreview
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.DownloadRepository
import com.yieyu.core.domain.repository.EqPresetStore
import com.yieyu.core.domain.repository.ExtraAppSettingsStore
import com.yieyu.core.domain.repository.HomeGreetingSettings
import com.yieyu.core.domain.repository.LibraryRepository
import com.yieyu.core.domain.repository.MusicSourceSettings
import com.yieyu.core.domain.repository.PlaybackSettings
import com.yieyu.core.domain.repository.SearchHistoryRepository
import com.yieyu.core.domain.repository.ThemeSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** [BackupRepository] 实现：组装/拆解各存储。注意注入清单里没有
 * RemoteApiSettings——备份代码连读密钥的机会都没有，白名单不只是文档承诺。 */
@Singleton
class BackupRepositoryImpl @Inject constructor(
    private val library: LibraryRepository,
    private val playbackSettings: PlaybackSettings,
    private val audioEffectSettings: AudioEffectSettings,
    private val musicSourceSettings: MusicSourceSettings,
    private val searchHistory: SearchHistoryRepository,
    private val themeSettings: ThemeSettingsRepository,
    private val eqPresetStore: EqPresetStore,
    private val greetingSettings: HomeGreetingSettings,
    private val extraSettings: ExtraAppSettingsStore,
    private val downloads: DownloadRepository,
) : BackupRepository {

    /** 预览过、待确认的备份；apply 用的就是这份，不重新解析文件 */
    @Volatile
    private var pending: BackupCodec.BackupData? = null

    override fun exportText(nowMs: Long): String = BackupCodec.encode(
        library = library.snapshot.value,
        playback = playbackSettings.options(),
        audioEffects = audioEffectSettings.options(),
        platform = musicSourceSettings.platform(),
        searchHistory = searchHistory.history(),
        theme = themeSettings.settings.value,
        eqPresets = eqPresetStore.all(),
        nowMs = nowMs,
        greetingEnabled = greetingSettings.prefs.value.enabled,
        nickname = greetingSettings.prefs.value.nickname,
        signatureAnimation = greetingSettings.prefs.value.signatureAnimation,
        extra = extraSettings.snapshot(),
        downloadQuality = downloads.downloadQuality.value,
        // 视频壁纸只记标记：文件几十上百 MB 不进备份，恢复保留本机壁纸
        hasVideoWallpaper =
            themeSettings.settings.value.backgroundVideoPath != null,
    )

    override fun previewImport(text: String): BackupPreview {
        val data = BackupCodec.decode(text)
        pending = data
        return BackupPreview(
            formatVersion = BackupCodec.VERSION,
            exportedAtMs = data.exportedAtMs,
            favoriteCount = data.library.favorites.size,
            playlistCount = data.library.playlists.size,
            playlistSongCount = data.library.playlists.sumOf { it.songs.size },
            recentCount = data.library.recents.size,
            eqPresetCount = data.eqPresets.size,
            searchHistoryCount = data.searchHistory.size,
            hasTheme = data.theme != null,
            hasPlaybackSettings = data.playback != null,
            hasExtraSettings = data.extra != null,
            downloadedFontCount = data.extra?.downloadedFonts?.size ?: 0,
            hasVideoWallpaper = data.hasVideoWallpaper == true,
            desktopLyricStyle = data.extra?.desktopLyricStyle,
            focusRecordCount = data.extra?.focusRecordsText
                ?.let { com.yieyu.core.domain.model.FocusLogic.decode(it).size }
                ?: 0,
            hasDataUsageHistory = !data.extra?.dataUsageText.isNullOrEmpty(),
            hasSensorSettings = data.extra?.let {
                it.tapSkipEnabled != null || it.spatialEnabled != null
            } ?: false,
            roomProfileCount = data.extra?.roomProfilesText
                ?.lineSequence()?.count { it.isNotBlank() } ?: 0,
            importedIrCount = data.extra?.importedIrText
                ?.lineSequence()?.count { it.isNotBlank() } ?: 0,
            importedIrSkippedCount = data.extra?.importedIrSkippedCount ?: 0,
            hasAdvancedAudioSettings = data.audioEffectsAdvancedPresent,
            hasSmartAlarmSettings = data.extra?.let {
                it.smartCacheEnabled != null || it.musicAlarmEnabled != null ||
                    it.lyricCalibrationText != null || it.recorderFormat != null
            } ?: false,
        )
    }

    override fun applyImport(strategy: BackupImportStrategy) {
        val data = pending ?: throw BackupException("没有待导入的备份，先选择文件预览")
        // 动手前全量快照旧值：覆盖写九个存储中途抛错时逆序写回，
        // 不半应用；pending 成功后才清，失败可重试
        val oldLibrary = library.snapshot.value
        val oldPlayback = playbackSettings.options()
        val oldAudio = audioEffectSettings.options()
        val oldPlatform = musicSourceSettings.platform()
        val oldTheme = themeSettings.settings.value
        val oldEq = eqPresetStore.all()
        val oldGreeting = greetingSettings.prefs.value
        val oldExtra = extraSettings.snapshot()
        val oldDownloadQuality = downloads.downloadQuality.value
        val oldSearch = searchHistory.history()
        val restoredAudio = BackupCodec.restoreAudioEffects(oldAudio, data)
        runCatching {
            when (strategy) {
                BackupImportStrategy.MERGE -> {
                    // 只合并资料库；设置/主题保留本机现值（策略在 UI 已明示）
                    library.replaceSnapshot(
                        BackupCodec.mergeLibrary(oldLibrary, data.library),
                    )
                }

                BackupImportStrategy.OVERWRITE -> {
                    library.replaceSnapshot(data.library)
                    data.playback?.let { playbackSettings.update(it) }
                    // 旧备份没有高级批字段组：那组保留本机现值，不冲默认
                    restoredAudio?.let { audioEffectSettings.update(it) }
                    data.platform?.let { musicSourceSettings.update(it) }
                    data.theme?.let { imported ->
                        // 背景图文件不随备份走：保留本机现有背景图，只恢复参数
                        themeSettings.update { current ->
                            imported.copy(
                                backgroundImagePath = current.backgroundImagePath,
                                backgroundVideoPath = current.backgroundVideoPath,
                                backgroundVideoPosterPath =
                                    current.backgroundVideoPosterPath,
                                backgroundAccentArgb = current.backgroundAccentArgb,
                                backgroundLuminance = current.backgroundLuminance,
                                backgroundLuminanceLow =
                                    current.backgroundLuminanceLow,
                                backgroundLuminanceHigh =
                                    current.backgroundLuminanceHigh,
                            )
                        }
                    }
                    // 均衡预设整体替换
                    eqPresetStore.all().forEach { eqPresetStore.delete(it.name) }
                    data.eqPresets.forEach { eqPresetStore.save(it) }
                    // 首页问候开关/昵称：旧备份没有此字段（null）就不动本机现值
                    listOfNotNull(
                        data.greetingEnabled,
                        data.nickname,
                        data.signatureAnimation,
                    ).takeIf { it.isNotEmpty() }?.let {
                        greetingSettings.update { current ->
                            current.copy(
                                enabled = data.greetingEnabled ?: current.enabled,
                                nickname = data.nickname ?: current.nickname,
                                signatureAnimation = data.signatureAnimation
                                    ?: current.signatureAnimation,
                            )
                        }
                    }
                    // app 层杂项设置/下载音质：旧备份没有（null）就不动本机
                    data.extra?.let { extraSettings.apply(it) }
                    data.downloadQuality?.let { downloads.setDownloadQuality(it) }
                    // 搜索历史整体替换（history() 是新→旧，add 是置顶，所以倒序加）
                    searchHistory.clear()
                    data.searchHistory.asReversed().forEach { searchHistory.add(it) }
                }
            }
        }.onFailure { error ->
            // 逆序尽力写回旧值，单项回滚失败不挡其余项
            runCatching {
                searchHistory.clear()
                oldSearch.asReversed().forEach { searchHistory.add(it) }
            }
            runCatching { downloads.setDownloadQuality(oldDownloadQuality) }
            runCatching { extraSettings.apply(oldExtra) }
            runCatching { greetingSettings.update { oldGreeting } }
            runCatching {
                eqPresetStore.all().forEach { eqPresetStore.delete(it.name) }
                oldEq.forEach { eqPresetStore.save(it) }
            }
            runCatching { themeSettings.update { oldTheme } }
            runCatching { musicSourceSettings.update(oldPlatform) }
            runCatching { audioEffectSettings.update(oldAudio) }
            runCatching { playbackSettings.update(oldPlayback) }
            runCatching { library.replaceSnapshot(oldLibrary) }
            throw error
        }
        pending = null
    }

    override fun discardImport() {
        pending = null
    }
}
