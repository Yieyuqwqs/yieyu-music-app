package com.yieyu.core.network.backup

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.model.EqCurve
import com.yieyu.core.domain.model.EqCurves
import com.yieyu.core.domain.model.LibrarySnapshot
import com.yieyu.core.domain.model.CoverStyle
import com.yieyu.core.domain.model.LyricAnchorBasis
import com.yieyu.core.domain.model.LyricCenterBasis
import com.yieyu.core.domain.model.LyricCenterReference
import com.yieyu.core.domain.model.LyricFontFamily
import com.yieyu.core.domain.model.LyricFuriganaMode
import com.yieyu.core.domain.model.LyricLineKind
import com.yieyu.core.domain.model.SpectrumStyle
import com.yieyu.core.domain.model.PlayRecord
import com.yieyu.core.domain.model.ThemeSettings
import com.yieyu.core.domain.model.UserPlaylist
import com.yieyu.core.domain.repository.AudioEffectOptions
import com.yieyu.core.domain.repository.AudioFocusBehavior
import com.yieyu.core.domain.repository.AudioFocusConfig
import com.yieyu.core.domain.repository.BackupException
import com.yieyu.core.domain.repository.CarLyricMode
import com.yieyu.core.domain.repository.BackupRepository
import com.yieyu.core.domain.repository.ExtraAppSettings
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.FailurePolicy
import com.yieyu.core.domain.repository.FailureStep
import com.yieyu.core.domain.repository.PlaybackOptions
import com.yieyu.core.network.library.LibraryCodec
import com.yieyu.core.network.persistence.SongDto
import com.yieyu.core.network.persistence.platformOf
import com.yieyu.core.network.persistence.toDomainOrNull
import com.yieyu.core.network.persistence.toDto
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject

/**
 * 备份文件编解码。格式：
 *
 * ```json
 * { "format": "yieyu-music-backup", "version": 1, "exportedAt": ...,
 *   "checksum": "<payload 的 SHA-256>", "payload": { ...白名单内容... } }
 * ```
 *
 * 白名单原则：DTO 字段就是白名单本身——没有的字段不可能被导出。
 * 解析服务地址/密钥、cookie、登录态、背景图路径在这里**没有对应字段**，
 * 不是「导出时记得删」，是结构上进不来。导入时未知字段一律忽略，
 * 哪怕有人往备份里塞了 apiKey 也不会被读进来。
 */
internal object BackupCodec {

    const val FORMAT = "yieyu-music-backup"
    const val VERSION = 1

    /** 备份文件大小上限：正常几千首歌也就几百 KB，超过说明不是我们的文件 */
    const val MAX_BYTES = BackupRepository.MAX_BACKUP_BYTES

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    /** 校验通过的备份内容（领域模型形态） */
    data class BackupData(
        val exportedAtMs: Long,
        val library: LibrarySnapshot,
        val playback: PlaybackOptions?,
        val audioEffects: AudioEffectOptions?,
        val platform: MusicPlatform?,
        val searchHistory: List<String>,
        val theme: ThemeSettings?,
        val eqPresets: List<EqCurve>,
        /** 首页问候开关/昵称；旧备份没有此字段为 null，导入时不覆盖本机 */
        val greetingEnabled: Boolean? = null,
        val nickname: String? = null,
        val signatureAnimation: Boolean? = null,
        /** app 层杂项设置；旧备份为 null，导入保留本机 */
        val extra: ExtraAppSettings? = null,
        /** 下载音质偏好；旧备份为 null */
        val downloadQuality: AudioQuality? = null,
        /** 备份时是否用了视频壁纸（仅标记，文件不随备份走） */
        val hasVideoWallpaper: Boolean? = null,
        /**
         * 备份里是否带高级批音效字段（头追踪/个人 HRTF/动态范围扩展/
         * 房间 EQ/IR 来源）。旧备份整组缺席为 false：覆盖导入时这组
         * 保留本机现值，不被默认值冲掉（见 [restoreAudioEffects]）。
         */
        val audioEffectsAdvancedPresent: Boolean = false,
    )

