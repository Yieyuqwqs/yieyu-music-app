package com.yieyu.music

/**
* 设置条目级全文搜索：声明式条目注册表 + 纯搜索逻辑（无 Android 依赖，
* Kotlin 单测直接覆盖）。
*
* 每条 = 一个真实设置条目：[id] 是稳定锚点，源码里对应落点
* （SettingsAnchor / anchorId 参数）由 Python 守卫与注册表对账，
* 注册了没落点、落了锚点没注册都红。先覆盖播放/歌词/主题/缓存/
* 解析高频页，其余页后续按同一形态补，条目数地板只涨。
*
* [secret] 条目只索引名称与说明，绝不索引值——注册表里根本没有
* 值字段，搜索也读不到任何密钥。条件隐藏/置灰条目用
* [requiresSwitch] 标注需先开的开关，搜索结果里明示。
* [route] 是页内二级落点（如解析器详情通道名），跳转时先开详情
* 再滚到锚点。
*/
data class SettingsSearchEntry(
val id: String,
val page: SettingsPage,
val group: String,
val section: String,
val title: String,
val titleEn: String,
val hint: String,
val options: List<String> = emptyList(),
val keywords: String = "",
val requiresSwitch: String? = null,
val secret: Boolean = false,
val route: String? = null,
) {
/** 结果行面包屑：分组 › 页面 › 小节 */
val breadcrumb: String get() = "$group › ${page.title} › $section"
}

