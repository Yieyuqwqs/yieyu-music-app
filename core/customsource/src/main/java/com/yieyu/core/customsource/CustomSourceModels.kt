package com.yieyu.core.customsource

import com.yieyu.core.domain.model.AudioQuality
import com.yieyu.core.domain.repository.CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS
import com.yieyu.core.domain.repository.MusicPlatform
import com.yieyu.core.domain.repository.ResolverDescriptor
import com.yieyu.core.domain.repository.ResolverIds
import com.yieyu.core.domain.repository.SettingDef
import com.yieyu.core.domain.repository.SettingType

/**
 * 落雪式 JS 自定义源的数据模型与沙箱限额。
 *
 * 安全模型一句话：脚本是**不可信代码**，宿主只给它一条能力——
 * 经 [SandboxHttp] 发受限的 http/https 请求。文件、账号 cookie、
 * SharedPreferences、反射、Java 类一律不暴露（引擎里根本没有这些绑定，
 * 不是靠黑名单拦名字）。限额全部收在这里，改限额只改这一处。
 */
object SandboxLimits {
    /** 脚本体大小上限（导入时拦，防把几十 MB 文本塞进引擎） */
    const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024

    /**
     * 导入原文（粘贴文本 / 文件字节）的上限：gz_ 的 base64 膨胀约 4/3、
     * UTF-16 存的脚本字节翻倍，给脚本上限两倍的余量；解码后的正文
     * 上限仍由 [MAX_SCRIPT_BYTES] 判。先按原文长度拦，免得超大粘贴
     * 在判大小之前就先把内存吃满。
     */
    const val MAX_IMPORTED_BYTES = MAX_SCRIPT_BYTES * 2
    const val MAX_IMPORTED_CHARS = MAX_SCRIPT_BYTES * 2

    /** 脚本自报信息（声明平台数 / updateAlert 文案）的落盘上限：脚本是不可信输入 */
    const val MAX_DECLARED_SOURCES = 32
    const val MAX_UPDATE_ALERT_CHARS = 1000

    /**
     * 引擎堆内存上限（每脚本独立上下文，且全局只活一个引擎）。
     * 社区脚本多为混淆打包，字符串表展开后 32MB 容易在探活解析期
     * 就 OOM 被误杀；64MB 仍是硬上限，内存炸弹照样拦得住。
     */
    const val MEMORY_LIMIT_BYTES = 64L * 1024 * 1024

    /** 引擎栈上限：与引擎默认一致，避免 native 栈溢出变崩溃而不是 JS 错误 */
    const val MAX_STACK_BYTES = 256L * 1024

    /**
     * 单次 evaluate 的硬超时（顶层初始化 / 回调投递），死循环靠它中断。
     * 大体积混淆脚本在中低端机上顶层解析+初始化可能超过 5 秒，
     * 超时即中毒放弃属于误杀；10 秒仍远小于探活/解析总超时。
     */
    const val EVALUATE_TIMEOUT_MS = 10_000L

    /**
     * 一次 musicUrl 解析的总超时（含全部脚本 × 音质梯子、脚本内多次请求）。
     * 与组装层自定义通道预算同源（domain 常量）：通道预算在此之上加余量，
     * 脚本不会被通道预算先掐死。
     */
    const val RESOLVE_TIMEOUT_MS = CUSTOM_SOURCE_RESOLVE_TIMEOUT_MS

    /** 导入探活（跑顶层 + 等 inited）的总超时 */
    const val INIT_TIMEOUT_MS = 15_000L

    /** 脚本单次 HTTP 请求：响应体上限 */
    const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024

    /** 脚本单次 HTTP 请求：请求体上限 */
    const val MAX_REQUEST_BODY_BYTES = 512 * 1024

    /** 脚本单次 HTTP 请求超时上限（脚本给更大也钳到这里） */
    const val MAX_REQUEST_TIMEOUT_MS = 20_000L
    const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L

    /** 一次解析里脚本最多发多少个请求（防请求风暴） */
    const val MAX_REQUESTS_PER_SESSION = 32

    /** 一次解析里脚本请求的并发上限 */
    const val MAX_CONCURRENT_REQUESTS = 4

    /** setTimeout 最多挂多少个、单次最长多久 */
    const val MAX_TIMERS = 32
    const val MAX_TIMER_DELAY_MS = 30_000L

    /** crypto/zlib/buffer 工具的输入输出上限 */
    const val MAX_UTIL_BYTES = 1024 * 1024