    fun encode(
        library: LibrarySnapshot,
        playback: PlaybackOptions,
        audioEffects: AudioEffectOptions,
        platform: MusicPlatform,
        searchHistory: List<String>,
        theme: ThemeSettings,
        eqPresets: List<EqCurve>,
        nowMs: Long,
        greetingEnabled: Boolean? = null,
        nickname: String? = null,
        signatureAnimation: Boolean? = null,
        extra: ExtraAppSettings? = null,
        downloadQuality: AudioQuality? = null,
        hasVideoWallpaper: Boolean? = null,
    ): String {
        val payload = PayloadDto(
            favorites = library.favorites.map { it.toDto() },
            recents = library.recents.map { RecentDto(it.song.toDto(), it.playedAt) },
            playlists = library.playlists.map { playlist ->
                PlaylistDto(
                    id = playlist.id,
                    name = playlist.name,
                    createdAt = playlist.createdAt,
                    updatedAt = playlist.updatedAt,
                    songs = playlist.songs.map { it.toDto() },
                )
            },
            playback = playback.normalized().let {
                PlaybackDto(
                    autoSkipOnError = it.autoSkipOnError,
                    audioFocus = it.audioFocusConfig.behavior.name,
                    autoPlayOnStart = it.autoPlayOnStart,
                    speed = it.speed,
                    pitchSemitones = it.pitchSemitones,
                    hqStretch = it.hqStretch,
                    crossfadeMs = it.crossfadeMs,
                    gaplessEnabled = it.gaplessEnabled,
                    loudnessEnabled = it.loudnessEnabled,
                    loudnessTargetDb = it.loudnessTargetDb,
                    silenceTrimEnabled = it.silenceTrimEnabled,
                    carLyricMode = it.carLyricMode.name,
                    dataSaverEnabled = it.dataSaverEnabled,
                    dataSaverQuality = it.dataSaverQuality.name,
                    pauseOnNoisy = it.audioFocusConfig.pauseOnNoisy,
                    // 默认值不写：与旧备份同形，缺席解码回默认 20%
                    duckPercent = it.audioFocusConfig.duckPercent.takeIf { percent ->
                        percent != AudioFocusConfig.DEFAULT_DUCK_PERCENT
                    },
                    hearingCapEnabled = it.hearingCapEnabled,
                    hearingCapDb = it.hearingCapDb,
                    podcastMode = it.podcastMode,
                    podcastSkipSilence = it.podcastSkipSilence,
                    failureStepOrder = it.failurePolicy.orderToRaw(),
                    failureStepDisabled = it.failurePolicy.disabledToRaw(),
                )
            },
            audioEffects = audioEffects.normalized().let {
                AudioEffectsDto(
                    eqEnabled = it.eqEnabled,
                    eqPresetName = it.eqPresetName,
                    eqCustomName = it.eqCustomName,
                    eqGainsDb = it.eqGainsDb,
                    reverbPreset = it.reverbPreset,
                    reverbWet = it.reverbWet,
                    reverbDry = it.reverbDry,
                    reverbWetGain = it.reverbWetGain,
                    surroundMode = it.surroundMode,
                    surroundAmount = it.surroundAmount,
                    surroundSpeedHz = it.surroundSpeedHz,
                    vinylEnabled = it.vinylEnabled,
                    vinylAmount = it.vinylAmount,
                    vinylTube = it.vinylTube,
                    vinylNoise = it.vinylNoise,
                    vinylWow = it.vinylWow,
                    vocalMode = it.vocalMode,
                    vocalStrength = it.vocalStrength,
                    multibandEnabled = it.multibandEnabled,
                    multibandPreset = it.multibandPreset,
                    multibandGainDb = it.multibandGainDb,
                    multibandThresholdDb = it.multibandThresholdDb,
                    multibandRatio = it.multibandRatio,
                    multibandExciter = it.multibandExciter,
                    headphoneEqEnabled = it.headphoneEqEnabled,
                    headphoneProfile = it.headphoneProfile,
                    headphoneStrength = it.headphoneStrength,
                    crossfeedStrength = it.crossfeedStrength,
                    declipEnabled = it.declipEnabled,
                    declipStrength = it.declipStrength,
                    denoiseEnabled = it.denoiseEnabled,
                    denoiseStrength = it.denoiseStrength,
                    hiresTarget = it.hiresTarget,
                    hrtfWanted = it.hrtfWanted,
                    masterGain = it.masterGain,
                    channelBalance = it.channelBalance,
                    monoMode = it.monoMode,
                    orbit8dEnabled = it.orbit8dEnabled,
                    orbit8dSpeedHz = it.orbit8dSpeedHz,
                    orbit8dStrength = it.orbit8dStrength,
                    usbBitPerfectEnabled = it.usbBitPerfectEnabled,
                    dopEnabled = it.dopEnabled,
                    // 高级批字段无条件写出（哪怕全默认）：导入方据此
                    // 区分「新备份的默认值」与「旧备份没这组字段」
                    headTrackingWanted = it.headTrackingWanted,
                    headTrackingSensitivity = it.headTrackingSensitivity,
                    personalHrtfEnabled = it.personalHrtfEnabled,
                    personalHrtfAbPersonal = it.personalHrtfAbPersonal,
                    personalHrtfHeadCircumferenceCm =
                        it.personalHrtfHeadCircumferenceCm,
                    personalHrtfEarHeightMm = it.personalHrtfEarHeightMm,
                    personalHrtfEarWidthMm = it.personalHrtfEarWidthMm,
                    expanderEnabled = it.expanderEnabled,
                    expanderMode = it.expanderMode,
                    expanderThresholdDb = it.expanderThresholdDb,
                    expanderRatio = it.expanderRatio,
                    expanderAttackMs = it.expanderAttackMs,
                    expanderReleaseMs = it.expanderReleaseMs,
                    roomEqEnabled = it.roomEqEnabled,
                    roomEqProfileName = it.roomEqProfileName,
                    roomEqGainsDb = it.roomEqGainsDb,
                    roomEqStrength = it.roomEqStrength,
                    irSourceKind = it.irSourceKind,
                    irSynthId = it.irSynthId,
                    irImportedId = it.irImportedId,
                    irImportedName = it.irImportedName,
                )
            },
            platform = platform.apiValue,
            searchHistory = searchHistory.map { it.trim() }.filter { it.isNotEmpty() }.take(50),
            // 主题只导出参数：backgroundImagePath 是本机绝对路径，
            // 换台设备毫无意义还泄露目录结构，DTO 里根本没有这个字段
            theme = theme.normalized().let {
                ThemeDto(
                    blurRadiusDp = it.blurRadiusDp,
                    scrimAlpha = it.scrimAlpha,
                    glassAlpha = it.glassAlpha,
                    glassBlurRadiusDp = it.glassBlurRadiusDp,
                    accentArgb = it.accentArgb,
                    darkText = it.darkText,
                    textMode = it.textMode.name,
                    appFont = it.appFont.name,
                    lyricAnimationEnabled = it.lyricAnimationEnabled,
                    lyricAnimationIntensity = it.lyricAnimationIntensity,
                    lyricDepthBlurEnabled = it.lyricDepthBlurEnabled,
                    lyricDepthBlurMaxDp = it.lyricDepthBlurMaxDp,
                    lyricDepthBlurFalloff = it.lyricDepthBlurFalloff,
                    lyricFontFamily = it.lyricFontFamily.name,
                    lyricFontSizeSp = it.lyricFontSizeSp,
                    lyricLineSpacing = it.lyricLineSpacing,
                    coverStyle = it.coverStyle.name,
                    spectrumStyle = it.spectrumStyle.name,
                    backgroundFocusX = it.backgroundFocusX,
                    backgroundFocusY = it.backgroundFocusY,
                    backgroundZoom = it.backgroundZoom,
                    backgroundDriftEnabled = it.backgroundDriftEnabled,
                    // 新字段取默认值时写 null（字段缺席）：与旧备份同形，
                    // 解码回填默认值即可；无条件写出会让「旧形态」导出
                    // 多出新字段，手动模式下 manual 色还会盖掉回填逻辑
                    miniPlayerLyricEnabled = it.miniPlayerLyricEnabled.takeIf { v -> !v },
                    accentMode = it.accentMode.name
                        .takeIf { it != com.yieyu.core.domain.model.AccentMode.MANUAL.name },
                    manualAccentArgb = it.manualAccentArgb
                        .takeIf { _ ->
                            it.accentMode != com.yieyu.core.domain.model.AccentMode.MANUAL
                        },
                    beatPulseEnabled = it.beatPulseEnabled.takeIf { v -> !v },
                    // 四开关取默认值时写 null（字段缺席），与旧备份同形
                    lyricTranslationEnabled = it.lyricTranslationEnabled
                        .takeIf { v -> !v },
                    lyricRomaEnabled = it.lyricRomaEnabled.takeIf { v -> !v },
                    lyricPinyinEnabled = it.lyricPinyinEnabled.takeIf { v -> v },
                    lyricDuetEnabled = it.lyricDuetEnabled.takeIf { v -> v },
                    // 播放页透视频开关默认开：取默认值写 null 与旧备份同形
                    playerVideoWallpaperEnabled =
                        it.playerVideoWallpaperEnabled.takeIf { v -> !v },
                    // 歌词显示设置组（v11）同上：逐项取默认值写 null
                    // （字段缺席）与旧备份同形，非默认值才写出
                    lyricOriginalEnabled =
                        it.lyricOriginalEnabled.takeIf { v -> !v },
                    lyricLineOrder = it.lyricLineOrder
                        .takeIf { order -> order != LyricLineKind.entries }
                        ?.map { kind -> kind.name },
                    lyricDoubleTapToggleEnabled =
                        it.lyricDoubleTapToggleEnabled.takeIf { v -> !v },
                    lyricFuriganaMode = it.lyricFuriganaMode.name
                        .takeIf { name -> name != LyricFuriganaMode.OFF.name },
                    lyricBackingMarkerEnabled =
                        it.lyricBackingMarkerEnabled.takeIf { v -> v },
                    lyricCenterBasis = it.lyricCenterBasis.name
                        .takeIf { name -> name != LyricCenterBasis.SCREEN.name },
                    lyricCenterReference = it.lyricCenterReference.name
                        .takeIf { name ->
                            name != LyricCenterReference.APP_WINDOW.name
                        },
                    lyricCenterOffsetPercent = it.lyricCenterOffsetPercent
                        .takeIf { v ->
                            v != ThemeSettings.DEFAULT_LYRIC_CENTER_OFFSET_PERCENT
                        },
                    // 默认原文中心不写：旧备份缺键即默认，零迁移
                    lyricAnchorBasis = it.lyricAnchorBasis.name
                        .takeIf { name ->
                            name != LyricAnchorBasis.ORIGINAL_CENTER.name
                        },
                    lyricWordFeatherEnabled =
                        it.lyricWordFeatherEnabled.takeIf { v -> !v },
                    lyricWordFeatherWidthPercent =
                        it.lyricWordFeatherWidthPercent.takeIf { v ->
                            v !=
                                ThemeSettings
                                    .DEFAULT_LYRIC_WORD_FEATHER_WIDTH_PERCENT
                        },
                    lyricWordWaveEnabled =
                        it.lyricWordWaveEnabled.takeIf { v -> v },
                    lyricStaggerScrollEnabled =
                        it.lyricStaggerScrollEnabled.takeIf { v -> !v },
                    lyricScrollDurationMs = it.lyricScrollDurationMs
                        .takeIf { v ->
                            v != ThemeSettings.DEFAULT_LYRIC_SCROLL_DURATION_MS
                        },
                    lyricStaggerDelayMs = it.lyricStaggerDelayMs
                        .takeIf { v ->
                            v != ThemeSettings.DEFAULT_LYRIC_STAGGER_DELAY_MS
                        },
                    lyricBlurDistanceLines = it.lyricBlurDistanceLines
                        .takeIf { v ->
                            v != ThemeSettings.DEFAULT_LYRIC_BLUR_DISTANCE_LINES
                        },
                    lyricBrowseClearEnabled =
                        it.lyricBrowseClearEnabled.takeIf { v -> !v },
                    // 逐字两色本身可空：null 字段缺席与旧备份同形
                    lyricSungColorArgb = it.lyricSungColorArgb,
                    lyricUnsungColorArgb = it.lyricUnsungColorArgb,
                )
            },
            eqPresets = EqCurves.normalizeAll(eqPresets).map {
                EqPresetDto(name = it.name, gainsDb = it.gainsDb)
            },
            greetingEnabled = greetingEnabled,
            // 空昵称写 null（字段缺席）：与旧备份同形，也少暴露无意义字段
            nickname = nickname?.let {
                com.yieyu.core.domain.util.HomeGreeting.sanitizeNickname(it)
            }?.takeIf { it.isNotEmpty() },
            signatureAnimation = signatureAnimation,
            extra = extra?.let { ExtraDto.from(it) },
            downloadQuality = downloadQuality?.name,
            hasVideoWallpaper = hasVideoWallpaper,
        )
        val file = BackupFileDto(
            format = FORMAT,
            version = VERSION,
            exportedAt = nowMs,
            checksum = checksumOf(payload),
            payload = payload,
        )
        return json.encodeToString(file)
    }

