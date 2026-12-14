package com.yieyu.core.domain.repository

import com.yieyu.core.domain.model.AudioQuality

/**
 * 播放失败后的三步（2026-12-14 夜雨拍板吸收 MPDL 结构，学结构不抄代码）：
 * 用户可排序、可开关，顺序与开关一起持久化（见 PlaybackOptions.failurePolicy）。
 *
 * 语义（结构定义，不靠文案猜）：
 * - 基础尝试恒在：首选解析服务 × 请求音质先试一次，它不是「失败步」，
 *   关掉任何一步都不会让一首歌连试都不试。
 * - [SWITCH_SERVICE] 同音质换解析服务：展开通道维度（直连/网关/脚本
 *   串行换，含跨平台同曲尾部）；关掉只用首选服务、不走跨平台尾部。
 * - [DEGRADE_QUALITY] 同源降质：展开音质维度（请求档逐档往下）；
 *   关掉只试请求音质。
 * - 两步都开时，排在前面的步是外层循环、后面的步是内层循环：
 *   换服务在前 = 同音质先换遍服务再降档；降质在前 = 同一服务先
 *   降到底再换服务。展开结果是一条一维尝试计划（[AttemptPlan]），
 *   一次解析走完，不再由播放器自愈层逐档重走序列。
 * - [SKIP_SONG] 跳歌是终点标记：排在它后面的步不执行（跳歌排第一 =
 *   基础尝试失败立刻跳）；跳歌关掉时标记失效，后面的步照常执行，
 *   全部失败停在当前歌报错、不假播。单曲循环/队列一首/暂停意图
 *   仍不跳（播放器收尾口径不变）。
 */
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

/**
 * 失败策略：三步的顺序 + 关掉的步。默认序换服务→降质→跳歌、全开，
 * 与旧口径等价（通道串行换、流失败逐档降、穷尽跳歌）。
 */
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

    /**
     * 真正展开的失败步（不含跳歌）：开启的步按用户序，跳歌开启时
     * 截断到跳歌之前；跳歌关掉时标记不截断。
     */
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
            disabled = if (enabled) disabled - step else disabled + step,
        ).normalized()

    /**
     * 穷尽后能不能自动跳歌（连续失败保护，结构上保证终止）：
     * 跳歌开启、没撞限流、连续失败没盖满整个队列、且连跳不超过
     * [MAX_CONSECUTIVE_AUTO_SKIPS] 首。限流时停跳——拿跳歌继续打
     * 网关只会把限流打狠；长队列全坏时有界停下报错，不无限跳。
     * [consecutiveFailures] 为含本次在内的连续失败数（>=1）。
     */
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

/**
 * 一次解析尝试：某个解析器 × 某个音质档（计划的一维元素）。
 * [resolverId] 是具体解析器身份（account:<platform>/gateway/
 * script:<id>/direct-anon:<platform>，见 ResolverIds）；缺省为
 * 通道槽位 id，供不关心具体身份的旧构造点用，计划生成恒填具体 id。
 */
data class ResolveAttempt(
    val channel: ResolveChannel,
    val quality: AudioQuality,
    val resolverId: String = channel.slotId,
)

/** 请求档往下的音质梯子（含请求档本身，到底 STANDARD） */
fun AudioQuality.ladderFrom(): List<AudioQuality> =
    AudioQuality.entries
        .filter { it.ordinal <= ordinal }
        .sortedByDescending { it.ordinal }

/**
 * (解析器 × 音质) 一维计划（纯函数，组装层照此串行执行、单测守语义）：
 * 通道序由 [ResolvePlan] 给（平台能力/用户通道排序），失败步决定
 * 展开哪些维度与嵌套次序。计划与通道内降档梯子去重：网关/脚本
 * 通道内部已从请求档逐档试完（[ResolveChannel.internalLadder]），
 * 计划里这类通道只出现一次，低档尝试被其请求档尝试覆盖——
 * 结构上每通道每档只打一次，不靠执行层事后剪枝。计划长度
 * <= 通道数 + 直连降档档数，结构有界；执行层成功即停、撞限流停、
 * 明确无链剪掉该通道剩余降档。首尝试恒为首选通道 × 请求档，
 * 与旧口径一致（网关不封顶、等它跑完的语义不动）。
 *
 * [resumeAfter]：流级失败续走用——上次成功出链的尝试之后继续，
 * 已走过的尝试不重打（尤其网关不重复打）。不在计划里（策略/通道
 * 刚改过）则整条计划照走，靠执行层失败汇总收尾。
 */
object AttemptPlan {

    /** 基础尝试（预取用）：首选候选 × 请求档，只此一次不展开失败步 */
    fun basic(
        candidates: List<ResolverCandidate>,
        requestedQuality: AudioQuality,
    ): List<ResolveAttempt> =
        candidates.firstOrNull()?.let {
            listOf(ResolveAttempt(it.channel, requestedQuality, it.resolverId))
        } ?: emptyList()

    /**
     * 该尝试是否已被计划里同通道的更高档尝试覆盖：通道内部梯子
     * 一次调用就把请求档以下的档位试完了，计划再排同通道低档
     * 就是把同一档打第二遍。
     */
    private fun coveredByInternalLadder(
        attempt: ResolveAttempt,
        planned: List<ResolveAttempt>,
    ): Boolean = attempt.channel.internalLadder && planned.any {
        it.resolverId == attempt.resolverId &&
            it.quality.ordinal > attempt.quality.ordinal
    }

    fun build(
        candidates: List<ResolverCandidate>,
        requestedQuality: AudioQuality,
        policy: FailurePolicy,
        resumeAfter: ResolveAttempt? = null,
    ): List<ResolveAttempt> {
        // 结构边界：没有可用候选就没有计划，组装层如实报未接入/全关
        if (candidates.isEmpty()) return emptyList()
        val qualities = when {
            policy.degradeQualityActive -> requestedQuality.ladderFrom()
            else -> listOf(requestedQuality)
        }
        val effective = when {
            policy.switchServiceActive -> candidates
            else -> candidates.take(1)
        }
        val expanded = when (policy.activeResolveSteps.firstOrNull()) {
            FailureStep.DEGRADE_QUALITY -> effective.flatMap { candidate ->
                qualities.map { quality ->
                    ResolveAttempt(candidate.channel, quality, candidate.resolverId)
                }
            }
            else -> qualities.flatMap { quality ->
                effective.map { candidate ->
                    ResolveAttempt(candidate.channel, quality, candidate.resolverId)
                }
            }
        }
        val plan = expanded.fold(mutableListOf<ResolveAttempt>()) { planned, attempt ->
            planned.apply {
                if (!coveredByInternalLadder(attempt, planned)) add(attempt)
            }
        }
        val resumeIndex = resumeAfter?.let { plan.indexOf(it) } ?: -1
        // 结构边界：续走点不在计划里时不剪，整条计划照走
        return if (resumeIndex >= 0) plan.drop(resumeIndex + 1) else plan
    }
}
