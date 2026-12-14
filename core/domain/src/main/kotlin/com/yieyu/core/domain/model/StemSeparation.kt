package com.yieyu.core.domain.model

/** AI 分轨的输入来源：只认本机已有文件，在线流不分离（不碰解析/拉流冻结层）。 */
enum class StemSourceKind { LOCAL_FILE, DOWNLOADED_FILE, ONLINE_STREAM }

/** 插件模型单个文件：官方源直链 + 大小 + SHA-256，下载后逐文件校验（同字体插件口径）。 */
data class StemModelFile(
    val name: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
)

/**
 * 分轨模型档位：模型一律外置下载、绝不进 APK。
 * 快速档 = Spleeter 2-stem fp16（Deezer 权重 MIT，sherpa-onnx 转换 Apache-2.0），
 * 2026-12-14 云端实测双文件共 39,362,041 字节；高质量档 UVR MDX-Net 权重
 * 尚未做 fp16 转换与许可复核，文件清单为空 = 如实不可用，不给假入口。
 */
enum class StemModelTier(
    val label: String,
    val modelVersion: String,
    val files: List<StemModelFile>,
) {
    FAST_SPLEETER_2STEM(
        label = "快速档 · Spleeter 人声/伴奏",
        modelVersion = "spleeter2stem-fp16-1",
        files = listOf(
            StemModelFile(
                name = "vocals.fp16.onnx",
                url = "https://huggingface.co/csukuangfj/" +
                    "sherpa-onnx-spleeter-2stems-fp16/resolve/main/vocals.fp16.onnx",
                sizeBytes = 19_681_017L,
                sha256 = "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668",
            ),
            StemModelFile(
                name = "accompaniment.fp16.onnx",
                url = "https://huggingface.co/csukuangfj/" +
                    "sherpa-onnx-spleeter-2stems-fp16/resolve/main/accompaniment.fp16.onnx",
                sizeBytes = 19_681_024L,
                sha256 = "d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0",
            ),
        ),
    ),
    HIGH_UVR_MDX(
        label = "高质量档 · UVR MDX-Net",
        modelVersion = "uvr-mdx-vocft-0",
        files = emptyList(),
    ),
    ;

    val available: Boolean get() = files.isNotEmpty()
    val downloadBytes: Long get() = files.sumOf { it.sizeBytes }
}

/** 分轨纯逻辑：资格、缓存键、清单校验、淘汰计划、缓存体积估算。推理与 IO 在 app 层。 */
object StemSeparation {

    /** 双轨缓存编码口径：每轨 AAC 256kbps，4 分钟歌双轨约 15.4MB。 */
    const val CACHE_BITS_PER_SECOND_PER_STEM: Long = 256_000L

    fun eligible(kind: StemSourceKind): Boolean = kind != StemSourceKind.ONLINE_STREAM

    /** 小写十六进制 SHA-256 才认：手写扫描，不用正则。 */
    fun isSha256Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    /**
     * 双轨缓存目录名：内容哈希 + 模型版本共同决定，换模型自动换目录、不串旧结果。
     * 内容哈希不合法返回 null，调用方如实报错，绝不拿歌名拼路径。
     */
    fun cacheDirName(contentSha256: String, tier: StemModelTier): String? =
        contentSha256.takeIf { isSha256Hex(it) }
            ?.let { "${tier.modelVersion}-${it.take(32)}" }

    /** 清单自检：下载前先验，清单本身坏了就不该开始下 39MB。 */
    fun manifestProblems(tier: StemModelTier): List<String> = buildList {
        if (tier.files.isEmpty()) add("模型文件未发布")
        tier.files.forEach { file ->
            if (!file.url.startsWith("https://")) add("${file.name} 不是 https 直链")
            if (file.sizeBytes <= 0L) add("${file.name} 大小不合法")
            if (!isSha256Hex(file.sha256)) add("${file.name} 哈希不合法")
        }
        val names = tier.files.map { it.name }
        if (names.size != names.toSet().size) add("模型文件名重复")
    }

    data class CacheEntry(val dirName: String, val bytes: Long, val lastUsedMs: Long)

    /**
     * LRU 淘汰计划：超预算时从最久未用开始删到装得下为止；
     * [protectedDirNames]（正在播/正在分离）永不删，哪怕它最旧。
     */
    fun evictionPlan(
        entries: List<CacheEntry>,
        budgetBytes: Long,
        protectedDirNames: Set<String>,
    ): List<String> {
        var remaining = entries.sumOf { it.bytes }
        val plan = mutableListOf<String>()
        entries
            .filter { it.dirName !in protectedDirNames }
            .sortedWith(compareBy({ it.lastUsedMs }, { it.dirName }))
            .forEach { entry ->
                if (remaining > budgetBytes) {
                    plan += entry.dirName
                    remaining -= entry.bytes
                }
            }
        return plan
    }

    /** 双轨缓存预计占用：时长 × 双轨码率，设置页提前告知，不分离完才发现爆存储。 */
    fun estimatedCacheBytes(durationMs: Long): Long =
        durationMs.coerceAtLeast(0L) * CACHE_BITS_PER_SECOND_PER_STEM * 2L / 8_000L
}
