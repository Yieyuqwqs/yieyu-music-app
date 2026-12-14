package com.yieyu.core.domain.repository


import com.yieyu.core.domain.model.AudioQuality

/** 播放失败后的三步（2026-12-14 夜雨拍板吸收 MPDL 结构，学结构不抄代码）：用户可排序、可开关，
 * 顺序与开关一起持久化（见 PlaybackOptions.failurePolicy）。 */
enum class FailureStep(val label: String, val hint: String) {
    SWITCH_SERVICE("同音质换解析服务", "保持音质，换直连/网关/脚本与跨平台同曲版本"),
    DEGRADE_QUALITY("同源降质", "同一解析服务逐档降低音质再试"),
    SKIP_SONG("跳歌", "都试完还不行就跳下一首；排在它后面的步不执行"),
    ;

    companion object {
        fun fromName(name: String?): FailureStep? =
            entries.firstOrNull { it.name == name }
    }
}

/** 失败策略：三步的顺序 + 关掉的步。默认序换服务→降质→跳歌、全开，与旧口径等价（通道串行换、流失败逐档降、
 * 穷尽跳歌）。 */
data class FailurePolicy(
    val order: List<FailureStep> = DEFAULT_ORDER,
    val disabled: Set<FailureStep> = emptySet(),
) {
    /** 归一：顺序补齐为三步全排列、去重；disabled 只留合法步 */
    fun normalized(): FailurePolicy {
        val distinct = order.distinct()
        return FailurePolicy(
            order = distinct + FailureStep.entries.filter { it !in distinct },
            disabled = disabled.intersect(FailureStep.entries.toSet()),
        )
    }

    val skipEnabled: Boolean get() = FailureStep.SKIP_SONG !in disabled

    /** 真正展开的失败步（不含跳歌）：开启的步按用户序，跳歌开启时截断到跳歌之前；跳歌关掉时标记不截断。 */
    val activeResolveSteps: List<FailureStep>
        get() = normalized().order
            .filter { it !in disabled }
            .takeWhile { it != FailureStep.SKIP_SONG }

    /** 换服务步是否展开（含跨平台尾部）：关掉或排在跳歌后面都不展开 */
    val switchServiceActive: Boolean
        get() = FailureStep.SWITCH_SERVICE in activeResolveSteps

    /** 降质步是否展开：关掉或排在跳歌后面都只试请求音质 */
    val degradeQualityActive: Boolean
        get() = FailureStep.DEGRADE_QUALITY in activeResolveSteps

    /** 上移一步（设置页排序骨架用；已在最前原样返回） */
    fun moveUp(step: FailureStep): FailurePolicy {
        val current = normalized().order.toMutableList()
        val index = current.indexOf(step)
        // 结构边界：最前一步没有可交换的前项，排序操作恒等
        if (index <= 0) return normalized()
        current[index] = current[index - 1]
        current[index - 1] = step
        return copy(order = current).normalized()
    }

    fun withEnabled(step: FailureStep, enabled: Boolean): FailurePolicy =
        copy(
            disabled = (disabled - step).takeIf { enabled } ?: (disabled + step),
        ).normalized()

    /** 穷尽后能不能自动跳歌（连续失败保护，结构上保证终止）：跳歌开启、没撞限流、连续失败没盖满整个队列、
     * 且连跳不超过[MAX_CONSECUTIVE_AUTO_SKIPS] 首。 */
    fun canAutoSkip(
        consecutiveFailures: Int,
        queueSize: Int,
        rateLimited: Boolean,
    ): Boolean = skipEnabled && !rateLimited &&
        consecutiveFailures < queueSize &&
        consecutiveFailures <= MAX_CONSECUTIVE_AUTO_SKIPS

    /** 持久化形态：逗号分隔枚举名（与 ResolveChannel 同口径） */
    fun orderToRaw(): String = normalized().order.joinToString(",") { it.name }

    fun disabledToRaw(): String =
        normalized().disabled.joinToString(",") { it.name }

    companion object {
        val DEFAULT_ORDER: List<FailureStep> = FailureStep.entries
        val DEFAULT: FailurePolicy = FailurePolicy()

        /** 连跳上限：防长队列全坏时无限跳歌打网络（限流另有停跳） */
        const val MAX_CONSECUTIVE_AUTO_SKIPS = 10

        fun parse(orderRaw: String?, disabledRaw: String?): FailurePolicy =
            FailurePolicy(
                order = orderRaw.orEmpty().split(',')
                    .mapNotNull { FailureStep.fromName(it.trim()) },
                disabled = disabledRaw.orEmpty().split(',')
                    .mapNotNull { FailureStep.fromName(it.trim()) }
                    .toSet(),
            ).normalized()
    }
}

