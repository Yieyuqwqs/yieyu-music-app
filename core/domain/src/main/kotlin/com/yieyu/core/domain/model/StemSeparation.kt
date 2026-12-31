package com.yieyu.core.domain.model

import com.yieyu.core.domain.util.sha256Hex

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
                sha256 = sha256Hex(0x24cef84aedcd1fe8uL, 0x7c0b743ef3370ad3uL, 0x4dc1fabf6c9014d6uL, 0x128a75a538c7b668uL),
            ),
            StemModelFile(
                name = "accompaniment.fp16.onnx",
                url = "https://huggingface.co/csukuangfj/" +
                    "sherpa-onnx-spleeter-2stems-fp16/resolve/main/accompaniment.fp16.onnx",
                sizeBytes = 19_681_024L,
                sha256 = sha256Hex(0xd14cea55793cc531uL, 0xa5875f5f4da08207uL, 0xd1c5ab9292e8e009uL, 0x9a104eecb014fcc0uL),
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

/** 分离产物双轨：文件名即缓存口径，播放器按本地文件直通。 */
enum class StemTrack(val label: String, val fileName: String) {
    VOCALS("人声", "vocals.m4a"),
    ACCOMPANIMENT("伴奏", "accompaniment.m4a"),
}

/** 练歌页播放切换：原曲与双轨三选一，[track] 为空即原曲。 */
enum class StemPlaybackChoice(val label: String, val track: StemTrack?) {
    ORIGINAL("原曲", null),
    VOCALS("人声", StemTrack.VOCALS),
    ACCOMPANIMENT("伴奏", StemTrack.ACCOMPANIMENT),
}

/** 分离流水线阶段与总进度区间：哈希→解码→分离→编码，区间首尾相接。 */
enum class StemPhase(val label: String, val start: Float, val end: Float) {
    HASHING("校验文件", 0f, 0.05f),
    DECODING("解码", 0.05f, 0.2f),
    SEPARATING("AI 分离", 0.2f, 0.9f),
    ENCODING("保存双轨", 0.9f, 1f),
}

/** 分轨纯逻辑：资格、缓存键、清单校验、淘汰计划、缓存体积估算。推理与 IO 在 app 层。 */
object StemSeparation {

    /** 双轨缓存编码口径：每轨 AAC 256kbps，4 分钟歌双轨约 15.4MB。 */
    const val CACHE_BITS_PER_SECOND_PER_STEM: Long = 256_000L

    /** 双轨缓存总预算：约 34 首 4 分钟歌，超限按 LRU 淘汰（正在播/分离的受保护）。 */
    const val CACHE_BUDGET_BYTES: Long = 512L * 1024 * 1024

    /**
     * 整曲分离时长上限：引擎整曲 FloatArray 进出，立体声峰值约 24 字节/帧
     * （输入+双轨输出），5 分钟约 318MB 已是手机堆上限附近；超限如实拒绝，
     * 不冒险 OOM 崩掉播放。
     */
    const val MAX_DURATION_MS: Long = 300_000L

    const val META_FILE_NAME: String = "meta.json"
    const val META_VERSION: Int = 1

    fun eligible(kind: StemSourceKind): Boolean = kind != StemSourceKind.ONLINE_STREAM

    /** 当前曲来源分类：本地文件优先，其次已下载文件，都没有即在线流。 */
    fun classify(isLocalFile: Boolean, hasDownloadedFile: Boolean): StemSourceKind =
        when {
            isLocalFile -> StemSourceKind.LOCAL_FILE
            hasDownloadedFile -> StemSourceKind.DOWNLOADED_FILE
            else -> StemSourceKind.ONLINE_STREAM
        }

    /** 已知时长超上限才拒绝；时长未知（0）放行到解码段按帧数封顶。 */
    fun durationProblem(durationMs: Long): String? =
        durationMs.takeIf { it > MAX_DURATION_MS }?.let {
            "这首歌 ${it / 60_000} 分多钟，超过整曲分离上限 5 分钟，暂分离不了"
        }

    /** 解码帧数硬顶：元数据时长说谎时也在此处截断报错，不无限吃内存。 */
    fun maxFrames(sampleRate: Int): Long =
        MAX_DURATION_MS * sampleRate.coerceAtLeast(0) / 1_000L

    fun phaseProgress(phase: StemPhase, fraction: Float): Float =
        phase.start + (phase.end - phase.start) * fraction.coerceIn(0f, 1f)

    /** 正在播的本就是分轨缓存文件：不再对分轨二次分离。 */
    fun isStemCacheUri(uriString: String): Boolean =
        uriString.contains("/stem-cache/")

    fun stemTitle(title: String, track: StemTrack): String =
        "$title（${track.label}）"

    /**
     * 线性重采样到模型采样率（直接写 FloatArray，不走装箱集合）；
     * 同采样率原样返回，引擎侧恒等直通不拷贝。
     */
    fun resampleLinear(
        interleaved: FloatArray,
        channels: Int,
        fromRate: Int,
        toRate: Int,
    ): FloatArray {
        val inFrames = interleaved.size / channels.coerceAtLeast(1)
        val usable = fromRate > 0 && toRate > 0 && channels > 0 &&
            fromRate != toRate && inFrames > 0
        val outFrames = (inFrames.toLong() * toRate / fromRate.coerceAtLeast(1))
            .toInt().takeIf { usable } ?: 0
        val out = FloatArray(outFrames * channels)
        val step = fromRate.toDouble() / toRate
        for (frame in 0 until outFrames) {
            val pos = frame * step
            val base = pos.toInt().coerceAtMost(inFrames - 1)
            val next = (base + 1).coerceAtMost(inFrames - 1)
            val frac = (pos - base).toFloat()
            for (channel in 0 until channels) {
                val a = interleaved[base * channels + channel]
                val b = interleaved[next * channels + channel]
                out[frame * channels + channel] = a + (b - a) * frac
            }
        }
        return out.takeIf { usable } ?: interleaved
    }

    /** 双轨缓存元数据：与双轨文件同目录，字节数对得上才算完整缓存。 */
    data class CacheMeta(
        val version: Int = META_VERSION,
        val contentSha256: String,
        val modelVersion: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val sampleRate: Int,
        val createdAtMs: Long,
        val lastUsedMs: Long,
        val vocalsBytes: Long,
        val accompanimentBytes: Long,
        val sourceKind: StemSourceKind,
    )

    /** 缓存完整判定：meta 在、版本对、双轨字节与 meta 记录严丝合缝（半截文件不冒充）。 */
    fun cacheComplete(
        meta: CacheMeta?,
        vocalsBytes: Long,
        accompanimentBytes: Long,
    ): Boolean = meta?.let {
        it.version == META_VERSION &&
            vocalsBytes > 0L && vocalsBytes == it.vocalsBytes &&
            accompanimentBytes > 0L && accompanimentBytes == it.accompanimentBytes
    } == true

    fun encodeMeta(meta: CacheMeta): String = buildString {
        append("{\"version\":").append(meta.version)
        append(",\"contentSha256\":").append(jsonString(meta.contentSha256))
        append(",\"modelVersion\":").append(jsonString(meta.modelVersion))
        append(",\"title\":").append(jsonString(meta.title))
        append(",\"artist\":").append(jsonString(meta.artist))
        append(",\"durationMs\":").append(meta.durationMs)
        append(",\"sampleRate\":").append(meta.sampleRate)
        append(",\"createdAtMs\":").append(meta.createdAtMs)
        append(",\"lastUsedMs\":").append(meta.lastUsedMs)
        append(",\"vocalsBytes\":").append(meta.vocalsBytes)
        append(",\"accompanimentBytes\":").append(meta.accompanimentBytes)
        append(",\"sourceKind\":").append(jsonString(meta.sourceKind.name))
        append('}')
    }

    /** meta 解码：字段缺失/损坏返回 null，调用方按无缓存处理、重新分离。 */
    fun decodeMeta(text: String): CacheMeta? = runCatching {
        CacheMeta(
            version = metaLong(text, "version")!!.toInt(),
            contentSha256 = metaString(text, "contentSha256")!!,
            modelVersion = metaString(text, "modelVersion")!!,
            title = metaString(text, "title")!!,
            artist = metaString(text, "artist")!!,
            durationMs = metaLong(text, "durationMs")!!,
            sampleRate = metaLong(text, "sampleRate")!!.toInt(),
            createdAtMs = metaLong(text, "createdAtMs")!!,
            lastUsedMs = metaLong(text, "lastUsedMs")!!,
            vocalsBytes = metaLong(text, "vocalsBytes")!!,
            accompanimentBytes = metaLong(text, "accompanimentBytes")!!,
            sourceKind = StemSourceKind.valueOf(metaString(text, "sourceKind")!!),
        )
    }.getOrNull()

    private val jsonEscapes = mapOf(
        '"' to "\\\"", '\\' to "\\\\", '\n' to "\\n", '\r' to "\\r", '\t' to "\\t",
    )

    private fun jsonString(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            append(
                jsonEscapes[char]
                    ?: ("\\u" + char.code.toString(16).padStart(4, '0'))
                        .takeIf { char < ' ' }
                    ?: char.toString(),
            )
        }
        append('"')
    }

    /** 找 `"key":` 后的值起点；标题里的同名字面量已被转义，不会误命中。 */
    private fun metaValueStart(text: String, key: String): Int? {
        val marker = "\"$key\":"
        return text.indexOf(marker).takeIf { it >= 0 }
            ?.let { it + marker.length }
    }

    private fun metaString(text: String, key: String): String? =
        metaValueStart(text, key)?.let { start ->
            val out = StringBuilder()
            var index = start + 1
            var closed = false
            while (index < text.length && !closed) {
                when (val char = text[index]) {
                    '"' -> closed = true
                    '\\' -> {
                        index++
                        out.append(
                            when (text.getOrNull(index)) {
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                'u' -> text.substring(index + 1, index + 5)
                                    .toInt(16).toChar()
                                    .also { index += 4 }
                                else -> text.getOrNull(index) ?: ' '
                            },
                        )
                    }
                    else -> out.append(char)
                }
                index++
            }
            out.toString().takeIf { closed && text.getOrNull(start) == '"' }
        }

    private fun metaLong(text: String, key: String): Long? =
        metaValueStart(text, key)?.let { start ->
            text.substring(start)
                .takeWhile { it == '-' || it in '0'..'9' }
                .toLongOrNull()
        }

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
    fun manifestProblems(tier: StemModelTier): List<String> {
        val names = tier.files.map { it.name }
        return listOfNotNull("模型文件未发布".takeIf { tier.files.isEmpty() }) +
            tier.files.flatMap { file ->
                listOfNotNull(
                    "${file.name} 不是 https 直链".takeIf { !file.url.startsWith("https://") },
                    "${file.name} 大小不合法".takeIf { file.sizeBytes <= 0L },
                    "${file.name} 哈希不合法".takeIf { !isSha256Hex(file.sha256) },
                )
            } +
            listOfNotNull("模型文件名重复".takeIf { names.size != names.toSet().size })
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
        val total = entries.sumOf { it.bytes }
        return entries
            .filter { it.dirName !in protectedDirNames }
            .sortedWith(compareBy({ it.lastUsedMs }, { it.dirName }))
            .fold(total to emptyList<String>()) { (remaining, plan), entry ->
                val evict = remaining > budgetBytes
                val freed = entry.bytes.takeIf { evict } ?: 0L
                (remaining - freed) to (plan + listOfNotNull(entry.dirName.takeIf { evict }))
            }.second
    }

    /** 双轨缓存预计占用：时长 × 双轨码率，设置页提前告知，不分离完才发现爆存储。 */
    fun estimatedCacheBytes(durationMs: Long): Long =
        durationMs.coerceAtLeast(0L) * CACHE_BITS_PER_SECOND_PER_STEM * 2L / 8_000L
}