    /**
     * 解析 + 校验。任何一步不过都抛 [BackupException] 并说明原因，
     * 绝不返回半份数据让上层猜。
     */
    fun decode(text: String): BackupData {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            throw BackupException(BackupRepository.MSG_FILE_TOO_LARGE)
        }
        val file = runCatching { json.decodeFromString<BackupFileDto>(text) }.getOrNull()
            ?: throw BackupException("读不懂这个文件：不是本 App 导出的备份（JSON 损坏或格式不对）")
        if (file.format != FORMAT) {
            throw BackupException("这不是本 App 的备份文件（格式标记对不上）")
        }
        if (file.version > VERSION) {
            throw BackupException(
                "备份格式版本 ${file.version} 比当前 App 支持的 $VERSION 新，先升级 App 再导入",
            )
        }
        if (file.version < 1) {
            throw BackupException("备份格式版本不合法")
        }
        // 双路校验：DTO 规范编码（当前导出形态）或文件里 payload 原文的
        // 紧凑编码（旧备份形态）。旧备份缺席的新字段在 DTO 解码时会被
        // 默认值填上、重编码多行，只认 DTO 路会把真旧备份误判篡改；
        // 原文路按文件实际内容算，旧字段缺席就按缺席算。任一路对上即
        // 通过——篡改内容两路都对不上，注入未知字段仍走 DTO 路忽略。
        val rawPayload = runCatching {
            json.parseToJsonElement(text).jsonObject["payload"]
        }.getOrNull()
        val checksumOk = checksumOf(file.payload)
            .equals(file.checksum, ignoreCase = true) ||
            (rawPayload != null &&
                checksumOfRaw(rawPayload).equals(file.checksum, ignoreCase = true))
        if (!checksumOk) {
            throw BackupException("校验和对不上：文件可能损坏或被改过，已拒绝导入")
        }

