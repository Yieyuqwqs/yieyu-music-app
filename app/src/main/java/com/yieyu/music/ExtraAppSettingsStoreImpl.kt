package com.yieyu.music

import com.yieyu.core.ui.ListeningDiaryStore

import android.content.Context
import com.yieyu.core.domain.model.AppFont
import com.yieyu.core.domain.model.DataUsageCodec
import com.yieyu.core.domain.model.FocusLogic
import com.yieyu.core.domain.model.FocusSoundMode
import com.yieyu.core.domain.model.TapSensitivity
import com.yieyu.core.domain.repository.DataUsageRepository
import com.yieyu.core.domain.repository.ExtraAppSettings
import com.yieyu.core.domain.repository.ExtraAppSettingsStore
import com.yieyu.core.domain.repository.ResolveChannel
import com.yieyu.core.ui.AppLanguage
import com.yieyu.core.ui.FontStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import com.yieyu.core.ui.AppPrefs
import com.yieyu.core.ui.BottomBarStyle

/** [ExtraAppSettingsStore] 的 app 层实现：
 * AppPrefs / 桌面歌词 / 已下载字体清单进备份。 */
@Singleton
class ExtraAppSettingsStoreImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val diaryStore: ListeningDiaryStore,
    private val sceneController: DeviceSceneController,
    private val gesturePrefs: GesturePrefs,
    private val capsuleStore: TimeCapsuleStore,
    private val smartRadio: SmartRadioController,
    private val noiseMix: com.yieyu.core.player.NoiseMixController,
    private val songNoteStore: SongNoteStore,
    private val focusController: FocusController,
    private val tapSkipController: TapSkipController,
    private val dataUsage: DataUsageRepository,
    private val player: com.yieyu.core.player.MusicPlayer,
    private val smartCache: SmartCacheManager,
    private val lyricCalibration: com.yieyu.core.player.LyricCalibrationStore,
) : ExtraAppSettingsStore {

    override fun snapshot(): ExtraAppSettings {
        AppPrefs.init(context)
        DesktopLyricStore.init(context)
        val prefs = AppPrefs.state.value
        val desktop = DesktopLyricStore.settings.value
        val haptics = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .getBoolean("haptics_enabled", true)
        val importedIr = importedIrSnapshot()
        val alarmSettings = alarm()
        return ExtraAppSettings(
            language = prefs.language.name,
            bottomBarStyle = prefs.bottomBarStyle.name,
            bottomBarLabels = prefs.bottomBarLabels,
            miniPlayerEnabled = prefs.miniPlayerEnabled,
            settingsBackToList = prefs.settingsBackToList,
            retapTabToRoot = prefs.retapTabToRoot,
            lyriconEnabled = prefs.lyriconEnabled,
            islandLyricEnabled = prefs.islandLyricEnabled,
            hapticsEnabled = haptics,
            cacheLimitMb = prefs.cacheLimitMb,
            resolveOrder = prefs.resolveOrder.map { it.name },
            resolveDisabled = prefs.resolveDisabled.map { it.name },
            thirdPartyResolveEnabled = prefs.thirdPartyResolveEnabled,
            localMinDurationSec = prefs.localMinDurationSec,
            localLosslessOnly = prefs.localLosslessOnly,
            desktopLyricEnabled = desktop.enabled,
            desktopLyricFontSizeSp = desktop.fontSizeSp,
            desktopLyricHighlightArgb = desktop.highlightArgb,
            desktopLyricTextArgb = desktop.textArgb,
            desktopLyricBackgroundAlpha = desktop.backgroundAlpha,
            desktopLyricLocked = desktop.locked,
            downloadedFonts = AppFont.entries
                .filter { it.downloadable && FontStore.isAvailable(context, it) }
                .map { it.name },
            listeningDiaryText = diaryStore.exportText().takeIf { it.isNotEmpty() },
            deviceSceneText = sceneController.exportText(),
            songNotesText = songNoteStore.exportText().takeIf { it.isNotEmpty() },
            gestureSettingsText = gesturePrefs.exportText(),
            timeCapsuleText = capsuleStore.exportText().takeIf { it.isNotEmpty() },
            smartRadioEnabled = smartRadio.enabled.value,
            favoriteSortMode = prefs.favoriteSortMode.name,
            noiseMixText = noiseMix.exportText(),
            desktopLyricStyle = desktop.style.name,
            desktopLyricAlign = desktop.align.name,
            desktopLyricSecondLine = desktop.secondLine.name,
            focusMinutes = focusController.state.value.plannedMinutes,
            focusSoundMode = focusController.state.value.mode.name,
            // 专注记录/流量聚合随备份走（判断与口径见 ExtraAppSettings 注释）；
            // 空文本写 null，与旧备份同形
            focusRecordsText = FocusLogic
                .encode(focusController.state.value.records)
                .takeIf { it.isNotEmpty() },
            dataUsageText = DataUsageCodec.encode(dataUsage.snapshot.value)
                .takeIf { it.isNotEmpty() },
            tapSkipEnabled = tapSkipController.state.value.enabled,
            tapSkipSensitivity = tapSkipController.state.value.sensitivity.name,
            spatialEnabled = player.state.value.spatialEnabled,
            spatialX = player.state.value.spatialX,
            spatialY = player.state.value.spatialY,
            roomProfilesText = roomProfilesText(),
            importedIrText = importedIr.first,
            importedIrSkippedCount = importedIr.second.takeIf { it > 0 },
            smartCacheEnabled = smartCache.settings.value.enabled,
            smartCacheLimitMb = smartCache.settings.value.limitMb,
            smartCacheNetworkPolicy =
                smartCache.settings.value.networkPolicy.name,
            smartCacheQuality = smartCache.settings.value.quality.name,
            musicAlarmEnabled = alarmSettings.enabled,
            musicAlarmHour = alarmSettings.hour,
            musicAlarmMinute = alarmSettings.minute,
            musicAlarmRepeatMask = alarmSettings.repeatMask,
            musicAlarmFadeSeconds = alarmSettings.fadeSeconds,
            musicAlarmSourceKind = alarmSettings.sourceKind.name,
            musicAlarmPlaylistId = alarmSettings.sourcePlaylistId,
            musicAlarmPlaylistName = alarmSettings.sourcePlaylistName,
            musicAlarmSnoozeMinutes = alarmSettings.snoozeMinutes,
            musicAlarmSnoozeMaxCount = alarmSettings.snoozeMaxCount,
            musicAlarmSongText = alarmSongText(alarmSettings),
            lyricCalibrationText = lyricCalibration.exportText()
                .takeIf { it.isNotEmpty() },
            recorderFormat = context
                .getSharedPreferences("hires_recorder", Context.MODE_PRIVATE)
                .getString("format", null),
        )
    }

    private fun alarm(): MusicAlarmSettings {
        MusicAlarmStore.init(context)
        return MusicAlarmStore.settings.value
    }

    /** 房间档案本机存储即文本形态（名字/曲线/创建时间），原样进备份 */
    private fun roomProfilesText(): String? = context
        .getSharedPreferences("room_profiles", Context.MODE_PRIVATE)
        .getString("profiles", null)
        ?.takeIf { it.isNotBlank() }

    /** 导入 IR 内嵌快照：按导入顺序逐个读文件，单文件/总量超上限的跳过并计数（预览明示），不截断、
     * 不静默丢。返回 (每行 id/名/base64 的文本, 跳过个数)。 */
    private fun importedIrSnapshot(): Pair<String?, Int> {
        var totalBytes = 0L
        var skipped = 0
        val lines = mutableListOf<String>()
        com.yieyu.core.player.IrLibraryStore.list(context)
            .forEach { entry ->
            com.yieyu.core.player.IrLibraryStore
                .read(context, entry.id)
                ?.takeIf { bytes ->
                    bytes.size <=
                        ExtraAppSettings.MAX_IMPORTED_IR_BYTES_EACH &&
                        totalBytes + bytes.size <=
                        ExtraAppSettings.MAX_IMPORTED_IR_BYTES_TOTAL
                }?.let { bytes ->
                    totalBytes += bytes.size
                    val name = entry.name.replace('\t', ' ')
                        .replace('\n', ' ')
                    val base64 = java.util.Base64.getEncoder()
                        .encodeToString(bytes)
                    lines += "${entry.id}\t$name\t$base64"
                } ?: skipped++
        }
        return lines.takeIf { it.isNotEmpty() }
            ?.joinToString("\n") to skipped
    }

    /** 闹钟指定单曲快照文本；没选单曲返回 null（字段缺席） */
    private fun alarmSongText(alarm: MusicAlarmSettings): String? {
        alarm.sourceSongId.isBlank().takeIf { it }?.let { _ -> return null }
        fun clean(value: String) =
            value.replace('\t', ' ').replace('\n', ' ')
        return listOf(
            clean(alarm.sourceSongId),
            clean(alarm.sourceSongTitle),
            clean(alarm.sourceSongArtist),
            clean(alarm.sourceSongAlbum),
            clean(alarm.sourceSongAlbumId),
            clean(alarm.sourceSongArtistId),
            clean(alarm.sourceSongCoverUrl),
            alarm.sourceSongDurationMs.toString(),
            clean(alarm.sourceSongSource),
            clean(alarm.sourceSongPlatformAltId),
            alarm.sourceSongReleaseYear.toString(),
        ).joinToString("\t")
    }

    override fun apply(settings: ExtraAppSettings) {
        AppPrefs.init(context)
        AppPrefs.update { current ->
            current.copy(
                language = settings.language
                    ?.let { name -> AppLanguage.entries.firstOrNull { it.name == name } }
                    ?: current.language,
                bottomBarStyle = settings.bottomBarStyle
                    ?.let { name -> BottomBarStyle.entries.firstOrNull { it.name == name } }
                    ?: current.bottomBarStyle,
                bottomBarLabels = settings.bottomBarLabels ?: current.bottomBarLabels,
                miniPlayerEnabled = settings.miniPlayerEnabled
                    ?: current.miniPlayerEnabled,
                settingsBackToList = settings.settingsBackToList
                    ?: current.settingsBackToList,
                retapTabToRoot = settings.retapTabToRoot ?: current.retapTabToRoot,
                lyriconEnabled = settings.lyriconEnabled ?: current.lyriconEnabled,
                islandLyricEnabled = settings.islandLyricEnabled
                    ?: current.islandLyricEnabled,
                cacheLimitMb = settings.cacheLimitMb?.coerceAtLeast(0)
                    ?: current.cacheLimitMb,
                resolveOrder = settings.resolveOrder
                    ?.let { ResolveChannel.parseOrder(it.joinToString(",")) }
                    ?: current.resolveOrder,
                resolveDisabled = settings.resolveDisabled
                    ?.mapNotNull { ResolveChannel.fromName(it) }
                    ?.toSet()
                    ?: current.resolveDisabled,
                thirdPartyResolveEnabled = settings.thirdPartyResolveEnabled
                    ?: current.thirdPartyResolveEnabled,
                localMinDurationSec = settings.localMinDurationSec?.coerceAtLeast(0)
                    ?: current.localMinDurationSec,
                localLosslessOnly = settings.localLosslessOnly
                    ?: current.localLosslessOnly,
                favoriteSortMode = settings.favoriteSortMode
                    ?.let {
                        com.yieyu.core.domain.model.FavoriteSortMode.fromName(it)
                    }
                    ?: current.favoriteSortMode,
            )
        }
        settings.hapticsEnabled?.let { enabled ->
            context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("haptics_enabled", enabled).apply()
        }
        DesktopLyricStore.init(context)
        DesktopLyricStore.update(context) { current ->
            current.copy(
                fontSizeSp = settings.desktopLyricFontSizeSp ?: current.fontSizeSp,
                highlightArgb = settings.desktopLyricHighlightArgb
                    ?: current.highlightArgb,
                textArgb = settings.desktopLyricTextArgb ?: current.textArgb,
                backgroundAlpha = settings.desktopLyricBackgroundAlpha
                    ?: current.backgroundAlpha,
                locked = settings.desktopLyricLocked ?: current.locked,
                // 版式/对齐/第二行：不认识的枚举名保留本机现值，不回退默认覆盖
                style = settings.desktopLyricStyle
                    ?.let { name ->
                        DesktopLyricStyle.entries.firstOrNull { it.name == name }
                    }
                    ?: current.style,
                align = settings.desktopLyricAlign
                    ?.let { name ->
                        DesktopLyricAlign.entries.firstOrNull { it.name == name }
                    }
                    ?: current.align,
                secondLine = settings.desktopLyricSecondLine
                    ?.let { name ->
                        DesktopLyricSecondLine.entries
                            .firstOrNull { it.name == name }
                    }
                    ?: current.secondLine,
            )
        }
        // 桌面歌词开关走控制器：没悬浮窗权限就不假装开启（设置页会引导授权）
        runCatching {
            when (settings.desktopLyricEnabled) {
                true -> DesktopLyricController.start(context)
                false -> DesktopLyricController.stop(context)
                null -> Unit
            }
        }
        settings.listeningDiaryText?.let { diaryStore.importText(it) }
        settings.deviceSceneText?.let { sceneController.importText(it) }
        settings.songNotesText?.let { songNoteStore.importText(it) }
        settings.gestureSettingsText?.let { gesturePrefs.importText(it) }
        settings.timeCapsuleText?.let { capsuleStore.importText(it) }
        settings.smartRadioEnabled?.let { smartRadio.setEnabled(it) }
        settings.noiseMixText?.let { noiseMix.importText(it) }
        // D 线：专注设置+记录 / 流量聚合 / 敲击 / 空间声场，
        // 旧备份字段为 null 时整项不动本机现值
        listOf(
            settings.focusMinutes,
            settings.focusSoundMode,
            settings.focusRecordsText,
        ).any { it != null }.takeIf { it }?.let { _ ->
            focusController.applyBackup(
                minutes = settings.focusMinutes,
                mode = settings.focusSoundMode
                    ?.let { name ->
                        FocusSoundMode.entries.firstOrNull { it.name == name }
                    },
                recordsText = settings.focusRecordsText,
            )
        }
        settings.dataUsageText?.let {
            dataUsage.replaceSnapshot(DataUsageCodec.decode(it))
        }
        tapSkipController.applyBackup(
            enabled = settings.tapSkipEnabled,
            sensitivity = settings.tapSkipSensitivity
                ?.let { name ->
                    TapSensitivity.entries.firstOrNull { it.name == name }
                },
        )
        listOf(
            settings.spatialEnabled,
            settings.spatialX,
            settings.spatialY,
        ).any { it != null }.takeIf { it }?.let { _ ->
            val current = player.state.value
            player.setSpatialPlacement(
                enabled = settings.spatialEnabled ?: current.spatialEnabled,
                x = settings.spatialX ?: current.spatialX,
                y = settings.spatialY ?: current.spatialY,
            )
        }
        // 高级批补齐：旧备份字段为 null 时整项不动本机现值
        settings.roomProfilesText?.let { text ->
            context.getSharedPreferences("room_profiles", Context.MODE_PRIVATE)
                .edit().putString("profiles", text).apply()
        }
        settings.importedIrText?.let { text ->
            // 按原 id 写回（WAV 合法性在 IrLibraryStore.restore 再验）；
            // 脏行/坏文件逐个跳过，不拖垮整份恢复
            text.lineSequence().forEach { line ->
                val parts = line.split('\t')
                (parts.size < 3).takeIf { it }?.let { _ -> return@forEach }
                val bytes = runCatching {
                    java.util.Base64.getDecoder().decode(parts[2])
                }.getOrNull() ?: return@forEach
                com.yieyu.core.player.IrLibraryStore.restore(
                    context, parts[0], parts[1], bytes,
                )
            }
        }
        listOf(
            settings.smartCacheEnabled,
            settings.smartCacheLimitMb,
            settings.smartCacheNetworkPolicy,
            settings.smartCacheQuality,
        ).any { it != null }.takeIf { it }?.let { _ ->
            smartCache.updateSettings { current ->
                com.yieyu.core.domain.model.SmartCacheSettings.sanitize(
                    current.copy(
                        enabled = settings.smartCacheEnabled
                            ?: current.enabled,
                        limitMb = settings.smartCacheLimitMb
                            ?: current.limitMb,
                        networkPolicy = settings.smartCacheNetworkPolicy
                            ?.let { name ->
                                com.yieyu.core.domain.model
                                    .SmartCacheNetworkPolicy.entries
                                    .firstOrNull { it.name == name }
                            } ?: current.networkPolicy,
                        quality = settings.smartCacheQuality
                            ?.let { name ->
                                com.yieyu.core.domain.model.AudioQuality
                                    .entries.firstOrNull { it.name == name }
                            } ?: current.quality,
                    ),
                )
            }
        }
        listOf(
            settings.musicAlarmEnabled,
            settings.musicAlarmHour,
            settings.musicAlarmSourceKind,
        ).any { it != null }.takeIf { it }?.let { _ ->
            val songParts = settings.musicAlarmSongText?.split('\t')
            MusicAlarmStore.update(context) { current ->
                current.copy(
                    enabled = settings.musicAlarmEnabled ?: current.enabled,
                    hour = settings.musicAlarmHour ?: current.hour,
                    minute = settings.musicAlarmMinute ?: current.minute,
                    repeatMask = settings.musicAlarmRepeatMask
                        ?: current.repeatMask,
                    fadeSeconds = settings.musicAlarmFadeSeconds
                        ?: current.fadeSeconds,
                    sourceKind = settings.musicAlarmSourceKind
                        ?.let { name ->
                            com.yieyu.core.domain.util.MusicAlarmMath
                                .AlarmSourceKind.entries
                                .firstOrNull { it.name == name }
                        } ?: current.sourceKind,
                    sourcePlaylistId = settings.musicAlarmPlaylistId
                        ?: current.sourcePlaylistId,
                    sourcePlaylistName = settings.musicAlarmPlaylistName
                        ?: current.sourcePlaylistName,
                    snoozeMinutes = settings.musicAlarmSnoozeMinutes
                        ?: current.snoozeMinutes,
                    snoozeMaxCount = settings.musicAlarmSnoozeMaxCount
                        ?: current.snoozeMaxCount,
                    // 触发时刻/贪睡进行态不随备份：清掉旧排程标记，
                    // 下面 reschedule 按恢复的设置重新排
                    nextTriggerAtMs = 0L,
                    snoozeCount = 0,
                    snoozeTriggerAtMs = 0L,
                    sourceSongId = songParts?.getOrNull(0)
                        ?: current.sourceSongId,
                    sourceSongTitle = songParts?.getOrNull(1)
                        ?: current.sourceSongTitle,
                    sourceSongArtist = songParts?.getOrNull(2)
                        ?: current.sourceSongArtist,
                    sourceSongAlbum = songParts?.getOrNull(3)
                        ?: current.sourceSongAlbum,
                    sourceSongAlbumId = songParts?.getOrNull(4)
                        ?: current.sourceSongAlbumId,
                    sourceSongArtistId = songParts?.getOrNull(5)
                        ?: current.sourceSongArtistId,
                    sourceSongCoverUrl = songParts?.getOrNull(6)
                        ?: current.sourceSongCoverUrl,
                    sourceSongDurationMs = songParts?.getOrNull(7)
                        ?.toLongOrNull()?.coerceAtLeast(0L)
                        ?: current.sourceSongDurationMs,
                    sourceSongSource = songParts?.getOrNull(8)
                        ?: current.sourceSongSource,
                    sourceSongPlatformAltId = songParts?.getOrNull(9)
                        ?: current.sourceSongPlatformAltId,
                    sourceSongReleaseYear = songParts?.getOrNull(10)
                        ?.toIntOrNull() ?: current.sourceSongReleaseYear,
                )
            }
            MusicAlarmScheduler.reschedule(context)
        }
        settings.lyricCalibrationText?.let { lyricCalibration.importText(it) }
        settings.recorderFormat?.let { name ->
            // 录音页 ViewModel 每次创建读此偏好；恢复只写偏好不打断录音
            context.getSharedPreferences("hires_recorder", Context.MODE_PRIVATE)
                .edit().putString("format", name).apply()
        }
        // downloadedFonts 只作清单记录：字体选择已随主题恢复，
        // 文件缺失时字体设置页显示「需下载」，不在这里自动下载
    }
}