/** 一次解析尝试：某个解析通道 × 某个音质档（计划的一维元素） */
data class ResolveAttempt(
    val channel: ResolveChannel,
    val quality: AudioQuality,
)

/** 请求档往下的音质梯子（含请求档本身，到底 STANDARD） */
fun AudioQuality.ladderFrom(): List<AudioQuality> =
    AudioQuality.entries
        .filter { it.ordinal <= ordinal }
        .sortedByDescending { it.ordinal }

/** (解析器 × 音质) 一维计划（纯函数，组装层照此串行执行、单测守语义）：
 * 通道序由 [ResolvePlan] 给（平台能力/用户通道排序），失败步决定展开哪些维度与嵌套次序。 */
object AttemptPlan {

    /** 基础尝试（预取用）：首选通道 × 请求档，只此一次不展开失败步 */
    fun basic(
        channels: List<ResolveChannel>,
        requestedQuality: AudioQuality,
    ): List<ResolveAttempt> =
        channels.firstOrNull()?.let { listOf(ResolveAttempt(it, requestedQuality)) }
            ?: emptyList()

    /** 该尝试是否已被计划里同通道的更高档尝试覆盖：通道内部梯子一次调用就把请求档以下的档位试完了，
     * 计划再排同通道低档就是把同一档打第二遍。 */
    private fun coveredByInternalLadder(
        attempt: ResolveAttempt,
        planned: List<ResolveAttempt>,
    ): Boolean = attempt.channel.internalLadder && planned.any {
        it.channel == attempt.channel &&
            it.quality.ordinal > attempt.quality.ordinal
    }

    fun build(
        channels: List<ResolveChannel>,
        requestedQuality: AudioQuality,
        policy: FailurePolicy,
        resumeAfter: ResolveAttempt? = null,
    ): List<ResolveAttempt> {
        // 结构边界：没有可用通道就没有计划，组装层如实报未接入/全关
        if (channels.isEmpty()) return emptyList()
        val qualities = when {
            policy.degradeQualityActive -> requestedQuality.ladderFrom()
            else -> listOf(requestedQuality)
        }
        val effectiveChannels = when {
            policy.switchServiceActive -> channels
            else -> channels.take(1)
        }
        val expanded = when (policy.activeResolveSteps.firstOrNull()) {
            FailureStep.DEGRADE_QUALITY -> effectiveChannels.flatMap { channel ->
                qualities.map { quality -> ResolveAttempt(channel, quality) }
            }
            else -> qualities.flatMap { quality ->
                effectiveChannels.map { channel -> ResolveAttempt(channel, quality) }
            }
        }
        val plan = expanded.fold(mutableListOf<ResolveAttempt>()) { planned, attempt ->
            planned.apply {
                attempt.takeUnless { coveredByInternalLadder(it, planned) }
                    ?.let(::add)
            }
        }
        val resumeIndex = resumeAfter?.let { plan.indexOf(it) } ?: -1
        // 结构边界：续走点不在计划里时不剪，整条计划照走
        return plan.drop((resumeIndex + 1).coerceAtLeast(0))
    }
}
