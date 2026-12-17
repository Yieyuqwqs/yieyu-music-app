package com.yieyu.core.player.audio

import java.util.Base64
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.tan

/** 网关 ekey 加密流解密（QMC2 形态，坤音同链：ekey 非空走加密流、不按平台分支）。
 * 算法对齐真实本体：ekey base64 后 TEA 派生密钥，密钥长 ≤300 走 Map、>300 走 RC4 分段。
 * 只在内存里用，不落盘、不进日志。 */
class Qmc2Decryptor private constructor(private val key: ByteArray) {

    private val n: Int = key.size
    private val box: IntArray = IntArray(n) { it and 0xFF }
    private val hash: Long

    init {
        var j = 0
        for (i in 0 until n) {
            j = (j + box[i] + (key[i].toInt() and 0xFF)) % n
            val tmp = box[i]
            box[i] = box[j]
            box[j] = tmp
        }
        var h = 1L
        run loop@{
            for (byte in key) {
                val value = byte.toInt() and 0xFF
                when (value) {
                    0 -> Unit
                    else -> {
                        val next = (h * value) and 0xFFFF_FFFFL
                        when {
                            next == 0L || next <= h -> return@loop
                            else -> h = next
                        }
                    }
                }
            }
        }
        hash = h
    }

    /** 就地解密 [length] 字节，[streamOffset] 是这段在整条流里的绝对偏移（seek 后同样成立） */
    fun decrypt(buffer: ByteArray, offset: Int, length: Int, streamOffset: Long) {
        var pos = streamOffset
        var done = 0
        while (done < length) {
            val segEnd = when {
                n <= MAP_MAX_KEY -> Long.MAX_VALUE
                pos < FIRST_SEGMENT -> FIRST_SEGMENT
                else -> (pos / SEGMENT + 1) * SEGMENT
            }
            val chunk = min((length - done).toLong(), segEnd - pos).toInt()
            when {
                n <= MAP_MAX_KEY -> decryptMap(buffer, offset + done, chunk, pos)
                pos < FIRST_SEGMENT -> decryptFirst(buffer, offset + done, chunk, pos)
                else -> decryptSegment(buffer, offset + done, chunk, pos)
            }
            pos += chunk
            done += chunk
        }
    }

    private fun decryptMap(buffer: ByteArray, offset: Int, length: Int, streamOffset: Long) {
        for (i in 0 until length) {
            var at = streamOffset + i
            at = when {
                at > MAP_BOUNDARY -> at % MAP_BOUNDARY
                else -> at
            }
            val idx = ((at * at + 71_214L) % n).toInt()
            val shift = ((idx and 0x07) + 4) % 8
            val value = key[idx].toInt() and 0xFF
            val mask = ((value shl shift) or (value ushr shift)) and 0xFF
            buffer[offset + i] = (buffer[offset + i].toInt() xor mask).toByte()
        }
    }

    private fun segmentSkip(id: Long): Int {
        val seed = key[(id % n).toInt()].toInt() and 0xFF
        return when (seed) {
            0 -> 0
            else -> ((hash.toDouble() / ((id + 1) * seed) * 100.0).toLong() % n).toInt()
        }
    }

    private fun decryptFirst(buffer: ByteArray, offset: Int, length: Int, streamOffset: Long) {
        for (i in 0 until length) {
            val mask = key[segmentSkip(streamOffset + i)].toInt()
            buffer[offset + i] = (buffer[offset + i].toInt() xor mask).toByte()
        }
    }

    private fun decryptSegment(buffer: ByteArray, offset: Int, length: Int, streamOffset: Long) {
        val state = box.copyOf()
        var j = 0
        var k = 0
        val skip = (streamOffset % SEGMENT).toInt() + segmentSkip(streamOffset / SEGMENT)
        for (i in -skip until length) {
            j = (j + 1) % n
            k = (state[j] + k) % n
            val tmp = state[j]
            state[j] = state[k]
            state[k] = tmp
            i.takeIf { it >= 0 }?.let { at ->
                val mask = state[(state[j] + state[k]) % n]
                buffer[offset + at] = (buffer[offset + at].toInt() xor mask).toByte()
            }
        }
    }

