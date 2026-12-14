package com.yieyu.music

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.sqrt

/**
 * 本机图变换：onnxruntime-mobile 1.18 CPU 算子集缺 BatchNormalization 与
 * Constant，加载前把 BN 折叠为逐通道仿射 Mul+Add、Constant 改 initializer
 * 并剪死节点（口径同 scripts/stem_transform_check.py 原型，已实证等价）。
 * 最小 protobuf wire 解析/序列化，不引 protobuf 库；无关字段原始透传。
 */
object StemModelTransform {

    /** 变换后文件：vocals.fp16.onnx → 同目录 vocals.fp16.mobile.onnx。 */
    fun transformedFileFor(source: File): File =
        File(source.parentFile, source.name.removeSuffix(".onnx") + ".mobile.onnx")

    /** 源文件哈希未变则复用已变换缓存，变了（或无缓存）才重变换。 */
    fun ensureTransformed(source: File): File {
        val target = transformedFileFor(source)
        val stamp = File(target.parentFile, target.name + ".sha256")
        val hash = sha256(source)
        val fresh = target.isFile &&
            stamp.takeIf { it.isFile }?.readText()?.trim() == hash
        return when (fresh) {
            true -> target
            false -> writeTransformed(source, target, stamp, hash)
        }
    }

    private fun writeTransformed(
        source: File,
        target: File,
        stamp: File,
        hash: String,
    ): File {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeBytes(transform(source.readBytes()))
            when (tmp.renameTo(target)) {
                true -> Unit
                false -> tmp.copyTo(target, overwrite = true).also { tmp.delete() }
            }
            stamp.writeText(hash)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            generateSequence { input.read(buffer) }
                .takeWhile { it >= 0 }
                .forEach { digest.update(buffer, 0, it) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- 图变换（与 Python 原型同口径） ----

    fun transform(modelBytes: ByteArray): ByteArray {
        val modelFields = parseFields(modelBytes)
        val graphBytes = modelFields.messages(7).firstOrNull()
            ?: error("模型缺 graph，无法变换")
        val graphFields = parseFields(graphBytes)
        val nodes = graphFields.messages(1).map(::parseNode)
        val initializers = graphFields.messages(5).map(::parseTensor).toMutableList()
        val byName = initializers.associateBy { it.name }.toMutableMap()
        val producers = nodes
            .flatMap { node -> node.outputs.map { it to node } }.toMap()
        val kept = mutableListOf<Node>()
        nodes.forEach { node ->
            when (node.op) {
                "Constant" -> constantTensor(node).also {
                    initializers += it
                    byName[it.name] = it
                }
                "BatchNormalization" ->
                    kept += batchNormAffine(node, initializers, byName, producers)
                else -> kept += node
            }
        }
        val alive = pruneAndSort(kept, initializers, graphFields)
        val used = alive.flatMap { it.inputs }.toSet()
        val newGraph = graphFields.filter { it.number != 1 && it.number != 5 } +
            alive.map { Field(1, 2, bytes = it.raw) } +
            initializers.filter { it.name in used }
                .map { Field(5, 2, bytes = it.raw) }
        val newModel = modelFields.filter { it.number != 7 } +
            Field(7, 2, bytes = encodeFields(newGraph))
        return encodeFields(newModel)
    }

    /** Constant 节点的 value 张量改名输出名后转 initializer。 */
    private fun constantTensor(node: Node): Tensor {
        val tensorBytes = node.attribute("value")?.messages(5)?.firstOrNull()
            ?: error("Constant 节点 ${node.name} 缺 value 张量")
        val output = node.outputs.firstOrNull()
            ?: error("Constant 节点 ${node.name} 缺输出")
        val fields = parseFields(tensorBytes).filter { it.number != 8 } +
            stringField(8, output)
        return Tensor(encodeFields(fields), output, fields)
    }

    /** BN（推理态）折叠：scale=gamma/sqrt(var+eps)，shift=beta-mean*scale，fp16 [1,C,1,1]。 */
    private fun batchNormAffine(
        node: Node,
        initializers: MutableList<Tensor>,
        byName: Map<String, Tensor>,
        producers: Map<String, Node>,
    ): List<Node> {
        require(node.inputs.size == 5) {
            "BatchNormalization ${node.name} 输入数 ${node.inputs.size}，只支持推理态 5 输入"
        }
        val (x, gamma, beta, mean, variance) = node.inputs
        val eps = node.attribute("epsilon")?.of(2)?.firstOrNull()
            ?.let { Float.fromBits(it.fixed.toInt()).toDouble() }
            ?: error("BatchNormalization ${node.name} 缺 epsilon 属性")
        val g = resolveValues(gamma, byName, producers)
        val b = resolveValues(beta, byName, producers)
        val m = resolveValues(mean, byName, producers)
        val v = resolveValues(variance, byName, producers)
        require(setOf(g.size, b.size, m.size, v.size).size == 1) {
            "BatchNormalization ${node.name} 参数通道数不一致"
        }
        val scale = DoubleArray(g.size) { i -> g[i] / sqrt(v[i] + eps) }
        val shift = DoubleArray(g.size) { i -> b[i] - m[i] * scale[i] }
        initializers += affineTensor("${node.name}.scale", scale)
        initializers += affineTensor("${node.name}.shift", shift)
        val mulOut = "${node.name}.mul"
        return listOf(
            makeNode("Mul", listOf(x, "${node.name}.scale"), listOf(mulOut),
                "${node.name}/Mul"),
            makeNode("Add", listOf(mulOut, "${node.name}.shift"), node.outputs,
                "${node.name}/Add"),
        )
    }

    /** 取常量张量数值：initializer 直达，或沿 Identity 链追溯（bn5-9 借用 bn4-0 的统计量）。 */
    private fun resolveValues(
        name: String,
        byName: Map<String, Tensor>,
        producers: Map<String, Node>,
    ): DoubleArray {
        var current = name
        val seen = mutableSetOf<String>()
        while (current !in byName && seen.add(current)) {
            val producer = producers[current]
            require(producer?.op == "Identity") { "无法解析常量张量 $name" }
            current = producer!!.inputs.firstOrNull()
                ?: error("Identity 节点输出 $current 缺输入")
        }
        return tensorValues(
            byName[current] ?: error("无法解析常量张量 $name（Identity 成环）"),
        )
    }

    /** 从图输出反向闭包剪死节点，再按依赖拓扑重排（原图非拓扑序）。 */
    private fun pruneAndSort(
        kept: List<Node>,
        initializers: List<Tensor>,
        graphFields: List<Field>,
    ): List<Node> {
        val producers = kept
            .flatMap { node -> node.outputs.map { it to node } }.toMap()
        val alive = mutableSetOf<Node>()
        val stack = graphFields.messages(12)
            .map { parseFields(it).firstString(1) }.toMutableList()
        while (stack.isNotEmpty()) {
            producers[stack.removeAt(stack.lastIndex)]?.let { node ->
                when (alive.add(node)) {
                    true -> stack += node.inputs
                    false -> Unit
                }
            }
        }
        val ready = (initializers.map { it.name } + graphFields.messages(11)
            .map { parseFields(it).firstString(1) }).toMutableSet()
        val ordered = mutableListOf<Node>()
        var pending = kept.filter { it in alive }
        while (pending.isNotEmpty()) {
            val progressed = pending.filter { node ->
                node.inputs.all { it.isEmpty() || it in ready }
            }
            require(progressed.isNotEmpty()) {
                val missing = pending.flatMap { it.inputs }
                    .filter { it.isNotEmpty() && it !in ready }
                    .distinct().sorted().take(8)
                "图存在环或悬空输入，无法拓扑排序：$missing"
            }
            ordered += progressed
            ready += progressed.flatMap { it.outputs }
            val done = progressed.toSet()
            pending = pending.filter { it !in done }
        }
        return ordered
    }

    private fun makeNode(
        op: String,
        inputs: List<String>,
        outputs: List<String>,
        name: String,
    ): Node {
        val fields = inputs.map { stringField(1, it) } +
            outputs.map { stringField(2, it) } +
            listOf(stringField(3, name), stringField(4, op))
        return Node(encodeFields(fields), inputs, outputs, name, op, emptyList())
    }

    /** fp16 仿射参数张量，形状 [1,C,1,1] 与图内精度一致。 */
    private fun affineTensor(name: String, values: DoubleArray): Tensor {
        val raw = ByteArray(values.size * 2)
        values.forEachIndexed { i, value ->
            val bits = doubleToHalf(value)
            raw[i * 2] = (bits and 0xff).toByte()
            raw[i * 2 + 1] = (bits ushr 8).toByte()
        }
        val fields = listOf(
            varintField(1, 1), varintField(1, values.size.toLong()),
            varintField(1, 1), varintField(1, 1),
            varintField(2, 10), stringField(8, name), Field(9, 2, bytes = raw),
        )
        return Tensor(encodeFields(fields), name, fields)
    }

    // ---- TensorProto 数值解码（只认 BN 参数可能的 fp16/float/double） ----

    private fun tensorValues(tensor: Tensor): DoubleArray {
        val fields = tensor.fields
        val count = packedVarints(fields, 1)
            .fold(1L) { acc, dim -> acc * dim }.toInt()
        val raw = fields.messages(9).firstOrNull()
        val values = when (val type = fields.firstVarint(2).toInt()) {
            10 -> raw?.let { bytes ->
                DoubleArray(count) { i ->
                    halfToDouble(readFixed(bytes, i * 2, 2).toInt())
                }
            } ?: packedVarints(fields, 5).let { packed ->
                DoubleArray(count) { i ->
                    halfToDouble((packed[i] and 0xffffL).toInt())
                }
            }
            1 -> raw?.let { bytes ->
                DoubleArray(count) { i ->
                    Float.fromBits(readFixed(bytes, i * 4, 4).toInt()).toDouble()
                }
            } ?: packedFixed(fields, 4, 4).let { packed ->
                DoubleArray(count) { i ->
                    Float.fromBits(packed[i].toInt()).toDouble()
                }
            }
            11 -> raw?.let { bytes ->
                DoubleArray(count) { i ->
                    Double.fromBits(readFixed(bytes, i * 8, 8))
                }
            } ?: packedFixed(fields, 10, 8).let { packed ->
                DoubleArray(count) { i -> Double.fromBits(packed[i]) }
            }
            else -> error("BN 参数张量 ${tensor.name} 类型 $type 不支持折叠")
        }
        return values
    }

    private fun halfToDouble(bits: Int): Double {
        val sign = when (bits ushr 15) { 0 -> 1.0; else -> -1.0 }
        val exp = (bits ushr 10) and 0x1f
        val frac = bits and 0x3ff
        return when (exp) {
            0 -> sign * Math.scalb(frac.toDouble(), -24)
            31 -> when (frac) {
                0 -> sign * Double.POSITIVE_INFINITY
                else -> Double.NaN
            }
            else -> sign * Math.scalb(1024.0 + frac, exp - 25)
        }
    }

    /** double → fp16 位模式，舍入到最近偶数（与原型 numpy astype 同口径）。 */
    private fun doubleToHalf(value: Double): Int {
        val bits = value.toRawBits()
        val sign = ((bits ushr 48) and 0x8000L).toInt()
        val exp = ((bits ushr 52) and 0x7ffL).toInt()
        val frac = bits and ((1L shl 52) - 1)
        val e = exp - 1023
        return sign or when {
            exp == 0 -> 0
            exp == 2047 -> when (frac) { 0L -> 0x7c00; else -> 0x7e00 }
            e > 15 -> 0x7c00
            e >= -14 -> {
                val base = ((e + 15) shl 10) or (frac ushr 42).toInt()
                val remainder = frac and ((1L shl 42) - 1)
                base + roundIncrement(remainder, 1L shl 41, base)
            }
            else -> {
                val shift = 28 - e
                when (shift > 53) {
                    true -> 0
                    false -> {
                        val significand = (1L shl 52) or frac
                        val quotient = (significand ushr shift).toInt()
                        val remainder = significand and ((1L shl shift) - 1)
                        quotient + roundIncrement(remainder, 1L shl (shift - 1),
                            quotient)
                    }
                }
            }
        }
    }

    private fun roundIncrement(remainder: Long, half: Long, quotient: Int): Int =
        when {
            remainder > half -> 1
            remainder == half && quotient % 2 == 1 -> 1
            else -> 0
        }

    // ---- 最小 protobuf wire 层：字段原样保留，只认相关字段号 ----

    private class Field(
        val number: Int,
        val wire: Int,
        val varint: Long = 0,
        val bytes: ByteArray? = null,
        val fixed: Long = 0,
    )

    private class Node(
        val raw: ByteArray,
        val inputs: List<String>,
        val outputs: List<String>,
        val name: String,
        val op: String,
        val attributes: List<Field>,
    )

    private fun Node.attribute(name: String): List<Field>? = attributes
        .map { parseFields(it.bytes ?: error("attribute 不是消息字段")) }
        .firstOrNull { it.firstString(1) == name }

    private class Tensor(
        val raw: ByteArray,
        val name: String,
        val fields: List<Field>,
    )

    private fun parseNode(raw: ByteArray): Node {
        val fields = parseFields(raw)
        return Node(
            raw, fields.strings(1), fields.strings(2),
            fields.firstString(3), fields.firstString(4), fields.of(5),
        )
    }

    private fun parseTensor(raw: ByteArray): Tensor {
        val fields = parseFields(raw)
        return Tensor(raw, fields.firstString(8), fields)
    }

    private fun List<Field>.of(number: Int): List<Field> =
        filter { it.number == number }

    private fun List<Field>.strings(number: Int): List<String> =
        of(number).map {
            String(it.bytes ?: error("字段 $number 不是长度分隔"), Charsets.UTF_8)
        }

    private fun List<Field>.messages(number: Int): List<ByteArray> =
        of(number).map { it.bytes ?: error("字段 $number 不是长度分隔") }

    private fun List<Field>.firstString(number: Int): String =
        strings(number).firstOrNull() ?: ""

    private fun List<Field>.firstVarint(number: Int): Long =
        of(number).firstOrNull()?.varint ?: 0L

    private fun stringField(number: Int, value: String): Field =
        Field(number, 2, bytes = value.toByteArray(Charsets.UTF_8))

    private fun varintField(number: Int, value: Long): Field =
        Field(number, 0, varint = value)

    private fun parseFields(bytes: ByteArray): List<Field> {
        val fields = mutableListOf<Field>()
        var pos = 0
        while (pos < bytes.size) {
            val (tag, afterTag) = readVarint(bytes, pos)
            pos = afterTag
            val number = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            require(number > 0) { "protobuf 字段号不合法" }
            pos = when (wire) {
                0 -> readVarint(bytes, pos).also {
                    fields += Field(number, wire, varint = it.first)
                }.second
                2 -> {
                    val (length, start) = readVarint(bytes, pos)
                    require(length in 0..(bytes.size - start).toLong()) {
                        "protobuf 长度字段越界"
                    }
                    val end = start + length.toInt()
                    fields += Field(number, wire,
                        bytes = bytes.copyOfRange(start, end))
                    end
                }
                5 -> fixedField(bytes, pos, 4, number, fields)
                1 -> fixedField(bytes, pos, 8, number, fields)
                else -> error("不支持的 protobuf wire type $wire")
            }
        }
        return fields
    }

    private fun fixedField(
        bytes: ByteArray,
        pos: Int,
        size: Int,
        number: Int,
        fields: MutableList<Field>,
    ): Int {
        require(pos + size <= bytes.size) { "protobuf 定长字段越界" }
        fields += Field(number, when (size) { 4 -> 5; else -> 1 },
            fixed = readFixed(bytes, pos, size))
        return pos + size
    }

    private fun encodeFields(fields: List<Field>): ByteArray {
        val out = ByteArrayOutputStream()
        fields.forEach { field ->
            writeVarint(out, (field.number.toLong() shl 3) or field.wire.toLong())
            when (field.wire) {
                0 -> writeVarint(out, field.varint)
                2 -> (field.bytes ?: error("长度分隔字段缺内容")).also {
                    writeVarint(out, it.size.toLong())
                    out.write(it)
                }
                5 -> writeFixed(out, field.fixed, 4)
                1 -> writeFixed(out, field.fixed, 8)
                else -> error("不支持的 protobuf wire type ${field.wire}")
            }
        }
        return out.toByteArray()
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (true) {
            require(pos < bytes.size) { "protobuf varint 截断" }
            val byte = bytes[pos].toInt() and 0xff
            pos += 1
            result = result or ((byte and 0x7f).toLong() shl shift)
            when {
                byte and 0x80 == 0 -> return result to pos
                shift >= 63 -> error("protobuf varint 过长")
                else -> shift += 7
            }
        }
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var rest = value
        do {
            val byte = (rest and 0x7f).toInt()
            rest = rest ushr 7
            out.write(when (rest) { 0L -> byte; else -> byte or 0x80 })
        } while (rest != 0L)
    }

    private fun readFixed(bytes: ByteArray, pos: Int, size: Int): Long =
        (0 until size).fold(0L) { acc, i ->
            acc or ((bytes[pos + i].toLong() and 0xff) shl (8 * i))
        }

    private fun writeFixed(out: ByteArrayOutputStream, value: Long, size: Int) {
        (0 until size).forEach { i -> out.write((value ushr (8 * i)).toInt()) }
    }

    /** packed/unpacked 两种写法的 repeated varint 一并认。 */
    private fun packedVarints(fields: List<Field>, number: Int): List<Long> =
        fields.of(number).flatMap { field ->
            when (field.wire) {
                0 -> listOf(field.varint)
                2 -> {
                    val bytes = field.bytes ?: error("packed 字段缺内容")
                    val values = mutableListOf<Long>()
                    var pos = 0
                    while (pos < bytes.size) {
                        val (value, next) = readVarint(bytes, pos)
                        values += value
                        pos = next
                    }
                    values
                }
                else -> error("字段 $number 不是 varint")
            }
        }

    /** packed/unpacked 两种写法的 repeated 定长数一并认。 */
    private fun packedFixed(
        fields: List<Field>,
        number: Int,
        size: Int,
    ): List<Long> = fields.of(number).flatMap { field ->
        when (field.wire) {
            1, 5 -> listOf(field.fixed)
            2 -> {
                val bytes = field.bytes ?: error("packed 字段缺内容")
                require(bytes.size % size == 0) { "packed 定长字段长度不整" }
                (bytes.indices step size).map { readFixed(bytes, it, size) }
            }
            else -> error("字段 $number 不是定长数")
        }
    }
}
