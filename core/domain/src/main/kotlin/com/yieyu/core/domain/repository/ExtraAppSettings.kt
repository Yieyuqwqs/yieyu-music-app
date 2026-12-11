package com.yieyu.core.domain.repository

/**
 * app 层杂项设置的备份快照（语言/界面/桌面歌词/已下载字体清单等）。
 *
 * 为什么单独一个端口：这些设置住在 app 层（AppPrefs/DesktopLyricStore/
 * FontStore），备份实现住在 core:network，直接引用会循环依赖。
 * 域层只定义原始类型字段，app 层实现读写与校验（枚举名不认识就回退默认）。
 *
 * 全部字段可空：旧备份没有这一节时整体为 null，导入不覆盖本机；
 * 新备份里某字段缺失（更旧的版本没这项）同样只跳过该项。
 * **不含**任何凭据：解析密钥、平台 Cookie、下载目录授权都不在这里。
 */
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
    // ---- 发现与歌单智能：时间胶囊（歌曲快照文本，格式见 TimeCapsuleCodec）
    // 与智能续播电台开关。胶囊到期前不可见是界面纪律，备份里是明文快照，
    // 与收藏/歌单同级，不假装加密 ----
    val timeCapsuleText: String? = null,
    val smartRadioEnabled: Boolean? = null,
    /** 收藏排序方式（枚举名；不认识回退默认） */
    val favoriteSortMode: String? = null,
    /** 白噪音混音设置（编解码文本，格式见 NoiseMixCodec） */
    val noiseMixText: String? = null,
    // ---- A 线手势/变速设置（编解码文本，见 GestureSettingsCodec）----
    val gestureSettingsText: String? = null,
)

/** app 层杂项设置的备份读写端口（实现在 app，见 ExtraAppSettingsStoreImpl） */
interface ExtraAppSettingsStore {
    fun snapshot(): ExtraAppSettings

    /** 覆盖恢复：只应用非空字段，空字段保留本机现值 */
    fun apply(settings: ExtraAppSettings)
}