        val payload = file.payload
        val library = LibraryCodec.sanitize(
            LibrarySnapshot(
                favorites = payload.favorites.mapNotNull { it.toDomainOrNull() },
                recents = payload.recents.mapNotNull { recent ->
                    recent.song.toDomainOrNull()?.let { PlayRecord(it, recent.playedAt) }
                },
                playlists = payload.playlists.mapNotNull { playlist ->
                    val name = playlist.name.trim()
                    if (playlist.id.isBlank() || name.isEmpty()) {
                        null
                    } else {
                        UserPlaylist(
                            id = playlist.id,
                            name = name,
                            createdAt = playlist.createdAt.coerceAtLeast(0L),
                            updatedAt = playlist.updatedAt.coerceAtLeast(0L),
                            songs = playlist.songs.mapNotNull { it.toDomainOrNull() },
                        )
                    }
                },
            ),
        )
        return BackupData(
            exportedAtMs = file.exportedAt,
            library = library,
            playback = payload.playback?.let {
                PlaybackOptions(
                    autoSkipOnError = it.autoSkipOnError,
                    audioFocusConfig = AudioFocusConfig(
                        behavior = runCatching {
                            AudioFocusBehavior.valueOf(it.audioFocus)
                        }.getOrDefault(AudioFocusBehavior.PAUSE),
                        // 旧备份没有此字段：按默认开（耳机拔出暂停）
                        pauseOnNoisy = it.pauseOnNoisy ?: true,
                        // 旧备份没有 duck 百分比：默认 20%（旧固定系数）
                        duckPercent = it.duckPercent
                            ?: AudioFocusConfig.DEFAULT_DUCK_PERCENT,
                    ),
                    autoPlayOnStart = it.autoPlayOnStart,
                    speed = it.speed,
                    pitchSemitones = it.pitchSemitones,
                    hqStretch = it.hqStretch,
                    crossfadeMs = it.crossfadeMs,
                    gaplessEnabled = it.gaplessEnabled,
                    loudnessEnabled = it.loudnessEnabled,
                    loudnessTargetDb = it.loudnessTargetDb,
                    silenceTrimEnabled = it.silenceTrimEnabled,
                    carLyricMode = runCatching { CarLyricMode.valueOf(it.carLyricMode) }
                        .getOrDefault(CarLyricMode.OFF),
                    dataSaverEnabled = it.dataSaverEnabled,
                    dataSaverQuality = runCatching { AudioQuality.valueOf(it.dataSaverQuality) }
                        .getOrDefault(AudioQuality.STANDARD),
                    // 旧备份没有听力保护字段：默认关
                    hearingCapEnabled = it.hearingCapEnabled ?: false,
                    hearingCapDb = it.hearingCapDb ?: -6f,
                    // 旧备份没有播客字段：默认关 + 跳静音开
                    podcastMode = it.podcastMode ?: false,
                    podcastSkipSilence = it.podcastSkipSilence ?: true,
                    // 旧备份没有失败策略字段：旧 autoSkip 关 = 跳歌步关
                    failurePolicy = when {
                        it.failureStepOrder != null || it.failureStepDisabled != null ->
                            FailurePolicy.parse(it.failureStepOrder, it.failureStepDisabled)
                        it.autoSkipOnError -> FailurePolicy.DEFAULT
                        else -> FailurePolicy(disabled = setOf(FailureStep.SKIP_SONG))
                    },
                ).normalized()
            },
            audioEffects = payload.audioEffects?.let {
                AudioEffectOptions(
                    eqEnabled = it.eqEnabled,
                    eqPresetName = it.eqPresetName,
                    eqCustomName = it.eqCustomName,
                    eqGainsDb = it.eqGainsDb,
                    reverbPreset = it.reverbPreset,
                    reverbWet = it.reverbWet,
                    reverbDry = it.reverbDry,
                    reverbWetGain = it.reverbWetGain,
                    surroundMode = it.surroundMode,
                    surroundAmount = it.surroundAmount,
                    surroundSpeedHz = it.surroundSpeedHz,
                    vinylEnabled = it.vinylEnabled,
                    vinylAmount = it.vinylAmount,
                    vinylTube = it.vinylTube,
                    vinylNoise = it.vinylNoise,
                    vinylWow = it.vinylWow,
                    vocalMode = it.vocalMode,
                    vocalStrength = it.vocalStrength,
                    multibandEnabled = it.multibandEnabled,
                    multibandPreset = it.multibandPreset,
                    multibandGainDb = it.multibandGainDb,
                    multibandThresholdDb = it.multibandThresholdDb,
                    multibandRatio = it.multibandRatio,
                    multibandExciter = it.multibandExciter,
                    headphoneEqEnabled = it.headphoneEqEnabled,
                    headphoneProfile = it.headphoneProfile,
                    headphoneStrength = it.headphoneStrength,
                    crossfeedStrength = it.crossfeedStrength,
                    declipEnabled = it.declipEnabled,
                    declipStrength = it.declipStrength,
                    denoiseEnabled = it.denoiseEnabled,
                    denoiseStrength = it.denoiseStrength,
                    hiresTarget = it.hiresTarget,
                    hrtfWanted = it.hrtfWanted,
                    masterGain = it.masterGain,
                    // 旧备份没有平衡/单耳字段：默认居中 + 关
                    channelBalance = it.channelBalance ?: 0f,
                    monoMode = it.monoMode ?: 0,
                    // 旧备份没有 8D 字段：默认关 + 默认速度/强度
                    orbit8dEnabled = it.orbit8dEnabled ?: false,
                    orbit8dSpeedHz = it.orbit8dSpeedHz ?: 0.08f,
                    orbit8dStrength = it.orbit8dStrength ?: 0.8f,
                    // 旧备份没有直通/DoP 字段：默认关
                    usbBitPerfectEnabled = it.usbBitPerfectEnabled ?: false,
                    dopEnabled = it.dopEnabled ?: false,
                    // 高级批字段：旧备份缺席先回填默认占位，覆盖导入时
                    // 由 restoreAudioEffects 按 present 标记换回本机现值；
                    // 脏值统一经 normalized() 钳制（范围与持久化一致）
                    headTrackingWanted = it.headTrackingWanted ?: false,
                    headTrackingSensitivity = it.headTrackingSensitivity ?: 1f,
                    personalHrtfEnabled = it.personalHrtfEnabled ?: false,
                    personalHrtfAbPersonal = it.personalHrtfAbPersonal ?: true,
                    personalHrtfHeadCircumferenceCm =
                        it.personalHrtfHeadCircumferenceCm ?: 57f,
                    personalHrtfEarHeightMm = it.personalHrtfEarHeightMm ?: 65f,
                    personalHrtfEarWidthMm = it.personalHrtfEarWidthMm ?: 32f,
                    expanderEnabled = it.expanderEnabled ?: false,
                    expanderMode = it.expanderMode ?: 0,
                    expanderThresholdDb = it.expanderThresholdDb ?: -24f,
                    expanderRatio = it.expanderRatio ?: 2f,
                    expanderAttackMs = it.expanderAttackMs ?: 5f,
                    expanderReleaseMs = it.expanderReleaseMs ?: 150f,
                    roomEqEnabled = it.roomEqEnabled ?: false,
                    roomEqProfileName = it.roomEqProfileName,
                    roomEqGainsDb = it.roomEqGainsDb
                        ?: List(AudioEffectOptions.EQ_BAND_COUNT) { 0f },
                    roomEqStrength = it.roomEqStrength ?: 1f,
                    irSourceKind = it.irSourceKind
                        ?: AudioEffectOptions.IR_SOURCE_BUILTIN,
                    irSynthId = it.irSynthId,
                    irImportedId = it.irImportedId,
                    irImportedName = it.irImportedName,
                ).normalized()
            },
            platform = payload.platform?.takeIf { it.isNotBlank() }?.let { platformOf(it) },
            searchHistory = payload.searchHistory
                .map { it.trim().take(100) }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }.take(50),
            theme = payload.theme?.let {
                ThemeSettings(
                    // 背景图路径不随备份走，恢复时由调用方保留本机现值
                    backgroundImagePath = null,
                    blurRadiusDp = it.blurRadiusDp,
                    scrimAlpha = it.scrimAlpha,
                    glassAlpha = it.glassAlpha,
                    glassBlurRadiusDp = it.glassBlurRadiusDp,
                    accentArgb = it.accentArgb,
                    darkText = it.darkText,
                    textMode = com.yieyu.core.domain.model.TextMode.fromName(it.textMode),
                    appFont = com.yieyu.core.domain.model.AppFont.fromName(it.appFont),
                    lyricAnimationEnabled = it.lyricAnimationEnabled,
                    lyricAnimationIntensity = it.lyricAnimationIntensity,
                    lyricDepthBlurEnabled = it.lyricDepthBlurEnabled,
                    lyricDepthBlurMaxDp = it.lyricDepthBlurMaxDp,
                    lyricDepthBlurFalloff = it.lyricDepthBlurFalloff,
                    lyricFontFamily = LyricFontFamily.fromName(it.lyricFontFamily),
                    lyricFontSizeSp = it.lyricFontSizeSp,
                    lyricLineSpacing = it.lyricLineSpacing,
                    coverStyle = CoverStyle.fromName(it.coverStyle),
                    spectrumStyle = SpectrumStyle.fromName(it.spectrumStyle),
                    backgroundFocusX = it.backgroundFocusX,
                    backgroundFocusY = it.backgroundFocusY,
                    backgroundZoom = it.backgroundZoom,
                    backgroundDriftEnabled = it.backgroundDriftEnabled,
                    // 旧备份没有此字段（null）：回退默认开，与 ThemeSettings 起始值一致
                    miniPlayerLyricEnabled = it.miniPlayerLyricEnabled ?: true,
                    // 动态取色：旧备份无此二字段 -> 手动模式 + 手动色回填生效色
                    accentMode = com.yieyu.core.domain.model.AccentMode
                        .fromName(it.accentMode),
                    manualAccentArgb = it.manualAccentArgb ?: it.accentArgb,
                    // 旧备份没有节拍同步开关：回退默认开
                    beatPulseEnabled = it.beatPulseEnabled ?: true,
                    // 旧备份没有四开关：译文/罗马音回退开，拼音/双色回退关
                    lyricTranslationEnabled = it.lyricTranslationEnabled ?: true,
                    lyricRomaEnabled = it.lyricRomaEnabled ?: true,
                    lyricPinyinEnabled = it.lyricPinyinEnabled ?: false,
                    lyricDuetEnabled = it.lyricDuetEnabled ?: false,
                    // 旧备份没有播放页透视频开关：回退默认开
                    playerVideoWallpaperEnabled =
                        it.playerVideoWallpaperEnabled ?: true,
                    // 旧备份没有歌词显示设置组：逐项回退默认值；
                    // 顺序表未知种类丢弃、缺失由 normalized() 去重补齐，
                    // 枚举名不认识回退默认档，数值超界 normalized() 钳制
                    lyricOriginalEnabled = it.lyricOriginalEnabled ?: true,
                    lyricLineOrder = it.lyricLineOrder
                        ?.mapNotNull { name ->
                            LyricLineKind.entries
                                .firstOrNull { kind -> kind.name == name }
                        }
                        ?: LyricLineKind.entries,
                    lyricDoubleTapToggleEnabled =
                        it.lyricDoubleTapToggleEnabled ?: true,
                    lyricFuriganaMode =
                        LyricFuriganaMode.fromName(it.lyricFuriganaMode),
                    lyricBackingMarkerEnabled =
                        it.lyricBackingMarkerEnabled ?: false,
                    lyricCenterBasis =
                        LyricCenterBasis.fromName(it.lyricCenterBasis),
                    lyricCenterReference =
                        LyricCenterReference.fromName(it.lyricCenterReference),
                    lyricCenterOffsetPercent = it.lyricCenterOffsetPercent
                        ?: ThemeSettings.DEFAULT_LYRIC_CENTER_OFFSET_PERCENT,
                    lyricAnchorBasis =
                        LyricAnchorBasis.fromName(it.lyricAnchorBasis),
                    lyricWordFeatherEnabled =
                        it.lyricWordFeatherEnabled ?: true,
                    lyricWordFeatherWidthPercent =
                        it.lyricWordFeatherWidthPercent
                            ?: ThemeSettings
                                .DEFAULT_LYRIC_WORD_FEATHER_WIDTH_PERCENT,
                    lyricWordWaveEnabled = it.lyricWordWaveEnabled ?: false,
                    lyricStaggerScrollEnabled =
                        it.lyricStaggerScrollEnabled ?: true,
                    lyricScrollDurationMs = it.lyricScrollDurationMs
                        ?: ThemeSettings.DEFAULT_LYRIC_SCROLL_DURATION_MS,
                    lyricStaggerDelayMs = it.lyricStaggerDelayMs
                        ?: ThemeSettings.DEFAULT_LYRIC_STAGGER_DELAY_MS,
                    lyricBlurDistanceLines = it.lyricBlurDistanceLines
                        ?: ThemeSettings.DEFAULT_LYRIC_BLUR_DISTANCE_LINES,
                    lyricBrowseClearEnabled =
                        it.lyricBrowseClearEnabled ?: true,
                    // 旧备份没有逐字两色：null 跟随默认色，即旧行为
                    lyricSungColorArgb = it.lyricSungColorArgb,
                    lyricUnsungColorArgb = it.lyricUnsungColorArgb,
                ).normalized()
            },
            eqPresets = EqCurves.normalizeAll(
                payload.eqPresets.map { EqCurve(name = it.name, gainsDb = it.gainsDb) },
            ),
            greetingEnabled = payload.greetingEnabled,
            nickname = payload.nickname?.let {
                com.yieyu.core.domain.util.HomeGreeting.sanitizeNickname(it)
            }?.takeIf { it.isNotEmpty() },
            signatureAnimation = payload.signatureAnimation,
            extra = payload.extra?.toDomain(),
            downloadQuality = payload.downloadQuality
                ?.let { name -> AudioQuality.entries.firstOrNull { it.name == name } },
            hasVideoWallpaper = payload.hasVideoWallpaper,
            audioEffectsAdvancedPresent = payload.audioEffects?.let {
                it.headTrackingWanted != null || it.expanderEnabled != null ||
                    it.roomEqEnabled != null || it.irSourceKind != null ||
                    it.personalHrtfEnabled != null
            } ?: false,
        )
    }

    /**
     * 覆盖导入的音效恢复：新备份整份用备份值；旧备份没有高级批
     * 字段组时，那组（头追踪/个人 HRTF/扩展器/房间 EQ/IR 来源）
     * 保留本机现值——旧文件不该把用户后来调好的新设置冲回默认。
     */
    fun restoreAudioEffects(
        current: AudioEffectOptions,
        data: BackupData,
    ): AudioEffectOptions? {
        val imported = data.audioEffects ?: return null
        if (data.audioEffectsAdvancedPresent) return imported
        return imported.copy(
            headTrackingWanted = current.headTrackingWanted,
            headTrackingSensitivity = current.headTrackingSensitivity,
            personalHrtfEnabled = current.personalHrtfEnabled,
            personalHrtfAbPersonal = current.personalHrtfAbPersonal,
            personalHrtfHeadCircumferenceCm =
                current.personalHrtfHeadCircumferenceCm,
            personalHrtfEarHeightMm = current.personalHrtfEarHeightMm,
            personalHrtfEarWidthMm = current.personalHrtfEarWidthMm,
            expanderEnabled = current.expanderEnabled,
            expanderMode = current.expanderMode,
            expanderThresholdDb = current.expanderThresholdDb,
            expanderRatio = current.expanderRatio,
            expanderAttackMs = current.expanderAttackMs,
            expanderReleaseMs = current.expanderReleaseMs,
            roomEqEnabled = current.roomEqEnabled,
            roomEqProfileName = current.roomEqProfileName,
            roomEqGainsDb = current.roomEqGainsDb,
            roomEqStrength = current.roomEqStrength,
            irSourceKind = current.irSourceKind,
            irSynthId = current.irSynthId,
            irImportedId = current.irImportedId,
            irImportedName = current.irImportedName,
        )
    }

    /**
     * 合并策略的库合并：收藏取并集（本机顺序优先）、同 id 歌单合并曲目
     * （保留本机歌单名）、新歌单整份加入、最近播放按歌取最新时间。
     */
    fun mergeLibrary(current: LibrarySnapshot, imported: LibrarySnapshot): LibrarySnapshot {
        val favoriteKeys = current.favorites.map { LibraryCodec.keyOf(it) }.toSet()
        val favorites = current.favorites +
            imported.favorites.filterNot { LibraryCodec.keyOf(it) in favoriteKeys }

        val importedById = imported.playlists.associateBy { it.id }
        val mergedPlaylists = current.playlists.map { playlist ->
            val incoming = importedById[playlist.id] ?: return@map playlist
            val keys = playlist.songs.map { LibraryCodec.keyOf(it) }.toSet()
            playlist.copy(
                songs = playlist.songs +
                    incoming.songs.filterNot { LibraryCodec.keyOf(it) in keys },
                updatedAt = maxOf(playlist.updatedAt, incoming.updatedAt),
            )
        }
        val currentIds = current.playlists.map { it.id }.toSet()
        val playlists = mergedPlaylists +
            imported.playlists.filterNot { it.id in currentIds }

        val recentsByKey = LinkedHashMap<Pair<String, String>, PlayRecord>()
        for (record in current.recents + imported.recents) {
            val key = LibraryCodec.keyOf(record.song)
            val old = recentsByKey[key]
            if (old == null || record.playedAt > old.playedAt) recentsByKey[key] = record
        }

        return LibraryCodec.sanitize(
            LibrarySnapshot(
                favorites = favorites,
                recents = recentsByKey.values.toList(),
                playlists = playlists,
            ),
        )
    }

    /**
     * 校验和：对 payload 的规范编码（字段序固定、默认值全写）做 SHA-256。
     * 解码后再编码必须得到同一串——序列化器对同一 DTO 是确定性的。
     */
    private fun checksumOf(payload: PayloadDto): String {
        val canonical = Json {
            encodeDefaults = true
            explicitNulls = false
        }.encodeToString(payload)
        return sha256Hex(canonical)
    }

    /** 旧备份兜底：对文件里 payload 原文紧凑编码算校验和（字段序/数值原文保留） */
    private fun checksumOfRaw(payload: JsonElement): String =
        sha256Hex(Json.encodeToString(JsonElement.serializer(), payload))

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