    /** 脚本 console 输出每行截断长度（只进内存日志，不落盘） */
    const val MAX_LOG_CHARS = 500
    const val MAX_LOG_LINES = 50
}

/** 脚本头注释里的元信息（落雪公开格式：@name/@description/@version/@author/@homepage） */
data class ScriptMeta(
    val name: String,
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val homepage: String = "",
)

/** 脚本在 inited 里声明的一个平台能力 */
data class DeclaredSource(
    /** 落雪平台码：wy/tx/kg/kw/mg/local */
    val code: String,
    val name: String = "",
    val actions: List<String> = emptyList(),
    /** 落雪音质词：128k/320k/flac/flac24bit（脚本也可能写 qualities，解析时已归一） */
    val qualitys: List<String> = emptyList(),
) {
    val supportsMusicUrl: Boolean get() = "musicUrl" in actions
}

/** 脚本通过 updateAlert 报告的更新（只展示，绝不自动下载执行新代码） */
data class ScriptUpdateAlert(
    val log: String = "",
    val updateUrl: String = "",
)

/**
 * 脚本探活健康评分（诊断路径手动触发，见 ScriptHealthProbe）：
 * 只展示给用户看，绝不参与脚本排序/解析决策——用户排的顺序
 * 永远说了算，评分低也不会被自动降级或禁用。
 */
data class ScriptHealth(
    /** 0..100 */
    val score: Int,
    /** 健康/可用/可疑/不可用 */
    val grade: String,
    /** 评分依据一句话（状态码/音频头/大小时长/耗时） */
    val detail: String,
    val checkedAtMs: Long,
    /** 探活时用的样本音质档标签 */
    val qualityLabel: String = "",
)

/** 一份已导入的自定义源（脚本正文单独存文件，这里只带索引信息） */
data class CustomSource(
    val id: String,
    val meta: ScriptMeta,
    val enabled: Boolean = true,
    /** 导入来源：粘贴/文件为空，链接导入记 URL（手动更新时重拉） */
    val originUrl: String = "",
    val declaredSources: List<DeclaredSource> = emptyList(),
    val updateAlert: ScriptUpdateAlert? = null,
    /** 最近一次失败原因（导入探活或解析），给用户看的原文，不吞 */
    val lastError: String? = null,
    val importedAtMs: Long = 0L,
    /**
     * 归一后脚本正文的 SHA-256（全长 hex）：重复导入同一份脚本靠它
     * 认出来并原地刷新，而不是再叠一份一模一样的源。旧索引没有
     * 这个字段时为空，导入去重时按脚本文件现算。
     */
    val scriptHash: String = "",
    /** 最近一次手动探活评分；从没探过为 null（不编造健康状态） */
    val health: ScriptHealth? = null,
) {
    /** 声明里能出 musicUrl 的平台码集合 */
    val musicUrlCodes: Set<String>
        get() = declaredSources.filter { it.supportsMusicUrl }.map { it.code }.toSet()
}

/** 自定义源层异常：message 直接给用户看，必须说清断在哪一层 */
open class CustomSourceException(message: String) : Exception(message)

/**
 * 脚本解析器描述符由 inited 声明生成（声明式模型，见 domain
 * ResolverDescriptor）：平台面只认声明了 musicUrl 的落雪码
 * （经 [LxProtocol.codeOf] 反查，映射单一事实源），音质面是
 * 声明音质词归一后的客户端档位；认不出的码/词不编造、不进
 * 描述符。settings 只有启用开关（脚本本体无用户设置字段）。
 */
fun CustomSource.toResolverDescriptor(): ResolverDescriptor {
    val musicUrlDeclared = declaredSources.filter { it.supportsMusicUrl }
    val platforms = MusicPlatform.entries
        .filter { platform ->
            LxProtocol.codeOf(platform)?.let { code ->
                musicUrlDeclared.any { it.code == code }
            } == true
        }
        .toSet()
    val qualities = musicUrlDeclared
        .flatMap { it.qualitys }
        .filter { LxProtocol.normalizeQualityWord(it) != null }
        .map {
            LxProtocol.qualityOf(
                it, AudioQuality.STANDARD,
            )
        }
        .distinct()
        .sortedBy { it.ordinal }
    return ResolverDescriptor(
        id = ResolverIds.script(id),
        label = meta.name,
        description = meta.description,
        platforms = platforms,
        qualities = qualities,
        settings = listOf(
            SettingDef(
                key = "enabled",
                label = "启用",
                type = SettingType.BOOLEAN,
                defaultValue = "true",
            ),
        ),
    )
}

