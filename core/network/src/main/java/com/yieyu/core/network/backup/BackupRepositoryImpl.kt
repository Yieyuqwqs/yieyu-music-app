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
        pending = null
        when (strategy) {
            BackupImportStrategy.MERGE -> {
                // 只合并资料库；设置/主题保留本机现值（策略在 UI 已明示）
                library.replaceSnapshot(
                    BackupCodec.mergeLibrary(library.snapshot.value, data.library),
                )
            }

            BackupImportStrategy.OVERWRITE -> {
                library.replaceSnapshot(data.library)
                data.playback?.let { playbackSettings.update(it) }
                // 旧备份没有高级批字段组：那组保留本机现值，不冲默认
                BackupCodec.restoreAudioEffects(
                    audioEffectSettings.options(),
                    data,
                )?.let { audioEffectSettings.update(it) }
                data.platform?.let { musicSourceSettings.update(it) }
                data.theme?.let { imported ->
                    // 背景图文件不随备份走：保留本机现有背景图，只恢复参数
                    themeSettings.update { current ->
                        imported.copy(
                            backgroundImagePath = current.backgroundImagePath,
                            // 视频壁纸同理是本机文件，备份恢复保留现值
                            backgroundVideoPath = current.backgroundVideoPath,
                            backgroundVideoPosterPath =
                                current.backgroundVideoPosterPath,
                            // 背景派生取色/亮度随本机背景图走，备份里没有，
                            // 恢复保留本机值不被 null 冲掉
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
    }

    override fun discardImport() {
        pending = null
    }
}
