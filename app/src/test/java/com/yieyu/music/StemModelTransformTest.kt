package com.yieyu.music

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图变换单测：合成迷你 ONNX 字节（BN+Constant+Identity 借用+死节点+非拓扑序）
 * 验证变换后算子集与仿射数值。编解码在测试内独立实现，不借被测代码，
 * 免得两边同错还互相点头。本地无 Java，待 CI 跑（Python 镜像已先行验证）。
 */
class StemModelTransformTest {

    // ---- 独立 wire 编码 ----

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var rest = value
        do {
            val byte = (rest and 0x7f).toInt()
            rest = rest ushr 7
            out.write(if (rest == 0L) byte else byte or 0x80)
        } while (rest != 0L)
        return out.toByteArray()
    }

    private fun field(number: Int, wire: Int, payload: ByteArray): ByteArray =
        varint((number.toLong() shl 3) or wire.toLong()) + payload

    private fun lenField(number: Int, payload: ByteArray): ByteArray =
        field(number, 2, varint(payload.size.toLong()) + payload)

    private fun strField(number: Int, value: String): ByteArray =
        lenField(number, value.toByteArray(Charsets.UTF_8))

    private fun varField(number: Int, value: Long): ByteArray =
        field(number, 0, varint(value))

    private fun fixed32Field(number: Int, bits: Int): ByteArray =
        field(number, 5, ByteArray(4) { i -> (bits ushr (8 * i)).toByte() })

    private fun concat(parts: List<ByteArray>): ByteArray =
        parts.fold(ByteArray(0)) { acc, part -> acc + part }

    private fun halfRaw(bits: List<Int>): ByteArray =
        ByteArray(bits.size * 2) { i -> (bits[i / 2] ushr (8 * (i % 2))).toByte() }

    /** fp16 张量：dims 原样逐个写（packed 变体在 gamma 上单独拼）。 */
    private fun halfTensor(name: String, dims: List<Long>, bits: List<Int>): ByteArray =
        concat(
            dims.map { varField(1, it) } + listOf(
                varField(2, 10), strField(8, name), lenField(9, halfRaw(bits)),
            ),
        )

    private fun node(
        op: String,
        inputs: List<String>,
        outputs: List<String>,
        name: String,
        attributes: List<ByteArray> = emptyList(),
    ): ByteArray = concat(
        inputs.map { strField(1, it) } + outputs.map { strField(2, it) } +
            listOf(strField(3, name), strField(4, op)) +
            attributes.map { lenField(5, it) },
    )

    private fun floatAttr(name: String, value: Float): ByteArray =
        strField(1, name) + fixed32Field(2, value.toRawBits())

    private fun tensorAttr(name: String, tensor: ByteArray): ByteArray =
        strField(1, name) + lenField(5, tensor)

    private fun valueInfo(name: String): ByteArray = strField(1, name)

    /**
     * 主合成模型：BN 在图首、输入 Cast 在图尾（非拓扑序），mean/var 经
     * Identity 借用 m0/v0，Constant 供尾部 Add，另有死 Relu 与无用 initializer。
     * gamma=[gamma0,4] beta=[1,-1] mean=[0.5,1] var=[0.75,15.75] eps=0.25
     * → scale=[gamma0,1] shift=[1-0.5*gamma0,-2]。
     */
    private fun mainModel(gamma0Bits: Int = 0x4000): ByteArray {
        val gamma = concat(
            listOf(
                lenField(1, varint(2)), // dims packed 写法
                varField(2, 10), strField(8, "gamma"),
                lenField(9, halfRaw(listOf(gamma0Bits, 0x4400))),
            ),
        )
        val beta = concat(
            listOf(
                varField(1, 2), varField(2, 10),
                lenField(5, varint(0x3c00) + varint(0xbc00)), // int32_data packed
                strField(8, "beta"),
            ),
        )
        val initializers = listOf(
            gamma, beta,
            halfTensor("m0", listOf(2), listOf(0x3800, 0x3c00)),
            halfTensor("v0", listOf(2), listOf(0x3a00, 0x4be0)),
            halfTensor("unused", listOf(1), listOf(0x3c00)),
        )
        val nodes = listOf(
            node(
                "BatchNormalization",
                listOf("x2", "gamma", "beta", "mean_alias", "var_alias"),
                listOf("y"), "bn", listOf(floatAttr("epsilon", 0.25f)),
            ),
            node("Identity", listOf("m0"), listOf("mean_alias"), "id_mean"),
            node("Identity", listOf("v0"), listOf("var_alias"), "id_var"),
            node(
                "Constant", emptyList(), listOf("c1"), "const1",
                listOf(
                    tensorAttr(
                        "value",
                        halfTensor("orig_name", listOf(1), listOf(0x3800)),
                    ),
                ),
            ),
            node("Add", listOf("y", "c1"), listOf("z"), "add1"),
            node("Relu", listOf("x"), listOf("dead_out"), "dead"),
            node(
                "Cast", listOf("x"), listOf("x2"), "cast1",
                listOf(strField(1, "to") + varField(3, 10)),
            ),
        )
        val graph = concat(
            listOf(strField(2, "g")) +
                nodes.map { lenField(1, it) } +
                initializers.map { lenField(5, it) } +
                listOf(
                    lenField(11, valueInfo("x")),
                    lenField(12, valueInfo("z")),
                    lenField(13, valueInfo("y")),
                ),
        )
        return concat(
            listOf(
                varField(1, 7), strField(2, "test-producer"),
                lenField(7, graph), lenField(8, varField(2, 13)),
            ),
        )
    }

    // ---- 独立 wire 解码 ----

    private class F(val number: Int, val wire: Int, val varint: Long,
        val bytes: ByteArray?, val fixed: Long)

    private fun parse(bytes: ByteArray): List<F> {
        val fields = mutableListOf<F>()
        var pos = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = bytes[pos].toInt() and 0xff
                pos += 1
                result = result or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
        }
        while (pos < bytes.size) {
            val tag = readVarint()
            val number = (tag ushr 3).toInt()
            when (val wire = (tag and 7L).toInt()) {
                0 -> fields += F(number, wire, readVarint(), null, 0)
                2 -> {
                    val length = readVarint().toInt()
                    fields += F(number, wire, 0,
                        bytes.copyOfRange(pos, pos + length), 0)
                    pos += length
                }
                5, 1 -> {
                    val size = if (wire == 5) 4 else 8
                    var fixed = 0L
                    for (i in 0 until size) {
                        fixed = fixed or
                            ((bytes[pos + i].toLong() and 0xff) shl (8 * i))
                    }
                    fields += F(number, wire, 0, null, fixed)
                    pos += size
                }
                else -> error("wire $wire")
            }
        }
        return fields
    }

    private fun List<F>.of(number: Int) = filter { it.number == number }
    private fun List<F>.strings(number: Int) =
        of(number).map { String(it.bytes!!, Charsets.UTF_8) }
    private fun List<F>.firstString(number: Int) =
        strings(number).firstOrNull() ?: ""
    private fun List<F>.messages(number: Int) =
        of(number).map { parse(it.bytes!!) }

    private fun graphOf(model: ByteArray): List<F> =
        parse(model).messages(7).single()

    private fun nodesOf(graph: List<F>): List<List<F>> = graph.messages(1)

    private fun initializersOf(graph: List<F>): Map<String, List<F>> =
        graph.messages(5).associateBy { it.firstString(8) }

    private fun halfBits(tensor: List<F>): List<Int> {
        val raw = tensor.of(9).single().bytes!!
        return (raw.indices step 2).map { i ->
            (raw[i].toInt() and 0xff) or ((raw[i + 1].toInt() and 0xff) shl 8)
        }
    }

    private fun dimsOf(tensor: List<F>): List<Long> =
        tensor.of(1).flatMap { field ->
            when (field.wire) {
                0 -> listOf(field.varint)
                else -> {
                    val packed = field.bytes!!
                    val dims = mutableListOf<Long>()
                    var pos = 0
                    while (pos < packed.size) {
                        var value = 0L
                        var shift = 0
                        while (true) {
                            val byte = packed[pos].toInt() and 0xff
                            pos += 1
                            value = value or ((byte and 0x7f).toLong() shl shift)
                            if (byte and 0x80 == 0) break
                            shift += 7
                        }
                        dims += value
                    }
                    dims
                }
            }
        }

    // ---- 用例 ----

    @Test
    fun transform_foldsBatchNormConstantAndPrunes() {
        val model = parse(StemModelTransform.transform(mainModel()))
        assertEquals(7L, model.of(1).single().varint)
        assertEquals("test-producer", model.firstString(2))
        assertEquals(13L, model.messages(8).single().of(2).single().varint)

        val graph = graphOf(StemModelTransform.transform(mainModel()))
        val nodes = nodesOf(graph)
        assertEquals(
            listOf("Cast", "Mul", "Add", "Add"),
            nodes.map { it.firstString(4) },
        )
        assertEquals(listOf("cast1", "bn/Mul", "bn/Add", "add1"),
            nodes.map { it.firstString(3) })
        assertEquals(listOf("x2", "bn.scale"), nodes[1].strings(1))
        assertEquals(listOf("bn.mul"), nodes[1].strings(2))
        assertEquals(listOf("bn.mul", "bn.shift"), nodes[2].strings(1))
        assertEquals(listOf("y"), nodes[2].strings(2))
        assertEquals(listOf("y", "c1"), nodes[3].strings(1))
        assertEquals(listOf("z"), nodes[3].strings(2))
        assertEquals("x", graph.messages(11).single().firstString(1))
        assertEquals("z", graph.messages(12).single().firstString(1))

        val initializers = initializersOf(graph)
        assertEquals(setOf("bn.scale", "bn.shift", "c1"), initializers.keys)
        val scale = initializers.getValue("bn.scale")
        assertEquals(listOf(1L, 2L, 1L, 1L), dimsOf(scale))
        assertEquals(10L, scale.of(2).single().varint)
        assertEquals(listOf(0x4000, 0x3c00), halfBits(scale)) // [2, 1]
        assertEquals(listOf(0x0000, 0xc000),
            halfBits(initializers.getValue("bn.shift"))) // [0, -2]
        assertEquals(listOf(0x3800),
            halfBits(initializers.getValue("c1"))) // Constant 改名保留
    }

    @Test
    fun transform_floatAndDoubleParams() {
        fun rawTensor(name: String, type: Long, raw: ByteArray) = concat(
            listOf(
                varField(1, 1), varField(2, type), strField(8, name),
                lenField(9, raw),
            ),
        )
        fun floatRaw(value: Float) =
            ByteArray(4) { i -> (value.toRawBits() ushr (8 * i)).toByte() }
        fun doubleRaw(value: Double) =
            ByteArray(8) { i -> (value.toRawBits() ushr (8 * i)).toByte() }
        // gamma=6f(raw) beta=5.0(raw) mean=2f(float_data) var=8.0(double_data)
        // eps=1 → scale=6/3=2，shift=5-2*2=1
        val mean = concat(
            listOf(
                varField(1, 1), varField(2, 1), strField(8, "mean"),
                lenField(4, floatRaw(2f)),
            ),
        )
        val variance = concat(
            listOf(
                varField(1, 1), varField(2, 11), strField(8, "var"),
                lenField(10, doubleRaw(8.0)),
            ),
        )
        val graph = concat(
            listOf(
                lenField(
                    1,
                    node(
                        "BatchNormalization",
                        listOf("x", "gamma", "beta", "mean", "var"),
                        listOf("y"), "bn", listOf(floatAttr("epsilon", 1f)),
                    ),
                ),
                lenField(5, rawTensor("gamma", 1, floatRaw(6f))),
                lenField(5, rawTensor("beta", 11, doubleRaw(5.0))),
                lenField(5, mean),
                lenField(5, variance),
                lenField(11, valueInfo("x")),
                lenField(12, valueInfo("y")),
            ),
        )
        val transformed = StemModelTransform.transform(
            concat(listOf(varField(1, 7), lenField(7, graph))),
        )
        val outGraph = graphOf(transformed)
        assertEquals(listOf("Mul", "Add"),
            nodesOf(outGraph).map { it.firstString(4) })
        val initializers = initializersOf(outGraph)
        assertEquals(listOf(0x4000),
            halfBits(initializers.getValue("bn.scale")))
        assertEquals(listOf(0x3c00),
            halfBits(initializers.getValue("bn.shift")))
    }

    @Test
    fun transform_rejectsNonConstantBnParams() {
        val graph = concat(
            listOf(
                lenField(1, node("Relu", listOf("x"), listOf("mean"), "relu")),
                lenField(
                    1,
                    node(
                        "BatchNormalization",
                        listOf("x", "gamma", "beta", "mean", "var"),
                        listOf("y"), "bn", listOf(floatAttr("epsilon", 0.25f)),
                    ),
                ),
                lenField(5, halfTensor("gamma", listOf(1), listOf(0x3c00))),
                lenField(5, halfTensor("beta", listOf(1), listOf(0x3c00))),
                lenField(5, halfTensor("var", listOf(1), listOf(0x3c00))),
                lenField(11, valueInfo("x")),
                lenField(12, valueInfo("y")),
            ),
        )
        val error = assertThrows(IllegalStateException::class.java) {
            StemModelTransform.transform(
                concat(listOf(varField(1, 7), lenField(7, graph))),
            )
        }
        assertTrue(error.message!!.contains("无法解析常量张量 mean"))
    }

    @Test
    fun ensureTransformed_cachesBySourceHash() {
        val dir = Files.createTempDirectory("stem-transform").toFile()
        try {
            val source = File(dir, "vocals.fp16.onnx")
            source.writeBytes(mainModel())
            val target = StemModelTransform.ensureTransformed(source)
            assertEquals("vocals.fp16.mobile.onnx", target.name)
            assertTrue(target.isFile)
            assertTrue(
                target.readBytes()
                    .contentEquals(StemModelTransform.transform(mainModel())),
            )
            target.setLastModified(1_000_000L)
            StemModelTransform.ensureTransformed(source)
            assertEquals(1_000_000L, target.lastModified())

            source.writeBytes(mainModel(gamma0Bits = 0x4600)) // gamma0: 2 → 6
            StemModelTransform.ensureTransformed(source)
            val scale = initializersOf(graphOf(target.readBytes()))
                .getValue("bn.scale")
            assertEquals(listOf(0x4600, 0x3c00), halfBits(scale))
        } finally {
            dir.deleteRecursively()
        }
    }
}