// ---------------------------------------------------------------------------
// DTO 即白名单：这里没有的字段，导出时不可能出现，导入时也不会被读
// ---------------------------------------------------------------------------

@Serializable
internal data class BackupFileDto(
    val format: String = "",
    val version: Int = 0,
    val exportedAt: Long = 0L,
    val checksum: String = "",
    val payload: PayloadDto = PayloadDto(),
)

@Serializable
internal data class PayloadDto(
    val favorites: List<SongDto> = emptyList(),
    val recents: List<RecentDto> = emptyList(),
    val playlists: List<PlaylistDto> = emptyList(),
    val playback: PlaybackDto? = null,
    val audioEffects: AudioEffectsDto? = null,
    val platform: String? = null,
    val searchHistory: List<String> = emptyList(),
    val theme: ThemeDto? = null,
    val eqPresets: List<EqPresetDto> = emptyList(),
    /**
     * 首页问候开关 + 昵称。刻意可空且排在末尾：旧备份没有这两行，
     * explicitNulls=false 让规范编码里整行缺席，旧备份校验和仍对得上；
     * 新备份才写。非空默认值会让旧备份解码后重编码多行、校验和必挂。
     */
    val greetingEnabled: Boolean? = null,
    val nickname: String? = null,
    /** 签名入场动画开关，同上：可空、排末尾，旧备份校验和不受影响 */
    val signatureAnimation: Boolean? = null,
    /** app 层杂项设置，同上 */
    val extra: ExtraDto? = null,
    val downloadQuality: String? = null,
    val hasVideoWallpaper: Boolean? = null,
)

@Serializable
internal data class RecentDto(
    val song: SongDto = SongDto(),
    val playedAt: Long = 0L,
)

@Serializable
internal data class PlaylistDto(
    val id: String = "",
    val name: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val songs: List<SongDto> = emptyList(),
)

@Serializable
internal data class PlaybackDto(
    val autoSkipOnError: Boolean = true,
    val audioFocus: String = "PAUSE",
    val autoPlayOnStart: Boolean = false,
    val speed: Float = 1f,
    val pitchSemitones: Int = 0,
    /** 高质量变速/变调；旧备份没有此字段时默认关（Sonic） */
    val hqStretch: Boolean = false,
    val crossfadeMs: Int = 0,
    val gaplessEnabled: Boolean = true,
    val loudnessEnabled: Boolean = false,
    val loudnessTargetDb: Float = -16f,
    /** 首尾静音裁剪；旧备份没有此字段时默认关 */
    val silenceTrimEnabled: Boolean = false,
    val carLyricMode: String = "OFF",
    val dataSaverEnabled: Boolean = false,
    val dataSaverQuality: String = "STANDARD",
    /**
     * 耳机拔出暂停。刻意可空且排末尾：旧备份没有这一行，
     * explicitNulls=false 让规范编码里整行缺席，旧备份校验和仍对得上
     * （与 PayloadDto 末尾字段同一套路）。
     */
    val pauseOnNoisy: Boolean? = null,
    /** 听力保护输出上限；同上可空排末尾，旧备份校验和不受影响 */
    val hearingCapEnabled: Boolean? = null,
    val hearingCapDb: Float? = null,
    /** 播客模式；同上可空排末尾，旧备份校验和不受影响 */
    val podcastMode: Boolean? = null,
    val podcastSkipSilence: Boolean? = null,
    /** 失败三步顺序/开关；同上可空排末尾，旧备份校验和不受影响 */
    val failureStepOrder: String? = null,
    val failureStepDisabled: String? = null,
    /** duck 目标音量百分比；同上可空排末尾，旧备份缺席回默认 20 */
    val duckPercent: Int? = null,
)

