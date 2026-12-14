package com.yieyu.core.domain.repository

/** app 层杂项设置的备份快照（语言/界面/桌面歌词/已下载字体清单等）。 */
data class ExtraAppSettings(
    // ---- AppPrefs（界面与习惯）----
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
    /** 解析通道顺序（枚举名列表）；密钥/地址不在备份里，顺序本身无敏感信息 */
    val resolveOrder: List<String>? = null,
    val resolveDisabled: List<String>? = null,
    /** 第三方解析总开关 */
    val thirdPartyResolveEnabled: Boolean? = null,
    val localMinDurationSec: Int? = null,
    val localLosslessOnly: Boolean? = null,
    // ---- 桌面歌词样式（位置是像素、与屏幕相关，不随备份走）----
    val desktopLyricEnabled: Boolean? = null,
    val desktopLyricFontSizeSp: Float? = null,
    val desktopLyricHighlightArgb: Int? = null,
    val desktopLyricTextArgb: Int? = null,
    val desktopLyricBackgroundAlpha: Float? = null,
    val desktopLyricLocked: Boolean? = null,
    // ---- 字体：已下载清单（字体文件本身不进备份，恢复后按清单重新下载）----
    val downloadedFonts: List<String>? = null,
    // ---- 玩法：听歌日记 / 蓝牙场景（编解码文本，格式见 domain 两个 Codec）----
    val listeningDiaryText: String? = null,
    val deviceSceneText: String? = null,
    /** 时间戳音乐笔记（编解码文本，格式见 domain SongNoteCodec） */
    val songNotesText: String? = null,
    // ---- 发现与歌单智能：时间胶囊（歌曲快照文本，格式见 TimeCapsuleCodec）与智能续播电台开
    // 关。胶囊到期前不可见是界面纪律，备份里是明文快照，与收藏/歌单同级，不假装加密 ----
    val timeCapsuleText: String? = null,
    val smartRadioEnabled: Boolean? = null,
    /** 收藏排序方式（枚举名；不认识回退默认） */
    val favoriteSortMode: String? = null,
    /** 白噪音混音设置（编解码文本，格式见 NoiseMixCodec） */
    val noiseMixText: String? = null,
    // ---- A 线手势/变速设置（编解码文本，见 GestureSettingsCodec）----
    val gestureSettingsText: String? = null,
    // ---- D 线补齐（全部可空排末尾：旧备份缺席时导入不覆盖本机）----
    /** 桌面歌词版式/对齐/第二行（枚举名，app 层 DesktopLyric* 枚举，不认识回退默认） */
    val desktopLyricStyle: String? = null,
    val desktopLyricAlign: String? = null,
    val desktopLyricSecondLine: String? = null,
    /** 番茄专注设置：上次时长档位（分钟）+ 陪伴声音模式（FocusSoundMode 枚举名） */
    val focusMinutes: Int? = null,
    val focusSoundMode: String? = null,
    /** 专注结算记录（编解码文本，见 FocusLogic）：统计随备份走——换机后连续天数/累计时长不清零；只有日期与时长，
     * 无敏感信息。进行中的会话不进备份（结束时刻与本机时钟绑定，恢复无意义）。 */
    val focusRecordsText: String? = null,
    /** 流量历史聚合（编解码文本，见 DataUsageCodec）：按天×平台×类别的字节聚合随备份走，报告换机不断档；
     * 不含 URL/歌曲/请求明细。 */
    val dataUsageText: String? = null,
    /** 敲击切歌开关 + 灵敏度（TapSensitivity 枚举名） */
    val tapSkipEnabled: Boolean? = null,
    val tapSkipSensitivity: String? = null,
    /** 空间声场手动定位：开关 + 声源位置 x/y（-1..1） */
    val spatialEnabled: Boolean? = null,
    val spatialX: Float? = null,
    val spatialY: Float? = null,
    // ---- 高级批补齐（全部可空排末尾：旧备份缺席时导入不覆盖本机）----；房间声学档案列表（编解码文本：
    // 每行 名字\t31段校正增益CSV\t创建时间，与 room_profiles 本机存储同形）。
    val roomProfilesText: String? = null,
    /** 用户导入的卷积 IR 文件（每行 id\t显示名\tWAV 的 base64）。 */
    val importedIrText: String? = null,
    /** 导出时因超上限未随备份的导入 IR 个数（导入预览明示；0/旧备份为 null） */
    val importedIrSkippedCount: Int? = null,
    /** 智能离线缓存设置（开关/上限/网络策略/音质；缓存文件本身不进备份） */
    val smartCacheEnabled: Boolean? = null,
    val smartCacheLimitMb: Int? = null,
    val smartCacheNetworkPolicy: String? = null,
    val smartCacheQuality: String? = null,
    /** 音乐闹钟设置（开关/时刻/重复/渐强/选歌/贪睡档位）。下一次触发时刻与贪睡进行态是本机时钟绑定运行时，不进备份，
     * 恢复后按设置重新排程。指定单曲快照走 [musicAlarmSongText]。 */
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
    /** 闹钟指定单曲快照（制表符分隔字段，编解码在 app 层备份映射） */
    val musicAlarmSongText: String? = null,
    /** 逐歌歌词校准（每行 歌曲键\t校准编码，见 LyricCalibration） */
    val lyricCalibrationText: String? = null,
    /** Hi-Res 录音格式偏好（RecordingFormat 枚举名；录音文件不进备份） */
    val recorderFormat: String? = null,
) {
    companion object {
        /** 房间档案上限（与 RoomIrViewModel.MAX_PROFILES 一致） */
        const val MAX_ROOM_PROFILES = 12

        /** 导入 IR 个数上限（与 IrLibraryStore.MAX_IMPORTED 一致） */
        const val MAX_IMPORTED_IR_FILES = 32

        /** 单个导入 IR 内嵌上限（归一化后 ≤4 秒，192k 立体声约 3MB） */
        const val MAX_IMPORTED_IR_BYTES_EACH = 4 * 1024 * 1024

        /** 导入 IR 内嵌总量上限（base64 后约 10.7MB，备份上限 20MB 内留余量） */
        const val MAX_IMPORTED_IR_BYTES_TOTAL = 8 * 1024 * 1024
    }
}

/** app 层杂项设置的备份读写端口（实现在 app，见 ExtraAppSettingsStoreImpl） */
interface ExtraAppSettingsStore {
    fun snapshot(): ExtraAppSettings

    /** 覆盖恢复：只应用非空字段，空字段保留本机现值 */
    fun apply(settings: ExtraAppSettings)
}