object SettingsSearchIndex {
val entries: List<SettingsSearchEntry> = listOf(
// ---------------------------------------------------------- 播放
SettingsSearchEntry(
id = "playback.quality", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "音质与顺序",
title = "播放音质", titleEn = "Playback quality",
hint = "与下载音质独立；切换后当前曲按新档位重新取链",
options = listOf("128k", "320k", "FLAC", "FLAC 24bit", "Master"),
keywords = "音质 无损 hires 高解析 码率 quality",
),
SettingsSearchEntry(
id = "playback.order", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "音质与顺序",
title = "播放顺序", titleEn = "Play order",
hint = "列表循环、单曲循环或随机播放",
options = listOf("列表循环", "单曲循环", "随机播放"),
keywords = "循环 随机 shuffle repeat",
),
SettingsSearchEntry(
id = "playback.autoSkip", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "播放行为",
title = "播放失败自动跳过", titleEn = "Skip on failure",
hint = "彻底取不到链的歌自动跳下一首（单曲循环/队列只有一首时不跳）",
keywords = "跳歌 失败 自动下一首",
),
SettingsSearchEntry(
id = "playback.autoPlayOnStart", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "播放行为",
title = "启动后自动播放", titleEn = "Auto-play on start",
hint = "冷启动接着播上次那首（默认只恢复队列，不自动出声）",
keywords = "开机 冷启动 恢复队列",
),
SettingsSearchEntry(
id = "playback.gapless", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "播放行为",
title = "无缝播放", titleEn = "Gapless playback",
hint = "提前解析下一首直链并预缓冲，切歌不停顿",
keywords = "无缝 预缓冲 gapless 切歌",
),
SettingsSearchEntry(
id = "playback.audioFocus", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "声音打断",
title = "其他应用出声时", titleEn = "When other apps play audio",
hint = "来电/导航等打断时暂停、压低音量或共同播放",
options = listOf("暂停播放", "压低音量", "共同播放"),
keywords = "音频焦点 打断 来电 导航 duck 焦点",
),
SettingsSearchEntry(
id = "playback.duckPercent", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "声音打断",
title = "压低到（音量百分比）", titleEn = "Duck volume",
hint = "导航提示等打断时压低到的音量（5%–80%），拖动立刻生效",
keywords = "压低 音量 duck 百分比",
requiresSwitch = "先把「其他应用出声时」选到「压低音量」",
),
SettingsSearchEntry(
id = "playback.pauseOnNoisy", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "声音打断",
title = "耳机拔出时暂停", titleEn = "Pause when headphones unplugged",
hint = "有线耳机拔出/蓝牙断开自动暂停，避免声音窜到外放",
keywords = "耳机 拔出 蓝牙 断开 外放",
),
SettingsSearchEntry(
id = "playback.loudness", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "音效（EQ / 混响 / 环绕）",
title = "响度均衡（EBU R128）", titleEn = "Loudness normalization",
hint = "按 Integrated LUFS 慢速拉平音量，真峰值天花板防爆",
keywords = "响度 均衡 LUFS 音量拉平 爆音",
),
SettingsSearchEntry(
id = "playback.loudnessTarget", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "音效（EQ / 混响 / 环绕）",
title = "目标响度（LUFS）", titleEn = "Target loudness",
hint = "响度均衡拉平到的目标值",
options = listOf("-20", "-18", "-16", "-14", "-12"),
keywords = "响度 LUFS 目标 分贝",
requiresSwitch = "先打开「响度均衡」开关",
),
SettingsSearchEntry(
id = "playback.silenceTrim", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "音效（EQ / 混响 / 环绕）",
title = "首尾静音裁剪", titleEn = "Trim silence",
hint = "测到首部静音跳到内容起点，尾部静音提前切歌",
keywords = "静音 裁剪 首尾 空白",
),
SettingsSearchEntry(
id = "playback.dataSaver", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "省流量",
title = "省流量模式", titleEn = "Data saver",
hint = "计费网络上自动把播放音质封顶，回 WiFi 自动恢复",
keywords = "省流量 移动数据 计费 封顶",
),
SettingsSearchEntry(
id = "playback.dataSaverQuality", page = SettingsPage.PLAYBACK,
group = "播放与歌词", section = "省流量",
title = "计费网络音质上限", titleEn = "Metered quality cap",
hint = "省流量模式在计费网络上的音质封顶档位",
options = listOf("128k", "320k", "FLAC", "FLAC 24bit", "Master"),
keywords = "省流量 音质上限 计费 封顶",
requiresSwitch = "先打开「省流量模式」开关",
),
// ---------------------------------------------------------- 歌词
SettingsSearchEntry(
id = "lyric.doubleTap", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "内容与交互",
title = "双击歌词播放或暂停", titleEn = "Double-tap lyrics to play/pause",
hint = "在歌词上双击切换播放/暂停；关掉后双击不触发",
keywords = "歌词 双击 播放 暂停",
),
SettingsSearchEntry(
id = "lyric.furigana", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "内容与交互",
title = "假名显示", titleEn = "Furigana position",
hint = "日文歌词自带假名注音时，注音放在原词上方或下方",
keywords = "歌词 假名 日文 注音 furigana",
),
SettingsSearchEntry(
id = "lyric.backingMarker", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "内容与交互",
title = "显示助唱标记", titleEn = "Backing vocal markers",
hint = "歌词自带助唱/和声标记时把标记显示出来",
keywords = "歌词 助唱 和声 标记",
),
SettingsSearchEntry(
id = "lyric.fontSize", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "字号与排版",
title = "歌词字号", titleEn = "Lyric font size",
hint = "作用于沉浸歌词与播放页歌词窗",
keywords = "歌词 字号 大小 字体",
),
SettingsSearchEntry(
id = "lyric.lineSpacing", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "字号与排版",
title = "歌词行距", titleEn = "Lyric line spacing",
hint = "歌词行与行之间的距离倍数",
keywords = "歌词 行距 间距 排版",
),
SettingsSearchEntry(
id = "lyric.pinyin", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "字号与排版",
title = "汉字拼音注音", titleEn = "Pinyin annotation",
hint = "本地拼音表逐字注音，不联网；多音字取常用读音",
keywords = "歌词 拼音 注音 汉字",
),
SettingsSearchEntry(
id = "lyric.duet", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "字号与排版",
title = "合唱双色", titleEn = "Duet two-color",
hint = "双人对唱按声部分色并左右对齐",
keywords = "歌词 合唱 对唱 双人 分色",
),
SettingsSearchEntry(
id = "lyric.wordColor", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "逐字颜色",
title = "逐字颜色（已唱/未唱）", titleEn = "Word-by-word colors",
hint = "自己选已唱与未唱的颜色，逐字高亮不用框",
keywords = "歌词 逐字 颜色 已唱 未唱 高亮 调色",
),
SettingsSearchEntry(
id = "lyric.centerReference", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "当前行位置",
title = "居中参照", titleEn = "Center reference",
hint = "当前行落在哪里：应用窗口中心（屏幕正中心）或歌词区域中心",
keywords = "歌词 居中 当前行 位置 中心 沉底",
),
SettingsSearchEntry(
id = "lyric.anchorBasis", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "当前行位置",
title = "锚点对齐", titleEn = "Anchor alignment",
hint = "当前行哪一处正对锚点：原文行中心或整块中心",
options = listOf("原文中心", "整块中心"),
keywords = "歌词 锚点 对齐 原文中心 整块中心 居中",
),
SettingsSearchEntry(
id = "lyric.centerOffset", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "当前行位置",
title = "当前行偏移", titleEn = "Center offset",
hint = "在参照中心基础上再上下挪，0% 就是正居中",
keywords = "歌词 偏移 居中 上下 位置",
),
SettingsSearchEntry(
id = "lyric.motion", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词动效",
title = "歌词动效", titleEn = "Lyric motion",
hint = "逐字进度、滚动与模糊等动态效果的总开关",
keywords = "歌词 动效 动画 总开关",
),
SettingsSearchEntry(
id = "lyric.feather", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词动效",
title = "逐字进度羽化", titleEn = "Word feathering",
hint = "逐字唱到的边界不硬切，边缘按羽化宽度柔和过渡",
keywords = "歌词 羽化 逐字 边界 柔和",
requiresSwitch = "先打开「歌词动效」总开关",
),
SettingsSearchEntry(
id = "lyric.wave", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词动效",
title = "逐字波浪上浮", titleEn = "Word wave",
hint = "唱到的字依次轻轻上浮，像波浪推过整行",
keywords = "歌词 波浪 上浮 逐字",
requiresSwitch = "先打开「歌词动效」总开关",
),
SettingsSearchEntry(
id = "lyric.depthBlur", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词动效",
title = "距离渐进模糊", titleEn = "Depth blur",
hint = "当前行清晰，离当前行越远越糊（景深对焦感）",
keywords = "歌词 模糊 景深 渐进 焦点",
requiresSwitch = "先打开「歌词动效」总开关",
),
SettingsSearchEntry(
id = "lyric.lineOrder", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词顺序与启用",
title = "歌词顺序与启用", titleEn = "Line order & visibility",
hint = "原词/翻译/罗马音的上下顺序与各自显不显，拖动排序",
options = listOf("原词", "翻译", "罗马音"),
keywords = "歌词 顺序 翻译 罗马音 启用 排序",
),
SettingsSearchEntry(
id = "lyric.timeOffset", page = SettingsPage.LYRIC_APP,
group = "播放与歌词", section = "歌词时间偏移",
title = "歌词时间偏移", titleEn = "Lyric time offset",
hint = "歌词整体提前或延后，对齐唱词时机",
keywords = "歌词 偏移 时间 校准 快慢 对齐",
),
// ---------------------------------------------------------- 主题
SettingsSearchEntry(
id = "theme.backgroundImage", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "背景图", titleEn = "Background image",
hint = "相册/文件选图或视频壁纸，点按拖动定焦点、双指缩放",
options = listOf("相册选图", "文件选图", "视频壁纸"),
keywords = "主题 背景图 壁纸 相册 焦点 缩放",
),
SettingsSearchEntry(
id = "theme.backgroundBlur", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "背景模糊", titleEn = "Background blur",
hint = "背景图的模糊强度",
keywords = "主题 背景 模糊",
),
SettingsSearchEntry(
id = "theme.scrim", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "背景暗化（遮罩）", titleEn = "Background scrim",
hint = "压暗或压亮背景，让文字看得清",
keywords = "主题 遮罩 暗化 压亮 对比",
),
SettingsSearchEntry(
id = "theme.glassOpacity", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "玻璃卡不透明度", titleEn = "Glass opacity",
hint = "毛玻璃卡片的通透程度",
keywords = "主题 玻璃 不透明度 毛玻璃 通透",
),
SettingsSearchEntry(
id = "theme.accent", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "强调色（动态取色）", titleEn = "Accent color",
hint = "手动选色，或随背景图/当前封面动态取色",
options = listOf("手动", "随背景图", "随当前封面"),
keywords = "主题 强调色 动态取色 颜色 主色",
),
SettingsSearchEntry(
id = "theme.textTone", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "文字深浅", titleEn = "Text tone",
hint = "浅色文字还是深色文字，配背景深浅选",
keywords = "主题 文字 深浅 深色 浅色",
),
SettingsSearchEntry(
id = "theme.drift", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "背景动态漂移", titleEn = "Background drift",
hint = "背景图缓慢漂移的动态效果",
keywords = "主题 背景 漂移 动态",
),
SettingsSearchEntry(
id = "theme.videoWallpaper", page = SettingsPage.THEME,
group = "通用与个性化", section = "背景图与自定义颜色",
title = "播放页透出视频壁纸", titleEn = "Video wallpaper on player",
hint = "播放页也透出动态视频壁纸",
keywords = "主题 视频壁纸 播放页 透出",
),
// ---------------------------------------------------------- 缓存
SettingsSearchEntry(
id = "cache.usage", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "缓存占用",
title = "缓存占用", titleEn = "Cache usage",
hint = "播放链接/智能离线/封面/下载文件各占多少",
keywords = "缓存 占用 空间 大小 统计",
),
SettingsSearchEntry(
id = "cache.urlCache", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "缓存占用",
title = "播放链接缓存", titleEn = "Play URL cache",
hint = "内存中的直链条数，超时自动重新解析，可手动清空",
keywords = "缓存 链接 直链 清空 解析",
),
SettingsSearchEntry(
id = "cache.smart", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "缓存占用",
title = "智能离线缓存", titleEn = "Smart offline cache",
hint = "存应用专属空间，不计入可清理合计，在下载页单独管理",
keywords = "缓存 智能 离线 专属空间",
),
SettingsSearchEntry(
id = "cache.clear", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "缓存清理",
title = "清理缓存", titleEn = "Clear cache",
hint = "链接缓存+封面/图片缓存+其他缓存+搜索历史，不删下载文件",
keywords = "缓存 清理 清除 搜索历史 释放空间",
),
SettingsSearchEntry(
id = "cache.limit", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "缓存上限",
title = "缓存上限", titleEn = "Cache limit",
hint = "只管可清理缓存，改完立即执行淘汰",
options = listOf("不限", "100MB", "300MB", "500MB", "1GB"),
keywords = "缓存 上限 容量 淘汰",
),
SettingsSearchEntry(
id = "cache.webData", page = SettingsPage.CACHE,
group = "音乐库与存储", section = "网页数据",
title = "网页数据（登录 Cookie）", titleEn = "Web data",
hint = "平台登录 Cookie 加密存本机，清缓存不清登录态",
keywords = "缓存 网页 cookie 登录态 清除",
),
// ---------------------------------------------------------- 解析
SettingsSearchEntry(
id = "resolver.card.direct", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析器",
title = "个人账号解析（平台直连）", titleEn = "Direct resolver",
hint = "客户端直连平台官方接口取链，匿名优先、登录只作增强",
keywords = "解析 直连 账号 匿名 官方接口",
),
SettingsSearchEntry(
id = "resolver.card.gateway", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析器",
title = "IKUN / 本地网关解析", titleEn = "Gateway resolver",
hint = "BASE_URL 解析服务（IKUN 系或自建 LX-Source 本地网关）",
keywords = "解析 网关 IKUN 本地网关 LX-Source",
),
SettingsSearchEntry(
id = "resolver.card.custom", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析器",
title = "自定义源脚本", titleEn = "Custom source script",
hint = "LX 格式 JS 自定义音源，沙箱运行、只许联网",
keywords = "解析 脚本 自定义源 JS LX 音源",
),
SettingsSearchEntry(
id = "resolver.gateway.baseUrl", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "BASE_URL（解析服务地址）", titleEn = "Gateway base URL",
hint = "解析服务地址，本地网关填 http://127.0.0.1:1101",
keywords = "解析 网关 地址 base url 本地网关",
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.gateway.allowCleartext", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "ALLOW_HTTP（允许明文 http）", titleEn = "Allow cleartext HTTP",
hint = "只管公网 http；本地/局域网网关自动放行不用开",
keywords = "解析 明文 http 网关 放行",
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.gateway.apiKey", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "API_KEY（解析服务密钥）", titleEn = "Gateway API key",
hint = "解析服务密钥，没配可留空；只搜名称，搜不到值",
keywords = "解析 密钥 api key 网关",
secret = true,
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.gateway.gatewayCardKey", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "网关卡密", titleEn = "Gateway card key",
hint = "QQ/酷狗经网关取链被要求卡密时填，加密存本机；只搜名称",
keywords = "解析 卡密 网关 QQ 酷狗 403",
secret = true,
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.gateway.keyHeader", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "KEY_HEADER（仅 LX-Source 网关用）", titleEn = "Key header",
hint = "密钥放请求头时的头名，一般填 X-Request-Key",
keywords = "解析 请求头 LX-Source header 密钥送法",
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.gateway.keyInQuery", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析服务",
title = "KEY_IN_QUERY", titleEn = "Key in query",
hint = "网关要求密钥放网址里时打开，改走?key=",
keywords = "解析 query 网址 LX-Source 密钥送法",
route = "GATEWAY",
),
SettingsSearchEntry(
id = "resolver.priority", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "解析优先级",
title = "解析优先级", titleEn = "Resolver priority",
hint = "拖动排序三条解析通道，开关关掉的通道会被跳过",
keywords = "解析 优先级 排序 通道 拖动",
),
SettingsSearchEntry(
id = "resolver.failure", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "播放失败时怎么办",
title = "播放失败时怎么办", titleEn = "On playback failure",
hint = "取不到链/播不动时按顺序换服务、降质或跳歌",
keywords = "解析 失败 降质 跳歌 换服务",
),
SettingsSearchEntry(
id = "resolver.customSource", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "JS 自定义音源",
title = "JS 自定义音源导入", titleEn = "Import custom source",
hint = "文件/在线链接导入 LX 格式脚本，沙箱运行",
keywords = "解析 脚本 导入 自定义源 JS 文件 链接",
route = "CUSTOM",
),
SettingsSearchEntry(
id = "resolver.remote", page = SettingsPage.RESOLVER,
group = "账号与音源", section = "热更新（远程配置）",
title = "热更新（远程配置）", titleEn = "Remote config",
hint = "只热更配置不热更代码，检查远程配置更新",
keywords = "解析 热更新 远程配置 检查更新",
),
)
}