@Serializable
internal data class ThemeDto(
    val blurRadiusDp: Float = ThemeSettings.DEFAULT_BLUR_DP,
    val scrimAlpha: Float = ThemeSettings.DEFAULT_SCRIM_ALPHA,
    val glassAlpha: Float = ThemeSettings.DEFAULT_GLASS_ALPHA,
    val glassBlurRadiusDp: Float = ThemeSettings.DEFAULT_GLASS_BLUR_DP,
    val accentArgb: Int = ThemeSettings.DEFAULT_ACCENT_ARGB,
    val darkText: Boolean = false,
    val textMode: String = "AUTO_BACKGROUND",
    val appFont: String = "SYSTEM",
    val lyricAnimationEnabled: Boolean = true,
    val lyricAnimationIntensity: Float = ThemeSettings.DEFAULT_LYRIC_INTENSITY,
    val lyricDepthBlurEnabled: Boolean = true,
    val lyricDepthBlurMaxDp: Float = ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_MAX_DP,
    val lyricDepthBlurFalloff: Float = ThemeSettings.DEFAULT_LYRIC_DEPTH_BLUR_FALLOFF,
    val lyricFontFamily: String = LyricFontFamily.DEFAULT.name,
    val lyricFontSizeSp: Float = ThemeSettings.DEFAULT_LYRIC_FONT_SIZE_SP,
    val lyricLineSpacing: Float = ThemeSettings.DEFAULT_LYRIC_LINE_SPACING,
    val coverStyle: String = CoverStyle.LARGE.name,
    val spectrumStyle: String = SpectrumStyle.BARS.name,
    val backgroundFocusX: Float = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
    val backgroundFocusY: Float = ThemeSettings.DEFAULT_BACKGROUND_FOCUS,
    val backgroundZoom: Float = ThemeSettings.DEFAULT_BACKGROUND_ZOOM,
    val backgroundDriftEnabled: Boolean = false,
    /**
     * 迷你播放器歌词行开关。刻意可空：旧备份没有此字段时为 null，
     * explicitNulls=false 让它在规范编码里整行缺席，旧备份的校验和
     * （按无此字段的 payload 算的）仍对得上；新备份写 true/false。
     * 非空默认值会让旧备份解码后重编码多一行、校验和必挂。
     */
    val miniPlayerLyricEnabled: Boolean? = null,
    /** 动态取色模式/手动色，同上：可空排末尾，旧备份校验和不受影响 */
    val accentMode: String? = null,
    val manualAccentArgb: Int? = null,
    /** 节拍同步开关，同上：可空排末尾，旧备份校验和不受影响 */
    val beatPulseEnabled: Boolean? = null,
    /** 歌词译文/罗马音/拼音/合唱双色四开关，同上：可空排末尾 */
    val lyricTranslationEnabled: Boolean? = null,
    val lyricRomaEnabled: Boolean? = null,
    val lyricPinyinEnabled: Boolean? = null,
    val lyricDuetEnabled: Boolean? = null,
    /** 播放页透出视频壁纸开关，同上：可空排末尾，旧备份校验和不受影响 */
    val playerVideoWallpaperEnabled: Boolean? = null,
    /**
     * 歌词显示设置组（schema v11）。刻意全可空且排末尾：旧备份没有
     * 这些行，explicitNulls=false 让规范编码整行缺席，旧备份校验和
     * 仍对得上；新备份也只在非默认值时写出（见 encode 的 takeIf）。
     * 枚举存名字、行序存名字列表，解码不认识的回退/丢弃后 normalized。
     */
    val lyricOriginalEnabled: Boolean? = null,
    val lyricLineOrder: List<String>? = null,
    val lyricDoubleTapToggleEnabled: Boolean? = null,
    val lyricFuriganaMode: String? = null,
    val lyricBackingMarkerEnabled: Boolean? = null,
    val lyricCenterBasis: String? = null,
    val lyricCenterReference: String? = null,
    val lyricCenterOffsetPercent: Float? = null,
    val lyricAnchorBasis: String? = null,
    val lyricWordFeatherEnabled: Boolean? = null,
    val lyricWordFeatherWidthPercent: Float? = null,
    val lyricWordWaveEnabled: Boolean? = null,
    val lyricStaggerScrollEnabled: Boolean? = null,
    val lyricScrollDurationMs: Int? = null,
    val lyricStaggerDelayMs: Int? = null,
    val lyricBlurDistanceLines: Int? = null,
    val lyricBrowseClearEnabled: Boolean? = null,
    /** 逐字已唱/未唱颜色（schema v12），同上可空排末尾 */
    val lyricSungColorArgb: Int? = null,
    val lyricUnsungColorArgb: Int? = null,
)

@Serializable
internal data class EqPresetDto(
    val name: String = "",
    val gainsDb: List<Float> = emptyList(),
)

@Serializable
internal data class AudioEffectsDto(
    val eqEnabled: Boolean = false,
    val eqPresetName: String? = null,
    val eqCustomName: String? = null,
    val eqGainsDb: List<Float> = emptyList(),
    val reverbPreset: Int = 0,
    val reverbWet: Float = 0.35f,
    val reverbDry: Float = 1f,
    val reverbWetGain: Float = 0.84f,
    val surroundMode: Int = 0,
    val surroundAmount: Float = 0.35f,
    val surroundSpeedHz: Float = 0.12f,
    val vinylEnabled: Boolean = false,
    val vinylAmount: Float = 0.35f,
    val vinylTube: Boolean = true,
    val vinylNoise: Boolean = true,
    val vinylWow: Boolean = true,
    val vocalMode: Int = 0,
    val vocalStrength: Float = 0.8f,
    /** 四段压缩；旧备份没有这些字段时默认关 + 平坦 */
    val multibandEnabled: Boolean = false,
    val multibandPreset: Int = 0,
    val multibandGainDb: List<Float> = emptyList(),
    val multibandThresholdDb: List<Float> = emptyList(),
    val multibandRatio: List<Float> = emptyList(),
    val multibandExciter: Float = 0f,
    val headphoneEqEnabled: Boolean = false,
    val headphoneProfile: Int = 0,
    val headphoneStrength: Float = 1f,
    val crossfeedStrength: Float = 0f,
    val declipEnabled: Boolean = false,
    val declipStrength: Float = 0.7f,
    val denoiseEnabled: Boolean = false,
    val denoiseStrength: Float = 0.5f,
    val hiresTarget: Int = 0,
    val hrtfWanted: Boolean = false,
    val masterGain: Float? = null,
    /** 左右平衡/单耳混音；可空排末尾，旧备份缺席时默认居中+关 */
    val channelBalance: Float? = null,
    val monoMode: Int? = null,
    /** 8D 旋转；可空排末尾，旧备份缺席时默认关 */
    val orbit8dEnabled: Boolean? = null,
    val orbit8dSpeedHz: Float? = null,
    val orbit8dStrength: Float? = null,
    /** USB DAC 直通/DoP 意图；可空排末尾，旧备份缺席时默认关 */
    val usbBitPerfectEnabled: Boolean? = null,
    val dopEnabled: Boolean? = null,
    /**
     * 高级批：头追踪意图/灵敏度、个人 HRTF（开关/A-B/头耳尺寸）、
     * 动态范围扩展、房间 EQ（开关/档案名/31 段曲线/强度）、卷积 IR
     * 来源（内置/合成 id/导入 id+名；导入文件本体在 Extra 内嵌）。
     * 刻意全可空且排末尾：旧备份没有这些行，explicitNulls=false 让
     * 规范编码整行缺席，旧备份校验和仍对得上；新备份无条件写出，
     * 解码以字段在场判定新旧（见 BackupData.audioEffectsAdvancedPresent）。
     */
    val headTrackingWanted: Boolean? = null,
    val headTrackingSensitivity: Float? = null,
    val personalHrtfEnabled: Boolean? = null,
    val personalHrtfAbPersonal: Boolean? = null,
    val personalHrtfHeadCircumferenceCm: Float? = null,
    val personalHrtfEarHeightMm: Float? = null,
    val personalHrtfEarWidthMm: Float? = null,
    val expanderEnabled: Boolean? = null,
    val expanderMode: Int? = null,
    val expanderThresholdDb: Float? = null,
    val expanderRatio: Float? = null,
    val expanderAttackMs: Float? = null,
    val expanderReleaseMs: Float? = null,
    val roomEqEnabled: Boolean? = null,
    val roomEqProfileName: String? = null,
    val roomEqGainsDb: List<Float>? = null,
    val roomEqStrength: Float? = null,
    val irSourceKind: Int? = null,
    val irSynthId: String? = null,
    val irImportedId: String? = null,
    val irImportedName: String? = null,
)

/**
 * app 层杂项设置 DTO：字段与 [ExtraAppSettings] 一一对应、全可空。
 * 解码时清洗（限长/钳范围/过滤未知枚举名），备份文件不可信。
 */
