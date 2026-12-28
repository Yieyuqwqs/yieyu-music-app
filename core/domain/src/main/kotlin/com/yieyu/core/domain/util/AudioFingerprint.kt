package com.yieyu.core.domain.util

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 本地音频指纹（Philips 式频谱差分指纹，纯 Kotlin 本地计算，不联网）。 */
object AudioFingerprint {

    /** 指纹采样率：分析带宽 5kHz 足够判同源，算力与存储都小 */
    const val SAMPLE_RATE = 11_025

    /** 建议取样窗口秒数（解码层按此截取，窗口位置见调用方） */
    const val WINDOW_SECONDS = 16

    /** 相似度 ≥ 此值判同源（校准依据见类注释） */
    const val MATCH_THRESHOLD = 0.70f

    private const val FFT_SIZE = 2048
    private const val HOP = 128
    private const val BANDS = 33
    private const val BAND_LOW_HZ = 100.0
    private const val BAND_HIGH_HZ = 5_000.0

    /** 对齐搜索范围（帧）：±96 帧 ≈ ±1.1s，覆盖编码器延迟与窗口位置差 */
    private const val MAX_OFFSET_FRAMES = 96

    private val window = FloatArray(FFT_SIZE) { i ->
        (0.5 - 0.5 * cos(2 * PI * i / FFT_SIZE)).toFloat()
    }

    /** 每个 FFT bin 所属频带，-1 = 带外不计 */
    private val bandEdges = DoubleArray(BANDS + 1) { i ->
        BAND_LOW_HZ * Math.pow(BAND_HIGH_HZ / BAND_LOW_HZ, i.toDouble() / BANDS)
    }

    private val binBand = IntArray(FFT_SIZE / 2 + 1) { k ->
        val freq = k.toDouble() * SAMPLE_RATE / FFT_SIZE
        (0 until BANDS).firstOrNull { freq >= bandEdges[it] && freq < bandEdges[it + 1] } ?: -1
    }

    /** 计算指纹。输入任意采样率的单声道浮点 PCM（-1..1），内部重采样到 [SAMPLE_RATE]。样本太
     * 短（不足一帧）返回空数组，调用方如实标注「无法指纹」而不是当作不重复。 */
    fun compute(pcmMono: FloatArray, sampleRate: Int): IntArray {
        if (sampleRate <= 0 || pcmMono.isEmpty()) return IntArray(0)
        val pcm = resample(pcmMono, sampleRate)
        if (pcm.size < FFT_SIZE + HOP) return IntArray(0)
        val frames = (pcm.size - FFT_SIZE) / HOP + 1
        val hashes = IntArray(frames - 1)
        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        var prevDiff: DoubleArray? = null
        for (frame in 0 until frames) {
            val pos = frame * HOP
            for (i in 0 until FFT_SIZE) {
                re[i] = pcm[pos + i] * window[i]
                im[i] = 0f
            }
            fft(re, im)
            val bandEnergy = DoubleArray(BANDS)
            for (k in 0..FFT_SIZE / 2) {
                val band = binBand[k]
                band.takeIf { it >= 0 }?.let {
                    bandEnergy[it] += re[k].toDouble() * re[k] + im[k].toDouble() * im[k]
                }
            }
            val bandLog = DoubleArray(BANDS) { ln(bandEnergy[it] + 1e-9) }
            val diff = DoubleArray(BANDS - 1) { bandLog[it + 1] - bandLog[it] }
            prevDiff?.let { previous ->
                hashes[frame - 1] = (0 until BANDS - 1).fold(0) { hash, i ->
                    hash or ((1 shl i).takeIf { diff[i] - previous[i] > 0 } ?: 0)
                }
            }
            prevDiff = diff
        }
        return hashes
    }

    /** 两份指纹的相似度 0..1（1 = 逐帧一致，异曲约 0.5）。在 ±[MAX_OFFSET_FRAMES]
     * 帧内搜索最佳对齐后算误码率；任一为空或重叠不足六成返回 0（判不了就不判重复）。 */
    fun similarity(a: IntArray, b: IntArray): Float {
        val minOverlap = (min(a.size, b.size) * 0.6).toInt()
        return (-MAX_OFFSET_FRAMES..MAX_OFFSET_FRAMES).mapNotNull { offset ->
            val lo = max(0, offset)
            val hi = min(a.size, b.size + offset)
            (hi - lo).takeIf { it >= minOverlap && it > 0 }?.let { n ->
                val bits = (lo until hi).sumOf { Integer.bitCount(a[it] xor b[it - offset]) }
                1f - bits.toFloat() / (n * 32f)
            }
        }.maxOrNull() ?: 0f
    }

    /** 片段匹配结果：相似度 + 片段在参考曲中的起始位置（秒） */
    data class SnippetMatch(
        val similarity: Float,
        val offsetSeconds: Float,
    )

    /** 听歌识曲判定阈值：麦克风经扬声器/房间退化比文件转码更狠，
     *  低于文件同源阈值 [MATCH_THRESHOLD]，但仍远高于异曲约 0.51 的基线 */
    const val SNIPPET_MATCH_THRESHOLD = 0.60f

    /** 片段最短帧数（约 3 秒）：再短区分度不够，宁可不判 */
    const val MIN_SNIPPET_FRAMES = 260