/** 一条命中：条目 + 总分 + 命中片段（结果行展示） */
data class SettingsSearchHit(
val entry: SettingsSearchEntry,
val score: Int,
val snippet: String,
)

/**
* 搜索纯逻辑：规范化（大小写/全半角）→ 分词（手写扫描，不用
* 正则）→ 多词 AND → 排序（标题 > 选项 > 说明 > 关键词）。
*/
object SettingsSearch {

private data class SearchField(val text: String, val weight: Int)

/** 字段权重：标题最高，依次选项/说明/关键词/面包屑 */
private fun fieldsOf(entry: SettingsSearchEntry): List<SearchField> = listOf(
SearchField(text = entry.title + " " + entry.titleEn, weight = 100),
SearchField(text = entry.options.joinToString(" "), weight = 60),
SearchField(text = entry.hint, weight = 30),
SearchField(text = entry.keywords, weight = 10),
SearchField(text = entry.breadcrumb, weight = 5),
)

/** 大小写折叠 + 全角转半角（全角空格一并），长度保持不变 */
fun normalize(text: String): String = buildString(text.length) {
for (ch in text) {
append(
when {
ch == '　' -> ' '
ch in '！'..'～' -> (ch.code - 0xFEE0).toChar().lowercaseChar()
else -> ch.lowercaseChar()
},
)
}
}

private val separators: Set<Char> =
"，。、；：·/\\|_-+()（）[]{}<>《》\"'“”‘’.,;:!?！？".toSet()

/** 分词：空白与标点都是分隔符，连续分隔符合并；不用正则 */
fun tokenize(query: String): List<String> {
val tokens = mutableListOf<String>()
val current = StringBuilder()
for (ch in normalize(query)) {
when {
ch.isWhitespace() || ch in separators -> {
if (current.isNotEmpty()) {
tokens += current.toString()
current.clear()
}
}
else -> current.append(ch)
}
}
if (current.isNotEmpty()) tokens += current.toString()
return tokens
}

fun search(
query: String,
entries: List<SettingsSearchEntry> = SettingsSearchIndex.entries,
): List<SettingsSearchHit> {
val tokens = tokenize(query)
if (tokens.isEmpty()) return emptyList()
val whole = normalize(query).trim()
return entries.mapIndexedNotNull { index, entry ->
val fields = fieldsOf(entry)
val normalized = fields.map { normalize(it.text)}
// 多词 AND：每个词都要在某个字段命中，词分取命中字段最高权重
var score = 0
for (token in tokens) {
val best = fields.indices
.filter { token in normalized[it]}
.maxOfOrNull { fields[it].weight}
?: return@mapIndexedNotNull null
score += best
}
val title = normalized.first()
score += when {
title.startsWith(whole) -> 50
whole in title -> 20
else -> 0
}
SettingsSearchHit(entry, score, snippet(fields, normalized, tokens)) to index
}.sortedWith(
compareByDescending<Pair<SettingsSearchHit, Int>> { it.first.score}
.thenBy { it.second},
).map { it.first}
}

/** 命中片段：最高权重命中字段里，首个命中词前后各截一段 */
private fun snippet(
fields: List<SearchField>,
normalized: List<String>,
tokens: List<String>,
): String {
val fieldIndex = fields.indices
.filter { i -> tokens.any { it in normalized[i]}}
.maxByOrNull { fields[it].weight}
?: return fields[2].text
val text = fields[fieldIndex].text
val at = tokens.map { normalized[fieldIndex].indexOf(it)}
.filter { it >= 0}.minOrNull()?: 0
val start = (at - 10).coerceAtLeast(0)
val end = (at + 24).coerceAtMost(text.length)
return (if (start > 0) "…" else "") + text.substring(start, end) +
(if (end < text.length) "…" else "")
}
}