    companion object {
        private const val MAP_MAX_KEY = 300
        private const val MAP_BOUNDARY = 0x7FFFL
        private const val FIRST_SEGMENT = 128L
        private const val SEGMENT = 5_120L
        private val ENCV2_PREFIX = "QQMusic EncV2,Key:".toByteArray(Charsets.US_ASCII)
        private val ENCV2_KEY1 = byteArrayOf(
            0x33, 0x38, 0x36, 0x5A, 0x4A, 0x59, 0x21, 0x40,
            0x23, 0x2A, 0x24, 0x25, 0x5E, 0x26, 0x29, 0x28,
        )
        private val ENCV2_KEY2 = byteArrayOf(
            0x2A, 0x24, 0x25, 0x5E, 0x26, 0x29, 0x28, 0x23,
            0x40, 0x21, 0x33, 0x38, 0x36, 0x5A, 0x4A, 0x59,
        )

        /** ekey 原样进来：只做空白→+ 的 base64 规范化（坤音同口径），派生失败返回 null 不假装能解 */
        fun fromEkey(ekey: String): Qmc2Decryptor? = runCatching {
            Base64.getDecoder().decode(ekey.trim().replace(' ', '+'))
        }.getOrNull()
            ?.let { deriveKey(it) }
            ?.takeIf { it.isNotEmpty() }
            ?.let { Qmc2Decryptor(it) }

        internal fun fromKey(key: ByteArray): Qmc2Decryptor = Qmc2Decryptor(key)

        private fun deriveKey(rawInput: ByteArray): ByteArray? {
            val raw = when {
                rawInput.startsWith(ENCV2_PREFIX) -> decryptEncV2(rawInput)
                    ?.takeIf { it.size >= 16 }
                else -> rawInput.takeIf { it.size >= 16 }
            } ?: return null
            val simple = ByteArray(8) { i ->
                (abs(tan(106.0 + i * 0.1)) * 100.0).toInt().toByte()
            }
            val teaKey = ByteArray(16) { i ->
                when (i % 2) {
                    0 -> simple[i / 2]
                    else -> raw[i / 2]
                }
            }
            return decryptTencentTea(raw.copyOfRange(8, raw.size), teaKey)
                ?.let { raw.copyOfRange(0, 8) + it }
        }

        private fun decryptEncV2(raw: ByteArray): ByteArray? =
            decryptTencentTea(raw.copyOfRange(ENCV2_PREFIX.size, raw.size), ENCV2_KEY1)
                ?.let { decryptTencentTea(it, ENCV2_KEY2) }
                ?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)

        private fun decryptTencentTea(input: ByteArray, key: ByteArray): ByteArray? {
            val valid = input.size % 8 == 0 && input.size >= 16
            val dest = teaDecryptBlock(input.copyOfRange(0, min(8, input.size)), key)
            val padLen = dest[0].toInt() and 0x07
            val outLen = input.size - 1 - padLen - 2 - 7
            return (valid && outLen > 0).takeIf { it }?.let {
                val out = ByteArray(outLen)
                var ivPrev = ByteArray(8)
                var ivCur = input.copyOfRange(0, 8)
                var block = dest
                var inPos = 8
                var destIdx = 1 + padLen
                fun cryptBlock() {
                    ivPrev = ivCur
                    ivCur = input.copyOfRange(inPos, inPos + 8)
                    block = teaDecryptBlock(
                        ByteArray(8) { i -> (block[i].toInt() xor input[inPos + i].toInt()).toByte() },
                        key,
                    )
                    inPos += 8
                    destIdx = 0
                }
                var skipped = 0
                while (skipped < 2) {
                    when {
                        destIdx < 8 -> {
                            destIdx++
                            skipped++
                        }
                        else -> cryptBlock()
                    }
                }
                var outPos = 0
                while (outPos < outLen) {
                    when {
                        destIdx < 8 -> {
                            out[outPos] = (block[destIdx].toInt() xor ivPrev[destIdx].toInt()).toByte()
                            destIdx++
                            outPos++
                        }
                        else -> cryptBlock()
                    }
                }
                out
            }
        }

        private fun teaDecryptBlock(block: ByteArray, key: ByteArray): ByteArray {
            fun word(bytes: ByteArray, at: Int): Int =
                ((bytes[at].toInt() and 0xFF) shl 24) or
                    ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[at + 2].toInt() and 0xFF) shl 8) or
                    (bytes[at + 3].toInt() and 0xFF)
            val padded = block.copyOf(8)
            var v0 = word(padded, 0)
            var v1 = word(padded, 4)
            val k0 = word(key, 0)
            val k1 = word(key, 4)
            val k2 = word(key, 8)
            val k3 = word(key, 12)
            val delta = 0x9E3779B9.toInt()
            var total = delta * 16
            repeat(16) {
                v1 -= ((v0 shl 4) + k2) xor (v0 + total) xor ((v0 ushr 5) + k3)
                v0 -= ((v1 shl 4) + k0) xor (v1 + total) xor ((v1 ushr 5) + k1)
                total -= delta
            }
            return ByteArray(8) { i ->
                val value = when {
                    i < 4 -> v0 ushr (24 - i * 8)
                    else -> v1 ushr (24 - (i - 4) * 8)
                }
                value.toByte()
            }
        }
    }
}