    /** 在整首参考指纹里找一段查询指纹（听歌识曲：麦克风片段 vs 本地整曲）。粗到细两段搜索：先以 4 帧步进、
     * 抽样比对定位候选偏移，再在候选附近逐帧全量比对取最佳。 */
    fun matchSnippet(query: IntArray, reference: IntArray): SnippetMatch? {
        if (query.size < MIN_SNIPPET_FRAMES || reference.size < query.size / 2) {
            return null
        }
        val maxOffset = reference.size - query.size / 2
        // 粗扫：抽样帧比对取最佳偏移（并列取先到者，与逐个扫描同口径）
        val bestOffset = generateSequence(0) { it + COARSE_STEP_FRAMES }
            .takeWhile { it <= maxOffset }
            .maxByOrNull { sampledSimilarity(query, reference, it) } ?: 0
        // 精扫：候选 ±粗步进内逐帧全量比对；全零时保留粗扫偏移（折叠初值）
        val from = max(0, bestOffset - COARSE_STEP_FRAMES)
        val until = min(maxOffset, bestOffset + COARSE_STEP_FRAMES)
        val (bestFineOffset, best) = (from..until)
            .fold(bestOffset to 0f) { (bestAt, bestSim), candidate ->
                val sim = fullSimilarity(query, reference, candidate)
                (candidate to sim).takeIf { sim > bestSim } ?: (bestAt to bestSim)
            }
        // 帧步进 = HOP/SAMPLE_RATE 秒
        return SnippetMatch(
            similarity = best,
            offsetSeconds = bestFineOffset * HOP.toFloat() / SAMPLE_RATE,
        )
    }

    private const val COARSE_STEP_FRAMES = 4
    private const val COARSE_SAMPLE_STRIDE = 8

    /** 抽样相似度：每 [COARSE_SAMPLE_STRIDE] 帧比一帧，粗扫定位用 */
    private fun sampledSimilarity(
        query: IntArray,
        reference: IntArray,
        offset: Int,
    ): Float {
        val sampled = generateSequence(0) { it + COARSE_SAMPLE_STRIDE }
            .takeWhile { it < query.size && offset + it < reference.size }
            .toList()
        return sampled.takeIf { it.isNotEmpty() }?.let { indices ->
            val bits = indices.sumOf { Integer.bitCount(query[it] xor reference[offset + it]) }
            1f - bits.toFloat() / (indices.size * 32f)
        } ?: 0f
    }

    /** 全量相似度：查询与参考在 [offset] 处重叠部分逐帧比对 */
    private fun fullSimilarity(
        query: IntArray,
        reference: IntArray,
        offset: Int,
    ): Float {
        val overlap = min(query.size, reference.size - offset)
        return overlap.takeIf { it > 0 }?.let { frames ->
            val bits = (0 until frames).sumOf {
                Integer.bitCount(query[it] xor reference[offset + it])
            }
            1f - bits.toFloat() / (frames * 32f)
        } ?: 0f
    }

    /** 一条可比对的本地条目：[id] 由调用方定义（uri/任务 id），时长做预筛 */
    class Entry(
        val id: String,
        val durationMs: Long,
        val fingerprint: IntArray,
    )

    /** 把条目按同源分组（并查集传递闭包：A≈B、B≈C 则三者一组）。预筛：
     * 时长差超过 max(3 秒, 2%) 的不比对——同源不同码率时长几乎一致，这一步既省算力也挡住「同名不同版」误判。 */
    fun groupDuplicates(
        entries: List<Entry>,
        threshold: Float = MATCH_THRESHOLD,
    ): List<List<Entry>> {
        val usable = entries.filter { it.fingerprint.isNotEmpty() }
        val parent = IntArray(usable.size) { it }
        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var cur = x
            while (parent[cur] != root) {
                val next = parent[cur]
                parent[cur] = root
                cur = next
            }
            return root
        }
        for (i in usable.indices) {
            for (j in i + 1 until usable.size) {
                if (find(i) == find(j)) continue
                val a = usable[i]
                val b = usable[j]
                if (a.durationMs > 0 && b.durationMs > 0) {
                    val diff = kotlin.math.abs(a.durationMs - b.durationMs)
                    val tolerance = max(3_000L, max(a.durationMs, b.durationMs) / 50)
                    if (diff > tolerance) continue
                }
                similarity(a.fingerprint, b.fingerprint).takeIf { it >= threshold }
                    ?.let { parent[find(i)] = find(j) }
            }
        }
        return usable.indices
            .groupBy { find(it) }
            .values
            .filter { it.size >= 2 }
            .map { indices -> indices.map { usable[it] } }
    }

    /** 线性插值重采样 + 降采样前滑动平均抗混叠（窗口宽=采样率比） */
    private fun resample(pcm: FloatArray, sampleRate: Int): FloatArray {
        if (sampleRate == SAMPLE_RATE) return pcm
        val ratio = sampleRate.toDouble() / SAMPLE_RATE
        val outSize = (pcm.size / ratio).toInt()
        val out = FloatArray(outSize)
        val smoothWidth = max(1, ratio.toInt())
        for (i in 0 until outSize) {
            val center = (i * ratio).toInt()
            var sum = 0f
            val from = max(0, center - smoothWidth / 2)
            val until = min(pcm.size, from + smoothWidth)
            for (j in from until until) sum += pcm[j]
            // 窗口恒非空（from <= center < pcm.size 且宽 >= 1）
            out[i] = sum / (until - from)
        }
        return out
    }

    /** 迭代基-2 FFT（原地），与 native 侧 FftRadix2 同构 */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            i.takeIf { it < j }?.let {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2 * PI / length
            val wr = cos(angle).toFloat()
            val wi = sin(angle).toFloat()
            var i = 0
            while (i < n) {
                var cwr = 1f
                var cwi = 0f
                for (k in 0 until length / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + length / 2] * cwr -
                        im[i + k + length / 2] * cwi
                    val vi = re[i + k + length / 2] * cwi +
                        im[i + k + length / 2] * cwr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + length / 2] = ur - vr
                    im[i + k + length / 2] = ui - vi
                    val nextWr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nextWr
                }
                i += length
            }
            length = length shl 1
        }
    }
}
