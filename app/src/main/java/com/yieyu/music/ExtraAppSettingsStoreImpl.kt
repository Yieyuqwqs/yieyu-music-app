package com.yieyu.music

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

/**
 * [ExtraAppSettingsStore] 的 app 层实现：AppPrefs / 桌面歌词 / 已下载字体
 * 清单进备份。字体文件本身不进备份（几十 MB），只记清单，恢复后在
 * 字体设置里按需重新下载——不自动下，不偷跑流量。
 */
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
) : ExtraAppSettingsStore {

    override fun snapshot(): ExtraAppSettings {
        AppPrefs.init(context)
        DesktopLyricStore.init(context)
        val prefs = AppPrefs.state.value
        val desktop = DesktopLyricStore.settings.value
        val haptics = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            .getBoolean("haptics_enabled", true)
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
        )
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
        if (settings.focusMinutes != null || settings.focusSoundMode != null ||
            settings.focusRecordsText != null
        ) {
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
        if (settings.spatialEnabled != null || settings.spatialX != null ||
            settings.spatialY != null
        ) {
            val current = player.state.value
            player.setSpatialPlacement(
                enabled = settings.spatialEnabled ?: current.spatialEnabled,
                x = settings.spatialX ?: current.spatialX,
                y = settings.spatialY ?: current.spatialY,
            )
        }
        // downloadedFonts 只作清单记录：字体选择已随主题恢复，
        // 文件缺失时字体设置页显示「需下载」，不在这里自动下载
    }
}