@Serializable
internal data class ExtraDto(
    val language: String? = null,
    val bottomBarStyle: String? = null,
    val bottomBarLabels: Boolean? = null,
    val miniPlayerEnabled: Boolean? = null,
    val settingsBackToList: Boolean? = null,
    val retapTabToRoot: Boolean? = null,
    val lyriconEnabled: Boolean? = null,
    val islandLyricEnabled: Boolean? = null,
    val hapticsEnabled: Boolean? = null,
    val cacheLimitMb: Int? = null,
    val resolveOrder: List<String>? = null,
    val resolveDisabled: List<String>? = null,
    val localMinDurationSec: Int? = null,
    val localLosslessOnly: Boolean? = null,
    val desktopLyricEnabled: Boolean? = null,
    val desktopLyricFontSizeSp: Float? = null,
    val desktopLyricHighlightArgb: Int? = null,
    val desktopLyricTextArgb: Int? = null,
    val desktopLyricBackgroundAlpha: Float? = null,
    val desktopLyricLocked: Boolean? = null,
    val downloadedFonts: List<String>? = null,
    val listeningDiaryText: String? = null,
    val deviceSceneText: String? = null,
    val gestureSettingsText: String? = null,
    /** 时间戳音乐笔记文本（编解码见 domain SongNoteCodec）；可空排末尾，旧备份校验和不受影响 */
    val songNotesText: String? = null,
    val timeCapsuleText: String? = null,
    val smartRadioEnabled: Boolean? = null,
    val favoriteSortMode: String? = null,
    val noiseMixText: String? = null,
    /**
     * D 线补齐：桌面歌词版式/对齐/第二行、番茄专注设置+记录、
     * 流量聚合、敲击切歌、空间声场。刻意全可空且排末尾：
     * 旧备份没有这些行，explicitNulls=false 让规范编码整行缺席，
     * 旧备份校验和仍对得上（与 PayloadDto 末尾字段同一套路）。
     * 后续新设置继续往这里末尾追加可空字段即可向后兼容。
     */
    val desktopLyricStyle: String? = null,
    val desktopLyricAlign: String? = null,
    val desktopLyricSecondLine: String? = null,
    val focusMinutes: Int? = null,
    val focusSoundMode: String? = null,
    val focusRecordsText: String? = null,
    val dataUsageText: String? = null,
    val tapSkipEnabled: Boolean? = null,
    val tapSkipSensitivity: String? = null,
    val spatialEnabled: Boolean? = null,
    val spatialX: Float? = null,
    val spatialY: Float? = null,
    /**
     * 高级批补齐：房间档案列表、导入 IR 内嵌（base64+上限）、
     * 智能缓存、音乐闹钟、逐歌歌词校准、录音格式。刻意全可空
     * 且排末尾，旧备份校验和不受影响（同上套路）。
     */
    val roomProfilesText: String? = null,
    val importedIrText: String? = null,
    val importedIrSkippedCount: Int? = null,
    val smartCacheEnabled: Boolean? = null,
    val smartCacheLimitMb: Int? = null,
    val smartCacheNetworkPolicy: String? = null,
    val smartCacheQuality: String? = null,
    val musicAlarmEnabled: Boolean? = null,
    val musicAlarmHour: Int? = null,
    val musicAlarmMinute: Int? = null,
    val musicAlarmRepeatMask: Int? = null,
    val musicAlarmFadeSeconds: Int? = null,
    val musicAlarmSourceKind: String? = null,
    val musicAlarmPlaylistId: String? = null,
    val musicAlarmPlaylistName: String? = null,
    val musicAlarmSnoozeMinutes: Int? = null,
    val musicAlarmSnoozeMaxCount: Int? = null,
    val musicAlarmSongText: String? = null,
    val lyricCalibrationText: String? = null,
    val recorderFormat: String? = null,
    /** 智能缓存存应用专属空间；同上可空排末尾，旧备份缺席不覆盖本机 */
    val smartCacheStoreInFilesDir: Boolean? = null,
) {
    fun toDomain(): ExtraAppSettings = ExtraAppSettings(
        language = language?.take(16),
        bottomBarStyle = bottomBarStyle?.take(16),
        bottomBarLabels = bottomBarLabels,
        miniPlayerEnabled = miniPlayerEnabled,
        settingsBackToList = settingsBackToList,
        retapTabToRoot = retapTabToRoot,
        lyriconEnabled = lyriconEnabled,
        islandLyricEnabled = islandLyricEnabled,
        hapticsEnabled = hapticsEnabled,
        cacheLimitMb = cacheLimitMb?.coerceIn(0, 102_400),
        resolveOrder = resolveOrder?.map { it.take(16) }?.take(8),
        resolveDisabled = resolveDisabled?.map { it.take(16) }?.take(8),
        localMinDurationSec = localMinDurationSec?.coerceIn(0, 3600),
        localLosslessOnly = localLosslessOnly,
        desktopLyricEnabled = desktopLyricEnabled,
        desktopLyricFontSizeSp = desktopLyricFontSizeSp
            ?.takeIf { it.isFinite() }?.coerceIn(10f, 40f),
        desktopLyricHighlightArgb = desktopLyricHighlightArgb,
        desktopLyricTextArgb = desktopLyricTextArgb,
        desktopLyricBackgroundAlpha = desktopLyricBackgroundAlpha
            ?.takeIf { it.isFinite() }?.coerceIn(0f, 0.9f),
        desktopLyricLocked = desktopLyricLocked,
        // 日记/场景文本限长防脏备份撑爆；内容合法性由各自 Codec 解码时清洗
        listeningDiaryText = listeningDiaryText?.take(512_000),
        deviceSceneText = deviceSceneText?.take(64_000),
        gestureSettingsText = gestureSettingsText?.take(4_000),
        songNotesText = songNotesText?.take(1_024_000),
        // 胶囊上限 50 只 × 500 首，文本限长防脏备份撑爆；内容由 Codec 清洗
        timeCapsuleText = timeCapsuleText?.take(2_000_000),
        smartRadioEnabled = smartRadioEnabled,
        favoriteSortMode = favoriteSortMode?.take(32),
        noiseMixText = noiseMixText?.take(256),
        downloadedFonts = downloadedFonts
            ?.filter { name ->
                com.yieyu.core.domain.model.AppFont.entries
                    .any { it.name == name && it.downloadable }
            }
            ?.distinct(),
        // 桌面歌词三枚举在 app 层，域层只透传限长名，app 校验不认识回退默认
        desktopLyricStyle = desktopLyricStyle?.take(16),
        desktopLyricAlign = desktopLyricAlign?.take(16),
        desktopLyricSecondLine = desktopLyricSecondLine?.take(16),
        // 专注时长只认真实档位，模式/灵敏度只认真实枚举名，脏值整项丢弃
        focusMinutes = focusMinutes?.takeIf {
            it in com.yieyu.core.domain.model.FocusLogic.DURATIONS_MINUTES
        },
        focusSoundMode = focusSoundMode?.takeIf { name ->
            com.yieyu.core.domain.model.FocusSoundMode.entries
                .any { it.name == name }
        },
        // 记录/聚合文本限长防脏备份撑爆；内容合法性由各自 Codec 清洗
        focusRecordsText = focusRecordsText?.take(128_000),
        dataUsageText = dataUsageText?.take(1_024_000),
        tapSkipEnabled = tapSkipEnabled,
        tapSkipSensitivity = tapSkipSensitivity?.takeIf { name ->
            com.yieyu.core.domain.model.TapSensitivity.entries
                .any { it.name == name }
        },
        spatialEnabled = spatialEnabled,
        spatialX = spatialX?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f),
        spatialY = spatialY?.takeIf { it.isFinite() }?.coerceIn(-1f, 1f),
        roomProfilesText = sanitizeRoomProfiles(roomProfilesText),
        importedIrText = sanitizeImportedIr(importedIrText),
        importedIrSkippedCount = importedIrSkippedCount
            ?.coerceIn(0, ExtraAppSettings.MAX_IMPORTED_IR_FILES),
        // 智能缓存：策略/音质只认真实枚举，脏值整项丢弃（保留本机）；
        // 上限档位吸附在 app 层 SmartCacheSettings.sanitize 再做一次
        smartCacheEnabled = smartCacheEnabled,
        smartCacheLimitMb = smartCacheLimitMb?.coerceIn(0, 102_400),
        smartCacheNetworkPolicy = smartCacheNetworkPolicy?.takeIf { name ->
            com.yieyu.core.domain.model.SmartCacheNetworkPolicy.entries
                .any { it.name == name }
        },
        smartCacheQuality = smartCacheQuality?.takeIf { name ->
            AudioQuality.entries.any { it.name == name }
        },
        // 音乐闹钟：时刻/重复/渐强钳到与 MusicAlarmSettings.normalized 同范围，
        // 来源只认真实枚举；触发时刻与贪睡进行态不在备份里
        musicAlarmEnabled = musicAlarmEnabled,
        musicAlarmHour = musicAlarmHour?.coerceIn(0, 23),
        musicAlarmMinute = musicAlarmMinute?.coerceIn(0, 59),
        musicAlarmRepeatMask = musicAlarmRepeatMask?.and(0b1111111),
        musicAlarmFadeSeconds = musicAlarmFadeSeconds?.coerceIn(
            0,
            com.yieyu.core.domain.util.MusicAlarmMath.MAX_FADE_SECONDS,
        ),
        musicAlarmSourceKind = musicAlarmSourceKind?.takeIf { name ->
            com.yieyu.core.domain.util.MusicAlarmMath.AlarmSourceKind.entries
                .any { it.name == name }
        },
        musicAlarmPlaylistId = musicAlarmPlaylistId?.take(128),
        musicAlarmPlaylistName = musicAlarmPlaylistName?.take(128),
        musicAlarmSnoozeMinutes = musicAlarmSnoozeMinutes?.let {
            com.yieyu.core.domain.util.MusicAlarmMath.clampSnoozeMinutes(it)
        },
        musicAlarmSnoozeMaxCount = musicAlarmSnoozeMaxCount?.let {
            com.yieyu.core.domain.util.MusicAlarmMath.clampSnoozeMaxCount(it)
        },
        musicAlarmSongText = musicAlarmSongText?.take(4_000),
        lyricCalibrationText = sanitizeLyricCalibration(lyricCalibrationText),
        recorderFormat = recorderFormat?.takeIf { name ->
            com.yieyu.core.domain.util.RecordingFormat.entries
                .any { it.name == name }
        },
        smartCacheStoreInFilesDir = smartCacheStoreInFilesDir,
    )

    /**
     * 房间档案清洗：逐行验 名字/31 段有限增益/创建时间，增益钳到
     * 校正限幅（-12..+6，与 AudioEffectOptions.normalized 一致），
     * 同名保留首条、总数封顶；全脏返回 null（导入不覆盖本机）。
     */
    private fun sanitizeRoomProfiles(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val seen = HashSet<String>()
        val lines = text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 3) return@mapNotNull null
            val name = parts[0].trim().take(32)
            if (name.isEmpty() || !seen.add(name)) return@mapNotNull null
            val gains = parts[1].split(',').map { it.toFloatOrNull() }
            if (gains.size != AudioEffectOptions.EQ_BAND_COUNT ||
                gains.any { it == null || !it.isFinite() }
            ) {
                return@mapNotNull null
            }
            val createdAt = parts[2].toLongOrNull()?.coerceAtLeast(0L)
                ?: return@mapNotNull null
            val safeGains = gains.joinToString(",") {
                it!!.coerceIn(-12f, 6f).toString()
            }
            "$name\t$safeGains\t$createdAt"
        }.take(ExtraAppSettings.MAX_ROOM_PROFILES).toList()
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /**
     * 导入 IR 内嵌清洗：逐行验 id 字符集（防路径穿越，与
     * IrLibraryStore.isSafeId 同口径）/显示名/base64 字符集与
     * 单文件+总量上限；超限行整行丢弃（不截断文件冒充完整 IR），
     * WAV 本体合法性在写回时由 IrLibrary.parseAndNormalize 再验。
     */
    private fun sanitizeImportedIr(text: String?): String? {
        if (text.isNullOrBlank()) return null
        var totalBytes = 0L
        val seen = HashSet<String>()
        val lines = text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 3) return@mapNotNull null
            val id = parts[0]
            if (id.length !in 4..64 ||
                !id.all { it.isLetterOrDigit() || it == '_' } ||
                !seen.add(id)
            ) {
                return@mapNotNull null
            }
            val base64 = parts[2]
            // base64 解码后约 3/4 长；先按编码长估上限再验字符集
            val approxBytes = base64.length.toLong() * 3 / 4
            if (approxBytes <= 0 ||
                approxBytes > ExtraAppSettings.MAX_IMPORTED_IR_BYTES_EACH ||
                totalBytes + approxBytes >
                ExtraAppSettings.MAX_IMPORTED_IR_BYTES_TOTAL ||
                !base64.all {
                    it.isLetterOrDigit() || it == '+' || it == '/' || it == '='
                }
            ) {
                return@mapNotNull null
            }
            totalBytes += approxBytes
            val name = parts[1].trim().ifBlank { "导入的 IR" }.take(64)
            "$id\t$name\t$base64"
        }.take(ExtraAppSettings.MAX_IMPORTED_IR_FILES).toList()
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** 逐歌歌词校准清洗：键/编码限长封顶，内容由 LyricCalibration 解码验 */
    private fun sanitizeLyricCalibration(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val lines = text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@mapNotNull null
            val key = parts[0].trim().take(128)
            val encoded = parts[1].trim().take(4_096)
            if (key.isEmpty() || encoded.isEmpty()) {
                null
            } else {
                "$key\t$encoded"
            }
        }.take(2_000).toList()
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    companion object {
        fun from(settings: ExtraAppSettings): ExtraDto = ExtraDto(
            language = settings.language,
            bottomBarStyle = settings.bottomBarStyle,
            bottomBarLabels = settings.bottomBarLabels,
            miniPlayerEnabled = settings.miniPlayerEnabled,
            settingsBackToList = settings.settingsBackToList,
            retapTabToRoot = settings.retapTabToRoot,
            lyriconEnabled = settings.lyriconEnabled,
            islandLyricEnabled = settings.islandLyricEnabled,
            hapticsEnabled = settings.hapticsEnabled,
            cacheLimitMb = settings.cacheLimitMb,
            resolveOrder = settings.resolveOrder,
            resolveDisabled = settings.resolveDisabled,
            localMinDurationSec = settings.localMinDurationSec,
            localLosslessOnly = settings.localLosslessOnly,
            desktopLyricEnabled = settings.desktopLyricEnabled,
            desktopLyricFontSizeSp = settings.desktopLyricFontSizeSp,
            desktopLyricHighlightArgb = settings.desktopLyricHighlightArgb,
            desktopLyricTextArgb = settings.desktopLyricTextArgb,
            desktopLyricBackgroundAlpha = settings.desktopLyricBackgroundAlpha,
            desktopLyricLocked = settings.desktopLyricLocked,
            downloadedFonts = settings.downloadedFonts,
            listeningDiaryText = settings.listeningDiaryText,
            deviceSceneText = settings.deviceSceneText,
            gestureSettingsText = settings.gestureSettingsText,
            songNotesText = settings.songNotesText,
            timeCapsuleText = settings.timeCapsuleText,
            smartRadioEnabled = settings.smartRadioEnabled,
            favoriteSortMode = settings.favoriteSortMode,
            noiseMixText = settings.noiseMixText,
            desktopLyricStyle = settings.desktopLyricStyle,
            desktopLyricAlign = settings.desktopLyricAlign,
            desktopLyricSecondLine = settings.desktopLyricSecondLine,
            focusMinutes = settings.focusMinutes,
            focusSoundMode = settings.focusSoundMode,
            focusRecordsText = settings.focusRecordsText,
            dataUsageText = settings.dataUsageText,
            tapSkipEnabled = settings.tapSkipEnabled,
            tapSkipSensitivity = settings.tapSkipSensitivity,
            spatialEnabled = settings.spatialEnabled,
            spatialX = settings.spatialX,
            spatialY = settings.spatialY,
            roomProfilesText = settings.roomProfilesText,
            importedIrText = settings.importedIrText,
            importedIrSkippedCount = settings.importedIrSkippedCount,
            smartCacheEnabled = settings.smartCacheEnabled,
            smartCacheLimitMb = settings.smartCacheLimitMb,
            smartCacheNetworkPolicy = settings.smartCacheNetworkPolicy,
            smartCacheQuality = settings.smartCacheQuality,
            musicAlarmEnabled = settings.musicAlarmEnabled,
            musicAlarmHour = settings.musicAlarmHour,
            musicAlarmMinute = settings.musicAlarmMinute,
            musicAlarmRepeatMask = settings.musicAlarmRepeatMask,
            musicAlarmFadeSeconds = settings.musicAlarmFadeSeconds,
            musicAlarmSourceKind = settings.musicAlarmSourceKind,
            musicAlarmPlaylistId = settings.musicAlarmPlaylistId,
            musicAlarmPlaylistName = settings.musicAlarmPlaylistName,
            musicAlarmSnoozeMinutes = settings.musicAlarmSnoozeMinutes,
            musicAlarmSnoozeMaxCount = settings.musicAlarmSnoozeMaxCount,
            musicAlarmSongText = settings.musicAlarmSongText,
            lyricCalibrationText = settings.lyricCalibrationText,
            recorderFormat = settings.recorderFormat,
            smartCacheStoreInFilesDir = settings.smartCacheStoreInFilesDir,
        )
    }
}
